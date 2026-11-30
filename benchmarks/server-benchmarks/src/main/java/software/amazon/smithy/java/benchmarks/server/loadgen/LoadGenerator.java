/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import com.sun.management.OperatingSystemMXBean;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Replays pre-serialized HTTP/1.1 requests over a fixed set of keep-alive connections, one thread per connection.
 * Closed loop: a connection sends its next request when the previous response has been read. A run is a window of
 * a given length, or a request budget shared by the connections. It reports how many requests completed and the
 * latency of each, from just before the request is written until its response is fully read.
 *
 * <p>A window counts exactly the requests whose response was fully read at or before its end. A request in flight
 * at the end is still read to completion, so the connection stays usable, but is not counted and has no latency.
 * All connections start together when the window opens.
 *
 * <p>As a program, it prints {@value #READY} and a loopback address, then serves one control connection until it closes.
 * Its CPU time is separate from the harness process.
 */
public final class LoadGenerator implements Closeable {

    /** Prefix of the line the child prints once its control port is listening. */
    public static final String READY = "LOADGEN control=";

    /**
     * Program argument: exit when standard input reaches its end. A harness that launches the generator holds
     * the other end of that pipe, so the generator cannot outlive a harness that is killed mid-run.
     */
    public static final String EXIT_ON_STDIN_CLOSE = "--exit-on-stdin-close";

    /** A run in which no request completes for this long is failed and its connections are closed. */
    static final long DEFAULT_STALL_NANOS = TimeUnit.SECONDS.toNanos(60);

    static final byte OP_PREPARE = 1;
    static final byte OP_RUN = 2;
    static final byte OP_QUIT = 3;
    static final byte OP_RUN_FOR = 4;
    static final byte OP_RATE_PREPARE = 5;
    static final byte OP_RATE_BEGIN = 6;
    static final byte OP_RATE_EDGE = 7;
    static final byte OP_RATE_WINDOW = 8;
    static final byte OP_RATE_END = 9;
    static final byte OP_COLLECT_GARBAGE = 10;
    static final byte OP_WIRE = 11;
    static final byte REPLY_OK = 0;
    static final byte REPLY_ERROR = 1;
    static final byte WINDOW_OPENED = 2;
    static final byte WINDOW_CLOSED = 3;

    static final int MAX_REQUEST_BYTES = 64 * 1024 * 1024;
    /** One thread, one 16 KB buffer and one latency histogram per connection, in a child with a small heap. */
    static final int MAX_CONNECTIONS = 1_024;
    private static final int MAX_ERROR_CHARS = 4_000;

    private final List<Worker> workers = new ArrayList<>();
    /** The open-loop mode. It has its own connections; the two modes are not used at the same time. */
    private final RateGenerator rate = new RateGenerator();
    private Wire wire = Wire.HTTP;
    private byte[] request;
    private int expectedStatus;
    private long expectedBodyBytes;
    private int expectedHeaderCount;
    private boolean headRequest;
    private boolean broken;
    private long stallNanos = DEFAULT_STALL_NANOS;

    public static void main(String[] args) throws IOException {
        if (args.length > 0 && EXIT_ON_STDIN_CLOSE.equals(args[0])) {
            exitWhenStdinCloses();
        }
        try (var listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                var generator = new LoadGenerator()) {
            System.out.println(READY + "127.0.0.1:" + listener.getLocalPort());
            System.out.flush();
            try (Socket control = listener.accept()) {
                control.setTcpNoDelay(true);
                generator.serve(control.getInputStream(), control.getOutputStream());
            }
        }
        // Exit even if a worker thread is stuck in a read.
        System.exit(0);
    }

    /**
     * Sets what the connections prepared from now on speak, in both load models. HTTP/1.1 in plaintext until
     * this is called.
     */
    public void wire(Wire wire) {
        this.wire = Objects.requireNonNull(wire, "wire");
        rate.wire(wire);
    }

    /**
     * Replaces previous connections and sends one checked request per connection.
     * Each response must have the expected status and body length, and the same header count on all connections:
     * the checks every response in a run gets. They reject responses that do less work than the benchmark
     * requires. Body content is not compared, since a protocol may put a per-request value in it; whether the
     * content is right is for the caller to establish before it prepares.
     *
     * @param connections number of connections, which is the concurrency level
     * @param request the complete HTTP/1.1 request, head and body
     * @param headRequest true if the request is a HEAD, whose responses carry no body
     * @param expectedBodyBytes the body length every response must have; 0 for a HEAD request or a bodyless
     *        response
     */
    public void prepare(
            InetSocketAddress server,
            int connections,
            byte[] request,
            int expectedStatus,
            boolean headRequest,
            long expectedBodyBytes
    ) throws IOException {
        if (connections <= 0 || connections > MAX_CONNECTIONS) {
            throw new IllegalArgumentException("connections must be between 1 and " + MAX_CONNECTIONS);
        }
        if (request.length == 0) {
            throw new IllegalArgumentException("The request is empty");
        }
        closeWorkers();
        // The open loop's pool would otherwise stay open next to these connections.
        rate.close();
        this.request = request.clone();
        this.expectedStatus = expectedStatus;
        if (expectedBodyBytes < 0) {
            throw new IllegalArgumentException("The expected body length is negative");
        }
        this.expectedBodyBytes = expectedBodyBytes;
        this.headRequest = headRequest;
        this.broken = false;
        try {
            for (int i = 0; i < connections; i++) {
                var connection = ReplayConnection.open(server, wire);
                var worker = new Worker(connection, i);
                workers.add(worker);
                // Bounded, unlike a replay inside a run: nothing else watches a connection that stalls here.
                RawResponse response = connection.exchange(this.request, headRequest);
                if (response.status() != expectedStatus) {
                    throw new IOException("Connection " + i + " got status " + response.status() + ", expected "
                            + expectedStatus);
                }
                if (response.body().length != expectedBodyBytes) {
                    throw new IOException("Connection " + i + " got a response body of " + response.body().length
                            + " bytes, expected " + expectedBodyBytes);
                }
                if (i == 0) {
                    this.expectedHeaderCount = response.headers().size();
                } else if (response.headers().size() != expectedHeaderCount) {
                    throw new IOException("Connection " + i + " got " + response.headers().size()
                            + " response headers, connection 0 got " + expectedHeaderCount);
                }
                if (connection.connectionClose()) {
                    throw new IOException("Connection " + i + ": the server asked to close the connection; "
                            + "replay needs keep-alive");
                }
            }
        } catch (IOException | RuntimeException e) {
            closeWorkers();
            throw e;
        }
        for (Worker worker : workers) {
            worker.thread.start();
        }
    }

    /**
     * Sends {@code requests} requests over the prepared connections and waits for every response.
     *
     * @throws IOException if any response failed a check or could not be framed. The generator must be
     *         prepared again before another run.
     */
    public RunResult run(long requests) throws IOException {
        if (requests <= 0) {
            throw new IllegalArgumentException("requests must be positive");
        }
        return execute(requests, 0, WindowListener.NONE);
    }

    /**
     * Told when a window opens and closes, on the thread that called {@link #runFor}.
     *
     * <p>Each call carries the time of the window's edge on the system's wall clock, in microseconds since the
     * epoch ({@link #epochMicros}). That clock is the same for every process on a host, unlike
     * {@link System#nanoTime}, whose origin is only defined within one JVM, so a listener in another process can
     * tell how long after the edge it was told.
     */
    public interface WindowListener {

        WindowListener NONE = new WindowListener() {};

        /**
         * The connections have just been released: the window is open.
         *
         * @param edgeEpochMicros when the window opened
         */
        default void opened(long edgeEpochMicros) throws IOException {}

        /**
         * The window's time is up. Requests in flight are still being read; they do not count.
         *
         * @param edgeEpochMicros when the window closed: its opening time plus its length, which is earlier than
         *        this call by however long this thread took to wake
         */
        default void closed(long edgeEpochMicros) throws IOException {}
    }

    /** The system wall clock in microseconds since the epoch. Comparable between processes on one host. */
    public static long epochMicros() {
        Instant now = Instant.now();
        return now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000;
    }

    /** As {@link #runFor(long, WindowListener)} without a listener. */
    public RunResult runFor(long nanos) throws IOException {
        return runFor(nanos, WindowListener.NONE);
    }

    /**
     * Sends requests over the prepared connections for a window of {@code nanos}. The result counts the requests
     * whose response was fully read within the window, and its wall time is exactly the window.
     *
     * @param listener told when the window opens and closes, so the caller can sample its own clocks at the
     *        same moments
     * @throws IOException as for {@link #run}
     */
    public RunResult runFor(long nanos, WindowListener listener) throws IOException {
        if (nanos <= 0) {
            throw new IllegalArgumentException("The run time must be positive");
        }
        return execute(Long.MAX_VALUE, nanos, listener);
    }

    private RunResult execute(long requests, long nanos, WindowListener listener) throws IOException {
        if (workers.isEmpty() || broken) {
            throw new IllegalStateException("Call prepare before run");
        }
        boolean timed = nanos > 0;
        var run = new Run(requests, timed, workers);
        for (Worker worker : workers) {
            // Assign each worker its own run so workers from an earlier preparation cannot select a later run.
            worker.assigned = run;
            worker.go.release();
        }
        long cpuAtOpen;
        long cpuAtClose = -1;
        long wall;
        try {
            // Every worker is at the gate before the clock starts, so thread wake-up is not part of the run.
            if (!run.ready.await(stallNanos, TimeUnit.NANOSECONDS)) {
                run.fail(new IOException("The connections' threads did not start"));
            }
            cpuAtOpen = processCpuNanos();
            long openedEpochMicros = epochMicros();
            long opened = System.nanoTime();
            run.deadlineNanos = opened + nanos;
            run.gate.countDown();
            listener.opened(openedEpochMicros);
            if (timed) {
                // Workers finish before the deadline only if the run failed. Otherwise this wait ends at the
                // deadline. Its return value does not say which: with fast responses every worker can have
                // finished by the time this thread wakes.
                long remaining = run.deadlineNanos - System.nanoTime();
                if (remaining > 0) {
                    run.done.await(remaining, TimeUnit.NANOSECONDS);
                }
                if (!run.stopped) {
                    cpuAtClose = processCpuNanos();
                    listener.closed(openedEpochMicros + nanos / 1_000);
                }
            }
            // A socket write has no timeout, so a server that stops reading would block a worker for ever.
            // Watch for progress instead: if no request completes for the stall period, close every
            // connection, which unblocks reads and writes alike.
            long lastProgress = -1;
            while (!run.done.await(stallNanos, TimeUnit.NANOSECONDS)) {
                long progress = run.progress();
                if (progress == lastProgress) {
                    run.fail(new IOException("No request completed for " + TimeUnit.NANOSECONDS.toMillis(stallNanos)
                            + " ms; closing all connections"));
                }
                lastProgress = progress;
            }
            wall = timed ? nanos : System.nanoTime() - opened;
            if (!timed) {
                cpuAtClose = processCpuNanos();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            broken = true;
            run.fail(e);
            throw new IOException("Interrupted while waiting for a run", e);
        } catch (IOException | RuntimeException e) {
            // The listener failed. The workers must not be left running.
            broken = true;
            run.fail(e);
            throw e;
        }
        Throwable failure = run.failure.get();
        if (failure != null) {
            broken = true;
            throw new IOException("Run failed after " + run.completed.get() + " requests: " + failure, failure);
        }
        long cpu = cpuAtOpen < 0 || cpuAtClose < 0 ? -1 : cpuAtClose - cpuAtOpen;
        return new RunResult(run.completed.get(), cpu, wall, run.latency());
    }

    /**
     * Serves control commands until a quit command or the end of the stream.
     *
     * <p>All integers are big-endian, strings are {@link DataOutputStream#writeUTF modified UTF-8}.
     * <pre>
     * PREPARE: op=1, host utf, port int, connections int, expectedStatus int, head boolean, length int, request,
     *          expected body length long
     *          reply: 0 | 1, message utf
     * RUN:     op=2, requests long
     * RUN_FOR: op=4, nanoseconds long
     *          a RUN_FOR first sends 2 when its window opens and 3 when the window's time is up, each followed by
     *          the edge's wall-clock time in microseconds since the epoch (long) and flushed at once, so the
     *          harness can sample its clocks at those moments and know how late it was; neither is sent if the
     *          run fails first
     *          reply to either: 0, completed long, generator CPU nanos long (-1 if unknown), wall nanos long,
     *          latency histogram in nanoseconds ({@link LatencyHistogram#writeTo}) | 1, message utf
     * QUIT:    op=3, no reply
     * RATE_PREPARE: op=5, host utf, port int, connections int, threads int, expectedStatus int, head boolean,
     *          length int, request, expected body length long
     *          reply: 0 | 1, message utf
     * RATE_BEGIN: op=6, requests per second double; reply: 0 | 1, message utf
     * RATE_EDGE: op=7, nanoseconds after the previous edge long
     *          sends 2 and the edge's wall-clock time when the edge is reached
     *          reply: 0, {@link RateGenerator.Progress} | 1, message utf
     * RATE_WINDOW: op=8, nanoseconds long, stop rule: miss fraction double, exhausted fraction double, stop on
     *          unsent boolean
     *          sends 2 and 3 with the edges' times as RUN_FOR does; 3 is not sent if the window is stopped early
     *          reply: 0, {@link RateGenerator.Result} | 1, message utf
     * RATE_END: op=9; reply: 0 | 1, message utf
     * COLLECT_GARBAGE: op=10; this JVM runs a full collection; reply: 0
     * </pre>
     * See {@link RateGenerator} for what the rate commands do.
     */
    public void serve(InputStream rawIn, OutputStream rawOut) throws IOException {
        var in = new DataInputStream(new BufferedInputStream(rawIn));
        var out = new DataOutputStream(new BufferedOutputStream(rawOut));
        while (true) {
            int op = in.read();
            if (op < 0 || op == OP_QUIT) {
                return;
            }
            try {
                switch (op) {
                    case OP_PREPARE -> {
                        String host = in.readUTF();
                        int port = in.readInt();
                        int connections = in.readInt();
                        int status = in.readInt();
                        boolean head = in.readBoolean();
                        int length = in.readInt();
                        if (length < 0 || length > MAX_REQUEST_BYTES) {
                            throw new ProtocolException("Request length " + length + " is out of range");
                        }
                        byte[] bytes = new byte[length];
                        in.readFully(bytes);
                        long bodyLength = in.readLong();
                        if (bodyLength < 0) {
                            throw new ProtocolException("Expected body length " + bodyLength + " is out of range");
                        }
                        prepare(new InetSocketAddress(host, port), connections, bytes, status, head, bodyLength);
                        out.writeByte(REPLY_OK);
                    }
                    case OP_WIRE -> {
                        wire(Wire.of(in.readUTF()));
                        out.writeByte(REPLY_OK);
                    }
                    case OP_RUN, OP_RUN_FOR -> {
                        long amount = in.readLong();
                        RunResult result = op == OP_RUN ? run(amount) : runFor(amount, signals(out));
                        out.writeByte(REPLY_OK);
                        out.writeLong(result.completed());
                        out.writeLong(result.cpuNanos());
                        out.writeLong(result.wallNanos());
                        result.latency().writeTo(out);
                    }
                    case OP_RATE_PREPARE -> {
                        String host = in.readUTF();
                        int port = in.readInt();
                        int connections = in.readInt();
                        int threads = in.readInt();
                        int status = in.readInt();
                        boolean head = in.readBoolean();
                        int length = in.readInt();
                        if (length < 0 || length > MAX_REQUEST_BYTES) {
                            throw new ProtocolException("Request length " + length + " is out of range");
                        }
                        byte[] bytes = new byte[length];
                        in.readFully(bytes);
                        long bodyLength = in.readLong();
                        if (bodyLength < 0) {
                            throw new ProtocolException("Expected body length " + bodyLength + " is out of range");
                        }
                        // The closed loop's connections would otherwise stay open next to the pool.
                        closeWorkers();
                        rate.prepare(new InetSocketAddress(host, port),
                                connections,
                                threads,
                                bytes,
                                status,
                                head,
                                bodyLength);
                        out.writeByte(REPLY_OK);
                    }
                    case OP_RATE_BEGIN -> {
                        rate.begin(in.readDouble());
                        out.writeByte(REPLY_OK);
                    }
                    case OP_RATE_EDGE -> {
                        long nanos = in.readLong();
                        RateGenerator.Progress progress = rate.edge(nanos, edgeEpochMicros -> {
                            out.writeByte(WINDOW_OPENED);
                            out.writeLong(edgeEpochMicros);
                            out.flush();
                        });
                        out.writeByte(REPLY_OK);
                        progress.writeTo(out);
                    }
                    case OP_RATE_WINDOW -> {
                        long nanos = in.readLong();
                        var rule = new RateGenerator.StopRule(in.readDouble(), in.readDouble(), in.readBoolean());
                        RateGenerator.Result result = rate.window(nanos, signals(out), rule);
                        out.writeByte(REPLY_OK);
                        result.writeTo(out);
                    }
                    case OP_RATE_END -> {
                        rate.end();
                        out.writeByte(REPLY_OK);
                    }
                    case OP_COLLECT_GARBAGE -> {
                        // Asked for while no load is offered, so that no collection of this JVM's own falls
                        // into a window: a collection stops every generator thread at once.
                        System.gc();
                        out.writeByte(REPLY_OK);
                    }
                    default -> throw new ProtocolException("Unknown control operation " + op);
                }
            } catch (ProtocolException e) {
                // The stream position is unknown after a malformed command, so report and stop.
                writeError(out, e);
                out.flush();
                return;
            } catch (IOException | RuntimeException e) {
                writeError(out, e);
            }
            out.flush();
        }
    }

    /** Sends a window's edges down the control channel the moment they happen. */
    private static WindowListener signals(DataOutputStream out) {
        return new WindowListener() {
            @Override
            public void opened(long edgeEpochMicros) throws IOException {
                out.writeByte(WINDOW_OPENED);
                out.writeLong(edgeEpochMicros);
                out.flush();
            }

            @Override
            public void closed(long edgeEpochMicros) throws IOException {
                out.writeByte(WINDOW_CLOSED);
                out.writeLong(edgeEpochMicros);
                out.flush();
            }
        };
    }

    @Override
    public void close() {
        closeWorkers();
        rate.close();
    }

    private static void writeError(DataOutputStream out, Exception e) throws IOException {
        String message = e.getMessage() == null ? e.toString() : e.getMessage();
        out.writeByte(REPLY_ERROR);
        out.writeUTF(message.length() > MAX_ERROR_CHARS ? message.substring(0, MAX_ERROR_CHARS) : message);
    }

    /** For tests: how long a run may make no progress before it is failed. */
    void stallNanos(long stallNanos) {
        this.stallNanos = stallNanos;
    }

    private static void exitWhenStdinCloses() {
        var watcher = new Thread(() -> {
            try {
                while (System.in.read() >= 0) {}
            } catch (IOException e) {}
            // halt, not exit: there is nothing to clean up, and workers may be stuck in I/O.
            Runtime.getRuntime().halt(1);
        }, "loadgen-parent-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    private void closeWorkers() {
        for (Worker worker : workers) {
            worker.stop = true;
            worker.go.release();
            try {
                // Closing the socket also unblocks a worker stuck in a read.
                worker.connection.close();
            } catch (IOException e) {}
        }
        workers.clear();
    }

    private static long processCpuNanos() {
        return ManagementFactory.getOperatingSystemMXBean() instanceof OperatingSystemMXBean os
                ? os.getProcessCpuTime()
                : -1;
    }

    /**
     * What one run did: requests completed, this process's CPU time during the run, wall time, and the latency
     * of every completed request in nanoseconds. For a window the wall time is exactly the window, and only
     * requests completed within it are counted.
     */
    public record RunResult(long completed, long cpuNanos, long wallNanos, LatencyHistogram latency) {

        public double requestsPerSecond() {
            return completed * 1_000_000_000.0 / wallNanos;
        }
    }

    private static final class ProtocolException extends IOException {
        ProtocolException(String message) {
            super(message);
        }
    }

    private static final class Run {
        /** The request budget of a counted run. Not used by a window. */
        final AtomicLong remaining;
        final boolean timed;
        /** For a window: its end as a {@link System#nanoTime}. Set before the gate opens. */
        volatile long deadlineNanos;
        final AtomicLong completed = new AtomicLong();
        /** Counted down by each worker when it is waiting at the gate. */
        final CountDownLatch ready;
        /** Opened once, for all workers together. The run starts then. */
        final CountDownLatch gate = new CountDownLatch(1);
        final CountDownLatch done;
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        volatile boolean stopped;

        /** The workers this run was started on. Fixed for the run's life, whatever is prepared afterwards. */
        private final Worker[] workers;

        Run(long requests, boolean timed, List<Worker> workers) {
            this.remaining = new AtomicLong(requests);
            this.timed = timed;
            this.workers = workers.toArray(new Worker[0]);
            this.ready = new CountDownLatch(this.workers.length);
            this.done = new CountDownLatch(this.workers.length);
        }

        /**
         * True if this worker may send another request.
         *
         * @param now a {@link System#nanoTime} no older than the worker's last response
         */
        boolean next(long now) {
            if (stopped) {
                return false;
            }
            return timed ? now - deadlineNanos < 0 : remaining.getAndDecrement() > 0;
        }

        /** True if a response read at this time counts: always in a counted run, within the window otherwise. */
        boolean counts(long responseNanos) {
            return !timed || responseNanos - deadlineNanos <= 0;
        }

        /** Requests completed so far by all workers. Only for noticing that the run has stalled. */
        long progress() {
            long total = 0;
            for (Worker worker : workers) {
                total += worker.progress;
            }
            return total;
        }

        /** Every worker's latencies. Call only after the run is done. */
        LatencyHistogram latency() {
            var merged = new LatencyHistogram();
            for (Worker worker : workers) {
                merged.add(worker.latency);
            }
            return merged;
        }

        /** Records the first failure and stops the run. It cannot succeed after a failure. */
        void fail(Throwable cause) {
            failure.compareAndSet(null, cause);
            stopped = true;
            remaining.set(0);
            // Workers still waiting for the gate must not wait for ever.
            gate.countDown();
            abortConnections();
        }

        /**
         * Closes only this run's connections to unblock reads and writes. A delayed worker can call this after
         * another preparation, so it must leave the new connections open.
         */
        void abortConnections() {
            for (Worker worker : workers) {
                try {
                    worker.connection.close();
                } catch (IOException e) {}
            }
        }
    }

    private final class Worker implements Runnable {
        final ReplayConnection connection;
        final Semaphore go = new Semaphore(0);
        final Thread thread;
        volatile boolean stop;
        /** The run this worker was last started on. Only ever a run whose worker set contains this worker. */
        volatile Run assigned;
        /** This worker's latencies in the current run. Written only by this worker; read after the run is done. */
        final LatencyHistogram latency = new LatencyHistogram();
        /** Requests this worker has completed in the current run. Written only by this worker. */
        volatile long progress;

        Worker(ReplayConnection connection, int index) {
            this.connection = connection;
            this.thread = new Thread(this, "loadgen-" + index);
            this.thread.setDaemon(true);
        }

        @Override
        public void run() {
            // Read once: these do not change while this worker exists.
            byte[] bytes = request;
            int expected = expectedStatus;
            long expectedBody = expectedBodyBytes;
            int expectedHeaders = expectedHeaderCount;
            boolean head = headRequest;
            while (true) {
                go.acquireUninterruptibly();
                // Read the assigned run before the stop check. A replaced worker must see only its own run,
                // so it cannot spend a later run's budget, fail it, or count down its latch.
                Run run = assigned;
                if (stop || run == null) {
                    return;
                }
                long sent = 0;
                latency.reset();
                progress = 0;
                try {
                    run.ready.countDown();
                    run.gate.await();
                    long now = System.nanoTime();
                    while (run.next(now)) {
                        int status = connection.replay(bytes, head);
                        if (status != expected) {
                            throw new IOException("Got status " + status + ", expected " + expected);
                        }
                        if (connection.lastHeaderCount() != expectedHeaders) {
                            throw new IOException("Got " + connection.lastHeaderCount() + " response headers, "
                                    + "expected " + expectedHeaders);
                        }
                        if (connection.lastBodyBytes() != expectedBody) {
                            throw new IOException("Got a response body of " + connection.lastBodyBytes()
                                    + " bytes, expected " + expectedBody);
                        }
                        now = connection.lastResponseNanos();
                        if (!run.counts(now)) {
                            // Read to the end so the connection is clean, but it finished after the window.
                            break;
                        }
                        latency.record(now - connection.lastWriteNanos());
                        progress = ++sent;
                    }
                } catch (Throwable t) {
                    // Close peers to unblock reads and writes.
                    run.fail(t);
                } finally {
                    run.completed.addAndGet(sent);
                    run.done.countDown();
                }
            }
        }
    }
}
