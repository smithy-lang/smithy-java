/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client.connection;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceArray;
import software.amazon.smithy.java.logging.InternalLogger;

final class EpollReactor implements AutoCloseable {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(EpollReactor.class);

    private final EpollKernel kernel;
    private final EpollKernel.Poller epoll;
    private final EpollKernel.Descriptor eventFd;
    private final int evfd;
    private final AtomicReferenceArray<EpollChannel> channels;
    private final Thread poller;
    private volatile boolean running = true;
    private final AtomicBoolean released = new AtomicBoolean();

    EpollReactor(EpollKernel kernel, String name, int maxFds, int eventArrayLen) throws IOException {
        this.kernel = kernel;
        EpollKernel.Poller ep = null;
        EpollKernel.Descriptor ev = null;
        boolean built = false;
        try {
            ep = kernel.newPoller(eventArrayLen);
            ev = kernel.newEventFd();
            this.channels = new AtomicReferenceArray<>(maxFds);
            // Shutdown signals the eventfd to wake the poller.
            ep.add(ev.intValue(), EpollKernel.EPOLLIN);
            this.poller = new Thread(this::pollLoop, name + "-poller");
            this.poller.setDaemon(true);
            built = true;
        } finally {
            if (!built) {
                if (ep != null) {
                    ep.close();
                }
                closeQuietly(ev);
            }
        }
        this.epoll = ep;
        this.eventFd = ev;
        this.evfd = ev.intValue();
    }

    private static void closeQuietly(EpollKernel.Descriptor fd) {
        if (fd != null) {
            try {
                fd.close();
            } catch (IOException ignore) {
                // Preserve the construction failure if cleanup also fails.
            }
        }
    }

    void start() {
        poller.start();
    }

    /**
     * Register an fd's channel. The slot is published BEFORE {@code epoll_ctl ADD} so
     * the poller can never see an event for an fd it cannot map.
     */
    void register(int fd, EpollChannel ch, int flags) throws IOException {
        checkRegistrable(fd);
        channels.set(fd, ch);
        boolean added = false;
        try {
            epoll.add(fd, flags);
            added = true;
        } finally {
            if (!added) {
                // Registration is lazy now, so a caller whose add failed does not consider itself registered
                // and will not deregister. Do not leave its channel published. compareAndSet, so a newer
                // channel that already reused this fd number keeps its slot.
                channels.compareAndSet(fd, ch, null);
            }
        }
    }

    /** Fail if {@code fd} is outside the range this reactor can map to a channel. */
    void checkRegistrable(int fd) throws IOException {
        if (fd >= channels.length()) {
            throw new IOException("fd " + fd + " exceeds map capacity " + channels.length());
        }
    }

    /** The channel currently mapped to {@code fd}, or null; exposed for tests. */
    EpollChannel channelAt(int fd) {
        return fd < channels.length() ? channels.get(fd) : null;
    }

    /** Change interest flags for an already-registered fd (e.g. arm/disarm EPOLLOUT). */
    void ctlMod(int fd, int flags) throws IOException {
        epoll.modify(fd, flags);
    }

    /** Remove an fd from epoll and clear its slot. Safe to call once per fd before close(). */
    void deregister(int fd) {
        try {
            epoll.remove(fd);
        } catch (IOException ignore) {
            // fd may already be gone (e.g. closed); DEL on a closed fd is harmless here.
        }
        if (fd < channels.length()) {
            channels.set(fd, null);
        }
    }

    private void pollLoop() {
        try {
            while (running) {
                int n = epoll.await(-1);
                for (int i = 0; i < n; i++) {
                    int fd = epoll.fd(i);
                    int ev = epoll.events(i);
                    if (fd == evfd) {
                        kernel.eventFdRead(evfd);
                        continue;
                    }
                    EpollChannel ch = channels.get(fd);
                    if (ch == null) {
                        continue;
                    }
                    try {
                        ch.onReady(ev);
                    } catch (Throwable t) {
                        LOGGER.error("epoll onReady failed for fd " + fd, t);
                    }
                }
            }
        } catch (Throwable t) {
            if (running) {
                LOGGER.error("epoll poller died", t);
            }
        } finally {
            if (!running) {
                release(); // close() could not wait for this thread, or lost the race to release
            }
        }
    }

    /** Close the epoll set, which frees the event buffer, and the eventfd. Runs once. */
    private void release() {
        if (released.compareAndSet(false, true)) {
            epoll.close();
            closeQuietly(eventFd);
        }
    }

    /** Wake the poller (used to unblock epoll_wait during shutdown). */
    void wakeup() {
        kernel.eventFdWrite(evfd, 1L);
    }

    @Override
    public void close() {
        running = false;
        wakeup();
        try {
            poller.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // The poller reads the event buffer of the set between its waits. While it runs, only the poller
        // can tell when the buffer is out of use, so it releases the set itself when its loop ends.
        if (!poller.isAlive()) {
            release();
        }
    }
}
