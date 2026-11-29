/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.epoll;

import io.netty.channel.epoll.EpollAccess;
import io.netty.channel.epoll.EpollEventArray;
import io.netty.channel.unix.FileDescriptor;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import software.amazon.smithy.java.logging.InternalLogger;

final class EpollReactor implements AutoCloseable {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(EpollReactor.class);

    /** EPOLLHUP is a fixed Linux constant not exported by Netty's Native; peer hangup. */
    static final int EPOLLHUP = 0x010;

    private final FileDescriptor epollFd;
    private final FileDescriptor eventFd;
    private final int epfd;
    private final int evfd;
    private final EpollEventArray events;
    private final AtomicReferenceArray<EpollChannel> channels;
    private final Thread poller;
    private volatile boolean running = true;
    private volatile boolean started;
    private final ReentrantReadWriteLock lifecycle =
            new ReentrantReadWriteLock();
    // Guarded by lifecycle: true once the descriptors and the event array have been given back.
    private boolean released;

    EpollReactor(String name, int maxFds, int eventArrayLen) throws IOException {
        this.channels = new AtomicReferenceArray<>(maxFds);
        this.epollFd = EpollAccess.newEpollCreate();
        FileDescriptor event = null;
        EpollEventArray array = null;
        Thread thread = null;
        boolean ok = false;
        try {
            event = EpollAccess.newEventFd();
            array = EpollAccess.newEventArray(eventArrayLen);
            // Register the wakeup eventfd (level-triggered EPOLLIN) so shutdown can unblock the poller.
            EpollAccess.epollCtlAdd(epollFd.intValue(), event.intValue(), EpollAccess.EPOLLIN);
            // Created inside the rollback: if the thread cannot be constructed, nothing above is leaked.
            thread = new Thread(this::pollLoop, name + "-poller");
            thread.setDaemon(true);
            ok = true;
        } finally {
            if (!ok) {
                // Nothing acquired so far outlives a failed construction.
                if (array != null) {
                    EpollAccess.free(array);
                }
                if (event != null) {
                    try {
                        event.close();
                    } catch (IOException ignore) {
                        // best effort
                    }
                }
                try {
                    epollFd.close();
                } catch (IOException ignore) {
                    // best effort
                }
            }
        }
        this.eventFd = event;
        this.events = array;
        this.epfd = epollFd.intValue();
        this.evfd = eventFd.intValue();
        this.poller = thread;
    }

    void start() {
        // Marked first: once the thread may be running, only it releases the native resources. If it cannot be
        // started at all, they are released here.
        started = true;
        try {
            poller.start();
        } catch (Throwable t) {
            started = false;
            running = false;
            releaseNative();
            throw t;
        }
    }

    int epfd() {
        return epfd;
    }

    /**
     * Register a freshly-created fd's channel. The slot is published BEFORE {@code epoll_ctl ADD} so
     * the poller can never see an event for an fd it cannot map.
     */
    void register(int fd, EpollChannel ch, int flags) throws IOException {
        if (fd >= channels.length()) {
            throw new IOException("fd " + fd + " exceeds map capacity " + channels.length());
        }
        lifecycle.readLock().lock();
        try {
            if (released) {
                throw new IOException("epoll runtime is closed");
            }
            channels.set(fd, ch);
            EpollAccess.epollCtlAdd(epfd, fd, flags);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    /** Change interest flags for an already-registered fd (e.g. arm/disarm EPOLLOUT). */
    void ctlMod(int fd, int flags) throws IOException {
        lifecycle.readLock().lock();
        try {
            if (released) {
                throw new IOException("epoll runtime is closed");
            }
            EpollAccess.epollCtlMod(epfd, fd, flags);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    /** Remove an fd from epoll and clear its slot. Safe to call once per fd before close(). */
    void deregister(int fd) {
        lifecycle.readLock().lock();
        try {
            if (!released) {
                try {
                    EpollAccess.epollCtlDel(epfd, fd);
                } catch (IOException ignore) {
                    // fd may already be gone (e.g. closed); DEL on a closed fd is harmless here.
                }
            }
        } finally {
            lifecycle.readLock().unlock();
        }
        if (fd < channels.length()) {
            channels.set(fd, null);
        }
    }

    private void pollLoop() {
        try {
            while (running) {
                int n = EpollAccess.epollWait(epollFd, events, -1); // block until ready or wakeup
                for (int i = 0; i < n; i++) {
                    int fd = EpollAccess.fd(events, i);
                    int ev = EpollAccess.events(events, i);
                    if (fd == evfd) {
                        EpollAccess.eventFdRead(evfd); // drain the wakeup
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
            // Only the poller touches the event array and waits on these descriptors, so only it releases them.
            running = false;
            releaseNative();
        }
    }

    /** Wake the poller (used to unblock epoll_wait during shutdown). A no-op once the poller has exited. */
    void wakeup() {
        lifecycle.readLock().lock();
        try {
            if (!released) {
                EpollAccess.eventFdWrite(evfd, 1L);
            }
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    /**
     * Stop the poller and wait until it has exited and released its descriptors and native event array.
     *
     * <p>The descriptors are released by the poller itself, under the write side of the lifecycle lock; every
     * operation that names them by number (the wakeup here, and the epoll_ctl calls) runs under the read side and
     * checks that they are still held. So nothing can act on a descriptor number after it has been given back to
     * the kernel, whatever the interleaving of the closing thread and the poller. Every caller, not only the
     * first, returns after teardown is complete. Safe if the caller is interrupted; idempotent.
     */
    @Override
    public void close() {
        running = false;
        if (!started) {
            // The poller thread never ran, so nothing else will release these.
            releaseNative();
            return;
        }
        wakeup();
        boolean interrupted = false;
        while (poller.isAlive()) {
            try {
                poller.join();
            } catch (InterruptedException e) {
                // Keep waiting: the poller owns the descriptors and native memory until it has exited.
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void releaseNative() {
        lifecycle.writeLock().lock();
        try {
            if (released) {
                return;
            }
            released = true;
            try {
                epollFd.close();
            } catch (IOException ignore) {
                // best effort
            }
            try {
                eventFd.close();
            } catch (IOException ignore) {
                // best effort
            }
            EpollAccess.free(events);
        } finally {
            lifecycle.writeLock().unlock();
        }
    }

}
