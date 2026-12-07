## metrics

Unit-of-work metrics. A unit of work is one operation, for example one request. All the code that takes part in
the operation writes to the same unit: counts, times, levels and properties.

Code writes through a `MetricsWriter`. This module supplies one implementation, `MetricsRecord`. A
`MetricsRecord` keeps the entries and goes to a `MetricsSink` when you close it. A different implementation can
send each entry directly to a different metrics library.

The API uses only JDK classes. The server uses this module for the metrics of each request. See
[Metrics](../server/README.md#metrics) in the server documentation. You can also use the module without the
server.

```kotlin
dependencies {
    implementation("software.amazon.smithy.java:metrics:<version>")
}
```

### Write metrics

Code that takes part in the work gets a `MetricsWriter`. On a server, `RequestContext.metrics()` returns it.

```java
static final CountKey ITEMS = CountKey.of("ItemsOrdered");
static final CountKey PAYLOAD = CountKey.of("PayloadSize", MetricUnit.BYTES);
static final TimeKey INVENTORY = TimeKey.of("InventoryTime");
static final LevelKey QUEUE = LevelKey.of("QueueDepth");
static final PropertyKey TIER = PropertyKey.of("CustomerTier");

void order(MetricsWriter metrics, Order order) {
    metrics.addCount(ITEMS, order.items().size());
    metrics.addCount(PAYLOAD, order.sizeInBytes());
    metrics.addLevel(QUEUE, queue.size());
    metrics.addProperty(TIER, order.customer().tier());
    try (MetricsTimer timer = metrics.startTimer(INVENTORY)) {
        inventory.reserve(order.items());
    }
}
```

The kind and the name identify an entry. Two entries of different kinds can have the same name. There are four
kinds:

| Kind | Use | A second write to the same entry |
|---|---|---|
| Count | A number of occurrences or an amount, for example items or bytes | Adds to the sum |
| Time | A duration. The record keeps it in nanoseconds | Adds to the total |
| Level | A sample of a value that goes up and down, for example a queue depth | Adds to the sum |
| Property | Text that identifies the work, for example an operation name | Replaces the value |

A count, a time and a level also keep the number of samples. Thus a reader can calculate a mean from the sum
and the samples. A property with a `null` value has no effect. It does not remove a value that is there.

`MetricsRecord` uses these rules. A writer for a different library sends each write to that library. That
library then decides the effect of a second write.

A time has three forms:

```java
metrics.addTime(INVENTORY, Duration.ofMillis(12));
metrics.addTimeNanos(INVENTORY, System.nanoTime() - start);
try (MetricsTimer timer = metrics.startTimer(INVENTORY)) {
    // The timer adds the time when the block ends.
}
```

Use each `MetricsTimer` from one thread only.

### Keys and names

A key is the name of a metric as a constant. The key also sets the kind and the unit of the metric. You can
write each entry with a key or with a name:

```java
metrics.addCount(ITEMS, 3);
metrics.addCount("ItemsOrdered", 3);    // the same entry
```

Use a key when you know the name at compile time:

- You write the name in one place.
- `CountKey.of` and `LevelKey.of` throw an exception if a key of the same kind and name has a different unit.
  With static fields, this occurs when the class initializes. A write with a name finds such an error only
  when the write runs.
- A record usually finds the entry of a key without a comparison of strings.

Create each key one time. Keep it in a static field. Keys stay in memory until the JVM stops. Do not create
keys from a set of names that has no limit, for example one key for each customer. For such metrics, use the
methods that take a `String` name.

### Open a record and read it

A `MetricsRecord` goes to its `MetricsSink` when you close it.

```java
MetricsSink sink = record -> {
    System.out.println(record.property(TIER)
            + " items=" + record.count(ITEMS)
            + " inventory=" + record.timeNanos(INVENTORY) / 1_000 + "us"
            + " total=" + record.duration().toMillis() + "ms");
};

try (MetricsRecord record = MetricsRecord.open(sink)) {
    order(record, order);
}   // close() sends the record to the sink
```

A sink reads one entry at a time, as in the example, or all of them:

```java
MetricsSink sink = record -> record.forEach(new MetricsVisitor() {
    @Override
    public void count(String name, double sum, int samples, MetricUnit unit) {
        publish(name, sum / samples, unit);
    }

    @Override
    public void time(String name, long totalNanos, int samples) {
        publish(name, (double) totalNanos / samples, MetricUnit.NANOSECONDS);
    }

    @Override
    public void level(String name, double sum, int samples, MetricUnit unit) {
        publish(name, sum / samples, unit);
    }

    @Override
    public void property(String name, String value) {
        tag(name, value);
    }
});
```

`record.metrics()` returns the same entries as a list of `Metric` values. `Metric` is a sealed interface with
the records `Count`, `Time`, `Level` and `Property`. Thus a `switch` can cover all kinds. `forEach` does not
create an object for each entry. `metrics()` creates one for each entry.

For an entry that is not in the record, `count` and `timeNanos` return zero. `time`, `property` and `find`
return `null`. Use `find` to see if an entry is in the record. Also use `find` to read a level:

```java
Metric.Count items = record.find(ITEMS);
if (items != null) {
    double mean = items.sum() / items.samples();
}
Metric.Level depth = record.find(QUEUE);
```

The sink runs one time for each record, on the thread that closed the record. The record does not change after
that, so the sink can keep it or give it to a different thread. Many records can use one sink. Make the sink
safe for calls from many threads at the same time.

A `MetricsWriter` has no methods that read. Code that has only a writer uses `unwrap` to get the record, and
can then read the record before it closes:

```java
MetricsRecord record = metrics.unwrap(MetricsRecord.class);
if (record != null) {
    double itemsSoFar = record.count(ITEMS);
}
```

`unwrap` returns `null` if the writer is not a record and has no record.

### A part of the work that ends at a different time

`newChild()` creates a unit of work of its own. Use it for a part that you report separately, or for a part
that continues after the parent closes. Close each child that you create.

```java
try (MetricsWriter call = metrics.newChild()) {
    call.addProperty("Dependency", "Payments");
    try (MetricsTimer timer = call.startTimer("CallTime")) {
        payments.charge(order);
    }
}
```

The child of a `MetricsRecord` is a record with the same sink. It starts empty. Its entries do not add to the
entries of the parent. It goes to the sink when you close it, which can be before or after the parent closes.
The parent does not close its children.

In the sink, `record.parent()` returns the parent and `record.root()` returns the first record of the chain. A
record with no parent has a `parent()` of `null`. When the sink gets a child, the parent can still be open.

### A writer that is on loan

Do not close a writer that other code owns. The server makes this safe: on the writer of a request,
`close()` has no effect. An ordinary record does not have this protection. If you give a record from
`MetricsRecord.open(sink)` to other code, that code can close it.

To lend a record safely, open it with an object that only you have. Then `close()` has no effect, and
`close(key)` closes the record:

```java
private static final Object OWNER = new Object();

MetricsRecord record = MetricsRecord.open(sink, OWNER);
try {
    handler.handle(input, record);    // the handler can write, but record.close() has no effect
} finally {
    record.close(OWNER);
}
```

### When no one reads the metrics

`MetricsWriter.disabled()` is a writer that records nothing. Each method returns immediately, so the code that
writes metrics does not have to do a check. But the JVM still calculates the arguments of a call. If an
argument costs much to calculate, call `isEnabled()` first:

```java
if (metrics.isEnabled()) {
    metrics.addProperty("Plan", describe(plan));
}
```

`isEnabled()` does not tell you if a record is closed. A `MetricsRecord` with a sink stays enabled after you
close it. Use `isOpen()` to see if the record still accepts writes.

### Many records with the same metrics

Code that opens one record for each unit of work, as a server does for each request, uses a `MetricsLayout`. The
layout gives each of its keys a fixed position in the record. A write or a read of these keys does not search
the record. The record has space for their values from the start. All other keys and names work as in a record
without a layout.

```java
private static final MetricsLayout LAYOUT = MetricsLayout.of(REQUEST_ID, OPERATION, TIME, FAULT);

MetricsRecord record = LAYOUT.open(sink);
try {
    record.addProperty(REQUEST_ID, id);
    handler.handle(input, record);
    record.addTimeNanos(TIME, System.nanoTime() - record.startNanos());
} finally {
    LAYOUT.close(record);
}
```

The layout owns the records that it opens. On such a record, `close()` has no effect. Use
`LAYOUT.close(record)` to close the record. Keep the layout private. Its keys can be public.

`MetricsLayout.of` throws an `IllegalArgumentException` if the same key is in the list two times. You do not
need a layout to write to a record that other code opened.

### Send the metrics to a different metrics library

**A sink.** Use a `MetricsRecord`. Read its entries in a `MetricsSink`, as in
[Open a record and read it](#open-a-record-and-read-it). This is sufficient when the other library only has to
receive the result of each unit of work.

**A writer of your own.** Implement `MetricsWriter` when the unit of work must be an object of the other
library. Other code can then write to that object directly.

Six methods have no default: `addCount`, `addTimeNanos` and `addLevel` in the form that takes a number of
samples, and `addProperty`, `newChild` and `close`. The other methods that write call one of these six. The
default `isEnabled()` returns `true`. The default `unwrap()` returns the writer if the writer has the type.

```java
final class LibraryWriter implements MetricsWriter {
    private final LibraryUnit unit;

    LibraryWriter(LibraryUnit unit) {
        this.unit = unit;
    }

    @Override
    public void addCount(String name, double sum, MetricUnit unit, int samples) {
        this.unit.count(name, sum, samples, libraryUnit(unit));
    }

    @Override
    public void addTimeNanos(String name, long totalNanos, int samples) {
        unit.time(name, totalNanos, samples);
    }

    @Override
    public void addLevel(String name, double sum, MetricUnit unit, int samples) {
        this.unit.level(name, sum, samples, libraryUnit(unit));
    }

    @Override
    public void addProperty(String name, Object value) {
        if (value != null) {
            unit.property(name, String.valueOf(value));
        }
    }

    @Override
    public MetricsWriter newChild() {
        return new LibraryWriter(unit.child());
    }

    @Override
    public void close() {
        unit.end();
    }

    @Override
    public <T> T unwrap(Class<T> type) {
        return type.isInstance(unit) ? type.cast(unit) : MetricsWriter.super.unwrap(type);
    }
}
```

`LibraryUnit` and `libraryUnit(...)` are placeholders for the object of the other library and for the
conversion of a `MetricUnit` to a unit of that library. They are not part of this module.

A `MetricsWriterFactory` opens one such writer for each unit of work. A server calls the factory one time for
each request:

```java
MetricsWriterFactory factory = () -> new LibraryWriter(library.newUnitOfWork());

Server.builder()
        .addService(service)
        .metricsFactory(factory)
        .build();
```

Rules for the factory and its writers:

- Many threads call the factory at the same time. Make it safe for that.
- Return a new writer from each call, or `MetricsWriter.disabled()`.
- If `open()` throws an exception, release in `open()` the resources that it acquired.
- Return quickly from each method that writes. The server calls it while it handles the request.
- Different writers get calls at the same time. Make the data that they share safe for that.

The server calls each writer from a factory, and each child, from one thread at a time. It calls `close()`
one time and calls nothing after that. An exception from the factory or from a writer does not fail the
request. A writer that you give directly to application code does not have this protection. Make such a
writer safe for calls from many threads. Make it ignore a write that comes after `close()`. Make only the
first `close()` have an effect.

Code that has the writer gets the object of the other library with `unwrap`:

```java
LibraryUnit unit = metrics.unwrap(LibraryUnit.class);    // null if there is no LibraryUnit
```

The server does not protect calls that you make directly to that object. Obey the rules of the other library
for threads and for the end of the unit.

### Threads and errors

- You can call each method of a writer from any thread. A `MetricsTimer` is different: use it from one thread.
- A writer ignores a write that comes after the unit of work ended. The write does not cause an error, so a
  thread that continues after the work can keep the writer.
- A `MetricsRecord` refuses a write that the entry cannot hold, and the entry stays as it was. A different
  unit for the same entry causes an `IllegalArgumentException`. More than `Integer.MAX_VALUE` samples, or a
  total time that a `long` cannot hold, causes an `ArithmeticException`.
- A number of samples must be 1 or more. A smaller number causes an `IllegalArgumentException`.
- Do not hold the monitor of a `MetricsRecord` when you close the record. `close()` and `close(key)` throw an
  `IllegalStateException` if they close an open record while you hold the monitor.
  `MetricsLayout.close(record)` does not do this check.
- Do not hold the monitor when you call `forEach`. An open record throws an `IllegalStateException` if you
  hold it. A closed record does not do this check.
- Do not hold the monitor when you add a property that is an object of your own. The record calls
  `toString()` on the object during the write, and throws an `IllegalStateException` if you hold the monitor.
  Strings and boxed primitives are safe.
- `close()` throws the exception that the sink throws.
