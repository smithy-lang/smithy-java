/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.acmeshaped;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import software.amazon.smithy.java.metrics.MetricUnit;
import software.amazon.smithy.java.metrics.MetricsGroup;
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
 * closing the adapter ends nothing. An adapter from {@link #factory} <em>owns</em> its writer and closes it when
 * the adapter is closed.
 *
 * <p>A contributor made with {@code newMetrics()} or {@code newMetrics(group)} is a child of the writer
 * ({@link MetricsWriter#newChild()}, {@link MetricsWriter#newChild(software.amazon.smithy.java.metrics.MetricsGroup)}),
 * and closing the contributor closes that child. So the contributors are closed in any order, as Acme allows,
 * and the unit of work is reported when the last of them has closed, as an Acme record is: a contributor that is
 * left open holds a request's record until the record's grace period is over.
 *
 * <p>Each contributor has an end of its own, and adding to one or making a contributor from it after it has
 * been closed is refused with {@code IllegalStateException}, as Acme's {@code DefaultMetrics} refuses it.
 *
 * <h2>Threads and nesting</h2>
 * The contributors to one record share a state whose monitor is held for every write, so the writer and its
 * children are written to by one thread at a time, whatever the writer is: an owning adapter's is an ordinary
 * object with nothing in front of it. While one of them is inside a call, a call that arrives on the same
 * thread, from the writer or from something it called, is refused with {@code IllegalStateException} and does
 * not enter the writer; and a contributor that is closed then has its writer closed when the call under way has
 * returned. A writer is closed without the monitor, after the last call on it.
 *
 * <h2>What has no counterpart</h2>
 * A date other than the start and the end becomes a property with ISO-8601 text. A level's value is multiplied
 * by its repeats, since a {@link MetricsWriter} takes the sum. Refused: a unit that is not one of
 * {@link MetricUnit}, a time or a date that is not a finite number in range, {@code addMetric} and
 * {@code addRatio} (there are no dimensions). {@code discard()} is not supported and says so by returning
 * false. {@code getMetricsFactory()} returns the factory the adapter was given, if any.
 */
public final class WriterBackedAcmeMetrics extends AcmeMetrics {

    /**
     * What the contributors to one record share. Its monitor guards everything in it and each contributor's
     * end, and is held while a writer is written to.
     */
    private static final class Shared {
        final boolean owned;
        final AcmeMetricsFactory factory;
        /** A writer is inside a call. Seen true only by the thread that is inside it. */
        boolean busy;
        /** The writers of contributors that were closed while one was busy: the call under way closes them. */
        List<MetricsWriter> owed;

        Shared(boolean owned, AcmeMetricsFactory factory) {
            this.owned = owned;
            this.factory = factory;
        }
    }

    /** A call on the writer, made with the shared monitor held and the contributor known to be open. */
    private interface Call {
        void on(MetricsWriter writer);
    }

    private final Shared shared;
    /** What this contributor writes to: the adapter's writer, or a child of it. */
    private final MetricsWriter writer;
    /** Whether closing this contributor closes {@link #writer}: a child always, the adapter's writer if owned. */
    private final boolean closes;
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
        this(new Shared(false, factory), Objects.requireNonNull(writer, "writer"), false);
    }

    private WriterBackedAcmeMetrics(Shared shared, MetricsWriter writer, boolean closes) {
        this.shared = shared;
        this.writer = writer;
        this.closes = closes;
    }

    /**
     * A factory in Acme's sense: each record it starts is a unit of work of its own, opened with
     * {@code opener} and closed when the adapter is; the unit of work is reported when the last contributor to
     * it has closed.
     *
     * @param opener opens a writer that the adapter is to close, such as {@code () -> MetricsRecord.open(sink)}
     */
    public static AcmeMetricsFactory factory(Supplier<? extends MetricsWriter> opener) {
        Objects.requireNonNull(opener, "opener");
        return new AcmeMetricsFactory() {
            @Override
            public AcmeMetrics newMetrics() {
                return new WriterBackedAcmeMetrics(new Shared(true, this), opener.get(), true);
            }
        };
    }

    /** With the shared monitor held. */
    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Metrics instances may not be used once closed");
        }
    }

    /** Passes one call on to this contributor's writer, alone and only while the contributor is open. */
    private void write(Call call) {
        List<MetricsWriter> owed = null;
        Throwable failure = null;
        try {
            synchronized (shared) {
                requireOpen();
                requireNotBusy();
                shared.busy = true;
                try {
                    call.on(writer);
                } finally {
                    shared.busy = false;
                    owed = shared.owed;
                    shared.owed = null;
                }
            }
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            // Out of the monitor, and whether or not the call threw: a close that came during the call is owed.
            if (owed != null) {
                closeOwed(owed, failure);
            }
        }
    }

    /**
     * Closes every writer that is owed a close, whatever the others do.
     *
     * @param failure what the call threw, or null. It is what the caller is told; what a close throws goes with
     *        it. If the call threw nothing, the first close that fails is thrown from here and the later ones go
     *        with that.
     */
    private static void closeOwed(List<MetricsWriter> owed, Throwable failure) {
        RuntimeException first = null;
        Error firstError = null;
        for (MetricsWriter ended : owed) {
            try {
                ended.close();
            } catch (Throwable t) {
                Throwable told = failure != null ? failure : first != null ? first : firstError;
                if (told == null) {
                    if (t instanceof RuntimeException e) {
                        first = e;
                    } else if (t instanceof Error e) {
                        firstError = e;
                    } else {
                        first = new IllegalStateException(t);
                    }
                } else if (told != t) {
                    // The very same exception cannot be added to itself.
                    told.addSuppressed(t);
                }
            }
        }
        if (failure == null) {
            if (first != null) {
                throw first;
            }
            if (firstError != null) {
                throw firstError;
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
        // In Acme this is another contributor to the same record, with a close of its own: a child.
        MetricsGroup ours = group.toMetricsGroup();
        MetricsWriter[] child = new MetricsWriter[1];
        try {
            write(writer -> child[0] = ours.isDefault() ? writer.newChild() : writer.newChild(ours));
            return new WriterBackedAcmeMetrics(shared, child[0], true);
        } catch (Throwable t) {
            // The child may exist all the same: the writer made it, and then a close that was owed to the
            // call failed. Nobody else knows of it, so it is closed here.
            if (child[0] != null) {
                try {
                    child[0].close();
                } catch (Throwable failure) {
                    if (failure != t) {
                        t.addSuppressed(failure);
                    }
                }
            }
            throw t;
        }
    }

    @Override
    public void close() {
        synchronized (shared) {
            if (closed) {
                return;
            }
            // Nothing more is passed on to this contributor's writer.
            closed = true;
            if (!closes) {
                return;
            }
            if (shared.busy) {
                // This thread is inside a writer. The call it is in closes this one on its way out.
                if (shared.owed == null) {
                    shared.owed = new ArrayList<>();
                }
                shared.owed.add(writer);
                return;
            }
        }
        writer.close();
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
        write(writer -> writer.addLevel(name, value * repeat, ours, repeat));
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
