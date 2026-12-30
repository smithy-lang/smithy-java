## metrics-emf

Writes unit-of-work [metrics](../metrics/README.md) in the Amazon CloudWatch
[embedded metric format](https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/CloudWatch_Embedded_Metric_Format.html)
(EMF). Each record becomes a line of JSON, or more than one if it does not fit the limits of the format, or
none if it is empty. CloudWatch Logs
extracts the metrics from the line and keeps it, so you can also search every property.

The module uses the JDK and the `metrics` module only. It does not use the network.

> [!WARNING]
> This module is in developer-preview, as the server is, and may contain bugs. Its API can change.

```kotlin
dependencies {
    implementation("software.amazon.smithy.java:metrics-emf:<version>")
}
```

### Use it with a server

```java
Server.builder()
        .addService(service)
        .addMetricsSink(EmfSink.create("BeerService"))    // the CloudWatch namespace
        .build();
```

This writes a line to standard output for each request (here with line breaks, and shorter than it is):

```json
{"_aws": {"Timestamp": 1798613787351, "CloudWatchMetrics": [{
    "Namespace": "BeerService",
    "Dimensions": [["Service", "Operation"]],
    "Metrics": [{"Name": "Fault", "Unit": "Count"}, {"Name": "Time", "Unit": "Milliseconds"}]}]},
 "Service": "com.example#BeerService", "Operation": "GetBeer", "RequestId": "387dff80", "Outcome": "Success",
 "Fault": 0, "Time": 2.574917}
```

You can also use the sink without a server: `MetricsRecord.open(sink)`.

The properties of a request are in the log as they are. The server's properties contain the `RemoteAddress` and the `Path`
of each request.

### Settings

```java
MetricsSink emf = EmfSink.builder("BeerService")
        .property("Stage", "prod")                         // on every event
        .dimensions("Stage", "Service", "Operation")       // one dimension set for each call
        .dimensions("Stage", "Service")
        .publish(MetricKind.LEVEL, EmfPublish.SUM)         // all levels
        .publish(PAYLOAD, EmfPublish.VALUES)               // one metric, by key
        .timeUnit(MetricUnit.MICROSECONDS)
        .build();
```

**Dimensions.** The default is one set: `Service` and `Operation`, as the server records them. The first call of `dimensions`
replaces it. CloudWatch charges for each combination of metric name, dimension set and values, so do not use a property
with very many values, such as `RequestId`.

- A set is used if the record has all of its properties. If no set can be used, the metrics have no dimensions. This occurs
  for a request that the server could not route.
- A record from `newUnitOfWork()` that does not have a dimension gets it from the record at the root of its chain. Thus background work is
  counted under the operation that started it.

**Times** are in milliseconds, or in the `timeUnit` that you set, in whatever unit they were recorded. CloudWatch keeps values with different units apart.
A `RATIO` has the unit `None` and keeps its value: 0.93 stays 0.93.

**Groups** have events of their own, with the dimensions `Group` (the name) and `Group.<attribute>` in addition.
**Observations** with dimensions also have events of their own, with those dimensions in addition.

### What is published for each name

| `EmfPublish` | The value of the metric in one record | Default for |
|---|---|---|
| `SUM` | The sum of the calls | Counts |
| `VALUES` | The value of each call, as a number or an array | Times, levels |
| `STATISTICS` | An object: maximum, minimum, count and sum | |
| `VALUES_AND_COUNTS` | An object: each different value and how often it occurred | |

If a request makes three calls of 10 ms, `VALUES` gives CloudWatch three latencies of 10 ms. `SUM` gives it one of 30 ms,
which is the total for the request and not a latency. CloudWatch can calculate percentiles from `VALUES`, unless a value is negative.

`VALUES` makes records keep each call of that kind, which takes memory. This is for a whole kind: if one
name has `VALUES`, records keep the calls of all names of that kind. If a request times something many thousand times, choose
`SUM` for `MetricKind.TIME`, or add the times up in your code and record them with one call.

> [!NOTE]
> The objects of `STATISTICS` and `VALUES_AND_COUNTS` are **not part of the
> [published specification](https://docs.aws.amazon.com/AmazonCloudWatch/latest/monitoring/CloudWatch_Embedded_Metric_Format_Specification.html)**
> of the format, which allows a number or an array of numbers. They are never a default. The EMF exporter of the OpenTelemetry
> Collector writes them. This module was not tested with them against CloudWatch. Make sure that your metrics arrive
> before you rely on them.

### Limits of CloudWatch

- An event has at most 100 metrics and an array at most 100 values. The rest goes to more events, and nothing is lost. Each
  event has the properties again.
- A call that was recorded with a number of samples, such as `addLevel("Depth", 300, MetricUnit.ONE, 60)`, is written as its
  mean for each sample, but at most 100 times. If it has more samples, the sink logs a warning.
- An event has at most 1,048,550 bytes. A property that does not fit is left out. Some log drivers for containers break long lines, and
  then CloudWatch finds no metrics. If yours does, set a lower limit with `maxEventBytes`.
- Names, dimension values and numbers that CloudWatch does not accept are left out.

For everything that is left out or changed, the sink logs a warning with the `System.Logger` of the JDK. The logger is
`software.amazon.smithy.java.metrics.emf`. There is at most one warning in a minute for each kind of problem. It has the name of an
example but never the value of a property.

### Where the events go

The default is standard output, which AWS Lambda and most container log drivers send to CloudWatch Logs. To write
elsewhere, use `EmfDestination.of(outputStream)` or your own `EmfDestination`. It gets one whole line in each call, from many threads. A
destination usually runs on the thread that ends the request, so it should not block for long. If it throws an exception, the sink logs it
and the request does not fail.

For the TCP or UDP input of the CloudWatch agent, send the lines in your destination and set `logGroupName`.

If the lines are in CloudWatch Logs but there are no metrics:

- The log group must have the Standard log class. CloudWatch extracts no metrics in the Essentials (Infrequent Access) class.
- On Lambda with the JSON log format, the log level for the application must be `INFO` or lower. The lines have no level, and
  Lambda removes them if the level is `WARN` or higher.
- See the metrics `EMFParsingErrors`, `EMFValidationErrors` and `EMFDisabledErrors` in the namespace `AWS/Logs`.
