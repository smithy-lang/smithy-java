/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import io.netty.channel.epoll.Epoll;
import io.netty.channel.unix.Buffer;
import io.netty.channel.unix.DomainSocketAddress;
import io.netty.channel.unix.FileDescriptor;
import java.io.IOException;
import java.lang.ref.Reference;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Seeded scripts run the same kernel calls on Linux and on {@link SimulatedEpollKernel}.
 * Scripts refer to descriptors by handle. Results use handles and exception categories so they compare across runs.
 * The comparison sorts each event batch because the transport accepts events in any order.
 *
 * <p>A held socket keeps its epoll entries after its descriptor closes. Events still carry the original number.
 * Linux loopback peers also allocate descriptors, so Linux and the simulator can reuse different numbers.
 * {@link #REUSE} marks a socket, eventfd, or timerfd that takes the held socket's number.
 *
 * <p>Scripts remove a socket from epoll before filling its send buffer. Linux buffer sizing affects when it becomes
 * writable again.
 */
final class EpollKernelScript {

    private static final int CHUNK = 1 << 16;

    /** Marks reuse of a held socket's descriptor number. */
    static final String REUSE = " reuse";

    private EpollKernelScript() {}

    interface Peers extends AutoCloseable {
        InetSocketAddress address();

        /** Associate the peer with its script handle after {@code connect}. */
        void connected(String handle, EpollKernel.Sock sock) throws IOException;

        void send(String handle, int count) throws IOException;

        void close(String handle) throws IOException;

        void reset(String handle) throws IOException;

        void drain(String handle) throws IOException;

        InetSocketAddress refusedAddress() throws IOException;

        /** Associate the socket with its script handle before attempting the refused connection. */
        void refused(String handle, EpollKernel.Sock sock);

        /** Keep the socket's open file alive after its descriptor closes. */
        void hold(String handle, EpollKernel.Sock sock) throws IOException;

        void unhold(String handle) throws IOException;

        /** Allow time for peer actions and timer expirations to become visible. */
        void settle();

        @Override
        void close();
    }

    // ---------------------------------------------------------------------
    // Generation
    // ---------------------------------------------------------------------

    private static final String[] EVENT_FLAGS = {"IN", "IN|ET"};
    private static final String[] SOCKET_FLAGS = {"IN|RDHUP", "OUT", "IN|OUT|RDHUP", "IN|RDHUP|ET", "IN|OUT|RDHUP|ET"};

    /**
     * Generate at least {@code steps} lines. Each operation includes all its follow-up calls.
     * Scripts include invalid epoll operations with defined errors, such as deleting an absent entry.
     */
    static List<String> generate(long seed, int steps) {
        Random random = new Random(seed);
        List<String> script = new ArrayList<>();
        List<String> events = new ArrayList<>();
        List<String> sockets = new ArrayList<>();
        List<String> pollers = new ArrayList<>();
        List<String> peers = new ArrayList<>();
        List<String> full = new ArrayList<>(); // Sockets the script has filled and has yet to drain.
        Set<String> registered = new HashSet<>(); // Pairs of poller and target handles.
        String timer = null;
        String held = null;
        boolean heldClosed = false;
        int next = 0;
        script.add("pnew p" + next + " " + (1 + random.nextInt(4)));
        pollers.add("p" + next++);
        while (script.size() < steps) {
            int pick = random.nextInt(120);
            List<String> targets = new ArrayList<>(events);
            for (String socket : sockets) {
                if (!full.contains(socket)) {
                    targets.add(socket);
                }
            }
            if (timer != null) {
                targets.add(timer);
            }
            if (pick < 6 && events.size() < 3) {
                script.add("evnew e" + next);
                events.add("e" + next++);
            } else if (pick < 12 && sockets.size() < 3) {
                script.add("sock s" + next);
                peers.add("s" + next);
                sockets.add("s" + next++);
                script.add("settle");
                script.add("finish s" + (next - 1));
            } else if (pick < 14 && pollers.size() < 2) {
                script.add("pnew p" + next + " " + (1 + random.nextInt(4)));
                pollers.add("p" + next++);
            } else if (pick < 34 && !targets.isEmpty()) {
                String target = any(random, targets);
                String flags = target.startsWith("t") ? "IN|ET"
                        : target.startsWith("e") ? any(random, EVENT_FLAGS)
                                : any(random, SOCKET_FLAGS);
                String op = pick < 24 ? "add" : pick < 29 ? "mod" : "del";
                String poller = any(random, pollers);
                script.add(op + " " + poller + " " + target + (op.equals("del") ? "" : " " + flags));
                if (op.equals("add")) {
                    registered.add(poller + " " + target);
                } else if (op.equals("del")) {
                    registered.remove(poller + " " + target);
                }
            } else if (pick < 54) {
                script.add("poll " + any(random, pollers));
            } else if (pick < 62 && !events.isEmpty()) {
                script.add((random.nextInt(3) == 0 ? "evread " : "evwrite ") + any(random, events));
            } else if (pick < 72 && !peers.isEmpty()) {
                script.add("psend " + any(random, peers) + " " + (1 + random.nextInt(40)));
                script.add("settle");
            } else if (pick < 82 && !sockets.isEmpty()) {
                script.add("recv " + any(random, sockets) + " " + (1 + random.nextInt(40)));
            } else if (pick < 88 && !sockets.isEmpty()) {
                // The free space after a fill depends on kernel buffering, so skip byte-count comparisons here.
                String socket = any(random, sockets);
                if (!full.contains(socket)) {
                    script.add("send " + socket + " " + (1 + random.nextInt(40)));
                    script.add("settle");
                }
            } else if (pick < 91 && !peers.isEmpty()) {
                String gone = peers.remove(random.nextInt(peers.size()));
                full.remove(gone);
                script.add((random.nextInt(4) == 0 ? "preset " : "pfin ") + gone);
                script.add("settle");
            } else if (pick < 94 && !sockets.isEmpty()) {
                String closed = sockets.remove(random.nextInt(sockets.size()));
                full.remove(closed);
                if (closed.equals(held)) {
                    heldClosed = true; // The peer and epoll registrations still refer to the held file.
                } else {
                    peers.remove(closed);
                    for (String poller : pollers) {
                        registered.remove(poller + " " + closed);
                    }
                }
                script.add("sclose " + closed);
            } else if (pick < 96 && !events.isEmpty()) {
                String closed = events.remove(random.nextInt(events.size()));
                for (String poller : pollers) {
                    registered.remove(poller + " " + closed);
                }
                script.add("evclose " + closed);
            } else if (pick < 97 && pollers.size() > 1) {
                String closed = pollers.remove(random.nextInt(pollers.size()));
                registered.removeIf(pair -> pair.startsWith(closed + " "));
                script.add("pclose " + closed);
            } else if (pick < 100 && sockets.size() < 3) {
                script.add("sockref s" + next);
                sockets.add("s" + next++);
                script.add("settle");
                script.add("finish s" + (next - 1));
            } else if (pick < 103 && timer == null) {
                timer = "t" + next++;
                script.add("tnew " + timer);
            } else if (pick < 108 && timer != null) {
                // Only a set that watches the timer can wake on its expiration.
                for (String poller : pollers) {
                    if (registered.contains(poller + " " + timer)) {
                        script.add("waitn " + poller + " " + timer + " 500");
                        script.add("settle");
                        break;
                    }
                }
            } else if (pick < 111 && held == null && !sockets.isEmpty()) {
                held = any(random, sockets);
                script.add("hold " + held);
            } else if (pick < 113 && held != null && heldClosed) {
                script.add("unhold " + held);
                peers.remove(held);
                for (String poller : pollers) {
                    registered.remove(poller + " " + held);
                }
                held = "-"; // one hold per script
                heldClosed = false;
            } else if (pick < 116 && !sockets.isEmpty()) {
                // Opening immediately after close makes descriptor reuse possible.
                String old = sockets.remove(random.nextInt(sockets.size()));
                full.remove(old);
                if (old.equals(held)) {
                    heldClosed = true;
                } else {
                    peers.remove(old);
                    for (String poller : pollers) {
                        registered.remove(poller + " " + old);
                    }
                }
                script.add("reopen " + old + " s" + next);
                peers.add("s" + next);
                sockets.add("s" + next++);
                script.add("settle");
                script.add("finish s" + (next - 1));
            } else if (pick < 118 && !peers.isEmpty()) {
                String socket = any(random, peers);
                if (sockets.contains(socket) && !full.contains(socket)) {
                    full.add(socket);
                    for (String poller : pollers) {
                        if (registered.remove(poller + " " + socket)) {
                            script.add("del " + poller + " " + socket);
                        }
                    }
                    script.add("fill " + socket);
                    script.add("settle");
                    script.add("sendq " + socket);
                }
            } else if (pick < 120 && !full.isEmpty()) {
                String socket = full.remove(random.nextInt(full.size()));
                script.add("pdrain " + socket);
                script.add("settle");
                script.add("sendq " + socket);
            }
        }
        return script;
    }

    private static String any(Random random, List<String> list) {
        return list.get(random.nextInt(list.size()));
    }

    private static String any(Random random, String[] array) {
        return array[random.nextInt(array.length)];
    }

    // ---------------------------------------------------------------------
    // Execution
    // ---------------------------------------------------------------------

    /**
     * @param addresses use a native buffer for socket I/O. The simulator also accepts address zero.
     * @return one result per script line
     */
    static List<String> run(List<String> script, EpollKernel kernel, Peers peers, boolean addresses) {
        Map<String, EpollKernel.Descriptor> events = new HashMap<>();
        Map<String, EpollKernel.Sock> sockets = new HashMap<>();
        Map<String, EpollKernel.Poller> pollers = new HashMap<>();
        Map<String, EpollKernel.Descriptor> timers = new HashMap<>();
        ByteBuffer memory = addresses ? ByteBuffer.allocateDirect(CHUNK) : null;
        long base = addresses ? Buffer.memoryAddress(memory) : 0L;
        List<String> results = new ArrayList<>();
        String held = null;
        int stale = -1; // Descriptor number to check for reuse while the extra reference exists.
        try {
            for (String line : script) {
                String[] w = line.split(" ");
                String result;
                try {
                    result = switch (w[0]) {
                        case "evnew" -> {
                            EpollKernel.Descriptor event = kernel.newEventFd();
                            events.put(w[1], event);
                            yield "ok" + (event.intValue() == stale ? REUSE : "");
                        }
                        case "evwrite" -> {
                            kernel.eventFdWrite(events.get(w[1]).intValue(), 1L);
                            yield "ok";
                        }
                        case "evread" -> {
                            kernel.eventFdRead(events.get(w[1]).intValue());
                            yield "ok";
                        }
                        case "evclose" -> {
                            events.remove(w[1]).close();
                            yield "ok";
                        }
                        case "pnew" -> {
                            int capacity = Integer.parseInt(w[2]);
                            pollers.put(w[1], kernel.newPoller(capacity));
                            yield "ok";
                        }
                        case "pclose" -> {
                            pollers.remove(w[1]).close();
                            yield "ok";
                        }
                        case "add" -> {
                            pollers.get(w[1]).add(fd(w[2], events, sockets, timers), flags(w[3]));
                            yield "ok";
                        }
                        case "mod" -> {
                            pollers.get(w[1]).modify(fd(w[2], events, sockets, timers), flags(w[3]));
                            yield "ok";
                        }
                        case "del" -> {
                            pollers.get(w[1]).remove(fd(w[2], events, sockets, timers));
                            yield "ok";
                        }
                        case "poll" -> {
                            EpollKernel.Poller poller = pollers.get(w[1]);
                            yield batch(poller, poller.await(0), events, sockets, timers);
                        }
                        case "tnew" -> {
                            EpollKernel.Descriptor timer = kernel.newTimerFd();
                            timers.put(w[1], timer);
                            yield "ok" + (timer.intValue() == stale ? REUSE : "");
                        }
                        case "waitn" -> {
                            EpollKernel.Poller poller = pollers.get(w[1]);
                            int n = poller.awaitNanos(timers.get(w[2]), Integer.parseInt(w[3]) * 1_000);
                            yield batch(poller, n, events, sockets, timers);
                        }
                        case "sockref" -> {
                            EpollKernel.Sock sock = kernel.newSocket();
                            sockets.put(w[1], sock);
                            peers.refused(w[1], sock);
                            yield "connect=" + sock.connect(peers.refusedAddress())
                                    + (sock.intValue() == stale ? REUSE : "");
                        }
                        case "hold" -> {
                            peers.hold(w[1], sockets.get(w[1]));
                            held = w[1];
                            yield "ok";
                        }
                        case "unhold" -> {
                            peers.unhold(w[1]);
                            held = null;
                            stale = -1;
                            yield "ok";
                        }
                        case "reopen" -> {
                            EpollKernel.Sock old = sockets.remove(w[1]);
                            if (w[1].equals(held)) {
                                stale = old.intValue();
                            }
                            old.close();
                            EpollKernel.Sock sock = kernel.newSocket();
                            sockets.put(w[2], sock);
                            boolean connected = sock.connect(peers.address());
                            peers.connected(w[2], sock);
                            yield "connect=" + connected + (sock.intValue() == stale ? REUSE : "");
                        }
                        case "fill" -> {
                            EpollKernel.Sock sock = sockets.get(w[1]);
                            long total = 0;
                            while (total < (1L << 30)) {
                                int n = sock.sendAddress(base, 0, CHUNK);
                                if (n == 0) {
                                    break;
                                }
                                total += n;
                            }
                            yield total < (1L << 30) ? "full" : "never full";
                        }
                        case "sendq" -> sockets.get(w[1]).sendAddress(base, 0, 16) > 0 ? "accepted" : "would block";
                        case "pdrain" -> {
                            peers.drain(w[1]);
                            yield "ok";
                        }
                        case "sock" -> {
                            EpollKernel.Sock sock = kernel.newSocket();
                            sockets.put(w[1], sock);
                            boolean connected = sock.connect(peers.address());
                            peers.connected(w[1], sock);
                            yield "connect=" + connected + (sock.intValue() == stale ? REUSE : "");
                        }
                        case "finish" -> String.valueOf(sockets.get(w[1]).finishConnect());
                        case "psend" -> {
                            peers.send(w[1], Integer.parseInt(w[2]));
                            yield "ok";
                        }
                        case "pfin" -> {
                            peers.close(w[1]);
                            yield "ok";
                        }
                        case "preset" -> {
                            peers.reset(w[1]);
                            yield "ok";
                        }
                        case "recv" -> String.valueOf(sockets.get(w[1]).recvAddress(base, 0, Integer.parseInt(w[2])));
                        case "send" -> String.valueOf(sockets.get(w[1]).sendAddress(base, 0, Integer.parseInt(w[2])));
                        case "sclose" -> {
                            EpollKernel.Sock sock = sockets.remove(w[1]);
                            if (w[1].equals(held)) {
                                stale = sock.intValue();
                            }
                            sock.close();
                            yield "ok";
                        }
                        case "settle" -> {
                            peers.settle();
                            yield "ok";
                        }
                        default -> throw new AssertionError("unknown script line: " + line);
                    };
                } catch (UnsupportedOperationException e) {
                    result = "UNSUPPORTED";
                } catch (IOException e) {
                    result = "IOE";
                } catch (LinuxModel.Unmodelled e) {
                    result = "UNMODELLED";
                } catch (RuntimeException e) {
                    result = "RTE";
                }
                results.add(result);
            }
        } finally {
            Reference.reachabilityFence(memory);
            for (EpollKernel.Poller poller : pollers.values()) {
                poller.close();
            }
            for (EpollKernel.Sock sock : sockets.values()) {
                closeQuietly(sock::close);
            }
            for (EpollKernel.Descriptor event : events.values()) {
                closeQuietly(event::close);
            }
            for (EpollKernel.Descriptor timer : timers.values()) {
                closeQuietly(timer::close);
            }
        }
        return results;
    }

    private interface Closing {
        void close() throws IOException;
    }

    private static void closeQuietly(Closing closing) {
        try {
            closing.close();
        } catch (IOException | RuntimeException ignore) {
            // Continue cleanup of the remaining script resources.
        }
    }

    private static int fd(
            String handle,
            Map<String, EpollKernel.Descriptor> events,
            Map<String, EpollKernel.Sock> sockets,
            Map<String, EpollKernel.Descriptor> timers
    ) {
        EpollKernel.Descriptor descriptor = handle.startsWith("t") ? timers.get(handle) : events.get(handle);
        return descriptor != null ? descriptor.intValue() : sockets.get(handle).intValue();
    }

    private static int flags(String text) {
        int flags = 0;
        for (String name : text.split("\\|")) {
            flags |= switch (name) {
                case "IN" -> EpollKernel.EPOLLIN;
                case "OUT" -> EpollKernel.EPOLLOUT;
                case "RDHUP" -> EpollKernel.EPOLLRDHUP;
                case "ET" -> EpollKernel.EPOLLET;
                default -> throw new AssertionError("unknown flag: " + name);
            };
        }
        return flags;
    }

    private static String flagNames(int mask) {
        StringBuilder names = new StringBuilder();
        if ((mask & EpollKernel.EPOLLIN) != 0) {
            names.append("IN|");
        }
        if ((mask & EpollKernel.EPOLLOUT) != 0) {
            names.append("OUT|");
        }
        if ((mask & EpollKernel.EPOLLERR) != 0) {
            names.append("ERR|");
        }
        if ((mask & EpollKernel.EPOLLHUP) != 0) {
            names.append("HUP|");
        }
        if ((mask & EpollKernel.EPOLLRDHUP) != 0) {
            names.append("RDHUP|");
        }
        return names.isEmpty() ? "0" : names.substring(0, names.length() - 1);
    }

    private static String batch(
            EpollKernel.Poller poller,
            int n,
            Map<String, EpollKernel.Descriptor> events,
            Map<String, EpollKernel.Sock> sockets,
            Map<String, EpollKernel.Descriptor> timers
    ) {
        List<String> batch = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int fd = poller.fd(i);
            String handle = "fd?"; // The script has no open handle for this number.
            for (var e : events.entrySet()) {
                if (e.getValue().intValue() == fd) {
                    handle = e.getKey();
                }
            }
            for (var e : timers.entrySet()) {
                if (e.getValue().intValue() == fd) {
                    handle = e.getKey();
                }
            }
            for (var e : sockets.entrySet()) {
                if (e.getValue().intValue() == fd) {
                    handle = e.getKey();
                }
            }
            batch.add(handle + ":" + flagNames(poller.events(i)));
        }
        batch.sort(null);
        return n + " " + batch;
    }

    // ---------------------------------------------------------------------
    // Peers
    // ---------------------------------------------------------------------

    static Peers simulatedPeers(SimulatedEpollKernel kernel) {
        Map<String, SimulatedEpollKernel.SimulatedSock> sockets = new HashMap<>();
        Map<String, Runnable> holds = new HashMap<>();
        return new Peers() {
            @Override
            public InetSocketAddress address() {
                kernel.holdHandshakes(false);
                return InetSocketAddress.createUnresolved("peer.invalid", 443);
            }

            @Override
            public void connected(String handle, EpollKernel.Sock sock) {
                sockets.put(handle, (SimulatedEpollKernel.SimulatedSock) sock);
            }

            @Override
            public void send(String handle, int count) {
                sockets.get(handle).peerSend(count);
            }

            @Override
            public void close(String handle) {
                sockets.get(handle).peerClose();
            }

            @Override
            public void reset(String handle) {
                sockets.get(handle).peerReset();
            }

            @Override
            public void drain(String handle) {
                while (sockets.get(handle).peerRead(1 << 20) > 0) {
                    // Discard the payload so the client can write again.
                }
            }

            @Override
            public InetSocketAddress refusedAddress() {
                kernel.holdHandshakes(true);
                return InetSocketAddress.createUnresolved("nobody.invalid", 443);
            }

            @Override
            public void refused(String handle, EpollKernel.Sock sock) {
                sockets.put(handle, (SimulatedEpollKernel.SimulatedSock) sock);
            }

            @Override
            public void hold(String handle, EpollKernel.Sock sock) {
                holds.put(handle, kernel.hold(sock.intValue()));
            }

            @Override
            public void unhold(String handle) {
                holds.remove(handle).run();
            }

            @Override
            public void settle() {
                for (SimulatedEpollKernel.SimulatedSock sock : sockets.values()) {
                    sock.refuseIfHeld();
                }
                kernel.holdHandshakes(false);
                kernel.settle();
            }

            @Override
            public void close() {}
        };
    }

    static Peers loopbackPeers() throws IOException {
        Epoll.ensureAvailability(); // Load Netty's native library before creating the Unix sockets.
        Map<String, Socket> accepted = new HashMap<>();
        Map<String, Integer> aliases = new HashMap<>();
        List<Closing> opened = new ArrayList<>();
        ServerSocket listener;
        io.netty.channel.unix.Socket nobody;
        io.netty.channel.unix.Socket controlSend;
        io.netty.channel.unix.Socket controlReceive;
        boolean ready = false;
        try {
            listener = new ServerSocket(0, 64, InetAddress.getLoopbackAddress());
            opened.add(listener::close);
            listener.setSoTimeout(5_000);
            // Binding reserves the port. Without a listener, the kernel refuses connections.
            nobody = io.netty.channel.unix.Socket.newSocketStream();
            opened.add(nobody::close);
            nobody.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            // Passing a descriptor over a Unix socket gives the receiver a reference to the same open file.
            Path path = Files.createTempFile("epoll-conformance", ".sock");
            opened.add(() -> Files.deleteIfExists(path));
            Files.delete(path);
            var controlAddress = new DomainSocketAddress(path.toString());
            io.netty.channel.unix.Socket controlListen = io.netty.channel.unix.Socket.newSocketDomain();
            opened.add(controlListen::close);
            controlSend = io.netty.channel.unix.Socket.newSocketDomain();
            opened.add(controlSend::close);
            controlListen.bind(controlAddress);
            controlListen.listen(1);
            controlSend.connect(controlAddress);
            controlReceive = new io.netty.channel.unix.Socket(controlListen.accept(new byte[64]));
            opened.add(controlReceive::close);
            ready = true;
        } finally {
            if (!ready) {
                opened.forEach(EpollKernelScript::closeQuietly);
            }
        }
        return new Peers() {
            @Override
            public InetSocketAddress address() {
                return (InetSocketAddress) listener.getLocalSocketAddress();
            }

            @Override
            public void connected(String handle, EpollKernel.Sock sock) throws IOException {
                Socket peer = listener.accept();
                peer.setTcpNoDelay(true);
                accepted.put(handle, peer);
            }

            @Override
            public void send(String handle, int count) throws IOException {
                accepted.get(handle).getOutputStream().write(new byte[count]);
                accepted.get(handle).getOutputStream().flush();
            }

            @Override
            public void close(String handle) throws IOException {
                accepted.get(handle).close();
            }

            @Override
            public void reset(String handle) throws IOException {
                accepted.get(handle).setSoLinger(true, 0);
                accepted.get(handle).close();
            }

            @Override
            public void drain(String handle) throws IOException {
                Socket peer = accepted.get(handle);
                peer.setSoTimeout(50);
                byte[] buffer = new byte[1 << 16];
                try {
                    while (peer.getInputStream().read(buffer) > 0) {
                        // Discard the payload so the client can write again.
                    }
                } catch (SocketTimeoutException done) {
                    // The sender stays open. A quiet interval ends the drain.
                }
            }

            @Override
            public InetSocketAddress refusedAddress() {
                return nobody.localAddress();
            }

            @Override
            public void refused(String handle, EpollKernel.Sock sock) {}

            @Override
            public void hold(String handle, EpollKernel.Sock sock) throws IOException {
                if (controlSend.sendFd(sock.intValue()) <= 0) {
                    throw new IOException("could not pass the descriptor");
                }
                int alias = controlReceive.recvFd();
                if (alias <= 0) {
                    throw new IOException("could not receive the descriptor");
                }
                aliases.put(handle, alias);
            }

            @Override
            public void unhold(String handle) throws IOException {
                new FileDescriptor(aliases.remove(handle)).close();
            }

            @Override
            public void settle() {
                try {
                    Thread.sleep(3);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void close() {
                for (Socket peer : accepted.values()) {
                    closeQuietly(peer::close);
                }
                for (int alias : aliases.values()) {
                    closeQuietly(() -> new FileDescriptor(alias).close());
                }
                opened.forEach(EpollKernelScript::closeQuietly);
            }
        };
    }
}
