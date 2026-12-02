/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.acmeshaped;

import java.time.Instant;
import java.util.Objects;
import java.util.function.Supplier;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsWriter;

/**
 * A {@link AcmeMetrics} over any {@link MetricsWriter}: what a service that is not backed by Acme gives a
 * library that takes Acme's type.
 *
 * <pre>{@code
 * AcmeMetrics acme = context.metrics().unwrap(AcmeMetrics.class);      // a Acme-backed service has the real one
 * if (acme == null) {
 *     acme = new WriterBackedAcmeMetrics(context.metrics());
 * }
 * library.call(input, acme);
 * }</pre>
 *
 * <h2>Whose the writer is</h2>
 * An adapter made with a constructor <em>borrows</em> its writer, which somebody else ends, such as a request's:
 * closing the adapter, or a contributor made from it with {@code newMetrics()}, ends nothing. A contributor that
 * is still open when the request ends writes to a unit of work that has ended, and those writes are dropped.
 *
 * <p>An adapter from {@link #factory} <em>owns</em> its writer. It and the contributors made from it are closed
 * in any order, as Acme allows, and the writer is closed when the last of them has closed.
 *
 * <p>Either way each contributor has an end of its own, and adding to one or making a contributor from it after
 * it has been closed is refused with {@code IllegalStateException}, as Acme's {@code DefaultMetrics} refuses
 * it.
 *
 * <h2>Threads and nesting</h2>
 * The contributors to one record share a state whose monitor is held for every step, so the writer is called by
 * one thread at a time and never after the last contributor has closed, whatever the writer is: an owning
 * adapter's is an ordinary object with nothing in front of it. While the writer is inside a call, a call that
 * arrives on the same thread, from the writer or from something it called, is refused with
 * {@code IllegalStateException} and does not enter the writer; and if the last contributor is closed then, the
 * writer is closed when the call under way has returned.
 *
 * <h2>What has no counterpart</h2>
 * A date other than the start and the end becomes a property with ISO-8601 text. Refused: a group other than the
 * default, a unit that is not one of {@link MetricUnit}, a time or a date that is not a finite number in range,
 * {@code addMetric} and {@code addRatio} (there are no dimensions). {@code discard()} is not supported and says
 * so by returning false. {@code getMetricsFactory()} returns the factory the adapter was given, if any.
 */
public final class WriterBackedAcmeMetrics extends AcmeMetrics {

    /**
     * What the contributors to one record share. Its monitor guards everything in it and each contributor's
     * end, and is held while the writer is called.
     */
    private static final class Shared {
        final MetricsWriter writer;
        final boolean owned;
        final AcmeMetricsFactory factory;
        /** How many contributors are open. */
        int open;
        /** The writer is inside a call. Seen true only by the thread that is inside it. */
        boolean busy;
        /** The last contributor was closed while the writer was busy: the call under way closes the writer. */
        boolean closePending;

        Shared(MetricsWriter writer, boolean owned, AcmeMetricsFactory factory) {
            this.writer = writer;
            this.owned = owned;
            this.factory = factory;
        }
    }

    /** A call on the writer, made with the shared monitor held and the contributor known to be open. */
    private interface Call {
        void on(MetricsWriter writer);
    }

    private final Shared shared;
    private volatile boolean closed;

    /** An adapter over a writer that is somebody else's to end, such as a request's. */
    public WriterBackedAcmeMetrics(MetricsWriter writer) {
        this(writer, null);
    }

    /**
     * An adapter over a writer that is somebody else's to end.
     *
     * @param factory what {@link #getMetricsFactory()} returns: the application's way to start unrelated
     *        records, such as one from {@link #factory}; or null
     */
    public WriterBackedAcmeMetrics(MetricsWriter writer, AcmeMetricsFactory factory) {
        this(new Shared(Objects.requireNonNull(writer, "writer"), false, factory));
    }

    private WriterBackedAcmeMetrics(Shared shared) {
        this.shared = shared;
        synchronized (shared) {
            shared.open++;
        }
    }

    /**
     * A factory in Acme's sense: each record it starts is a unit of work of its own, opened with
     * {@code opener} and closed when the last contributor to it has closed.
     *
     * @param opener opens a writer that the adapter is to close, such as {@code () -> MetricsRecord.open(sink)}
     */
    public static AcmeMetricsFactory factory(Supplier<? extends MetricsWriter> opener) {
        Objects.requireNonNull(opener, "opener");
        return new AcmeMetricsFactory() {
            @Override
            public AcmeMetrics newMetrics() {
                return new WriterBackedAcmeMetrics(new Shared(opener.get(), true, this));
            }
        };
    }

    /** With the shared monitor held. */
    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Metrics instances may not be used once closed");
        }
    }

    /** Passes one call on to the writer, alone and only while this contributor is open. */
    private void write(Call call) {
        boolean close = false;
        Throwable failure = null;
        try {
            synchronized (shared) {
                requireOpen();
                requireNotBusy();
                shared.busy = true;
                try {
                    call.on(shared.writer);
                } finally {
                    shared.busy = false;
                    close = shared.closePending;
                    shared.closePending = false;
                }
            }
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            // Out of the monitor, and whether or not the call threw: a close that came during the call is owed.
            if (close) {
                try {
                    shared.writer.close();
                } catch (Throwable t) {
                    if (failure == null) {
                        throw t;
                    }
                    // What the call threw is what the caller is told; the close's failure goes with it, unless
                    // it is the very same exception, which cannot be added to itself.
                    if (failure != t) {
                        failure.addSuppressed(t);
                    }
                }
            }
        }
    }

    /** With the shared monitor held. */
    private void requireNotBusy() {
        if (shared.busy) {
            throw new IllegalStateException("The writer of this Metrics is being called and cannot be called "
                    + "again from inside that call");
        }
    }

    @Override
    public AcmeMetricsFactory getMetricsFactory() {
        if (shared.factory == null) {
            throw new UnsupportedOperationException("This Metrics was not given a MetricsFactory");
        }
        return shared.factory;
    }

    @Override
    public AcmeMetrics newMetrics(AcmeGroup group) {
        if (!AcmeGroup.DEFAULT_GROUP.equals(group)) {
            throw new UnsupportedOperationException("Metric groups are not supported: " + group.name());
        }
        synchronized (shared) {
            requireOpen();
            // In Acme this is another contributor to the same record, with a close of its own.
            return new WriterBackedAcmeMetrics(shared);
        }
    }

    @Override
    public void close() {
        synchronized (shared) {
            if (closed) {
                return;
            }
            closed = true;
            if (--shared.open != 0 || !shared.owned) {
                return;
            }
            // The last one: nothing more can be passed on to the writer.
            if (shared.busy) {
                // This thread is inside the writer. The call it is in closes the writer on its way out.
                shared.closePending = true;
                return;
            }
        }
        shared.writer.close();
    }

    @Override
    public void addProperty(String name, CharSequence value) {
        // The value's own code must not run with the monitor held, and this thread holds it if it is inside
        // the writer: such a call would be refused in any case, so it is refused before the value is asked.
        if (Thread.holdsLock(shared)) {
            synchronized (shared) {
                requireOpen();
                requireNotBusy();
            }
        }
        // Otherwise the value's code runs here, before the monitor is taken; the contributor is checked after.
        String text = value == null ? null : value.toString();
        write(writer -> writer.addProperty(name, text));
    }

    @Override
    public void addDate(String name, double value) {
        if (name.equals("StartTime") || name.equals("EndTime")) {
            // The unit of work has its own.
            synchronized (shared) {
                requireOpen();
            }
            return;
        }
        if (!(Math.abs(value) <= MAX_EPOCH_MILLIS)) {
            throw new IllegalArgumentException("Not a date: " + value);
        }
        String text = Instant.ofEpochMilli(Math.round(value)).toString();
        write(writer -> writer.addProperty(name, text));
    }

    /** The year 9999 and its mirror image: well inside what {@link Instant} holds and prints with four digits. */
    private static final double MAX_EPOCH_MILLIS = 253_402_300_799_999d;

    @Override
    public void addCount(String name, double value, AcmeUnit unit, int repeat) {
        MetricUnit ours = unit(unit);
        write(writer -> writer.addCount(name, value, ours, repeat));
    }

    @Override
    public void addLevel(String name, double value, AcmeUnit unit, int repeat) {
        MetricUnit ours = unit(unit);
        write(writer -> writer.addLevel(name, value, ours, repeat));
    }

    @Override
    public void addTime(String name, double value, AcmeUnit unit, int repeat) {
        if (unit.nanos() == 0) {
            throw new IllegalArgumentException("Not a unit of time: " + unit);
        }
        double nanos = value * unit.nanos();
        // Math.round would turn a value that does not fit into Long.MAX_VALUE, and NaN into 0.
        if (!(Math.abs(nanos) < 0x1p63)) {
            throw new IllegalArgumentException("Not a time that can be recorded: " + value + " " + unit);
        }
        long rounded = Math.round(nanos);
        write(writer -> writer.addTimeNanos(name, rounded, repeat));
    }

    @Override
    public void addMetric(String name, double value, int repeat, AcmeUnit unit, AcmeDimension... dimensions) {
        throw new UnsupportedOperationException("Metrics with dimensions are not supported: " + name);
    }

    @Override
    public void addRatio(String name, double ratio, int count, AcmeDimension... dimensions) {
        throw new UnsupportedOperationException("Ratios are not supported: " + name);
    }

    private static MetricUnit unit(AcmeUnit unit) {
        if (unit == AcmeUnit.ONE) {
            return MetricUnit.ONE;
        } else if (unit == AcmeUnit.PERCENT) {
            return MetricUnit.PERCENT;
        } else if (unit == AcmeUnit.BYTE) {
            return MetricUnit.BYTES;
        } else if (unit == AcmeUnit.KILOBYTE) {
            return MetricUnit.KILOBYTES;
        } else if (unit == AcmeUnit.MEGABYTE) {
            return MetricUnit.MEGABYTES;
        } else if (unit == AcmeUnit.GIGABYTE) {
            return MetricUnit.GIGABYTES;
        } else if (unit == AcmeUnit.NANOSECOND) {
            return MetricUnit.NANOSECONDS;
        } else if (unit == AcmeUnit.MICROSECOND) {
            return MetricUnit.MICROSECONDS;
        } else if (unit == AcmeUnit.MILLISECOND) {
            return MetricUnit.MILLISECONDS;
        } else if (unit == AcmeUnit.SECOND) {
            return MetricUnit.SECONDS;
        }
        throw new IllegalArgumentException("No such unit here: " + unit);
    }
}
