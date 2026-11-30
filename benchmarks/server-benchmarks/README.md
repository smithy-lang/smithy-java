# smithy-java server benchmarks

Measures complete server-side handling of one request: protocol resolution, routing,
deserialization, a handler that returns a prebuilt output, serialization, and the HTTP engine. It
uses the same cases as the client benchmark in [`../e2e-benchmarks`](../e2e-benchmarks/README.md).

The server under test runs in the measured JVM. A load generator in a child JVM replays each case's
request over loopback connections. There are two load models, and one result file holds both:

- **Open loop, the primary benchmark.** Requests are offered at a fixed rate that the benchmark
  chooses, whatever the server does. Each request is timed from the moment it was scheduled. The
  result is the share of offered requests that completed within 1, 5, 10 and 50 ms.
- **Closed loop, the secondary.** Completed requests per second at fixed closed-loop connection
  counts on pinned cores, with per-request latency and CPU per request.

**Why two.** In a closed loop each connection sends its next request only when the previous
response has arrived, so the server sets its own load: a slower server is asked for less, and a
stall stops the arrivals that would have observed it. That is a legitimate workload, bounded
concurrency, and it is good for throughput, CPU cost, batching and contention. Its throughput is not
the server's limit and its latency is not latency under independent arrivals. In an open loop two
servers, or two commits, face the same demand, and queueing shows up as latency.

There is no single capacity number and no latency budget yet. The four on-time fractions show how a
result depends on the deadline.

Operations per CPU-second, the client benchmark's headline, is a diagnostic here: CPU per request is
blind to contention. A global lock in the handler cut throughput by 83% while operations per
CPU-second rose.

## Cases

One server instance hosts one service, `ServerDataPlane` ([`model/ServerDataPlane.smithy`](model/ServerDataPlane.smithy)),
which carries the rpcv2Cbor, restJson1, awsJson1_0 and awsQuery protocol traits and binds the operations of the five single-protocol
services in [`../serde-benchmarks/model`](../serde-benchmarks/model). The protocol is chosen per
request, as in a real multi-protocol service. The client and serde benchmarks do not read that file.
restXml is left out: its requests for these cases are byte-identical to the restJson1 ones, so one
service cannot tell them apart.

The canonical list is the client benchmark's `canonical-benchmarks.txt`, copied into this module at
build time. Cases run for the protocols smithy-java has a server for.

| Protocol | Cases |
|---|---:|
| `rpcv2Cbor` | 19 |
| `restJson1` | 10 |

A request case sends the fixture input; the handler returns an output holding only required members.
A response case sends an input holding only URI labels and required members; the handler returns the
fixture output, obtained by deserializing the fixture once with the generated client.

Each case runs at every rate the rate table has for it, with the id `<case id>@r<requests per second>`,
and at every closed-loop connection count, with the id `<case id>@c<connections>`.

A target can list cases it is known not to handle. Such a case is skipped only if its checked call
fails, and is recorded under `metadata.skipped_cases`. `smithy-http` lists none.

## Run

```bash
./gradlew :benchmarks:server-benchmarks:shadowJar
java -Xbatch -jar benchmarks/server-benchmarks/build/libs/smithy-java-server-benchmark.jar \
    --instance-type m7i.metal-24xl --output run1.json
```

| Option | Default | Purpose |
|---|---|---|
| `--mode MODE` | `http` | `http`, `https`, `h2c` or `h2`. See [Modes](#modes) |
| `--target NAME` | `smithy-http` | Server implementation under test |
| `--protocol NAMES` | all | `rpcv2Cbor`, `restJson1` |
| `--load MODEL` | `both` | `open`, `closed` or `both` |
| `--rates RATES` | the rate table | Open loop: requests per second for every case, for experiments |
| `--pool N` | `2048` | Open loop: connections in the pool |
| `--generator-threads N` | `16` | Open loop: generator threads, each owning an equal share of the pool |
| `--self-check` | off | Open loop: first run the generator against a server that does no work |
| `--log-generator-jvm` | off | Print the generator JVM's safepoints, collections, deoptimizations and compilations, where each of its passes over 5 ms spent its time, and the stack of a thread stuck in a pass for 3 ms |
| `--generator-jvm-flag FLAG` | none | Add a flag to the generator JVM's, for experiments; repeatable; recorded in the results |
| `--propose-rates FILE` | none | Write a proposed rate table from a closed-loop result to `--output` and exit |
| `--concurrency LEVELS` | `1,256` | Closed loop: connection counts |
| `--server-cores N` | `16` | Physical cores the server is pinned to on Linux |
| `--filter SUBSTRINGS` | none | Case-insensitive substrings of case ids |
| `--list` | off | List selected ids and exit |
| `--output PATH` | timestamped JSON | Results file |
| `--instance-type TYPE` | IMDSv2 lookup | Instance label in metadata |
| `--notes TEXT` | none | Run annotation |
| `--quick` | off | Short warmup and window for smoke tests; marked in the results |
| `--inject-spin-micros N` | off | Verification: busy-spin in every handler call |
| `--inject-lock-sleep-micros N` | off | Verification: sleep under one global lock in every handler call |

## Modes

| Mode | What the generator and the server speak |
|---|---|
| `http` | HTTP/1.1 in plaintext |
| `https` | HTTP/1.1 over TLS |
| `h2c` | HTTP/2 in plaintext, with prior knowledge |
| `h2` | HTTP/2 over TLS, negotiated with ALPN |

**The workload is the same in every mode: one request in flight per connection**, over the same pool in the
open loop and the same connection counts in the closed loop. An HTTP/2 connection carries one stream at a time.
The modes therefore differ in what a request costs on the wire (record encryption, frames, header compression)
and can be read against each other. They say nothing about many streams sharing a connection, which is where an
HTTP/2 server's write path and flow control are contended; that needs a multiplexed workload, which does not
exist yet.

- **The same request.** A case's request is captured once as HTTP/1.1 bytes. On an HTTP/2 connection the
  generator sends the same method, target, headers and body as frames, leaving out the headers that describe an
  HTTP/1.1 connection. Each connection compresses headers with its own table, as a client does: the first
  request spells its headers out and later ones refer to the table. The server compresses its responses the
  same way and the generator decodes every header block.
- **The same checks.** Every response is checked for its status, its number of header fields and its body
  length, in every mode. On HTTP/2 the count leaves out `:status`.
- **TLS.** The server gets a self-signed EC P-256 certificate made with `keytool` when the run starts, and the
  generator accepts it unverified: it only ever talks to that server on loopback. The server uses the JDK's TLS
  provider. The negotiated version and cipher suite are in `metadata.target_description`. The handshake is
  outside every measured window, except for a connection the open loop replaces after a timeout.
- **The generator's TLS is BoringSSL** (netty-tcnative), in both load models, when its native library loads,
  and the JDK's otherwise; `metadata.target_description` says which. This is not a preference: the JDK's
  AES-GCM allocates a few kilobytes for every record, which at a million requests a second was 4.5 GB a second
  in the generator on m7i.metal-24xl. Its young generation filled twice a second, and the 10 to 19 collections
  in each window stopped its threads for 3 to 4 ms, so every open-loop point was invalid. With BoringSSL the
  generator's load threads allocate nothing of their own. `-Dsmithy.bench.generator.jdkTls=true` forces the
  JDK's. What is left is a small object the engine returns from every call, so outside `http` the generator runs
  with a 16 GB heap, 14 GB of it young generation, instead of 4 GB and 3 GB.
- **Flow control.** The generator opens its receive windows as far as they go, so it never holds the server
  back. It sends a request whole and does not wait for window in the middle of one: a request body larger than
  the windows the server grants fails the run instead of being sent in violation of them.
- **The generator pays too.** Encryption and framing cost the generator CPU as well as the server. Whether it
  kept its schedule is judged by the same tolerances as in `http`; a point it could not carry is invalid, not a
  server result. `--generator-threads` raises its capacity.
- **Rates.** The rate table was derived from `http` runs. A server that is slower in another mode is offered
  the same rates and may fail points it passes in `http`; that is a result. Use `--rates` to explore.
- **Not available:** `--self-check` outside `http` (its canned responder speaks HTTP/1.1 in plaintext), and
  HTTP/2 with the `netty` target, which has none.

Results in different modes are different benchmarks: `metadata.mode` records the mode and the comparison script
refuses to compare runs whose modes differ.

## Pinning

On Linux the server gets 16 physical cores with every hardware thread of those cores (32 CPUs on
m7i.metal-24xl, 16 on m7g.metal), and the load generator gets every other core. Cores are never
split between the two. The number is deliberately not small: a server tuned to look good on four
cores should not win.

- The topology is read from `/sys/devices/system/cpu`. The server takes the lowest-numbered cores.
- The host must have at least twice as many physical cores as the server gets, or the run refuses to
  start. `--server-cores` changes the number.
- A JVM sizes its thread pools, GC and compiler threads from the CPUs it may use when it starts. So
  the benchmark starts itself again under `taskset -c <server CPUs>` with the same JVM options and
  arguments, and that process launches the generator under `taskset -c <generator CPUs>`. One
  command line does all of it; `taskset` (util-linux) must be installed.
- The CPU lists are recorded in `metadata.pinning`.
- On other systems the benchmark runs unpinned, says so, and marks every result `pinned: false`.
  Such results are for checking that things work, not for comparison.

## Open loop

### Rates

Rates are absolute and frozen in a rate table that is checked in next to the cases:
[`rate-table.json`](src/main/resources/software/amazon/smithy/java/benchmarks/server/rate-table.json),
a list of requests per second per case id. A rate is never a fraction recomputed per run, which would
ask less of a slower server. The table's id and the SHA-256 of its file are recorded in every
result.

The first table was derived once from a reference run on m7i.metal-24xl: 50% and 80% of each case's
closed-loop throughput at 256 connections, rounded to two significant figures. That run measured six
cases, so the table has six; the other cases have no open-loop points until a full reference run is
proposed and checked in. Such cases are listed in `metadata.open_loop.cases_without_rates`.

```bash
java -jar smithy-java-server-benchmark.jar --propose-rates closed-loop-result.json --output proposed.json
```

writes a proposed table. A person checks it, gives it an id and replaces the file. `--rates`
overrides the table for experiments and the result says so.

### The generator

A few threads (16 by default), each a loop that never blocks over its own share of a fixed pool of
2,048 keep-alive connections, opened and checked before warmup. Connection `i` belongs to thread
`i mod threads`, and an arrival can only use its own thread's connections: the pool is sixteen pools
of 128, not one of 2,048. The pool size and the thread count are part of the workload, like 256
connections in the closed loop. On m7i.metal-24xl eight threads kept their tolerances up to about
80,000 arrivals a second each and not at 120,000, which is why there are sixteen.

- **Schedule.** Arrival `n` is due at `epoch + round(n * 1e9 / rate)` on the generator's monotonic
  clock. Thread `k` owns arrivals `k, k + threads, ...`, so the threads are phase-offset. An arrival's
  scheduled time is a function of its number and never moves.
- **One loop iteration** makes one pass over the connections that have something to read, reading
  each until a read returns nothing, then sends at most 16 arrivals that are due, each with its own
  clock reading. Once a pass has read 8 MB it reads no further (it can overshoot by one 64 KB read),
  and the connections it did not get to wait for the next pass; `generator.read_budget_exhausted`
  counts that. Receiving and sending alternate, so due
  arrivals cannot keep the thread from the reads that free connections. The threads spin; they do not
  sleep while load is offered.
- **One request per connection.** Connections are used in rotation. A request the socket does not
  take whole is written in pieces; the connection is busy until it is all written and the response
  has been read.
- **No idle connection.** The arrival waits in its thread's queue (65,536 places), behind earlier
  ones, and keeps its scheduled time. If the queue is full it is dropped and counted unsent.
- **Timeout.** 5 seconds from a request's first write attempt, a hundred times the largest deadline.
  The request is counted timed out and its connection is replaced, without blocking, so a late
  response cannot be taken for another request's. A waiting arrival older than the timeout is unsent.

### How a point runs

```text
open the pool: one checked request on every connection
offer the rate
warm up in contiguous one-second slices for at least 20 s, then until five consecutive slices each
        have JIT compilation below 2% of wall time and at most 1% of arrivals late or lost; at most 60 s
stop the load and wait for every request in flight; System.gc() in the server and in the generator
offer the rate again on a new schedule; settle for 1 to 10 s, until at the end of a second no arrival
        is waiting for a connection and at most 1% had to wait during it
mark a 10 s window; follow every arrival scheduled in it to its outcome, also after it closes
```

**Practice windows.** At every mark during warmup and settling the generator also marks a window of half a
second whose results nobody reads. Its threads run the same loop with and without a window, and the JIT compiles
that loop on what it has seen: without practice, everything that only happens in a window (the bookkeeping when
one is adopted, opens and closes, and also ordinary things while one is active, such as queueing an arrival that
finds no idle connection) would be compiled as if it never happened. The first time a thread did any of it, it
left its compiled code and ran slowly until the code was compiled again: on m7i.metal-24xl a millisecond or two
on every thread at the opening of the measured window, or on half of them the first time their pools ran dry,
which exceeded the generator's tolerances and invalidated the point. With practice windows that happens in the
first second of warmup.

Warmup slices are the intervals between evenly spaced marks on the running load. A mark waits for
nothing, so the slices have no gaps. The load stops for the collection because a full collection
under load would start the window with a backlog; **every result is therefore a window that follows
an explicit collection**, and a window this short can miss the server's natural collections.

**The window** is a stretch of the schedule: the arrivals whose scheduled time is in `[open, close)`,
which is an exact range of sequence numbers, so the planned count is exact. Load continues after the
window closes; its arrivals complete under load, not into silence. Every one of them is in the
denominator.

### Results

Each open-loop point records:

| Field | Meaning |
|---|---|
| `offered_rps`, `connection_pool`, `generator_threads` | The workload |
| `planned` | Arrivals the schedule puts in the window |
| `scheduled`, `sent`, `completed`, `failed`, `timed_out`, `unsent`, `outstanding_at_end`, `not_offered` | What happened to them. `planned = scheduled + not_offered`, `scheduled = sent + unsent`, `sent = completed + failed + timed_out + outstanding_at_end`. `counts_add_up` says whether they do; if not the result is invalid |
| `unsent_reasons` | `queue_full`, `expired_waiting`, `cancelled_at_stop` |
| `outstanding_at_window_close`, `waiting_at_window_close` | A snapshot when the window's time was up: planned arrivals without an outcome yet, and those of them waiting for a connection |
| `on_time_fraction.within_1ms`, `_5ms`, `_10ms`, `_50ms` | The share of **planned** arrivals that completed **successfully** within that time of their **scheduled** time. An error, a timeout and an unsent arrival all count against it. Compared in exact nanoseconds |
| `latency_micros.*` | Scheduled time to response fully read, for completed arrivals. Read it next to the counts, never instead of them |
| `service_latency_micros.*` | First write attempt to response fully read, as the client observed it. It is not server time: it includes loopback, the kernel's buffers and the generator's own reading |
| `achieved_rps` | Successful completions of the window's arrivals divided by the window, whenever they completed |
| `cpu_micros_per_request`, `server_cpu_utilization`, `gc_*`, `jit_millis` | Differences of the server process's counters between the window's edges. They describe that interval of the process, not the window's arrivals, some of which complete after it. Utilization divides by the interval the server actually sampled, `server_cpu_interval_seconds` |
| `valid`, `invalid_reasons` | Whether the generator did what it was asked. See below |
| `point_failed`, `point_failure_reasons`, `stopped_early` | Whether the server carried the rate. See below |
| `pool_limited` | More than 1% of arrivals had to wait for a connection. A flag, not a failure |
| `server_cpu_read_bracket_micros` | The wider of the two clock brackets the server's CPU time was read in: the CPU interval is uncertain by at most this |
| `generator.*` | `schedule_delay_micros`, `receive_gap_micros`, `loop_gap_micros`, `read_budget_exhausted`, `max_read_passes`, `partial_writes`, `max_write_micros`, `cpu_utilization`, and per-thread figures |
| `pool.wait_micros`, `pool.total_wait_seconds` | For arrivals that waited for a connection **and got one** |
| `pool.censored_waits` | `count`, `total_seconds`, `max_micros` for arrivals that gave up waiting, expired or cancelled at a stop. Their waits were cut short, so they are the longest waits and are not in `wait_micros` |
| `pool.queued_arrivals`, `pool.exhausted_arrivals`, `pool.max_queue_depth` | Arrivals that found no idle connection when they came due; those of them still waiting after their thread had read all its sockets once, counted when that becomes certain; the deepest any thread's queue got |
| `pool.max_in_use_sum_of_thread_maxima`, `pool.max_out_of_service_sum_of_thread_maxima` | Each thread's own highest number of connections in use, or being replaced, added up. The threads need not have peaked together, so this is an upper bound on the pool's simultaneous use |
| `pool.replaced_connections` | Connections closed and reopened during the window |
| `warmup`, `settle` | How long each took, whether it hit its cap, and how many warmup slices were overloaded |

For one arrival, schedule delay plus pool wait plus service latency is its latency. Their
percentiles do not add.

### Was the generator the limit

Two different things, judged separately, by rules recorded in `metadata.open_loop.rules`.

**Invalid: the generator did not do what it was asked.** The result says nothing about the server,
and this takes precedence over everything else it shows.

- `generator.schedule_delay_micros`: from an arrival's scheduled time to the generator reaching it,
  before it looks for a connection. Tolerances: p99 at most 100 microseconds, p99.99 at most 1 ms.
- `generator.receive_gap_micros`: for every arrival that was sent, whatever its outcome, the longest
  a response to it can have been waiting unread when the outcome was decided. For a response read in
  a pass, that is the time since the start of the pass before it, or since a pass first left bytes
  of it behind. For a timeout or a cancellation it is the time since the pass in progress began. Same
  tolerances.
- `generator.loop_gap_micros`: the time from the start of one pass over the sockets to the start of
  the next, from the window's opening until its last arrival was resolved, including the pass that
  was in progress then, each weighted by its own length. Its p99 is a duration such that for 99% of
  the time, a connection becoming ready would have waited no longer than that for a pass to
  **start**; the pass then takes its own time to reach and read it, which the receive gap covers.
  Same tolerances. Schedule delay only sees the sending side; this covers all of the time, so a
  stall is seen whatever followed it, including a stall that ends in timeouts.
- The counts do not add up, or a thread learnt of the window after it opened.

**The generator's own garbage collection.** A collection in the generator JVM stops all its threads
at once. On m7i.metal-24xl one young collection of 1.3 to 2 ms inside a window was enough to exceed
the p99.99 tolerances, and every such stall in the measured points was traced to one. So the
generator runs with a fixed 4 GB heap, touched before use, of which 3 GB is young generation, and
collects between windows while no load is offered. `generator.gc_count` is the generator JVM's
collections from shortly before a window opens until just after it closes (read outside the edges,
so one at an edge is never missed and one just outside can be counted) and should be 0; a window with one stays invalid through the
tolerances. `generator.stalls` lists every loop gap over 1 ms with the wall-clock time it began, and
`--log-generator-jvm` adds the generator JVM's safepoints, collections, deoptimizations and compilations
to the run's output, each with its wall-clock time, to set one against the other. A stall need not be a pause:
a thread that leaves its compiled code is not stopped and shows in no safepoint. So the same option also prints,
for every pass over the sockets that took more than 5 ms, how its time divides between reading, dispatching,
the sweep and the top of the loop, and the stack of any thread that has been in one pass for 3 ms. The generator's JVM flags are recorded in `metadata.load_generator_jvm_flags`.

These are declared tolerances on percentiles, not hard maxima and not proof of an undistorted
arrival stream. A result inside them can carry that much generator time in its latencies, and more
in the fraction of arrivals or of time beyond the percentile; the maxima are exported next to them.

**Failed: the server did not carry the rate.** A failed point is a result, not an error.

- Fewer than 99% of arrivals completed within 50 ms.
- Any arrival could not be sent: its thread's queue was full, or it waited for a connection longer
  than the timeout.

**Pool-limited: a flag, not a failure.** `pool_limited` is true if more than 1% of arrivals had to
wait for a connection (`pool.queued_arrivals`). Waiting for a connection never fails a point and
never stops a window: the wait is inside latency, which runs from the scheduled time, and on
m7i.metal-24xl it was the server that caused it (a pause of a millisecond or two at these rates
fills a thread's 128 connections). The flag says the pool shaped the result.
`pool.exhausted_arrivals` counts those still waiting after their thread had read all its sockets
once.

**Early stop.** A window is stopped as soon as its failure is certain: more than 1% of its planned
arrivals have irreversibly missed 50 ms (failed, timed out, unsent, completed late, or still
unresolved past the deadline, each counted once), or an arrival was unsent. A stopped point is a
proved failure, not a measurement of the window: it has `planned`, what was observed, the
cancellations, and `on_time_fraction_bounds.within_50ms.lower` and `.upper` (rounded outward), and
no fractions, percentiles or achieved rate. The harness then starts a new server before the next
point, so a backlog is not inherited; so it does after any failed point.

**Self-check.** `--self-check` runs the generator first against a server that does no work: the real
request and a canned response of the real size, for the selected case with the smallest response and
the one with the largest, each at 1.5 times its highest rate, with the same pool, threads and pinning.
It passes if nothing was unsent, no arrival found the pool exhausted, every arrival completed, and
the tolerances above held. It reports the latency this generator observed with the canned responder
(`canned_response_latency_micros`): a baseline to know about, which includes the responder's own
socket and scheduling costs. It is not a lower bound on what can be observed and not a number to
subtract. It covers those two response sizes on that host; not other sizes, framing or batching,
not whether the responder had headroom, and not interference from a real server.

## Closed loop

Each connection sends its next request when the previous response is complete. No pipelining.
`concurrency` is the number of persistent connections, which is also the most requests that can be
outstanding. Two levels by default:

- **1 connection**: serial baseline latency.
- **256 connections**: an operating point, chosen as a stable regression workload. It is not a
  measured limit. On m7i.metal-24xl a sweep showed throughput still rising 3 to 7% from 256 to 512
  connections while latency doubled, and 58% from 64 to 128 with the server's CPUs already 94% busy,
  so neither CPU utilization nor any one level identifies a limit.

### How a case runs

1. One checked call with the generated client through a capturing transport. It records the request
   bytes and requires that the server handler received the input that was sent and that the client
   deserialized the output the handler returned. Both load models use it.
2. Per concurrency level, the load generator opens that many keep-alive connections and sends one
   checked request on each.
3. Warm up, collect garbage, and measure one fixed window:

```text
warm up in one-second slices for at least 20 s, then until JIT compilation stays below 2% of wall
        time for five consecutive slices, at most 60 s
System.gc()
measure: the load generator runs for 10 s of wall-clock time
requests_per_sec       = completed requests / the window's wall time
cpu_micros_per_request = server process CPU over the window / completed requests
```

The window is exact. All connections start together when it opens. A request counts only if its
response was fully read by the end of the window; one still in flight then is read to completion, so
the connection stays usable, but is not counted and has no latency. Requests per second, CPU per
request and utilization all divide by the same window. The server's CPU time, JIT time and GC
counters are read, in that order, when the generator signals that the window opens and again when it signals that
the window's time is up, before the generator gathers its results. Warmup slices are read the same
way. Each signal carries the edge's time on the system wall clock, which both processes share, so the
harness knows how long after each edge it had finished reading all three:
`server_reading_delay_micros.open` and `.close`. CPU time is read between two readings of the
clock, and its interval, `server_cpu_interval_seconds`, runs between the middles of those brackets. A
result is marked `server_reading_late` if either exceeds 1% of the window. The open loop reads
the server at its window's edges in the same way.

The closed-loop generator uses one blocking thread per connection. It writes the pre-serialized
request, frames and checks the response, and records the request's latency in a histogram with a
relative error below 1%. Latency runs from a timestamp taken immediately before the request is
written to one taken when the response has been read to its end.

`--quick` uses a 2 to 6 second warmup and a 2 second window in both load models.

### Results

Each closed-loop benchmark records:

| Field | Meaning |
|---|---|
| `requests_per_sec` | Checked requests completed within the window, divided by the window |
| `latency_micros.avg`, `.p50`, `.p90`, `.p99`, `.p999`, `.max` | From just before the write to the response fully read, for requests completed within the window |
| `cpu_micros_per_request` | Server process CPU over the window divided by requests: a ratio, not a measured per-request cost |
| `ops_per_cpu_sec` | The inverse, kept as a secondary figure |
| `server_cpu_utilization` | Server process CPU divided by wall time times the server's CPU count. A diagnostic only |
| `load_model` | `closed_loop` |
| `requests`, `wall_seconds`, `server_cpu_seconds` | The raw inputs: requests completed in the window, the window, server CPU over it |
| `server_cpu_interval_seconds` | The interval the server's CPU was read over, as the server timed it |
| `server_reading_delay_micros`, `server_reading_late` | How long after each edge of the window the server read its counters; late if over 1% of the window |
| `gc_count`, `gc_millis`, `jit_millis`, `under_warmed`, `warmup` | JVM activity in the window, and how long warmup took |
| `loadgen_cpu_utilization` | Generator CPU over its own CPUs, as a diagnostic |
| `pinned`, `concurrency`, `case_id`, `protocol`, `workload_fingerprint`, request and response sizes | What was run |

**Reading the latency figures.** They are latencies under closed-loop demand at that connection
count, measured by the generator, so they include generator and loopback time. Only requests
completed within the window have one: a request still in flight when the window closes is read but
excluded, so the percentiles omit that tail. At one connection they are the serial round trip. At
256 connections they reflect queueing in a closed loop, where a slow server slows the arrival of its
own requests. They are not latency at a fixed arrival rate.

## Result files and comparison

Schema `smithy-java/server-benchmark/2`. Every entry of `benchmarks` carries its `load_model`.
`summary` has one member per load model and nothing is combined across them. `summary.open_loop`
counts the points that passed and lists the failed and the invalid ones; rates differ by case, so
points are not averaged. `summary.closed_loop` has the geometric mean of `requests_per_sec` per
protocol and connection count, and per connection count; nothing is combined across connection
counts, and latency is summarised as the median across benchmarks of each percentile. Metadata
records the pinning, the windows, the case selection, the server protocol providers on the class
path and, under `open_loop`, the pool, the threads, the rate table, the rules and the self-check.

`scripts/compare-server-throughput.py` compares two sets of result files, per load model:

- Open-loop points at equal rates, on the four on-time fractions (in percentage points) and on p99
  and p99.9 from the scheduled time. It refuses to compare different rate tables, pool sizes,
  generator thread counts, pinning, measurement windows, rules, or a point offered at different
  rates. A point whose workload fingerprint differs between the sides is excluded and listed. A point
  that is invalid on either side is listed and not judged; a point that failed where the baseline
  passed is reported. A stopped point has only a proved range for the 50 ms fraction: it is worse
  where the most the current side can have been is below the least the baseline can have been, and
  otherwise the pair is listed as not judged. Pool-limited points are judged like any other; a point
  that is pool-limited on one side only gets a warning.
- Closed-loop benchmarks at equal connection counts, on `requests_per_sec` (higher is better), `p99`
  (lower is better) and `cpu_micros_per_request`.

It warns about `--quick` or injected runs, unpinned results and a failed self-check. Files on one
side must share their setup and workload fingerprints, or it refuses to pool them. It is a report and
always exits 0. `scripts/compare-ocs.py` is for client results.

### What a response is checked for

A server that answers with the right status and the wrong content does less work and would score
better. Content is checked once per case, by the checked call: the generated client deserializes the
server's response and the output must equal what the handler returned. The load generator then holds
every response to that call's shape: before a run, one request on every connection, and during a
run every response, must have the same status, number of headers and body length, and no bytes may
be waiting on a connection before a request is sent. In the open loop an unexpected status is a
failed arrival, which is counted, while a response with the expected status and the wrong header
count or body length, or bytes that answer no request, fail the run. Header values and body bytes are not compared
by the generator, because a protocol may put a per-request value such as a request id in them. So a
response of the right shape with wrong content, after the checked call, would still be counted.

## Metal runs

`scripts/run-metal-benchmarks.py --benchmark server` builds this jar and runs it on a bare-metal
host the same way it runs the client benchmark; see
[`../e2e-benchmarks/README.md`](../e2e-benchmarks/README.md#metal-runs). The jar pins itself, so
nothing else is needed on the host.

## Request export

`./gradlew :benchmarks:server-benchmarks:exportRequests -PexportDir=<dir>` writes the HTTP/1.1 request
the generated `ServerDataPlane` client sends for each of the 61 canonical cases of its four
protocols: `<case id>.http` (the raw request) and `manifest.json`. Credentials, signing time and host
are fixed, so the output does not change between runs; the OS and Java versions in `user-agent` are
replaced by fixed values. Server benchmarks outside this repository replay these files.

## Not measured, and known limits

A capacity search, a latency budget, bursty arrivals, behaviour beyond the two rates per case,
memory per connection, HTTP/2 and TLS. The open loop offers evenly spaced arrivals; real arrivals
are burstier.

Known limits of the open-loop generator's own diagnostics:

- No burst diagnostics beyond the cap of 16 sends per loop iteration and the count of partial
  writes. A generator that catches up after a short delay sends a small burst, which the schedule
  delay shows as lateness but not as a burst.
- No trend of queue depth or queue age over the window: only `pool.max_queue_depth`, the wait
  figures and the snapshot at the window's close.
- The self-check covers two response sizes at 1.5 times their highest rate. It does not establish
  the envelope for other sizes, chunked framing, fragmented or batched responses, or that the canned
  responder had headroom.
- **An open observation.** In the self-check at 1.5 times the top rate, all generator threads have
  stalled or fallen behind together once for 15 to 30 ms, in each of four metal runs, with no
  safepoint or collection of the generator JVM logged near it, also with the fixed, pre-touched heap.
  Its cause is not known. It has not appeared in a measured point. The self-check reports it and
  fails on it.
- JIT and GC figures are differences of cumulative counters read at the window's edges, just after
  the CPU time, not timed events and without clock brackets of their own: the reading delay bounds
  when they were read, and a collection that straddles an edge is attributed whole to one side.
