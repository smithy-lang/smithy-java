/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import com.sun.management.OperatingSystemMXBean;
import java.io.Closeable;
import java.io.DataInput;
import java.io.DataOutput;
import java.io.EOFException;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * Offers pre-serialized HTTP/1.1 requests at a fixed rate over a fixed pool of keep-alive connections: an open
 * loop. Arrivals are evenly spaced on a schedule that depends only on an epoch and a sequence number, so a slow
 * server is offered exactly what a fast one is, and a response's latency runs from the time its request was
 * scheduled, not from when it could be sent.
 *
 * <p>A few threads each own a share of the pool, and each runs one loop without blocking: read what has arrived
 * on its connections, then send a bounded number of the arrivals that are due. Nothing is shared between threads
 * on the request path. A connection carries one request at a time. An arrival that finds every connection of its
 * thread busy waits in a bounded queue and keeps its scheduled time.
 *
 * <p>Load is continuous between {@link #begin} and {@link #end}. A {@link #window} marks a stretch of the
 * schedule: every arrival scheduled in it is followed to its outcome, also after the window has closed, and the
 * call returns when all of them have one. {@link #edge} marks an instant on the same load for a caller that wants
 * to read its own clocks at regular intervals. Uses only the JDK.
 */
public final class RateGenerator implements Closeable {

    /** The deadlines for which a window reports how many arrivals completed on time, in nanoseconds. */
    public static final long[] ON_TIME_NANOS = {1_000_000L, 5_000_000L, 10_000_000L, 50_000_000L};

    /** The largest deadline. An arrival not completed within it is a miss, and misses decide an early stop. */
    public static final long DEADLINE_NANOS = ON_TIME_NANOS[ON_TIME_NANOS.length - 1];

    /** A request not answered this long after its first write attempt is timed out and its connection replaced. */
    public static final long DEFAULT_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(5);

    /** Arrivals one thread can hold while all its connections are busy. One past this is dropped. */
    public static final int DEFAULT_WAITING_CAPACITY = 65_536;

    /** Due arrivals one thread sends before it reads its connections again. */
    static final int DISPATCH_BATCH = 16;

    public static final int MAX_CONNECTIONS = 8_192;
    public static final int MAX_THREADS = 64;

    private static final long LEAD_NANOS = TimeUnit.MILLISECONDS.toNanos(20);
    private static final long SPIN_NANOS = TimeUnit.MICROSECONDS.toNanos(200);
    private static final long TICK_NANOS = TimeUnit.MILLISECONDS.toNanos(5);
    /** How long a practice window is. Shorter than a warmup slice, so it closes and reports before the next. */
    private static final long PRACTICE_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final int READ_BUFFER = 64 * 1024;
    /** The most one thread reads in one pass over its connections before it looks at due arrivals again. */
    static final long DEFAULT_POLL_BYTE_BUDGET = 8L * 1024 * 1024;
    /** A loop gap longer than this is recorded by itself, with the time it began. */
    public static final long STALL_NANOS = 1_000_000L;
    /** The most stalls one thread records in one window. */
    static final int MAX_STALLS = 64;
    private static final int PREPARE_TIMEOUT_MILLIS = 10_000;

    private static final int CONNECTING = 0;
    private static final int IDLE = 1;
    private static final int WRITING = 2;
    private static final int READING = 3;
    /** Connected, and setting the connection up: the TLS handshake, then the HTTP/2 preface and settings. */
    private static final int OPENING = 4;
    private static final int RESOLVED = 4;

    /**
     * Prints where every pass over the sockets longer than 5 ms spent its time, and the stack of a thread whose
     * pass has lasted 3 ms. For finding a stall's cause; {@code --log-generator-jvm} turns it on.
     */
    private static final boolean TRACE_STALLS = Boolean.getBoolean("smithy.bench.generator.traceStalls");
    private static final long TRACE_STALL_NANOS = TimeUnit.MILLISECONDS.toNanos(5);

    /**
     * For -Dsmithy.bench.generator.traceStalls: a thread that looks at each generator thread every half
     * millisecond and prints its stack when its pass over the sockets has lasted more than 3 ms.
     */
    private static final Set<Shard> WATCHED = ConcurrentHashMap.newKeySet();
    private static Thread watchdog;

    private static synchronized void watch(Shard shard) {
        WATCHED.add(shard);
        if (watchdog == null) {
            watchdog = new Thread(() -> {
                var dumped = new HashMap<Shard, Long>();
                while (true) {
                    LockSupport.parkNanos(500_000);
                    long now = System.nanoTime();
                    for (Shard watched : WATCHED) {
                        Thread thread = watched.thread;
                        long started = watched.pollStartNanos;
                        if (thread == null || !thread.isAlive()) {
                            WATCHED.remove(watched);
                            continue;
                        }
                        if (now - started > 3_000_000 && !Long.valueOf(started).equals(dumped.get(watched))) {
                            dumped.put(watched, started);
                            Thread.State state = thread.getState();
                            long before = System.nanoTime();
                            StackTraceElement[] stack = thread.getStackTrace();
                            long after = System.nanoTime();
                            var text = new StringBuilder("rategen-" + watched.index + " in a pass for "
                                    + (before - started) / 1_000 + " us, state " + state + ", stack taken in "
                                    + (after - before) / 1_000 + " us at epoch us " + LoadGenerator.epochMicros()
                                    + ":");
                            for (int i = 0; i < Math.min(stack.length, 14); i++) {
                                text.append(" | ").append(stack[i]);
                            }
                            System.out.println(text);
                        }
                    }
                }
            }, "rategen-watchdog");
            watchdog.setDaemon(true);
            watchdog.start();
        }
    }

    private static final int COMPLETED = 0;
    private static final int FAILED = 1;
    private static final int TIMED_OUT = 2;

    private InetSocketAddress server;
    private Wire wire = Wire.HTTP;
    private ByteBuffer request;
    /** The request as HTTP/2 says it, or null when the connections speak HTTP/1.1. */
    private Http2Framing.Request http2Request;
    private int expectedStatus;
    private long expectedBodyBytes;
    private int expectedHeaderCount;
    private boolean headRequest;
    private int connections;

    private Shard[] shards = new Shard[0];
    private boolean running;
    private boolean broken;
    private boolean hasEdge;
    private long lastEdgeNanos;
    private double offeredRate;

    private long timeoutNanos = DEFAULT_TIMEOUT_NANOS;
    private long sweepNanos = TimeUnit.MILLISECONDS.toNanos(10);
    private int waitingCapacity = DEFAULT_WAITING_CAPACITY;
    private long pollByteBudget = DEFAULT_POLL_BYTE_BUDGET;
    private volatile Interference interference;

    /** The schedule: arrival {@code n} is due at {@code epochNanos + round(n * intervalNanos)}. */
    private volatile long epochNanos;
    private volatile double intervalNanos;

    private volatile boolean offering;
    private volatile boolean aborted;
    private volatile Window window;
    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    /** Told when an edge is reached, with the edge's time on the system wall clock ({@link LoadGenerator#epochMicros}). */
    public interface EdgeListener {
        void edge(long edgeEpochMicros) throws IOException;
    }

    /** For tests: called on a generator thread before it looks for due arrivals. It may stall the thread. */
    interface Interference {
        void beforeDispatch(int thread, long nextSequence);

        /** Called before a connection that is ready is read. */
        default void beforeRead(int thread) {}

        /** Called when a response has been read to its end and stamped, before its arrival gets its outcome. */
        default void beforeOutcome(int thread, boolean inWindow) {}
    }

    /**
     * When a window is stopped before its end because its failure is already certain. Fractions are of the
     * window's planned arrivals. A negative fraction never stops.
     *
     * @param maxMissFraction stop once more than this share of the planned arrivals has irreversibly missed
     *        {@link #DEADLINE_NANOS}
     * @param maxExhaustedFraction stop once more than this share found the pool exhausted
     * @param stopOnUnsent stop as soon as one arrival could not be sent at all
     */
    public record StopRule(double maxMissFraction, double maxExhaustedFraction, boolean stopOnUnsent) {
        public static final StopRule NEVER = new StopRule(-1, -1, false);
    }

    /**
     * Replaces previous connections with a pool of {@code connections}, split evenly between {@code threads},
     * and sends one checked request on each: the same checks as {@link LoadGenerator#prepare}.
     */
    public void prepare(
            InetSocketAddress server,
            int connections,
            int threads,
            byte[] request,
            int expectedStatus,
            boolean headRequest,
            long expectedBodyBytes
    ) throws IOException {
        if (running) {
            throw new IllegalStateException("Call end before prepare");
        }
        if (threads <= 0 || threads > MAX_THREADS) {
            throw new IllegalArgumentException("threads must be between 1 and " + MAX_THREADS);
        }
        if (connections < threads || connections > MAX_CONNECTIONS) {
            throw new IllegalArgumentException("connections must be between the thread count and " + MAX_CONNECTIONS);
        }
        if (request.length == 0) {
            throw new IllegalArgumentException("The request is empty");
        }
        if (expectedBodyBytes < 0) {
            throw new IllegalArgumentException("The expected body length is negative");
        }
        closeShards();
        this.server = server;
        this.request = ByteBuffer.allocateDirect(request.length).put(request).flip().asReadOnlyBuffer();
        this.http2Request = wire.http2() ? Http2Framing.Request.of(request, wire.tls()) : null;
        this.expectedStatus = expectedStatus;
        this.headRequest = headRequest;
        this.expectedBodyBytes = expectedBodyBytes;
        this.connections = connections;
        this.broken = false;
        this.failure.set(null);
        Shard[] created = new Shard[threads];
        try {
            for (int k = 0; k < threads; k++) {
                // Connection i belongs to thread i mod threads.
                created[k] = new Shard(k, threads, (connections - k + threads - 1) / threads);
            }
            for (int i = 0; i < connections; i++) {
                created[i % threads].adopt(checkedConnection(i, request));
            }
        } catch (IOException | RuntimeException e) {
            for (Shard shard : created) {
                if (shard != null) {
                    shard.close();
                }
            }
            throw e;
        }
        this.shards = created;
    }

    private Conn checkedConnection(int index, byte[] bytes) throws IOException {
        if (wire != Wire.HTTP) {
            return checkedConnectionOver(index);
        }
        SocketChannel channel = SocketChannel.open();
        try {
            channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
            channel.socket().connect(server, PREPARE_TIMEOUT_MILLIS);
            // Bounded: nothing else watches a connection that stalls here.
            channel.socket().setSoTimeout(PREPARE_TIMEOUT_MILLIS);
            channel.socket().getOutputStream().write(bytes);
            var reader = new Http1ResponseReader(channel.socket().getInputStream());
            RawResponse response = reader.read(headRequest);
            if (response.status() != expectedStatus) {
                throw new IOException("Connection " + index + " got status " + response.status() + ", expected "
                        + expectedStatus);
            }
            if (response.body().length != expectedBodyBytes) {
                throw new IOException("Connection " + index + " got a response body of " + response.body().length
                        + " bytes, expected " + expectedBodyBytes);
            }
            if (index == 0) {
                expectedHeaderCount = response.headers().size();
            } else if (response.headers().size() != expectedHeaderCount) {
                throw new IOException("Connection " + index + " got " + response.headers().size()
                        + " response headers, connection 0 got " + expectedHeaderCount);
            }
            if (reader.connectionClose()) {
                throw new IOException("Connection " + index + ": the server asked to close the connection; "
                        + "replay needs keep-alive");
            }
            if (reader.hasUnreadBytes()) {
                throw new IOException("Connection " + index + ": the server sent more than one response");
            }
            channel.configureBlocking(false);
            return new Conn(channel, Link.open(channel, wire, server), null, request);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /**
     * Opens a connection over TLS, HTTP/2 or both, sets it up and sends one checked request on it, all in
     * blocking mode: the same checks as the plaintext HTTP/1.1 path, through the layers a run uses.
     */
    private Conn checkedConnectionOver(int index) throws IOException {
        Link link = wire.openBlocking(server, PREPARE_TIMEOUT_MILLIS);
        SocketChannel channel = link.channel;
        // A blocking channel read has no timeout of its own: nothing else watches a connection that stalls here.
        var deadline = ReplayConnection.closeAfter(channel, PREPARE_TIMEOUT_MILLIS);
        try {
            Http2Framing http2 = wire.http2() ? new Http2Framing() : null;
            Conn conn = new Conn(channel, link, http2, request);
            ByteBuffer read = ByteBuffer.allocate(READ_BUFFER);
            ByteBuffer out;
            if (http2 != null) {
                writeAll(link, http2.preface());
                while (!http2.ready()) {
                    readSome(link, read);
                    while (read.hasRemaining()) {
                        if (http2.feed(read)) {
                            throw new IOException("Connection " + index + ": a response to no request");
                        }
                    }
                }
                out = http2.request(http2Request);
            } else {
                conn.parser.reset(headRequest);
                out = conn.out.clear();
            }
            writeAll(link, out);
            boolean ended = false;
            while (!ended) {
                readSome(link, read);
                while (read.hasRemaining()) {
                    if (http2 != null) {
                        ended |= http2.feed(read);
                    } else if (conn.parser.feed(read)) {
                        ended = true;
                        if (read.hasRemaining()) {
                            throw new IOException("Connection " + index + ": the server sent more than one response");
                        }
                    }
                }
            }
            if (conn.status() != expectedStatus) {
                throw new IOException("Connection " + index + " got status " + conn.status() + ", expected "
                        + expectedStatus);
            }
            if (conn.bodyBytes() != expectedBodyBytes) {
                throw new IOException("Connection " + index + " got a response body of " + conn.bodyBytes()
                        + " bytes, expected " + expectedBodyBytes);
            }
            if (index == 0) {
                expectedHeaderCount = conn.headerCount();
            } else if (conn.headerCount() != expectedHeaderCount) {
                throw new IOException("Connection " + index + " got " + conn.headerCount()
                        + " response headers, connection 0 got " + expectedHeaderCount);
            }
            if (conn.connectionClose()) {
                throw new IOException("Connection " + index + ": the server asked to close the connection; "
                        + "replay needs keep-alive");
            }
            channel.configureBlocking(false);
            return conn;
        } catch (IOException | RuntimeException e) {
            link.close();
            if (deadline.isDone() && !deadline.isCancelled()) {
                throw new IOException("Connection " + index + " was not ready within " + PREPARE_TIMEOUT_MILLIS
                        + " ms", e);
            }
            throw e;
        } finally {
            deadline.cancel(false);
        }
    }

    private static void writeAll(Link link, ByteBuffer bytes) throws IOException {
        if (!link.write(bytes)) {
            throw new IOException("A blocking write did not write everything");
        }
    }

    private static void readSome(Link link, ByteBuffer into) throws IOException {
        into.clear();
        int n = link.read(into);
        if (n < 0) {
            throw new EOFException("The server closed the connection");
        }
        into.flip();
    }

    /**
     * Starts offering {@code requestsPerSecond} on a new schedule. Load continues until {@link #end}.
     */
    public void begin(double requestsPerSecond) {
        if (shards.length == 0 || broken) {
            throw new IllegalStateException("Call prepare before begin");
        }
        if (running) {
            throw new IllegalStateException("Load is already running");
        }
        if (!(requestsPerSecond > 0) || Double.isInfinite(requestsPerSecond)) {
            throw new IllegalArgumentException("The rate must be positive");
        }
        offeredRate = requestsPerSecond;
        intervalNanos = 1e9 / requestsPerSecond;
        epochNanos = System.nanoTime() + LEAD_NANOS;
        hasEdge = false;
        aborted = false;
        offering = true;
        running = true;
        for (Shard shard : shards) {
            shard.start();
        }
    }

    /**
     * Stops offering, waits until every request in flight has an outcome, and stops the threads. Arrivals still
     * waiting for a connection are dropped. The connections stay open for the next {@link #begin}.
     */
    public void end() throws IOException {
        if (!running) {
            return;
        }
        if (window != null && !window.practice) {
            throw new IllegalStateException("A window is open");
        }
        window = null;
        offering = false;
        long deadline = System.nanoTime() + timeoutNanos + TimeUnit.SECONDS.toNanos(10);
        boolean stopped = joinShards(deadline);
        running = false;
        Throwable failed = failure.get();
        if (failed != null || !stopped) {
            abort();
            throw new IOException(failed != null
                    ? "The load failed: " + failed
                    : "The load did not drain", failed);
        }
    }

    /**
     * Marks an instant on the running load and returns what the load has done up to about then. The first edge
     * after {@link #begin} is a moment from now; every later one is {@code nanosAfterPrevious} after the edge
     * before it, whenever this is called, so the edges are evenly spaced and the intervals between them have no
     * holes.
     */
    public Progress edge(long nanosAfterPrevious, EdgeListener listener) throws IOException {
        requireRunning();
        long target = hasEdge ? lastEdgeNanos + nanosAfterPrevious : System.nanoTime() + LEAD_NANOS;
        sleepUntil(target);
        listener.edge(epochMicrosAt(target));
        hasEdge = true;
        lastEdgeNanos = target;
        markPracticeWindow();
        var progress = new Progress();
        for (Shard shard : shards) {
            progress.arrivals += shard.publishedArrivals;
            progress.completions += shard.publishedCompletions;
            progress.late += shard.publishedLate;
            progress.lost += shard.publishedLost;
            progress.queued += shard.publishedQueued;
            progress.waitingNow += shard.publishedWaiting;
            progress.inFlightNow += shard.publishedActive;
        }
        return progress;
    }

    /**
     * Marks a window of {@code nanos} on the running load, starting a moment from now, and returns when every
     * arrival scheduled in it has an outcome or the stop rule has proved the window failed. After an early stop
     * the load is over and the generator must be prepared again.
     *
     * @param listener told when the window opens and when its time is up, with each edge's wall-clock time. It
     *        is not told of a close that an early stop prevented.
     */
    public Result window(long nanos, LoadGenerator.WindowListener listener, StopRule rule) throws IOException {
        requireRunning();
        if (nanos <= 0) {
            throw new IllegalArgumentException("The window must be positive");
        }
        long open = System.nanoTime() + LEAD_NANOS;
        long close = open + nanos;
        long first = sequenceAtOrAfter(open);
        long end = sequenceAtOrAfter(close);
        var marked = new Window(open, close, first, end, shards.length);
        window = marked;
        long planned = end - first;
        long cpuAtOpen;
        long cpuAtClose = -1;
        long gcCountAtOpen = 0;
        long gcMillisAtOpen = 0;
        long gcCount = -1;
        long gcMillis = -1;
        boolean closed = false;
        String stopReason = null;
        try {
            // Before the opening, not at it: a collection that overlaps the opening, or runs while these are
            // read, must be counted. One that ends in the few milliseconds before the opening is counted too.
            gcCountAtOpen = gcCount();
            gcMillisAtOpen = gcMillis();
            sleepUntil(open);
            cpuAtOpen = processCpuNanos();
            listener.opened(epochMicrosAt(open));
            while (true) {
                long now = System.nanoTime();
                if (!closed && close - now <= TICK_NANOS) {
                    sleepUntil(close);
                    cpuAtClose = processCpuNanos();
                    listener.closed(epochMicrosAt(close));
                    // After the close and after the signal: a collection that overlaps the close is counted.
                    gcCount = gcCount() - gcCountAtOpen;
                    gcMillis = gcMillis() - gcMillisAtOpen;
                    closed = true;
                    now = System.nanoTime();
                }
                long wait = closed ? TICK_NANOS : Math.max(1, Math.min(TICK_NANOS, close - now - TICK_NANOS));
                if (marked.resolved.await(wait, TimeUnit.NANOSECONDS)) {
                    break;
                }
                requireNoFailure();
                stopReason = stopReason(marked, planned, rule);
                if (stopReason != null) {
                    marked.stop = true;
                    aborted = true;
                    if (!marked.resolved.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("The generator's threads did not stop");
                    }
                    break;
                }
                if (now - close > timeoutNanos + TimeUnit.SECONDS.toNanos(10)) {
                    throw new IOException("Arrivals of the window were not resolved "
                            + TimeUnit.NANOSECONDS.toSeconds(now - close) + " s after it closed");
                }
            }
            requireNoFailure();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            abort();
            throw new IOException("Interrupted while waiting for a window", e);
        } catch (IOException | RuntimeException e) {
            abort();
            throw e;
        }
        Result result = gather(marked, planned, nanos);
        result.cpuNanos = cpuAtOpen < 0 || cpuAtClose < 0 ? -1 : cpuAtClose - cpuAtOpen;
        result.gcCount = gcCount;
        result.gcMillis = gcMillis;
        result.stoppedEarly = stopReason != null;
        result.stopReason = stopReason == null ? "" : stopReason;
        window = null;
        if (stopReason != null) {
            abort();
        }
        return result;
    }

    /**
     * Marks a window whose results nobody reads, so that the threads run, before the measured window, the code
     * they run in it.
     *
     * <p>Without this, load before a window runs with no window marked, and the JIT compiles the threads' loop on
     * that evidence: whatever only happens in a window is compiled as if it never happened. That is the
     * bookkeeping when a window is adopted, opens and closes, but also ordinary things while one is active, such
     * as queueing an arrival that finds no idle connection. The first time a thread does any of them it leaves
     * its compiled code and runs slowly until the code is compiled again. On m7i.metal-24xl that was a millisecond
     * or two of every thread at the opening of a measured window, or of half of them the first time their pools
     * ran dry, which was enough to exceed the generator's own tolerances and invalidate the point.
     *
     * <p>One is marked at every edge, which the harness calls about once a second throughout warmup and settling,
     * so the threads go through many whole windows before the one that counts.
     */
    private void markPracticeWindow() {
        long open = System.nanoTime() + LEAD_NANOS;
        long close = open + PRACTICE_NANOS;
        window = new Window(open, close, sequenceAtOrAfter(open), sequenceAtOrAfter(close), shards.length, true);
    }

    private String stopReason(Window marked, long planned, StopRule rule) {
        long misses = 0;
        long exhausted = 0;
        long unsent = 0;
        for (Shard shard : shards) {
            if (shard.publishedWindow == marked) {
                misses += shard.publishedMisses;
                exhausted += shard.publishedExhausted;
                unsent += shard.publishedUnsent;
            }
        }
        if (rule.stopOnUnsent() && unsent > 0) {
            return "unsent";
        }
        if (rule.maxExhaustedFraction() >= 0 && exhausted > rule.maxExhaustedFraction() * planned) {
            return "pool_exhausted";
        }
        if (rule.maxMissFraction() >= 0 && misses > rule.maxMissFraction() * planned) {
            return "late";
        }
        return null;
    }

    private Result gather(Window marked, long planned, long nanos) {
        var result = new Result();
        result.offeredRate = offeredRate;
        result.threads = shards.length;
        result.connections = connections;
        result.windowNanos = nanos;
        result.planned = planned;
        result.openAfterEpochNanos = marked.openNanos - epochNanos;
        result.perThread = new ThreadSummary[shards.length];
        for (int k = 0; k < shards.length; k++) {
            Stats st = shards[k].stats;
            result.scheduled += st.scheduled;
            result.sent += st.sent;
            result.completed += st.completed;
            result.failed += st.failed;
            result.timedOut += st.timedOut;
            result.unsentQueueFull += st.unsentQueueFull;
            result.unsentExpired += st.unsentExpired;
            result.cancelledWaiting += st.cancelledWaiting;
            result.outstandingAtEnd += st.outstandingAtEnd;
            result.notOffered += st.notOffered;
            result.outstandingAtClose += st.outstandingAtClose;
            result.waitingAtClose += st.waitingAtClose;
            result.misses += st.misses;
            for (int i = 0; i < ON_TIME_NANOS.length; i++) {
                result.onTime[i] += st.onTime[i];
            }
            result.latency.add(st.latency);
            result.serviceLatency.add(st.service);
            result.scheduleDelay.add(st.scheduleDelay);
            result.poolWait.add(st.poolWait);
            result.receiveGap.add(st.receiveGap);
            result.loopGap.add(st.loopGap);
            result.censoredWaits += st.censoredWaits;
            result.censoredWaitNanos += st.censoredWaitNanos;
            result.maxCensoredWaitNanos = Math.max(result.maxCensoredWaitNanos, st.maxCensoredWaitNanos);
            result.readBudgetExhausted += st.readBudgetExhausted;
            result.maxReadPasses = Math.max(result.maxReadPasses, st.maxReadPasses);
            result.stallCount += st.stalls;
            for (int i = 0; i < Math.min(st.stalls, MAX_STALLS); i++) {
                result.stalls.add(new Stall(k, st.stallEpochMicros[i], st.stallNanos[i]));
            }
            result.queuedArrivals += st.queued;
            result.exhaustedArrivals += st.exhausted;
            result.maxInUse += st.maxInUse;
            result.maxQueueDepth = Math.max(result.maxQueueDepth, st.maxQueueDepth);
            result.replacedConnections += st.replaced;
            result.maxOutOfService += st.maxOutOfService;
            result.partialWrites += st.partialWrites;
            result.maxWriteNanos = Math.max(result.maxWriteNanos, st.maxWriteNanos);
            result.announcedLate |= st.adoptedLate;
            var summary = new ThreadSummary();
            summary.planned = st.planned;
            summary.connections = shards[k].slots.length;
            summary.scheduleDelayP99Nanos = st.scheduleDelay.valueAtPercentile(99);
            summary.scheduleDelayMaxNanos = st.scheduleDelay.max();
            summary.receiveGapP99Nanos = st.receiveGap.valueAtPercentile(99);
            summary.receiveGapMaxNanos = st.receiveGap.max();
            summary.loopGapP99Nanos = st.loopGap.valueAtPercentile(99);
            summary.loopGapMaxNanos = st.loopGap.max();
            summary.maxInUse = st.maxInUse;
            summary.queuedArrivals = st.queued;
            summary.exhaustedArrivals = st.exhausted;
            summary.maxQueueDepth = st.maxQueueDepth;
            result.perThread[k] = summary;
        }
        return result;
    }

    /** The sequence number of the first arrival scheduled at or after {@code nanos}. */
    private long sequenceAtOrAfter(long nanos) {
        return sequenceAtOrAfter(nanos - epochNanos, intervalNanos);
    }

    /**
     * The first sequence number whose arrival is due at or after {@code afterEpochNanos} past the epoch, on a
     * schedule where arrival {@code n} is due {@code round(n * intervalNanos)} past it.
     */
    static long sequenceAtOrAfter(long afterEpochNanos, double intervalNanos) {
        long n = Math.max(0, (long) Math.floor(afterEpochNanos / intervalNanos) - 1);
        while (Math.round(n * intervalNanos) < afterEpochNanos) {
            n++;
        }
        while (n > 0 && Math.round((n - 1) * intervalNanos) >= afterEpochNanos) {
            n--;
        }
        return n;
    }

    private long due(long sequence) {
        return epochNanos + Math.round(sequence * intervalNanos);
    }

    private void requireRunning() throws IOException {
        if (!running) {
            throw new IllegalStateException("Call begin first");
        }
        requireNoFailure();
    }

    private void requireNoFailure() throws IOException {
        Throwable failed = failure.get();
        if (failed != null) {
            abort();
            throw new IOException("The load failed: " + failed, failed);
        }
    }

    private void sleepUntil(long target) throws IOException {
        while (true) {
            long remaining = target - System.nanoTime();
            if (remaining <= 0) {
                return;
            }
            if (remaining > SPIN_NANOS + 100_000) {
                LockSupport.parkNanos(Math.min(remaining - SPIN_NANOS, TICK_NANOS));
                if (Thread.interrupted()) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for an edge");
                }
                requireNoFailure();
            } else {
                Thread.onSpinWait();
            }
        }
    }

    /** The wall-clock time of an instant given on this JVM's monotonic clock. */
    private static long epochMicrosAt(long nanos) {
        return LoadGenerator.epochMicros() - (System.nanoTime() - nanos) / 1_000;
    }

    private boolean joinShards(long deadline) {
        boolean all = true;
        for (Shard shard : shards) {
            Thread thread = shard.thread;
            if (thread == null) {
                continue;
            }
            try {
                long millis = Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                thread.join(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (thread.isAlive()) {
                all = false;
            } else {
                shard.thread = null;
            }
        }
        return all;
    }

    /** Stops everything and closes the pool. The generator must be prepared again. */
    private void abort() {
        aborted = true;
        offering = false;
        joinShards(System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
        running = false;
        broken = true;
        window = null;
        closeShards();
    }

    /** Sets what the connections prepared from now on speak. HTTP/1.1 in plaintext until this is called. */
    public void wire(Wire wire) {
        if (running) {
            throw new IllegalStateException("Call end before changing the wire");
        }
        this.wire = Objects.requireNonNull(wire, "wire");
    }

    private void closeShards() {
        for (Shard shard : shards) {
            shard.close();
        }
        shards = new Shard[0];
    }

    @Override
    public void close() {
        abort();
    }

    /** For tests. */
    void timeoutNanos(long timeoutNanos) {
        this.timeoutNanos = timeoutNanos;
    }

    /** For tests. */
    void sweepNanos(long sweepNanos) {
        this.sweepNanos = sweepNanos;
    }

    /** For tests. Must be a power of two. Takes effect at the next prepare. */
    void waitingCapacity(int waitingCapacity) {
        this.waitingCapacity = waitingCapacity;
    }

    /** For tests. */
    void pollByteBudget(long pollByteBudget) {
        this.pollByteBudget = pollByteBudget;
    }

    /** For tests. */
    void interference(Interference interference) {
        this.interference = interference;
    }

    private static long gcCount() {
        long count = 0;
        for (var collector : ManagementFactory.getGarbageCollectorMXBeans()) {
            count += Math.max(0, collector.getCollectionCount());
        }
        return count;
    }

    private static long gcMillis() {
        long millis = 0;
        for (var collector : ManagementFactory.getGarbageCollectorMXBeans()) {
            millis += Math.max(0, collector.getCollectionTime());
        }
        return millis;
    }

    private static long processCpuNanos() {
        return ManagementFactory.getOperatingSystemMXBean() instanceof OperatingSystemMXBean os
                ? os.getProcessCpuTime()
                : -1;
    }

    /** A response that is not what the benchmark requires. It fails the run; it is not an outcome to count. */
    private static final class CheckFailure extends RuntimeException {
        CheckFailure(String message) {
            super(message);
        }
    }

    /** A stretch of the schedule: the arrivals with sequence numbers in {@code [first, end)}. */
    private static final class Window {
        final long openNanos;
        final long closeNanos;
        final long first;
        final long end;
        /** Counted down by each thread when all its arrivals of the window have an outcome. */
        final CountDownLatch resolved;
        /** True for a window marked only so that the threads run a window's code. Nobody reads its results. */
        final boolean practice;
        volatile boolean stop;

        Window(long openNanos, long closeNanos, long first, long end, int threads) {
            this(openNanos, closeNanos, first, end, threads, false);
        }

        Window(long openNanos, long closeNanos, long first, long end, int threads, boolean practice) {
            this.practice = practice;
            this.openNanos = openNanos;
            this.closeNanos = closeNanos;
            this.first = first;
            this.end = end;
            this.resolved = new CountDownLatch(threads);
        }
    }

    /** One thread's figures for one window. Written only by that thread; read after it has counted down. */
    private static final class Stats {
        long planned;
        long scheduled;
        long sent;
        long completed;
        long failed;
        long timedOut;
        long unsentQueueFull;
        long unsentExpired;
        long cancelledWaiting;
        long outstandingAtEnd;
        long notOffered;
        long outstandingAtClose;
        long waitingAtClose;
        long resolved;
        long misses;
        final long[] onTime = new long[ON_TIME_NANOS.length];
        final LatencyHistogram latency = new LatencyHistogram();
        final LatencyHistogram service = new LatencyHistogram();
        final LatencyHistogram scheduleDelay = new LatencyHistogram();
        final LatencyHistogram poolWait = new LatencyHistogram();
        final LatencyHistogram receiveGap = new LatencyHistogram();
        /** The time between the starts of consecutive polls, each weighted by its own length. */
        final LatencyHistogram loopGap = new LatencyHistogram();
        long censoredWaits;
        long censoredWaitNanos;
        long maxCensoredWaitNanos;
        long readBudgetExhausted;
        int maxReadPasses;
        int stalls;
        final long[] stallEpochMicros = new long[MAX_STALLS];
        final long[] stallNanos = new long[MAX_STALLS];
        long queued;
        long exhausted;
        int maxInUse;
        int maxQueueDepth;
        long replaced;
        int maxOutOfService;
        long partialWrites;
        long maxWriteNanos;
        boolean adoptedLate;
        boolean closeSnapshot;
        /** Unresolved arrivals whose deadline passed before this time have been counted as misses. */
        long missSweepNanos;

        void reset(long now) {
            planned = scheduled = sent = completed = failed = timedOut = 0;
            unsentQueueFull = unsentExpired = cancelledWaiting = outstandingAtEnd = notOffered = 0;
            outstandingAtClose = waitingAtClose = resolved = misses = 0;
            for (int i = 0; i < onTime.length; i++) {
                onTime[i] = 0;
            }
            latency.reset();
            service.reset();
            scheduleDelay.reset();
            poolWait.reset();
            receiveGap.reset();
            loopGap.reset();
            censoredWaits = censoredWaitNanos = maxCensoredWaitNanos = readBudgetExhausted = 0;
            queued = exhausted = replaced = partialWrites = maxWriteNanos = 0;
            maxInUse = maxQueueDepth = maxOutOfService = maxReadPasses = stalls = 0;
            adoptedLate = closeSnapshot = false;
            missSweepNanos = now;
        }
    }

    /** One connection for as long as its channel lives. A replacement is another object. */
    private static final class Conn {
        int slot;
        final SocketChannel channel;
        /** The socket, or TLS over it. */
        final Link link;
        /** The HTTP/2 side of the connection, or null on an HTTP/1.1 connection. */
        final Http2Framing http2;
        /** The bytes being written: the request, or for HTTP/2 whatever the framing produced last. */
        ByteBuffer out;
        final Http1ResponseParser parser = new Http1ResponseParser();
        boolean prefaceSent;
        SelectionKey key;
        int state;
        /** Set when the channel is given up, so a key selected earlier in the same poll is ignored. */
        boolean retired;
        long sequence;
        long scheduledNanos;
        long firstWriteNanos;
        boolean member;
        boolean partial;
        long connectStartNanos;
        /** True if a poll left bytes of this connection unread, and since when they may have been waiting. */
        boolean unread;
        long unreadSinceNanos;
        /** Passes over the sockets in which bytes of the current response were looked for. */
        int readPasses;

        Conn(SocketChannel channel, Link link, Http2Framing http2, ByteBuffer request) {
            this.channel = channel;
            this.link = link;
            this.http2 = http2;
            this.out = http2 == null ? request.duplicate() : null;
        }

        int status() {
            return http2 != null ? http2.status() : parser.status();
        }

        int headerCount() {
            return http2 != null ? http2.headerCount() : parser.headerCount();
        }

        long bodyBytes() {
            return http2 != null ? http2.bodyBytes() : parser.bodyBytes();
        }

        boolean connectionClose() {
            return http2 == null && parser.connectionClose();
        }
    }

    private final class Shard implements Runnable, Consumer<SelectionKey> {
        final int index;
        final int stride;
        final Selector selector;
        final Conn[] slots;
        int adopted;
        final ArrayDeque<Conn> idle = new ArrayDeque<>();
        final ByteBuffer buffer = ByteBuffer.allocateDirect(READ_BUFFER);
        final Stats stats = new Stats();
        Thread thread;

        // Arrivals waiting for a connection, oldest first.
        final long[] waitingSequence;
        final long[] waitingReady;
        final int waitingMask;
        int waitingHead;
        int waitingCount;
        /** How many of the waiting arrivals, from the oldest, have been counted as finding the pool exhausted. */
        int waitingCounted;
        long pollBudget;
        /** True while the sockets are being read, false in the rest of an iteration. */
        boolean inPoll;

        // Slots whose connection has to be opened again: at once, or at the next sweep after a failure.
        final int[] reconnect;
        int reconnectCount;
        final int[] down;
        int downCount;
        int connecting;

        // For -Dsmithy.bench.generator.traceStalls: the pass in progress.
        long traceAfterPoll;
        long traceAfterDispatch;
        long traceEnd;
        long traceCompletions;
        long traceArrivals;
        boolean traceSwept;
        boolean traceAdopted;

        long nextSequence;
        int active;
        long pollStartNanos;
        long previousPollStartNanos;

        Window window;
        boolean reported;

        // Since begin, by the time things happened. Published at each sweep.
        long arrivals;
        long completions;
        long late;
        long lost;
        long queued;
        volatile long publishedArrivals;
        volatile long publishedCompletions;
        volatile long publishedLate;
        volatile long publishedLost;
        volatile long publishedQueued;
        volatile long publishedWaiting;
        volatile long publishedActive;
        volatile Window publishedWindow;
        volatile long publishedMisses;
        volatile long publishedExhausted;
        volatile long publishedUnsent;

        Shard(int index, int stride, int connections) throws IOException {
            this.index = index;
            this.stride = stride;
            this.selector = Selector.open();
            this.slots = new Conn[connections];
            this.reconnect = new int[connections];
            this.down = new int[connections];
            int capacity = Integer.highestOneBit(Math.max(1, waitingCapacity - 1)) * 2;
            if (waitingCapacity == 1) {
                capacity = 1;
            }
            this.waitingSequence = new long[capacity];
            this.waitingReady = new long[capacity];
            this.waitingMask = capacity - 1;
        }

        void adopt(Conn conn) throws IOException {
            conn.slot = adopted;
            conn.key = conn.channel.register(selector, SelectionKey.OP_READ, conn);
            conn.state = IDLE;
            slots[adopted++] = conn;
            idle.add(conn);
        }

        void start() {
            if (TRACE_STALLS) {
                watch(this);
            }
            nextSequence = index;
            arrivals = completions = late = lost = queued = 0;
            publish(null);
            waitingHead = 0;
            waitingCount = 0;
            waitingCounted = 0;
            window = null;
            reported = false;
            thread = new Thread(this, "rategen-" + index);
            thread.setDaemon(true);
            thread.start();
        }

        void close() {
            for (Conn conn : slots) {
                if (conn != null) {
                    try {
                        conn.link.close();
                    } catch (IOException e) {}
                }
            }
            try {
                selector.close();
            } catch (IOException e) {}
        }

        @Override
        public void run() {
            try {
                loop();
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            } finally {
                Window marked = window;
                if (marked != null && !reported) {
                    reported = true;
                    marked.resolved.countDown();
                }
            }
        }

        private void loop() throws IOException {
            long lastSweep = System.nanoTime();
            pollStartNanos = lastSweep;
            while (true) {
                if (failure.get() != null) {
                    return;
                }
                Window marked = RateGenerator.this.window;
                if (marked != window) {
                    adoptWindow(marked);
                    traceAdopted = true;
                }
                if (window != null && window.stop && !reported) {
                    cancelWindow();
                }
                if (aborted) {
                    return;
                }

                // Receive first: reading is what frees connections for the arrivals that are due.
                previousPollStartNanos = pollStartNanos;
                pollStartNanos = System.nanoTime();
                if (TRACE_STALLS && pollStartNanos - previousPollStartNanos > TRACE_STALL_NANOS) {
                    // Where the pass that has just ended spent its time, and how much it did.
                    System.out.println("rategen-" + index + " pass of "
                            + (pollStartNanos - previousPollStartNanos) / 1_000 + " us ending at epoch us "
                            + LoadGenerator.epochMicros() + ": poll "
                            + (traceAfterPoll - previousPollStartNanos) / 1_000
                            + " us, dispatch " + (traceAfterDispatch - traceAfterPoll) / 1_000
                            + " us, sweep and checks " + (traceEnd - traceAfterDispatch) / 1_000
                            + " us, top of loop " + (pollStartNanos - traceEnd) / 1_000
                            + " us; completions " + (completions - traceCompletions)
                            + ", arrivals " + (arrivals - traceArrivals) + ", swept " + traceSwept
                            + ", adopted " + traceAdopted + ", waiting " + waitingCount + ", active " + active
                            + ", window " + (window != null) + ", reported " + reported);
                }
                traceCompletions = completions;
                traceArrivals = arrivals;
                traceSwept = false;
                traceAdopted = false;
                if (window != null && !reported) {
                    atPollStart(pollStartNanos);
                }
                pollBudget = pollByteBudget;
                inPoll = true;
                selector.selectNow(this);
                inPoll = false;
                if (TRACE_STALLS) {
                    traceAfterPoll = System.nanoTime();
                }
                // Every arrival still waiting now was waiting before this pass over the sockets and is waiting
                // after it: the pool had no connection for it.
                while (waitingCounted < waitingCount) {
                    if (member(waitingSequence[(waitingHead + waitingCounted) & waitingMask])) {
                        stats.exhausted++;
                    }
                    waitingCounted++;
                }
                while (reconnectCount > 0) {
                    connect(reconnect[--reconnectCount]);
                }

                if (offering) {
                    Interference hook = interference;
                    if (hook != null) {
                        hook.beforeDispatch(index, nextSequence);
                    }
                    for (int sent = 0; sent < DISPATCH_BATCH; sent++) {
                        long scheduled = due(nextSequence);
                        long now = System.nanoTime();
                        if (scheduled - now > 0) {
                            break;
                        }
                        if (window != null && !reported) {
                            closeSnapshot(now);
                        }
                        arrive(nextSequence, scheduled, now);
                        nextSequence += stride;
                    }
                } else {
                    while (waitingCount > 0) {
                        dequeue();
                        lost++;
                    }
                    if (active == 0) {
                        publish(window);
                        return;
                    }
                }

                long now = System.nanoTime();
                traceAfterDispatch = now;
                if (now - lastSweep >= sweepNanos) {
                    sweep(now);
                    lastSweep = now;
                    traceSwept = true;
                }
                if (window != null && !reported) {
                    checkWindow(now);
                }
                if (TRACE_STALLS) {
                    traceEnd = System.nanoTime();
                }
                Thread.onSpinWait();
            }
        }

        // ---- the window ----

        private void adoptWindow(Window marked) {
            window = marked;
            reported = false;
            if (marked == null) {
                return;
            }
            stats.reset(System.nanoTime());
            // A request in flight may belong to the window this one replaces, which can only be a practice
            // window. Its outcome is nobody's now.
            for (Conn conn : slots) {
                if (conn != null) {
                    conn.member = false;
                }
            }
            stats.planned = ownBelow(marked.end) - ownBelow(marked.first);
            // An arrival of the window that this thread has already passed was not followed.
            stats.adoptedLate = (nextSequence - index) / stride > ownBelow(marked.first);
        }

        /** How many of this thread's sequence numbers are below {@code sequence}. */
        private long ownBelow(long sequence) {
            return sequence <= index ? 0 : (sequence - index + stride - 1) / stride;
        }

        private boolean member(long sequence) {
            Window marked = window;
            return marked != null && !reported && sequence >= marked.first && sequence < marked.end;
        }

        /**
         * Before anything else happens in an iteration: the snapshot at the window's close, taken the first time
         * this thread sees the clock at or past it, and the time since the previous poll began.
         */
        private void atPollStart(long now) {
            Stats st = stats;
            closeSnapshot(now);
            if (now - window.openNanos >= 0) {
                // While a poll and what follows it take this long, a response that is ready waits to be read.
                long gap = now - previousPollStartNanos;
                st.loopGap.record(gap, Math.max(1, gap));
                if (gap > STALL_NANOS) {
                    stall(gap);
                }
            }
        }

        /** Notes a long gap that has just ended, with the wall-clock time it began, to find its cause by. */
        private void stall(long gap) {
            Stats st = stats;
            if (st.stalls < MAX_STALLS) {
                st.stallEpochMicros[st.stalls] = LoadGenerator.epochMicros() - gap / 1_000;
                st.stallNanos[st.stalls] = gap;
            }
            st.stalls++;
        }

        /**
         * Takes the snapshot at the window's close if this clock reading is the first at or past it. Called with
         * every reading the loop takes before it acts on it, so nothing done after the close is in the snapshot.
         */
        private void closeSnapshot(long now) {
            Stats st = stats;
            if (!st.closeSnapshot && now - window.closeNanos >= 0) {
                st.closeSnapshot = true;
                st.outstandingAtClose = st.planned - st.resolved;
                st.waitingAtClose = waitingMembers();
            }
        }

        private void checkWindow(long now) {
            Stats st = stats;
            if (nextSequence >= window.end && st.resolved == st.planned) {
                report();
            } else if (st.adoptedLate && st.closeSnapshot) {
                // Some of the window's arrivals were not followed, so the counts can never add up. Say so now.
                report();
            }
        }

        private long waitingMembers() {
            long members = 0;
            for (int i = 0; i < waitingCount; i++) {
                if (member(waitingSequence[(waitingHead + i) & waitingMask])) {
                    members++;
                }
            }
            return members;
        }

        /** The window was stopped: account for what had no outcome yet. */
        private void cancelWindow() {
            Stats st = stats;
            st.cancelledWaiting = waitingMembers();
            long now = System.nanoTime();
            for (int i = 0; i < waitingCount; i++) {
                int at = (waitingHead + i) & waitingMask;
                if (member(waitingSequence[at])) {
                    if (i >= waitingCounted) {
                        st.exhausted++;
                    }
                    censored(now - waitingReady[at]);
                }
            }
            waitingCounted = waitingCount;
            for (Conn conn : slots) {
                if (conn != null && !conn.retired && conn.member && (conn.state == WRITING || conn.state == READING)) {
                    st.outstandingAtEnd++;
                    // Given up on: its response may have been waiting since the last pass read the sockets.
                    st.receiveGap.record(now - (conn.unread ? conn.unreadSinceNanos : pollStartNanos));
                }
            }
            st.notOffered = st.planned - st.scheduled;
            report();
        }

        private void report() {
            // The pass in progress has no next pass to record it, and it may be the one that stalled.
            long gap = System.nanoTime() - pollStartNanos;
            stats.loopGap.record(gap, Math.max(1, gap));
            if (gap > STALL_NANOS) {
                stall(gap);
            }
            publish(window);
            reported = true;
            window.resolved.countDown();
        }

        private void publish(Window marked) {
            publishedArrivals = arrivals;
            publishedCompletions = completions;
            publishedLate = late;
            publishedLost = lost;
            publishedQueued = queued;
            publishedWaiting = waitingCount;
            publishedActive = active;
            if (marked != null && !reported) {
                publishedMisses = stats.misses;
                publishedExhausted = stats.exhausted;
                publishedUnsent = stats.unsentQueueFull + stats.unsentExpired;
                publishedWindow = marked;
            }
        }

        // ---- arrivals ----

        private void arrive(long sequence, long scheduled, long ready) {
            arrivals++;
            boolean member = member(sequence);
            if (member) {
                stats.scheduled++;
                // How far behind its schedule the generator was, before it looked for a connection.
                stats.scheduleDelay.record(ready - scheduled);
                if (scheduled + DEADLINE_NANOS - stats.missSweepNanos < 0) {
                    // Reached only after its deadline had passed a sweep: no sweep saw it and its outcome
                    // will take it for counted, so it is counted here.
                    stats.misses++;
                }
            }
            // Arrivals that are already waiting go first.
            Conn conn = waitingCount == 0 ? takeIdle() : null;
            if (conn != null) {
                // It did not have to wait: it is written at the instant it was ready.
                start(conn, sequence, scheduled, ready);
                return;
            }
            queued++;
            if (member) {
                stats.queued++;
            }
            if (waitingCount > waitingMask) {
                if (member) {
                    stats.exhausted++;
                }
                unsent(sequence, scheduled, true);
                return;
            }
            int at = (waitingHead + waitingCount) & waitingMask;
            waitingSequence[at] = sequence;
            waitingReady[at] = ready;
            waitingCount++;
            if (member && waitingCount > stats.maxQueueDepth) {
                stats.maxQueueDepth = waitingCount;
            }
        }

        private Conn takeIdle() {
            Conn conn;
            while ((conn = idle.poll()) != null) {
                if (!conn.retired && conn.state == IDLE) {
                    return conn;
                }
            }
            return null;
        }

        /** Removes the oldest waiting arrival and returns its place in the arrays. */
        private int dequeue() {
            int at = waitingHead;
            waitingHead = (waitingHead + 1) & waitingMask;
            waitingCount--;
            if (waitingCounted > 0) {
                waitingCounted--;
            }
            return at;
        }

        /** An arrival stopped waiting without ever getting a connection: its wait is at least this long. */
        private void censored(long waitedNanos) {
            Stats st = stats;
            st.censoredWaits++;
            st.censoredWaitNanos += waitedNanos;
            if (waitedNanos > st.maxCensoredWaitNanos) {
                st.maxCensoredWaitNanos = waitedNanos;
            }
        }

        /** An arrival that will never be sent: the queue was full, or it waited longer than the timeout. */
        private void unsent(long sequence, long scheduled, boolean queueFull) {
            lost++;
            if (!member(sequence)) {
                return;
            }
            Stats st = stats;
            if (queueFull) {
                st.unsentQueueFull++;
            } else {
                st.unsentExpired++;
            }
            st.resolved++;
            missAtOutcome(scheduled);
        }

        /** A connection is free: give it to the oldest waiting arrival, or put it at the back of the idle ones. */
        private void release(Conn conn) {
            if (waitingCount == 0) {
                conn.state = IDLE;
                idle.add(conn);
                return;
            }
            long now = System.nanoTime();
            if (window != null && !reported) {
                closeSnapshot(now);
            }
            int at = dequeue();
            long sequence = waitingSequence[at];
            if (member(sequence)) {
                Stats st = stats;
                st.poolWait.record(now - waitingReady[at]);
            }
            start(conn, sequence, due(sequence), now);
        }

        private void start(Conn conn, long sequence, long scheduled, long writeNanos) {
            conn.sequence = sequence;
            conn.scheduledNanos = scheduled;
            conn.firstWriteNanos = writeNanos;
            conn.member = member(sequence);
            conn.partial = false;
            conn.readPasses = 0;
            conn.state = WRITING;
            if (conn.http2 == null) {
                conn.out.clear();
                conn.parser.reset(headRequest);
            }
            active++;
            if (conn.member) {
                stats.sent++;
                if (active > stats.maxInUse) {
                    stats.maxInUse = active;
                }
            }
            try {
                if (conn.http2 != null) {
                    conn.out = conn.http2.request(http2Request);
                }
                write(conn);
            } catch (IOException e) {
                connectionFailed(conn);
            }
        }

        private void write(Conn conn) throws IOException {
            if (!conn.link.write(conn.out)) {
                if (!conn.partial) {
                    conn.partial = true;
                    conn.key.interestOps(SelectionKey.OP_READ | SelectionKey.OP_WRITE);
                    if (conn.member) {
                        stats.partialWrites++;
                    }
                }
                return;
            }
            conn.state = READING;
            if (conn.partial) {
                conn.key.interestOps(SelectionKey.OP_READ);
                if (conn.member) {
                    stats.maxWriteNanos = Math.max(stats.maxWriteNanos, System.nanoTime() - conn.firstWriteNanos);
                }
            }
        }

        // ---- the sockets ----

        @Override
        public void accept(SelectionKey key) {
            Conn conn = (Conn) key.attachment();
            if (conn.retired || !key.isValid()) {
                return;
            }
            try {
                if (conn.state == CONNECTING) {
                    if (key.isConnectable() && conn.channel.finishConnect()) {
                        key.interestOps(SelectionKey.OP_READ);
                        conn.state = OPENING;
                        open(conn);
                    }
                    return;
                }
                if (conn.state == OPENING) {
                    open(conn);
                    return;
                }
                if (key.isWritable() && conn.state == WRITING) {
                    write(conn);
                }
                if (key.isReadable()) {
                    read(conn);
                }
            } catch (IOException e) {
                connectionFailed(conn);
            }
        }

        /**
         * Sets a connected connection up as far as it goes without waiting: the TLS handshake, then the HTTP/2
         * preface and the server's settings. When that is done the connection comes into service. Called again
         * whenever its socket is ready.
         */
        private void open(Conn conn) throws IOException {
            int interest = conn.link.handshake();
            if (interest != 0) {
                conn.key.interestOps(interest | SelectionKey.OP_READ);
                return;
            }
            if (conn.http2 != null) {
                if (!conn.prefaceSent) {
                    if (conn.out == null) {
                        conn.out = conn.http2.preface();
                    }
                    if (!conn.link.write(conn.out)) {
                        conn.key.interestOps(SelectionKey.OP_READ | SelectionKey.OP_WRITE);
                        return;
                    }
                    conn.prefaceSent = true;
                }
                conn.key.interestOps(SelectionKey.OP_READ);
                // Requests wait for the server's settings: they say how much it accepts.
                ByteBuffer in = buffer;
                while (!conn.http2.ready()) {
                    in.clear();
                    int n = conn.link.read(in);
                    if (n < 0) {
                        throw new EOFException("The server closed the connection");
                    }
                    if (n == 0) {
                        return;
                    }
                    in.flip();
                    while (in.hasRemaining()) {
                        if (conn.http2.feed(in)) {
                            throw new IOException("A response to no request");
                        }
                    }
                }
            } else {
                conn.key.interestOps(SelectionKey.OP_READ);
            }
            connecting--;
            release(conn);
        }

        private void read(Conn conn) throws IOException {
            ByteBuffer in = buffer;
            Interference hook = interference;
            if (hook != null) {
                hook.beforeRead(index);
            }
            conn.readPasses++;
            // Read until the socket has no more, so a response that has arrived whole is finished in this pass
            // and not one buffer per pass. The budget keeps large responses from starving the dispatch of due
            // arrivals: once a pass has read that much, the remaining connections wait for the next pass.
            while (true) {
                if (pollBudget <= 0) {
                    // Bytes may be left in the socket. They may have been there since the pass before this one.
                    if (!conn.unread) {
                        conn.unread = true;
                        conn.unreadSinceNanos = previousPollStartNanos;
                    }
                    if (conn.member) {
                        stats.readBudgetExhausted++;
                    }
                    return;
                }
                in.clear();
                int n = conn.link.read(in);
                if (n < 0) {
                    throw new EOFException("The server closed the connection");
                }
                if (n == 0) {
                    // Only a read that returns nothing shows the socket is empty: whatever comes next arrives
                    // after this. A short read does not show it.
                    conn.unread = false;
                    return;
                }
                pollBudget -= n;
                in.flip();
                if (conn.http2 != null) {
                    // Frames that belong to no stream may come at any time, also after a response: the framing
                    // tells them from a response nobody asked for, which fails the connection.
                    while (in.hasRemaining()) {
                        if (conn.http2.feed(in)) {
                            // The response has just been read to its end. Nothing comes between that and the clock.
                            long end = System.nanoTime();
                            complete(conn, end);
                            if (conn.retired) {
                                return;
                            }
                        }
                    }
                    continue;
                }
                while (in.hasRemaining()) {
                    if (conn.state != WRITING && conn.state != READING) {
                        throw new CheckFailure("The server sent " + in.remaining()
                                + " bytes that answer no request");
                    }
                    if (conn.parser.feed(in)) {
                        // The response has just been read to its end. Nothing comes between that and the clock.
                        long end = System.nanoTime();
                        if (in.hasRemaining()) {
                            throw new CheckFailure("The server sent " + in.remaining() + " bytes after a response");
                        }
                        complete(conn, end);
                        return;
                    }
                }
            }
        }

        private void complete(Conn conn, long end) {
            Interference hook = interference;
            if (hook != null) {
                hook.beforeOutcome(index, conn.member);
            }
            if (conn.state == WRITING) {
                // Answered before the request was written: whatever it is, it is not an answer to the request.
                connectionFailed(conn);
                return;
            }
            if (conn.status() != expectedStatus) {
                resolve(conn, FAILED, end);
            } else {
                if (conn.headerCount() != expectedHeaderCount) {
                    throw new CheckFailure("Got " + conn.headerCount() + " response headers, expected "
                            + expectedHeaderCount);
                }
                if (conn.bodyBytes() != expectedBodyBytes) {
                    throw new CheckFailure("Got a response body of " + conn.bodyBytes() + " bytes, expected "
                            + expectedBodyBytes);
                }
                resolve(conn, COMPLETED, end);
            }
            if (conn.connectionClose()) {
                replace(conn);
            } else {
                release(conn);
            }
        }

        /** The one place an arrival that was sent gets its outcome. A second outcome is a bug, not a count. */
        private void resolve(Conn conn, int outcome, long now) {
            if (conn.state != WRITING && conn.state != READING) {
                throw new IllegalStateException("An arrival got a second outcome");
            }
            if (window != null && !reported) {
                closeSnapshot(now);
            }
            if (conn.member) {
                Stats st = stats;
                // Every outcome gets a receive-side figure: the longest a response to this request can have
                // been waiting unread when the outcome was decided. For a response read in this pass that is
                // since the pass before it, which had emptied the socket, or since a pass first left its bytes
                // behind. For an outcome decided outside the reading, a timeout or a cancellation, it is since
                // this pass read the socket. A generator that stalls and then gives up on a request shows here.
                long since = conn.unread ? conn.unreadSinceNanos : inPoll ? previousPollStartNanos : pollStartNanos;
                st.receiveGap.record(now - since);
                if (conn.readPasses > st.maxReadPasses) {
                    st.maxReadPasses = conn.readPasses;
                }
            }
            conn.unread = false;
            conn.state = RESOLVED;
            active--;
            long latency = now - conn.scheduledNanos;
            if (outcome == COMPLETED) {
                completions++;
                if (latency > DEADLINE_NANOS) {
                    late++;
                }
            } else {
                lost++;
            }
            if (!conn.member) {
                return;
            }
            Stats st = stats;
            st.resolved++;
            switch (outcome) {
                case COMPLETED -> {
                    st.completed++;
                    st.latency.record(latency);
                    st.service.record(now - conn.firstWriteNanos);
                    for (int i = 0; i < ON_TIME_NANOS.length; i++) {
                        if (latency <= ON_TIME_NANOS[i]) {
                            st.onTime[i]++;
                        }
                    }
                    if (latency > DEADLINE_NANOS) {
                        missAtOutcome(conn.scheduledNanos);
                    }
                }
                case FAILED -> {
                    st.failed++;
                    missAtOutcome(conn.scheduledNanos);
                }
                default -> {
                    st.timedOut++;
                    missAtOutcome(conn.scheduledNanos);
                }
            }
        }

        /** Counts a miss at an arrival's outcome unless a sweep already counted it while it was unresolved. */
        private void missAtOutcome(long scheduled) {
            if (scheduled + DEADLINE_NANOS - stats.missSweepNanos >= 0) {
                stats.misses++;
            }
        }

        /** The connection is unusable. Its request, if it has one, failed. */
        private void connectionFailed(Conn conn) {
            if (conn.state == WRITING || conn.state == READING) {
                resolve(conn, FAILED, System.nanoTime());
            }
            replace(conn);
        }

        private void replace(Conn conn) {
            if (conn.retired) {
                return;
            }
            conn.retired = true;
            if (conn.state == CONNECTING || conn.state == OPENING) {
                connecting--;
            }
            try {
                conn.link.close();
            } catch (IOException e) {}
            slots[conn.slot] = null;
            reconnect[reconnectCount++] = conn.slot;
            if (window != null && !reported) {
                stats.replaced++;
            }
            outOfService();
        }

        private void outOfService() {
            int out = connecting + reconnectCount + downCount;
            if (window != null && !reported && out > stats.maxOutOfService) {
                stats.maxOutOfService = out;
            }
        }

        /** Opens the connection of a slot without blocking. It comes into service when the connect finishes. */
        private void connect(int slot) {
            SocketChannel channel = null;
            try {
                channel = SocketChannel.open();
                channel.configureBlocking(false);
                channel.setOption(StandardSocketOptions.TCP_NODELAY, true);
                boolean connected = channel.connect(server);
                var conn = new Conn(
                        channel,
                        Link.open(channel, wire, server),
                        wire.http2() ? new Http2Framing() : null,
                        request);
                conn.slot = slot;
                conn.key = channel.register(selector,
                        connected ? SelectionKey.OP_READ : SelectionKey.OP_CONNECT,
                        conn);
                slots[slot] = conn;
                conn.state = connected ? OPENING : CONNECTING;
                conn.connectStartNanos = System.nanoTime();
                connecting++;
                if (connected) {
                    try {
                        open(conn);
                    } catch (IOException e) {
                        connectionFailed(conn);
                    }
                }
            } catch (IOException e) {
                if (channel != null) {
                    try {
                        channel.close();
                    } catch (IOException ignored) {}
                }
                slots[slot] = null;
                down[downCount++] = slot;
            }
            outOfService();
        }

        // ---- every few milliseconds ----

        private void sweep(long now) {
            if (window != null && !reported) {
                closeSnapshot(now);
            }
            for (Conn conn : slots) {
                if (conn == null || conn.retired) {
                    continue;
                }
                if (conn.state == WRITING || conn.state == READING) {
                    if (now - conn.firstWriteNanos > timeoutNanos) {
                        resolve(conn, TIMED_OUT, now);
                        // The response may still come. It must not be taken for the answer to another request.
                        replace(conn);
                    }
                } else if ((conn.state == CONNECTING || conn.state == OPENING)
                        && now - conn.connectStartNanos > timeoutNanos) {
                    replace(conn);
                }
            }
            while (waitingCount > 0) {
                long sequence = waitingSequence[waitingHead];
                long scheduled = due(sequence);
                if (now - scheduled <= timeoutNanos) {
                    break;
                }
                int at = dequeue();
                if (member(sequence)) {
                    censored(now - waitingReady[at]);
                }
                unsent(sequence, scheduled, false);
            }
            if (window != null && !reported) {
                countMisses(now);
            }
            // Connections that could not even be opened are tried again here, not in a tight loop.
            int retry = downCount;
            downCount = 0;
            for (int i = 0; i < retry; i++) {
                connect(down[i]);
            }
            publish(window);
        }

        /**
         * Counts, once each, the window's arrivals that have no outcome and whose deadline passed since the last
         * sweep. Their outcome, when it comes, does not count them again.
         */
        private void countMisses(long now) {
            Stats st = stats;
            long previous = st.missSweepNanos;
            for (Conn conn : slots) {
                if (conn != null && !conn.retired
                        && conn.member
                        && (conn.state == WRITING || conn.state == READING)
                        && newlyMissed(conn.scheduledNanos, previous, now)) {
                    st.misses++;
                }
            }
            for (int i = 0; i < waitingCount; i++) {
                long sequence = waitingSequence[(waitingHead + i) & waitingMask];
                long scheduled = due(sequence);
                if (scheduled + DEADLINE_NANOS - now >= 0) {
                    // Oldest first: every later one is younger.
                    break;
                }
                if (member(sequence) && newlyMissed(scheduled, previous, now)) {
                    st.misses++;
                }
            }
            st.missSweepNanos = now;
        }

        private boolean newlyMissed(long scheduled, long previous, long now) {
            long deadline = scheduled + DEADLINE_NANOS;
            return deadline - previous >= 0 && deadline - now < 0;
        }
    }

    /** What the load has done since {@link #begin}, counted when things happened and read at an edge. */
    public static final class Progress {
        /** Arrivals that came due. */
        public long arrivals;
        /** Responses with the expected status. */
        public long completions;
        /** Of the completions, those later than {@link #DEADLINE_NANOS} after their scheduled time. */
        public long late;
        /** Arrivals that failed, timed out or could not be sent. */
        public long lost;
        /** Arrivals that found no idle connection when they came due. */
        public long queued;
        /** Arrivals waiting for a connection now. */
        public long waitingNow;
        /** Requests in flight now. */
        public long inFlightNow;

        void writeTo(DataOutput out) throws IOException {
            out.writeLong(arrivals);
            out.writeLong(completions);
            out.writeLong(late);
            out.writeLong(lost);
            out.writeLong(queued);
            out.writeLong(waitingNow);
            out.writeLong(inFlightNow);
        }

        static Progress readFrom(DataInput in) throws IOException {
            var progress = new Progress();
            progress.arrivals = in.readLong();
            progress.completions = in.readLong();
            progress.late = in.readLong();
            progress.lost = in.readLong();
            progress.queued = in.readLong();
            progress.waitingNow = in.readLong();
            progress.inFlightNow = in.readLong();
            return progress;
        }
    }

    /**
     * One long loop gap.
     *
     * @param thread the generator thread
     * @param startEpochMicros when it began, on the system wall clock
     * @param nanos how long it lasted
     */
    public record Stall(int thread, long startEpochMicros, long nanos) {}

    /** One generator thread's part in a window. */
    public static final class ThreadSummary {
        public long planned;
        public int connections;
        public long scheduleDelayP99Nanos;
        public long scheduleDelayMaxNanos;
        public long receiveGapP99Nanos;
        public long receiveGapMaxNanos;
        public long loopGapP99Nanos;
        public long loopGapMaxNanos;
        public int maxInUse;
        public long queuedArrivals;
        public long exhaustedArrivals;
        public int maxQueueDepth;
    }

    /**
     * What happened to the arrivals scheduled in one window. All durations are nanoseconds.
     *
     * <p>The counts obey {@code planned = scheduled + notOffered}, {@code scheduled = sent + unsent} and
     * {@code sent = completed + failed + timedOut + outstandingAtEnd}; see {@link #conserved}. A window that ran
     * to its end has {@code notOffered}, {@code cancelledWaiting} and {@code outstandingAtEnd} of zero.
     */
    public static final class Result {
        public double offeredRate;
        public int threads;
        public int connections;
        public long windowNanos;
        /** Arrivals the schedule puts in the window. Exact. */
        public long planned;
        /** Arrivals the generator reached. Less than planned only after an early stop. */
        public long scheduled;
        /** Arrivals whose request began to be written. */
        public long sent;
        /** Responses with the expected status, headers and body length. */
        public long completed;
        /** Responses with another status, and connections that broke with a request on them. */
        public long failed;
        public long timedOut;
        /** Arrivals dropped because their thread's queue was full. */
        public long unsentQueueFull;
        /** Arrivals that waited for a connection longer than the timeout. */
        public long unsentExpired;
        /** After an early stop: arrivals that were still waiting for a connection. */
        public long cancelledWaiting;
        /** After an early stop: requests that were still in flight. */
        public long outstandingAtEnd;
        /** After an early stop: planned arrivals whose time had not come. */
        public long notOffered;
        /** Planned arrivals without an outcome when the window's time was up: in flight, waiting, or not yet reached. */
        public long outstandingAtClose;
        /** Of those, the ones waiting for a connection. */
        public long waitingAtClose;
        /** Arrivals that certainly did not complete within {@link #DEADLINE_NANOS}, each counted once. */
        public long misses;
        /** Per deadline of {@link #ON_TIME_NANOS}: completions within it of their scheduled time. */
        public final long[] onTime = new long[ON_TIME_NANOS.length];
        /** Scheduled time to response fully read, for completed arrivals. */
        public final LatencyHistogram latency = new LatencyHistogram();
        /** First write attempt to response fully read, for completed arrivals. */
        public final LatencyHistogram serviceLatency = new LatencyHistogram();
        /** Scheduled time to the generator reaching the arrival, for every arrival reached. */
        public final LatencyHistogram scheduleDelay = new LatencyHistogram();
        /** Reaching the arrival to its first write attempt, for arrivals that waited for a connection. */
        public final LatencyHistogram poolWait = new LatencyHistogram();
        /**
         * For every arrival that was sent, whatever its outcome: the longest a response to it can have been
         * waiting unread when the outcome was decided.
         */
        public final LatencyHistogram receiveGap = new LatencyHistogram();
        /**
         * The time from the start of one pass over the sockets to the start of the next, from the window's
         * opening until its last arrival was resolved, each weighted by its own length: the share of time in
         * which a connection that became ready would have waited up to that long.
         */
        public final LatencyHistogram loopGap = new LatencyHistogram();
        /** Arrivals that stopped waiting for a connection without getting one: expired or cancelled. */
        public long censoredWaits;
        /** How long those had waited, in total. Their real waits would have been longer. */
        public long censoredWaitNanos;
        public long maxCensoredWaitNanos;
        /** Times a pass over the sockets left bytes of a response unread because it had read its fill. */
        public long readBudgetExhausted;
        /**
         * Collections of this JVM from shortly before the window opened until just after it closed, and their
         * time, or -1 if the window was stopped. The readings are taken outside the edges so that a collection
         * at an edge is never missed; one just outside an edge can therefore be counted. Zero means none.
         */
        public long gcCount = -1;
        public long gcMillis = -1;
        /** Loop gaps over {@link #STALL_NANOS}, all threads. */
        public long stallCount;
        /** The first {@link #MAX_STALLS} of them per thread, with when each began. */
        public final List<Stall> stalls = new ArrayList<>();
        /** The most passes over the sockets any one response was read in. */
        public long maxReadPasses;
        /** When the window opened, in nanoseconds after the schedule's epoch. With the rate it fixes the plan. */
        public long openAfterEpochNanos;
        /** Arrivals that found no idle connection when they came due. */
        public long queuedArrivals;
        /** Arrivals still without a connection after their thread had read all its sockets once, or dropped. */
        public long exhaustedArrivals;
        /** The sum over threads of each thread's highest number of connections in use. */
        public int maxInUse;
        /** The deepest any thread's queue got. */
        public int maxQueueDepth;
        public long replacedConnections;
        /** The sum over threads of each thread's highest number of connections out of service. */
        public int maxOutOfService;
        /** Requests that the socket did not accept whole at the first attempt. */
        public long partialWrites;
        /** The longest such a request took to be written. */
        public long maxWriteNanos;
        /** True if a thread learnt of the window after the window's first arrival. The result is not valid. */
        public boolean announcedLate;
        public boolean stoppedEarly;
        public String stopReason = "";
        /** This process's CPU time between the window's edges, or -1. */
        public long cpuNanos = -1;
        public ThreadSummary[] perThread = new ThreadSummary[0];

        public long unsent() {
            return unsentQueueFull + unsentExpired + cancelledWaiting;
        }

        /** True if every planned arrival is accounted for exactly once. */
        public boolean conserved() {
            return planned == scheduled + notOffered
                    && scheduled == sent + unsent()
                    && sent == completed + failed + timedOut + outstandingAtEnd
                    && (stoppedEarly || (notOffered == 0 && cancelledWaiting == 0 && outstandingAtEnd == 0));
        }

        /** The share of planned arrivals that completed within deadline {@code i} of {@link #ON_TIME_NANOS}. */
        public double onTimeFraction(int i) {
            return planned == 0 ? 0 : (double) onTime[i] / planned;
        }

        /** The most the on-time fraction for {@link #DEADLINE_NANOS} can still be, given the misses so far. */
        public double onTimeUpperBound() {
            return planned == 0 ? 0 : (double) (planned - misses) / planned;
        }

        public double achievedRate() {
            return completed * 1e9 / windowNanos;
        }

        void writeTo(DataOutput out) throws IOException {
            out.writeDouble(offeredRate);
            out.writeInt(threads);
            out.writeInt(connections);
            long[] values = {windowNanos,
                    planned,
                    scheduled,
                    sent,
                    completed,
                    failed,
                    timedOut,
                    unsentQueueFull,
                    unsentExpired,
                    cancelledWaiting,
                    outstandingAtEnd,
                    notOffered,
                    outstandingAtClose,
                    waitingAtClose,
                    misses,
                    queuedArrivals,
                    exhaustedArrivals,
                    maxInUse,
                    maxQueueDepth,
                    replacedConnections,
                    maxOutOfService,
                    partialWrites,
                    maxWriteNanos,
                    cpuNanos,
                    censoredWaits,
                    censoredWaitNanos,
                    maxCensoredWaitNanos,
                    readBudgetExhausted,
                    openAfterEpochNanos,
                    maxReadPasses,
                    gcCount,
                    gcMillis,
                    stallCount};
            for (long value : values) {
                out.writeLong(value);
            }
            for (long count : onTime) {
                out.writeLong(count);
            }
            latency.writeTo(out);
            serviceLatency.writeTo(out);
            scheduleDelay.writeTo(out);
            poolWait.writeTo(out);
            receiveGap.writeTo(out);
            loopGap.writeTo(out);
            out.writeBoolean(announcedLate);
            out.writeBoolean(stoppedEarly);
            out.writeUTF(stopReason);
            out.writeInt(stalls.size());
            for (Stall stall : stalls) {
                out.writeInt(stall.thread());
                out.writeLong(stall.startEpochMicros());
                out.writeLong(stall.nanos());
            }
            out.writeInt(perThread.length);
            for (ThreadSummary t : perThread) {
                out.writeLong(t.planned);
                out.writeInt(t.connections);
                out.writeLong(t.scheduleDelayP99Nanos);
                out.writeLong(t.scheduleDelayMaxNanos);
                out.writeLong(t.receiveGapP99Nanos);
                out.writeLong(t.receiveGapMaxNanos);
                out.writeLong(t.loopGapP99Nanos);
                out.writeLong(t.loopGapMaxNanos);
                out.writeInt(t.maxInUse);
                out.writeLong(t.queuedArrivals);
                out.writeLong(t.exhaustedArrivals);
                out.writeInt(t.maxQueueDepth);
            }
        }

        static Result readFrom(DataInput in) throws IOException {
            var r = new Result();
            r.offeredRate = in.readDouble();
            r.threads = in.readInt();
            r.connections = in.readInt();
            r.windowNanos = in.readLong();
            r.planned = in.readLong();
            r.scheduled = in.readLong();
            r.sent = in.readLong();
            r.completed = in.readLong();
            r.failed = in.readLong();
            r.timedOut = in.readLong();
            r.unsentQueueFull = in.readLong();
            r.unsentExpired = in.readLong();
            r.cancelledWaiting = in.readLong();
            r.outstandingAtEnd = in.readLong();
            r.notOffered = in.readLong();
            r.outstandingAtClose = in.readLong();
            r.waitingAtClose = in.readLong();
            r.misses = in.readLong();
            r.queuedArrivals = in.readLong();
            r.exhaustedArrivals = in.readLong();
            r.maxInUse = (int) in.readLong();
            r.maxQueueDepth = (int) in.readLong();
            r.replacedConnections = in.readLong();
            r.maxOutOfService = (int) in.readLong();
            r.partialWrites = in.readLong();
            r.maxWriteNanos = in.readLong();
            r.cpuNanos = in.readLong();
            r.censoredWaits = in.readLong();
            r.censoredWaitNanos = in.readLong();
            r.maxCensoredWaitNanos = in.readLong();
            r.readBudgetExhausted = in.readLong();
            r.openAfterEpochNanos = in.readLong();
            r.maxReadPasses = in.readLong();
            r.gcCount = in.readLong();
            r.gcMillis = in.readLong();
            r.stallCount = in.readLong();
            for (int i = 0; i < r.onTime.length; i++) {
                r.onTime[i] = in.readLong();
            }
            r.latency.add(LatencyHistogram.readFrom(in));
            r.serviceLatency.add(LatencyHistogram.readFrom(in));
            r.scheduleDelay.add(LatencyHistogram.readFrom(in));
            r.poolWait.add(LatencyHistogram.readFrom(in));
            r.receiveGap.add(LatencyHistogram.readFrom(in));
            r.loopGap.add(LatencyHistogram.readFrom(in));
            r.announcedLate = in.readBoolean();
            r.stoppedEarly = in.readBoolean();
            r.stopReason = in.readUTF();
            int stallsRecorded = in.readInt();
            if (stallsRecorded < 0 || stallsRecorded > MAX_THREADS * MAX_STALLS) {
                throw new IOException("Stall count " + stallsRecorded + " is out of range");
            }
            for (int i = 0; i < stallsRecorded; i++) {
                r.stalls.add(new Stall(in.readInt(), in.readLong(), in.readLong()));
            }
            int threads = in.readInt();
            if (threads < 0 || threads > MAX_THREADS) {
                throw new IOException("Thread count " + threads + " is out of range");
            }
            r.perThread = new ThreadSummary[threads];
            for (int k = 0; k < threads; k++) {
                var t = new ThreadSummary();
                t.planned = in.readLong();
                t.connections = in.readInt();
                t.scheduleDelayP99Nanos = in.readLong();
                t.scheduleDelayMaxNanos = in.readLong();
                t.receiveGapP99Nanos = in.readLong();
                t.receiveGapMaxNanos = in.readLong();
                t.loopGapP99Nanos = in.readLong();
                t.loopGapMaxNanos = in.readLong();
                t.maxInUse = in.readInt();
                t.queuedArrivals = in.readLong();
                t.exhaustedArrivals = in.readLong();
                t.maxQueueDepth = in.readInt();
                r.perThread[k] = t;
            }
            return r;
        }
    }
}
