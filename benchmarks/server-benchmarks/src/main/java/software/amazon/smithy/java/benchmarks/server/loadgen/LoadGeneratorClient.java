/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import software.amazon.smithy.java.benchmarks.server.loadgen.LoadGenerator.RunResult;
import software.amazon.smithy.java.benchmarks.server.loadgen.LoadGenerator.WindowListener;

/** Launches a child load-generator JVM and provides the harness side of its control channel. */
public final class LoadGeneratorClient implements AutoCloseable {

    /**
     * A collection of the generator's own stops all its threads at once, for a millisecond or two, and that is
     * inside every latency measured across it. So the heap is fixed and touched before use, and the young
     * generation is large enough to take what the generator allocates over many windows without a collection:
     * on Linux that is some tens of megabytes per window. The harness asks for a collection between windows,
     * while no load is offered ({@link #collectGarbage}). The serial collector is chosen explicitly: with one
     * collection between windows and none inside them, a concurrent collector's background threads would only
     * be something else that runs during a window.
     */
    public static final List<String> DEFAULT_JVM_FLAGS = List.of(
            "-XX:+UseSerialGC",
            "-Xms4g",
            "-Xmx4g",
            "-Xmn3g",
            "-XX:+AlwaysPreTouch");

    /**
     * The flags for a generator that speaks TLS or HTTP/2. Its load threads allocate nothing of their own, but
     * the TLS engine returns a small object from every call, and at a million requests a second on
     * m7i.metal-24xl that filled the 3 GB young generation once in a window. This one outlasts the settle and
     * the window several times over. The plaintext HTTP/1.1 generator keeps {@link #DEFAULT_JVM_FLAGS}, which
     * its existing results were recorded with.
     */
    public static final List<String> LARGE_HEAP_JVM_FLAGS = List.of(
            "-XX:+UseSerialGC",
            "-Xms16g",
            "-Xmx16g",
            "-Xmn14g",
            "-XX:+AlwaysPreTouch");

    /**
     * Adds the generator JVM's safepoints, collections, deoptimizations and compilations to its output, each
     * with the wall-clock time in milliseconds and the JVM's uptime in nanoseconds. For finding what stopped or
     * slowed the generator's threads: a deoptimization stops nothing, and shows in no safepoint, but sends a
     * thread back to the interpreter until its code is compiled again.
     */
    public static final List<String> JVM_LOG_FLAGS = List.of(
            "-Xlog:safepoint,gc,deoptimization=debug,jit+compilation=debug:stdout:tm,un,tags",
            "-Dsmithy.bench.generator.traceStalls=true");

    public static final String RATE_DESCRIPTION =
            "Replay client in a child JVM speaking the run's mode, open loop: a few threads, "
                    + "each a non-blocking loop over its own share of a fixed connection pool, offer the pre-serialized "
                    + "request on a fixed schedule; latency runs from an arrival's scheduled time to its response fully "
                    + "read; one request per connection, no pipelining and one HTTP/2 stream";

    public static final String DESCRIPTION =
            "Replay client in a child JVM speaking the run's mode: one blocking thread per "
                    + "keep-alive connection writes the pre-serialized request, frames and checks the response, and "
                    + "records the time from just before the write to the response fully read; closed loop, no pipelining and one HTTP/2 stream";

    private static final int CONTROL_TIMEOUT_MILLIS = 600_000;
    private static final int START_TIMEOUT_SECONDS = 60;

    private final Process process;
    private final Socket socket;
    private final DataInputStream in;
    private final DataOutputStream out;

    private LoadGeneratorClient(Process process, Socket socket) throws IOException {
        this.process = process;
        this.socket = socket;
        this.in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        this.out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
    }

    /** Starts the generator in a child JVM with this JVM's class path and connects to it. */
    public static LoadGeneratorClient launch(List<String> jvmFlags) throws IOException {
        return launch(jvmFlags, List.of());
    }

    /**
     * Starts the generator in a child JVM with this JVM's class path and connects to it.
     *
     * @param commandPrefix put in front of the java command, such as {@code taskset -c <cpus>} to pin the child
     */
    public static LoadGeneratorClient launch(List<String> jvmFlags, List<String> commandPrefix) throws IOException {
        List<String> command = new ArrayList<>(commandPrefix);
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(jvmFlags);
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(LoadGenerator.class.getName());
        // The child's standard input is a pipe from this process and is never written. It ends when this process
        // dies, which is how the child learns to exit even if it is in the middle of a run.
        command.add(LoadGenerator.EXIT_ON_STDIN_CLOSE);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            var output = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            // Read on another thread so a child that never prints its ready line cannot hang the harness.
            var ready = new CompletableFuture<String>();
            var starter = new Thread(() -> {
                try {
                    String printed;
                    while ((printed = output.readLine()) != null && !printed.startsWith(LoadGenerator.READY)) {
                        System.err.println("loadgen: " + printed);
                    }
                    ready.complete(printed);
                } catch (IOException e) {
                    ready.completeExceptionally(e);
                }
            }, "loadgen-start");
            starter.setDaemon(true);
            starter.start();
            String line;
            try {
                line = ready.get(START_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                throw new IOException("The load generator did not start within " + START_TIMEOUT_SECONDS + " s", e);
            } catch (ExecutionException e) {
                throw new IOException("Could not read the load generator's output", e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while starting the load generator", e);
            }
            if (line == null) {
                throw new IOException("The load generator exited before listening (status " + exitStatus(process)
                        + ")");
            }
            String[] hostAndPort = line.substring(LoadGenerator.READY.length()).strip().split(":");
            var control = new InetSocketAddress(hostAndPort[0], Integer.parseInt(hostAndPort[1]));
            var forwarder = new Thread(() -> forward(output), "loadgen-output");
            forwarder.setDaemon(true);
            forwarder.start();
            return new LoadGeneratorClient(process, open(control));
        } catch (IOException | RuntimeException | Error e) {
            process.destroyForcibly();
            throw e;
        }
    }

    /** Connects to a generator that is already serving its control channel at this address. */
    public static LoadGeneratorClient connect(InetSocketAddress control) throws IOException {
        return new LoadGeneratorClient(null, open(control));
    }

    private static Socket open(InetSocketAddress control) throws IOException {
        var socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.connect(control, 5_000);
            socket.setSoTimeout(CONTROL_TIMEOUT_MILLIS);
            return socket;
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /** See {@link LoadGenerator#wire}. */
    public void wire(Wire wire) throws IOException {
        out.writeByte(LoadGenerator.OP_WIRE);
        out.writeUTF(wire.mode());
        out.flush();
        expectOk("wire");
    }

    /** See {@link LoadGenerator#prepare}. */
    public void prepare(
            InetSocketAddress server,
            int connections,
            byte[] request,
            int expectedStatus,
            boolean headRequest,
            long expectedBodyBytes
    ) throws IOException {
        out.writeByte(LoadGenerator.OP_PREPARE);
        out.writeUTF(server.getHostString());
        out.writeInt(server.getPort());
        out.writeInt(connections);
        out.writeInt(expectedStatus);
        out.writeBoolean(headRequest);
        out.writeInt(request.length);
        out.write(request);
        out.writeLong(expectedBodyBytes);
        out.flush();
        expectOk("prepare");
    }

    /** See {@link LoadGenerator#run}. Blocks until the generator has finished the run. */
    public RunResult run(long requests) throws IOException {
        return runCommand(LoadGenerator.OP_RUN, requests);
    }

    /** See {@link LoadGenerator#runFor(long)}. Blocks until the generator has finished the run. */
    public RunResult runFor(long nanos) throws IOException {
        return runFor(nanos, WindowListener.NONE);
    }

    /**
     * See {@link LoadGenerator#runFor(long, WindowListener)}. The listener is called on this thread as soon as the
     * generator's signal arrives: when its window opens, and when the window's time is up, which is before the
     * generator has gathered its results.
     */
    public RunResult runFor(long nanos, WindowListener listener) throws IOException {
        out.writeByte(LoadGenerator.OP_RUN_FOR);
        out.writeLong(nanos);
        out.flush();
        while (true) {
            int signal = in.read();
            if (signal == LoadGenerator.WINDOW_OPENED) {
                listener.opened(in.readLong());
            } else if (signal == LoadGenerator.WINDOW_CLOSED) {
                listener.closed(in.readLong());
            } else {
                return runResult(signal);
            }
        }
    }

    /** See {@link RateGenerator#prepare}. */
    public void ratePrepare(
            InetSocketAddress server,
            int connections,
            int threads,
            byte[] request,
            int expectedStatus,
            boolean headRequest,
            long expectedBodyBytes
    ) throws IOException {
        out.writeByte(LoadGenerator.OP_RATE_PREPARE);
        out.writeUTF(server.getHostString());
        out.writeInt(server.getPort());
        out.writeInt(connections);
        out.writeInt(threads);
        out.writeInt(expectedStatus);
        out.writeBoolean(headRequest);
        out.writeInt(request.length);
        out.write(request);
        out.writeLong(expectedBodyBytes);
        out.flush();
        expectOk("rate prepare");
    }

    /** See {@link RateGenerator#begin}. */
    public void rateBegin(double requestsPerSecond) throws IOException {
        out.writeByte(LoadGenerator.OP_RATE_BEGIN);
        out.writeDouble(requestsPerSecond);
        out.flush();
        expectOk("rate begin");
    }

    /** See {@link RateGenerator#edge}. The listener is called on this thread as soon as the signal arrives. */
    public RateGenerator.Progress rateEdge(long nanosAfterPrevious, RateGenerator.EdgeListener listener)
            throws IOException {
        out.writeByte(LoadGenerator.OP_RATE_EDGE);
        out.writeLong(nanosAfterPrevious);
        out.flush();
        while (true) {
            int signal = in.read();
            if (signal == LoadGenerator.WINDOW_OPENED) {
                listener.edge(in.readLong());
            } else {
                expectOk("rate edge", signal);
                return RateGenerator.Progress.readFrom(in);
            }
        }
    }

    /** See {@link RateGenerator#window}. The listener is called on this thread as soon as each signal arrives. */
    public RateGenerator.Result rateWindow(long nanos, WindowListener listener, RateGenerator.StopRule rule)
            throws IOException {
        out.writeByte(LoadGenerator.OP_RATE_WINDOW);
        out.writeLong(nanos);
        out.writeDouble(rule.maxMissFraction());
        out.writeDouble(rule.maxExhaustedFraction());
        out.writeBoolean(rule.stopOnUnsent());
        out.flush();
        while (true) {
            int signal = in.read();
            if (signal == LoadGenerator.WINDOW_OPENED) {
                listener.opened(in.readLong());
            } else if (signal == LoadGenerator.WINDOW_CLOSED) {
                listener.closed(in.readLong());
            } else {
                expectOk("rate window", signal);
                return RateGenerator.Result.readFrom(in);
            }
        }
    }

    /**
     * Has the generator JVM run a full collection now. Call it while no load is offered.
     */
    public void collectGarbage() throws IOException {
        out.writeByte(LoadGenerator.OP_COLLECT_GARBAGE);
        out.flush();
        expectOk("collect garbage");
    }

    /** See {@link RateGenerator#end}. */
    public void rateEnd() throws IOException {
        out.writeByte(LoadGenerator.OP_RATE_END);
        out.flush();
        expectOk("rate end");
    }

    private RunResult runCommand(byte op, long amount) throws IOException {
        out.writeByte(op);
        out.writeLong(amount);
        out.flush();
        return runResult(in.read());
    }

    private RunResult runResult(int reply) throws IOException {
        expectOk("run", reply);
        return new RunResult(in.readLong(), in.readLong(), in.readLong(), LatencyHistogram.readFrom(in));
    }

    private void expectOk(String what) throws IOException {
        expectOk(what, in.read());
    }

    private void expectOk(String what, int reply) throws IOException {
        if (reply == LoadGenerator.REPLY_OK) {
            return;
        }
        if (reply == LoadGenerator.REPLY_ERROR) {
            throw new IOException("Load generator " + what + " failed: " + in.readUTF());
        }
        throw new IOException(reply < 0
                ? "The load generator closed the control channel during " + what
                : "Unexpected control reply " + reply + " to " + what);
    }

    @Override
    public void close() throws IOException {
        try {
            out.writeByte(LoadGenerator.OP_QUIT);
            out.flush();
        } catch (IOException e) {} finally {
            socket.close();
            if (process != null) {
                try {
                    if (!process.waitFor(5, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    process.destroyForcibly();
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static void forward(BufferedReader output) {
        try {
            String line;
            while ((line = output.readLine()) != null) {
                System.err.println("loadgen: " + line);
            }
        } catch (IOException e) {}
    }

    private static String exitStatus(Process process) {
        try {
            return process.waitFor(5, TimeUnit.SECONDS) ? Integer.toString(process.exitValue()) : "still running";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "unknown";
        }
    }
}
