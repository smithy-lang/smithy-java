/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics;

/**
 * Opens units of work whose metrics go somewhere other than a {@link MetricsRecord}: the way to make a server
 * write each request's metrics straight into another metrics library, with nothing kept in between.
 *
 * <pre>{@code
 * Server.builder()
 *         .addService(service)
 *         .metricsFactory(() -> new LibraryWriter(library.newUnitOfWork()))
 *         .build();
 * }</pre>
 *
 * <p>What {@link #open} returns is an ordinary {@link MetricsWriter}: its {@code close()} ends the unit of work.
 * The caller of the factory, a server for each request, owns it from the moment it is returned, and promises:
 * <ul>
 * <li>to call {@code close()} on it exactly once, whatever happens to the request, and to call nothing on it
 *     afterwards;
 * <li>never to make two calls on it at the same time, from whatever threads the application writes;
 * <li>to treat each child it returns from {@code newChild()} in the same way: one caller at a time, one
 *     {@code close()}. A child that the application has not closed when the request has ended and the server's
 *     grace period is over (or at once, if there is no grace period or no deadline can be set) is closed by the
 *     server, which first tries to write the property
 *     {@code Incomplete} with the value {@code "true"} to the request's unit. This reaches the children made through the writer, not what the application makes on an object it
 *     got from {@code unwrap};
 * <li>not to call {@code newUnitOfWork()} on it: for a unit of work of its own the server calls this factory;
 * <li>to keep whatever it throws away from the request.
 * </ul>
 * So a writer made here needs no lock and no memory of having been closed. What stays with the implementation:
 * different units, such as two requests or a unit and its child, are used at the same time, so what they share
 * must be safe for that; and a write must return promptly, because it is made on the path of a request.
 *
 * <p>The factory itself is shared by every request and is called from many threads at once.
 */
@FunctionalInterface
public interface MetricsWriterFactory {

    /**
     * Opens a unit of work: a new writer each time, never one that another unit of work has. A server calls
     * this once for each request, on the thread that runs the request, before it does anything else for it; and
     * once more whenever the application asks for a unit of work of its own
     * ({@link MetricsWriter#newUnitOfWork()}), on the thread that asks, during a request or after it.
     *
     * <p>Once this has returned, the writer is the caller's to close, even one that records nothing. To leave
     * a unit of work out, return {@link MetricsWriter#disabled()}, or a writer whose
     * {@link MetricsWriter#isEnabled()} is false. If this throws, nothing was handed over: release here what
     * was acquired.
     */
    MetricsWriter open();
}
