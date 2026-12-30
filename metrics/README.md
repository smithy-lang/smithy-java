## metrics

Unit-of-work metrics. A unit of work is one operation, for example one request. All the code that takes part in
the operation writes to the same unit: counts, times, levels and properties.

Code writes through a `MetricsWriter`. This module supplies one implementation, `MetricsRecord`. A
`MetricsRecord` keeps the entries and goes to a `MetricsSink` when you close it and each child of it. A different implementation can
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

The kind and the name identify an entry in a group. Entries that you do not write through a child with a
group are in the default group. See [Groups](#groups). Two entries of different kinds can have the same name. There are four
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

A `MetricsRecord` with no open child goes to its `MetricsSink` when you close it. A record with an open child
waits for the child. See [Children of a unit of work](#children-of-a-unit-of-work).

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

The sink runs one time for each record. For a record with no open child, the sink runs on the thread that
closes the record. [When the record goes to the sink](#when-the-record-goes-to-the-sink) gives the rule for a
record with children. The record does not change after that, so the sink can keep it or give it to a different
thread. Many records can use one sink. Make the sink safe for calls from many threads at the same time.

A `MetricsWriter` has no methods that read. Code that has only a writer uses `unwrap` to get the record, and
can then read the record before it closes:

```java
MetricsRecord record = metrics.unwrap(MetricsRecord.class);
if (record != null) {
    double itemsSoFar = record.count(ITEMS);
}
```

`unwrap` returns `null` if the writer is not a record and has no record.

### Children of a unit of work

`newChild()` creates a second writer for the same unit of work. Use a child for a part of the work that a
different component does, or that ends at a different time. Close each child that you create.

```java
try (MetricsWriter call = metrics.newChild()) {
    call.addCount(ITEMS, 2);
    try (MetricsTimer timer = call.startTimer("CallTime")) {
        payments.charge(order);
    }
}
```

A child of a `MetricsRecord` has no entries of its own. A write to the child is a write to the record:

- A count, a time or a level adds to the entry of the record that has the same name.
- A property replaces the value in the record.

In the example, `ItemsOrdered` in the record increases by 2. A child does not accept writes after you close
it.

`unwrap(MetricsRecord.class)` on a child of a record returns the record, also after you close the child.

Rules for `newChild`:

- `newChild()` creates a child in the default group. This is also true when you call it on a child that has a
  group.
- You can call `newChild` on an open child, also after you closed the record, until the deadline. The record
  waits for the new child too. The new child does not start a new grace period.
- `newChild` on a closed child, on a closed record, or after the deadline returns
  `MetricsWriter.disabled()`, which records nothing. This is also true if the sink did not run yet. After you close the record, `record.newChild()` returns the disabled writer even if a child is
  still open.

#### When the record goes to the sink

The record goes to the sink after you close the record and all its children. The sequence of the closes is
not important.

- If no child is open when you close the record, the thread that closes the record calls the sink.
- If a child is open, the record waits. The thread that closes the last child calls the sink.
- If a child stays open, the record goes to the sink without it. See
  [A child that stays open](#a-child-that-stays-open).

The `close()` that calls the sink throws the exception that the sink throws.

`record.isOpen()` tells you if the record itself still accepts writes. It returns `false` after you close the
record, also while children write to it and before the record goes to the sink.

#### Groups

A child can keep its entries apart from the other entries of the record. Give the child a `MetricsGroup`. A
group has a name and, optionally, attributes:

```java
static final MetricsGroup PAYMENTS = MetricsGroup.of("Dependency", Map.of("Name", "Payments"));

try (MetricsWriter call = metrics.newChild(PAYMENTS)) {
    call.addCount("Calls", 1);
}
```

`Calls` in the group `PAYMENTS` and `Calls` in the record are different entries. Two groups are the same group
if the names are equal and the attributes are equal. All the children of the same group write to the same
entries, and the entries stay in the record after a child closes. Create each group one time and keep it in a
static field.

`newChild()` creates a child without a group, also when you call it on a child that has a group. To create a
child in a group, call `newChild(group)`.

A sink reads the groups from the record:

```java
MetricsSink sink = record -> {
    record.forEach(visitorFor(MetricsGroup.DEFAULT));    // the entries that are not in a group
    for (MetricsGroup group : record.groups()) {
        record.forEach(group, visitorFor(group));        // the entries of one group
    }
};
```

A visitor gets the name of each entry but not its group. Thus `visitorFor(group)`, which is your code, must
create a visitor that knows the group. If the sink sends the entries to a different system, keep the name
and the attributes of the group. If you do not, entries of different groups can become one entry.

`record.metrics(group)` returns the entries of a group as a list. All the other methods that read a record
read only the default group. This includes `forEach(visitor)` and `metrics()`.

#### A child that stays open

The record waits for its children. If you close the record while a child is open, the record sets a deadline.
The time to the deadline is the grace period. The default grace period is 5 seconds. If the deadline comes
before you close the last child, the record goes to the sink without the open children. If you close the last
child first, the record goes to the sink complete.

If the deadline comes first, the record is incomplete:

- `record.isComplete()` returns `false`.
- `record.unclosedChildren()` returns the number of children that were open at that time.
- The record contains the entries that the children wrote before that time. Writes that come later have no
  effect.

These methods describe the record at the time it went to the sink. Before that time, `isComplete()` returns
`true` and `unclosedChildren()` returns 0, also when children are open. After that time, the values do not
change when you close a child.

The sink for an incomplete record usually runs on a new virtual thread. An exception from the sink then goes
to the handler for uncaught exceptions of that thread. There are three exceptions to this rule:

- With a grace period of zero, the record does not wait. The thread that closes the record calls the sink.
- If the library cannot start the timer for the grace period, the result is the same as for a grace period of
  zero.
- If the library cannot start the virtual thread, the timer thread of the library calls the sink.

The grace period sets the earliest time for the deadline. The deadline and the sink can run later, for
example when the timer thread is busy.

To set the grace period, open the record with a `MetricsLayout`. The layout owns the record, so close the
record with the layout:

```java
private static final MetricsLayout LAYOUT = MetricsLayout.of().childGrace(Duration.ofSeconds(1));

MetricsRecord record = LAYOUT.open(sink);
try {
    handler.handle(input, record);
} finally {
    LAYOUT.close(record);
}
```

`Duration.ZERO` means that the record does not wait. A negative duration causes an
`IllegalArgumentException`.

`record.unclosedChildSites()` tells you where your code created the open children. It returns one `Throwable`
for each open child that the library watched, unless the library found the child as a leak before that. The stack trace of the `Throwable` shows where your code created
the child. By default the library watches only a sample of the children, so the list is usually empty. See
[Find a writer that you did not close](#find-a-writer-that-you-did-not-close).

### Work that continues after the unit of work

A child delays the record of its unit of work. If the deadline comes before you close the child, the record
is incomplete. For work that has its own end, call `newUnitOfWork()`. It starts a new unit of work:

```java
executor.submit(() -> {
    try (MetricsWriter background = metrics.newUnitOfWork()) {
        background.addCount("Refreshed", refresh());
    }
});
```

The first unit of work does not wait for the new one. You can call `newUnitOfWork()` at any time, also after
the first unit of work ended. Thus the example starts the new unit of work in the task that closes it.

The new unit of work obeys the same rules as the first one. It can have children, and it waits for them.

For a `MetricsRecord`, the new unit of work is a new record. It starts empty. It has the same sink and the same
grace period as the first record. It goes to the sink when you close it and its children.

In the sink, `record.parent()` returns the record that the unit of work came from, and `record.root()` returns
the first record of the chain. A record that did not come from `newUnitOfWork()` has a `parent()` of `null`.
The parent can be open or closed when the sink gets the new record.

### Find a writer that you did not close

The library finds writers that your code dropped and did not close. It watches these writers:

- children, from `newChild()` and `newChild(group)`
- records from `MetricsRecord.open` and from `newUnitOfWork()`

It does not watch a record from `MetricsLayout.open`. The owner of the layout must close such a record. The
library watches the children of such a record.

When the garbage collector finds a watched writer that is not closed, the library logs a warning. The stack
trace in the warning shows where your code created the writer:

```
WARNING: A child of a metrics record, made with newChild(), was dropped without being closed. The stack trace
shows where it was made. Leaks counted from there since the last report or reset: 1; in this JVM: 1. ...
A child of a metrics record was made here and not closed
	at software.amazon.smithy.java.metrics.MetricsRecord.newChild(MetricsRecord.java:571)
	at com.example.OrderEvents.publish(OrderEvents.java:42)
```

The warning can come while the record is still open. Thus you can find a child that your code dropped early in
long work. The warning comes only after a garbage collection, and only if your program cannot reach the writer any more.

The warning does not change the record. A record with a dropped child waits for the grace period and is
incomplete. A record that you do not close does not go to the sink.

The library logs one warning in an hour for each different stack trace, also if the records have different
sinks. If a very large number of different stack traces leak, or if many calls of `leaked` do not return, the
library only counts some leaks. `MetricsLeak.found()` returns the number of all leaks that the library found in this JVM, also those
that it did not log. Use it for an alarm.

By default the library watches a maximum of 10 new writers in each second. To change this, set a system
property when you start the JVM:

| Option | Effect |
|---|---|
| `-Dsmithy.java.metrics.leakSampling=10` | The library watches the first 10 new writers in each second. This is the default |
| `-Dsmithy.java.metrics.leakSampling=all` | The library watches each new writer |
| `-Dsmithy.java.metrics.leakSampling=0` | The library watches no writers and starts no thread for this |

The library records a stack trace for each writer that it watches. This takes some microseconds and some
kilobytes. Thus use `all` only to find a problem. With a number, the library stops watching new writers while
it watches approximately 10,000 open writers.

A sample can miss a leak. If each unit of work creates more than 10 writers at a low rate, the library sees
only the first ones. Use `all` to find the others.

To send the warning to a different place, override `leaked` in your sink:

```java
MetricsSink sink = new MetricsSink() {
    @Override
    public void accept(MetricsRecord record) {
        publish(record);
    }

    @Override
    public boolean leaked(MetricsLeak leak) {
        logger.warn(leak.toString(), leak.site());
        return true;    // the library does not log this leak
    }
};
```

The library calls `leaked` on a virtual thread. If `leaked` returns `false` or throws an exception, the library
logs the warning with the `System.Logger` of the JDK. The name of the logger is
`software.amazon.smithy.java.metrics`. The library does not keep the sink in memory. If the garbage collector
removes the sink together with the record, the library logs the warning itself.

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

`MetricsWriter.disabled()` is a writer that records nothing. Each method that writes returns immediately, so
the code that writes metrics does not have to do a check. `newChild` and `newUnitOfWork` return the same
disabled writer. But the JVM still calculates the arguments of a call. If an
argument costs much to calculate, call `isEnabled()` first:

```java
if (metrics.isEnabled()) {
    metrics.addProperty("Plan", describe(plan));
}
```

`isEnabled()` does not tell you if a record is closed. A `MetricsRecord` with a sink stays enabled after you
close it. Use `isOpen()` to see if the record itself still accepts writes.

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

Eight methods have no default: `addCount`, `addTimeNanos` and `addLevel` in the form that takes a number of
samples, `addProperty`, `newChild()`, `newChild(group)`, `newUnitOfWork` and `close`. The other methods that
write call one of these. The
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
    public MetricsWriter newChild(MetricsGroup group) {
        return new LibraryWriter(unit.child(group.name(), group.attributes()));
    }

    @Override
    public MetricsWriter newUnitOfWork() {
        return new LibraryWriter(library.newUnitOfWork());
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

`LibraryUnit`, `library` and `libraryUnit(...)` are placeholders for the object of the other library, for the
library and for the conversion of a `MetricUnit` to a unit of that library. They are not part of this module.

Make each child write to the same unit of work. Make the other library wait until the application closes the
unit of work and each child. Then the same application code gives the same result with a record and with your
writer. Keep the name and the attributes of a `MetricsGroup`, because the two together identify the group. `addLevel` gets the sum of the samples and the
number of samples. If the other library expects one sample value and a number of repeats, divide the sum by
the number of samples.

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
one time and calls nothing after that. The server does not call `newUnitOfWork()` on a writer from a factory.
When the application asks for a new unit of work, the server calls the factory. An exception from the factory or from a writer does not fail the
request. A writer that you give directly to application code does not have this protection. Make such a
writer safe for calls from many threads. Make it ignore a write that comes after `close()`. Make only the
first `close()` have an effect.

Code that has the writer gets the object of the other library with `unwrap`:

```java
LibraryUnit unit = metrics.unwrap(LibraryUnit.class);    // null if there is no LibraryUnit
```

The server does not protect calls that you make directly to that object. Obey the rules of the other library
for threads and for the end of the unit. The server does not know the children that you create on that
object. If you do not close such a child, the grace period of the server does not help, and the other library
can keep the metrics of the request.

### Threads and errors

- You can call each method of a writer from any thread. A `MetricsTimer` is different: use it from one thread.
- A writer ignores a write that comes after the unit of work ended. The write does not cause an error, so a
  thread that continues after the work can keep the writer.
- A `MetricsRecord` refuses a write that the entry cannot hold, and the entry stays as it was. A different
  unit for the same entry causes an `IllegalArgumentException`. More than `Integer.MAX_VALUE` samples, or a
  total time that a `long` cannot hold, causes an `ArithmeticException`.
- A number of samples must be 1 or more. A smaller number causes an `IllegalArgumentException`.
- Do not hold the monitor of a `MetricsRecord` when you close the record or a child of the record. `close()`
  and `close(key)` on the record, and `close()` on an open child, throw an `IllegalStateException` if you hold
  the monitor. `MetricsLayout.close(record)` does not do this check.
- Do not hold the monitor when you call `forEach`. A record that did not go to the sink throws an
  `IllegalStateException` if you hold it. A record that went to the sink does not do this check.
- Do not hold the monitor when you add a property that is an object of your own, to the record or to a child.
  The write calls `toString()` on the object, and throws an `IllegalStateException` if you hold the monitor.
  Strings and boxed primitives are safe.
- The `close()` that sends the record to the sink throws the exception that the sink throws. This is the
  `close()` of the record or the `close()` of the last child.
- After the grace period, the sink usually runs on a virtual thread. On that thread, or on the timer thread,
  an exception from the sink goes to the handler for uncaught exceptions of the thread. See
  [A child that stays open](#a-child-that-stays-open).
