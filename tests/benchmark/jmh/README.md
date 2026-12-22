Benchmarks
---

# JMH

JMH tests are being executed with maven profile `mvn clean install -Pjmh`, baseline result is created if
file `benchmarks/jmh/jmh-baseline.json` doesn't exist. Baseline is used for current result comparison, if regression larger than
error margin(15% by default)
is detected, build fails.

The comparison treats higher throughput and lower average, sampled, or single-shot time as improvements. The error margin
is a percentage of the current score. Histograms show the score unit reported by JMH; an existing baseline with a different
unit must be regenerated before comparison. Deterministic runner tests execute with the ordinary `tests` profile;
benchmark campaigns additionally require the `jmh` profile.

```shell
[ERROR] Failures: 
[ERROR]   JunitJMHRunnerTest.renderResult:69 
==================== HttpJMH.http2 (-31.41%)
     Baseline ▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒ 44877.472 ops/s
      Current ▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒▒ 30781.420 ops/s
HttpJMH.http2 regression detected. Error margin 10%(3078.14)
Expected: a value equal to or greater than <44877.471663551245>
     but: <33859.562325823645> was less than <44877.471663551245>
[INFO] 
[ERROR] Tests run: 2, Failures: 1, Errors: 0, Skipped: 0
```

## Adding JMH tests

New JMH benchmark classes should be created under `src/main/java` using a package appropriate for the subsystem being measured.
Benchmarks that use the legacy webserver baseline runner end with `JmhTest`; subsystem benchmarks can instead provide a dedicated
JUnit runner under `src/test/java`.

Before running any module-scoped benchmark command below from a clean checkout, install the repository artifacts from
the repository root:

```shell
mvn -ntp clean install -DskipTests
```

The blocking TLS handshake benchmark measures a fresh TLS 1.3 connection and a small HTTP/1 response.
It runs with `x25519` and `X25519MLKEM768`, each with the listener using its default TLS parameters
and with the listener restricted to the client's protocol, cipher suite, and group.

```shell
mvn test -Ptests,jmh -pl :helidon-tests-benchmark-jmh -Dtest=TlsBlockingHandshakeJmhRunnerTest
```

The JDBC client creation benchmark isolates the statement-stage path before
connection acquisition. It compares the cached imperative path with the
compile-time marker-count path used by generated repositories for one repeated
SQL string and 32 pre-warmed SQL strings. By default its runner executes at 1,
8, 32, and 128 threads and writes one JSON result per thread count. A short
smoke run can use:

```shell
mvn test -Ptests,jmh -pl :helidon-data-jdbc,:helidon-tests-benchmark-jmh -am \
    -Dtest=JdbcClientCreationJmhRunnerTest -Dsurefire.failIfNoSpecifiedTests=false \
    -Djdbc.client.creation.jmh.threads=1,8 \
    -Djdbc.client.creation.jmh.warmupIterations=1 -Djdbc.client.creation.jmh.warmupMillis=100 \
    -Djdbc.client.creation.jmh.measurementIterations=1 -Djdbc.client.creation.jmh.measurementMillis=100 -ntp
```

## JDBC callable outputs

`JdbcCallableJmhBenchmark` measures registration, execution with marker coverage validation, scoped output lookup,
and detached scalar snapshots with 1, 8, and 64 outputs. Each operation creates a fresh call from a prepared definition.
The terminal cases include registration, JDBC stub execution, and cleanup, so their timings are cumulative.
The thread-local JDBC stubs perform no database work. These benchmarks measure provider overhead and allocations,
including proxy dispatch, and do not establish driver or database performance.

Build the benchmark and its classpath from the repository root after installing the prerequisite artifacts:

```shell
mvn -ntp -f tests/benchmark/jmh/pom.xml -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/jmh-classpath.txt
```

Run the callable benchmarks with the GC profiler to record time per call and bytes allocated per call:

```shell
java -cp "tests/benchmark/jmh/target/classes:$(cat tests/benchmark/jmh/target/jmh-classpath.txt)" org.openjdk.jmh.Main '.*JdbcCallableJmhBenchmark\.(registerOutputs|execute|lookupOutputs|lookupInoutOutputs|snapshotOutputs)$' -t 1 -prof gc -rf json -rff tests/benchmark/jmh/target/jdbc-callable-jmh-result.json -foe true -jvmArgs '-Xms256m -Xmx256m'
```

The defaults use two forks, three one-second warmup iterations, and five one-second measurement iterations.
For a smoke run, add `-f 1 -wi 1 -w 100ms -i 1 -r 100ms`. Smoke timings only verify that the benchmarks execute.
Save the JSON results before another run. Use identical benchmark sources, JDKs, JVM options, output counts,
and thread counts when comparing revisions. Compare each method at the same output count and inspect
`gc.alloc.rate.norm` alongside its timing.

`lookupInoutOutputs` binds each integer input and reads every registered output before cleanup.
Use this workload to compare INOUT binding with equivalent completion and ownership on both runtimes.

## JDBC row mapping

`JdbcRowMappingJmhBenchmark` compares ordinary SELECT and generated-key mapping using APIs common to the pre-CALL
and current runtimes. It covers indexed mapping and three-column label-based mapping with 1 and 128 rows.
Each operation includes statement execution, materialization, and cleanup against JDBC stubs.
Use the Maven command above to build the benchmark and its classpath.

```shell
java -cp "tests/benchmark/jmh/target/classes:$(cat tests/benchmark/jmh/target/jmh-classpath.txt)" org.openjdk.jmh.Main '.*JdbcRowMappingJmhBenchmark\.(select|generatedKeys)$' -t 1 -prof gc -rf json -rff tests/benchmark/jmh/target/jdbc-row-mapping-jmh-result.json -foe true -jvmArgs '-Xms256m -Xmx256m'
```

To compare runtime revisions, use the same compiled benchmark and change only the JDBC runtime jar in the classpath.
Record the source revisions and artifact hashes for both runtimes. Compare each mapping style at the same row count.
Run callable mapping separately against the candidate runtime because the pre-CALL runtime has no Statement.call API:

```shell
java -cp "tests/benchmark/jmh/target/classes:$(cat tests/benchmark/jmh/target/jmh-classpath.txt)" org.openjdk.jmh.Main '.*JdbcCallableJmhBenchmark\.mapCallableRows$' -t 1 -prof gc -rf json -rff tests/benchmark/jmh/target/jdbc-callable-rows-jmh-result.json -foe true -jvmArgs '-Xms256m -Xmx256m'
```

Compare time per operation, its confidence interval, and allocated bytes per operation at each row count. Subtract
the 1-row score from the 128-row score and divide by 127 to estimate the cost per additional row. This estimate includes
JDBC stub dispatch and result materialization. Use the full run for comparisons.

## HTTP/2 client DATA

`Http2ClientDataJmhBenchmark` exercises the real client stream, connection writer and flow-control path using a bounded in-memory transport. It measures repeated nonfinal DATA on an open stream, new streams with final DATA or empty final DATA, and a HEADERS-only control. Payloads of 1, 16,384 and 32,768 bytes distinguish tiny, single-frame and fragmented writes. Run it with one thread, then with four threads sharing the same connection:

```sh
mvn -B -ntp -Ptests,jmh -pl :helidon-tests-benchmark-jmh -am \
    -Dtest=Http2ClientDataJmhRunnerTest -Dsurefire.failIfNoSpecifiedTests=false \
    -Dhttp2.client.data.jmh.threads=1 \
    -Dhttp2.client.data.jmh.result=./target/http2-client-data-t1.json test
```

Change `threads` to `4` and the result file name for the shared-writer run. The runner defaults to three JVM forks, five one-second warmups and eight one-second measurements; `http2.client.data.jmh.forks`, `warmupIterations`, `warmupMillis`, `measurementIterations`, `measurementMillis`, and `include` can be set for an isolated comparison or smoke run. Results include `gc.alloc.rate.norm` (bytes per benchmark operation). Both scores and allocation include real framing, HPACK for new streams, flow-credit return and the in-memory sink; they exclude sockets, TLS and transport-level full payload copying. Protocol fragmentation still copies payload data as in production. Compare exact base and candidate with the same compiled benchmark, dependencies, JVM settings and CPU affinity before attributing a difference to the client change. An isolated writer benchmark does not exercise the client stream path.

## Messaging runtime

The messaging benchmarks separate payload and batch construction, runtime dispatch, singleton-versus-batch
amortization, retained incoming-connector settlement, and saturated admission latency. Runtime results include the JMH
GC profiler. Saturation results compare a single-capacity messaging channel with a fair-lock same-work control at 1, 8,
and 32 callers. The sampled `messagingEmit` method returns only after a successful delivery, so transient `SATURATED`
retries are included in its caller-observed latency. An in-fork profiler reports aggregate `deliveries` and
`saturatedRetries` events from the exact same iterations for both sampled latency and throughput. Use
`emitPrebuiltMessagesIndividually` versus `emitPrebuiltBatch` for the equal-input batching comparison; `emitSingletons`
additionally measures the payload convenience path's per-message envelope construction.

Run a short executable smoke test with:

```shell
mvn -ntp test -Ptests,jmh \
    -pl :helidon-messaging,:helidon-tests-benchmark-jmh -am \
    -Dtest=MessagingJmhRunnerTest -Dsurefire.failIfNoSpecifiedTests=false \
    -Dmessaging.jmh.smoke=true
```

Run the evidence profile with three forks, five one-second warmups, eight one-second measurements, a fixed 1 GiB heap,
and separate saturation results for each caller count with:

```shell
mvn -ntp test -Ptests,jmh \
    -pl :helidon-messaging,:helidon-tests-benchmark-jmh -am \
    -Dtest=MessagingJmhRunnerTest -Dsurefire.failIfNoSpecifiedTests=false
```

The runner writes `target/messaging-runtime-jmh-result.json` and
`target/messaging-saturation-jmh-result-t{1,8,32}.json`. Runtime operations parameterized by `batchSize` process that
many messages per invocation; multiply operations per second by `batchSize` for messages per second and divide
`gc.alloc.rate.norm` by `batchSize` for bytes per message. Saturation JSON contains sampled p50, p90, p99, and p99.9
latency plus delivery and retry totals collected from each result's own trial. The event totals are summed across
measurement iterations and forks; divide `saturatedRetries` by `deliveries` to obtain the retry ratio for that benchmark
result. Override defaults with `messaging.jmh.forks`,
`messaging.jmh.warmupIterations`, `messaging.jmh.warmupMillis`, `messaging.jmh.measurementIterations`,
`messaging.jmh.measurementMillis`, `messaging.jmh.heap`, `messaging.jmh.runtimeInclude`,
`messaging.jmh.saturationInclude`, `messaging.jmh.runtimeResult`, `messaging.jmh.saturationResultPrefix`, and
comma-separated `messaging.jmh.saturationThreads`. The two include properties are Java regular expressions matched
against fully qualified benchmark method names. For example, this selects one runtime and one saturation method while
still allowing both runner methods to complete:

```shell
'-Dmessaging.jmh.runtimeInclude=.*MessagingRuntimeJmhBenchmark\.emitPayload' \
    '-Dmessaging.jmh.saturationInclude=.*MessagingSaturationJmhBenchmark\.messagingEmit'
```

The gRPC streaming benchmark covers the resource-owning server-streaming, client-streaming, and bidirectional APIs,
same-run legacy iterator baselines, mixed new-client/legacy-server and legacy-client/new-server pairs, and a deliberately
CPU-bound slow-consumer bidirectional path. Payloads exercise both sides of the client's readiness threshold. The JSON
result includes GC allocation metrics; compare each resource API method with its `legacy` counterpart for the same payload
size, then use the mixed pairs to attribute a difference to the client or server adapter. The legacy paths collect or eagerly
enqueue a whole stream, while the resource-owning paths apply bounded transport demand. Treat a legacy throughput advantage
as a buffering tradeoff rather than removing readiness checks; normalized allocation does not measure peak retained stream
data. The small-payload cases stream enough messages per RPC to amortize connection setup and keep a full multi-fork run below
ephemeral-port limits. Run a short smoke test with:

```shell
mvn test -Ptests,jmh -pl :helidon-http-http2,:helidon-webclient-grpc,:helidon-webserver-grpc,:helidon-tests-benchmark-jmh \
    -Dtest=GrpcStreamingJmhRunnerTest -Dsurefire.failIfNoSpecifiedTests=false \
    '-Dgrpc.streaming.jmh.include=.*GrpcStreamingJmhBenchmark.*' \
    -Dgrpc.streaming.jmh.warmupIterations=1 -Dgrpc.streaming.jmh.warmupMillis=100 \
    -Dgrpc.streaming.jmh.measurementIterations=1 -Dgrpc.streaming.jmh.measurementMillis=100 -ntp
```

For a full comparison, omit the gRPC JMH iteration and time properties and add
`-Dgrpc.streaming.jmh.forks=3`.

`GrpcTransportCompatibilityJmhBenchmark` uses only raw gRPC handlers and legacy client calls so the identical source
can run on both the pre-change and current trees. It fixes the message count and tests payloads immediately below, at,
and above the 64 KiB framed boundary. Run its per-operation methods with three forks and one thread on both trees. For
the eight-thread comparison, select only `bidirectionalSteadyState`; it keeps one long-lived stream per thread instead
of measuring new TCP connections until the operating system runs out of ephemeral ports. Compare throughput confidence
intervals and `·gc.alloc.rate.norm` from the JSON results. For the one-thread comparison, run:

```shell
mvn test -Ptests,jmh \
    -pl :helidon-http-http2,:helidon-webclient-http2,:helidon-webserver-http2,:helidon-grpc-core,:helidon-webclient-grpc,:helidon-webserver-grpc,:helidon-tests-benchmark-jmh \
    -Dtest=GrpcStreamingJmhRunnerTest -Dsurefire.failIfNoSpecifiedTests=false \
    '-Dgrpc.streaming.jmh.include=.*GrpcTransportCompatibilityJmhBenchmark\.(serverStreaming|clientStreaming|bidirectional|earlyClose)$' \
    -Dgrpc.streaming.jmh.payloadSizes=65530,65531 -Dgrpc.streaming.jmh.forks=3 \
    -Dgrpc.streaming.jmh.threads=1 -Dgrpc.streaming.jmh.warmupIterations=3 \
    -Dgrpc.streaming.jmh.warmupMillis=1000 -Dgrpc.streaming.jmh.measurementIterations=5 \
    -Dgrpc.streaming.jmh.measurementMillis=2000 \
    -Dgrpc.streaming.jmh.result=./target/grpc-transport-baseline-t1.json
```

Run it again in the current tree with the result name changed from `baseline` to `current`. The pre-change transport
cannot complete the 131,072-byte per-operation bidirectional case, so the comparable payload set stops at 65,531.
For concurrent steady-state streaming, run this command in both trees, again changing the result name for the current
tree:

```shell
mvn test -Ptests,jmh \
    -pl :helidon-http-http2,:helidon-webclient-http2,:helidon-webserver-http2,:helidon-grpc-core,:helidon-webclient-grpc,:helidon-webserver-grpc,:helidon-tests-benchmark-jmh \
    -Dtest=GrpcStreamingJmhRunnerTest -Dsurefire.failIfNoSpecifiedTests=false \
    '-Dgrpc.streaming.jmh.include=.*GrpcTransportCompatibilityJmhBenchmark.bidirectionalSteadyState.*' \
    -Dgrpc.streaming.jmh.payloadSizes=65530,65531,131072 -Dgrpc.streaming.jmh.forks=3 \
    -Dgrpc.streaming.jmh.threads=8 -Dgrpc.streaming.jmh.warmupIterations=3 \
    -Dgrpc.streaming.jmh.warmupMillis=1000 -Dgrpc.streaming.jmh.measurementIterations=5 \
    -Dgrpc.streaming.jmh.measurementMillis=2000 \
    -Dgrpc.streaming.jmh.result=./target/grpc-transport-baseline-steady-t8.json
```

## HTTP transport provider dispatch

`HttpTransportMetricsDispatchJmhBenchmark` measures cold, filtered registration attempts through the real HTTP transport
metrics dispatcher. Each producer has a distinct configured registry wrapper and recorder cache; all wrappers unwrap the
same native registry and therefore share one dispatcher. Each transport identifier is used once per iteration. Only the
connection-open counter is selected by name. The provider counts its tag-aware selection calls and returns `false`, so every
attempt exercises queued cold resolution without native meter construction, timers, or percentile computation. This is a
dispatcher comparison, not a measurement of Micrometer registration cost or warmed recording throughput.

The dedicated runner selects only `producerAdmission` and `completeWave`, at one and four producer threads, with 32 and 128
registrations per producer. It uses single-shot iterations with batch size one, three forks, 1,000 warmups, 100 measurements,
and a fixed 1 GiB heap. Setup acquires fresh leases and precomputes identifiers outside timing. `producerAdmission` measures
one producer's batch of connection-open/close callbacks while the provider can drain concurrently. `completeWave` additionally
waits for all producers, all expected provider callbacks, and the final observation dispatcher thread to terminate, including
its outstanding-task accounting. Results are microseconds per producer batch; concurrent complete-wave samples are each
producer's time to the shared completion boundary, not independent waves. Divide admission time by registrations per producer
only when interpreting amortized callback cost.

Every iteration verifies that the number of executed provider callbacks equals the number of attempts. Missing work fails
the run instead of improving the score. Teardown closes every lease, awaits release completion, and closes the owned registry.
The GC profiler includes iteration setup and teardown allocation as well as the measured calls; compare matched configurations
and source-identical harnesses, and do not describe normalized allocation as dispatcher-only allocation.

After installing the repository artifacts, compile and run the ordinary correctness checks without executing JMH:

```shell
mvn verify -Ptests,jmh -pl :helidon-tests-benchmark-jmh -Dtest=HttpTransportMetricsDispatchTest
```

The explicit test selection is required: the `jmh` profile enables test execution in this module. These checks directly invoke
both benchmark paths, cover serial and concurrent producers and fresh iterations, and hold a provider callback while submitting
1,280 cold attempts across five recorder caches. Exactly 1,024 must execute after release. No sockets or containers are used.

Run the timing comparison on the benchmark host using matched build JDKs and artifacts, with identical harness source on the
pre-dispatcher-fix and candidate revisions:

```shell
mvn test -Ptests,jmh -pl :helidon-tests-benchmark-jmh -Dtest=HttpTransportMetricsDispatchJmhRunnerTest
```

The runner writes `target/http-transport-dispatch-jmh-t1.json` and `target/http-transport-dispatch-jmh-t4.json`. Properties
`http.transport.dispatch.jmh.threads`, `http.transport.dispatch.jmh.forks`,
`http.transport.dispatch.jmh.warmupIterations`, `http.transport.dispatch.jmh.measurementIterations`, and
`http.transport.dispatch.jmh.resultPrefix` override the corresponding defaults. Timed waves above the 1,024-action budget,
repeated invocations within an iteration, and modes other than single-shot with batch size one are rejected.

## HTTP/2 bound server responses

`Http2BoundServerJmhBenchmark.downloadBatch` sends requests through a real local server and its bound HTTP/2 writer.
One JMH worker owns one persistent raw HTTP/2 connection. Each invocation completes a batch of either one or four
responses. The four-stream case sends all request headers before reading responses, and a reusable handler barrier
establishes overlapping server handlers on that same connection.

| Scenario | Response bytes | Peer DATA frame limit | Initial stream credit |
| --- | ---: | ---: | ---: |
| `credited16k` | 262,144 | 16,384 | 1,048,576 |
| `stalled16k` | 262,144 | 16,384 | 8,192 |
| `credited1m` | 32,769 | 1,048,576 | 1,048,576 |

Connection credit remains sufficient for the entire batch. In `stalled16k`, the client grants another 8,192 bytes only
after every response reaches the previous credit boundary. Each response therefore requires 31 stream WINDOW_UPDATE
frames. Trial setup additionally verifies that every server handler reaches a native flow-control wait before the first
credit grant. Stack inspection is confined to setup; measured iterations use ordinary credit-driven response processing.
The credited cases do not send stream WINDOW_UPDATE frames. The larger peer-frame case exposes the cost of a bound writer
splitting a 32,769-byte response into 16 KiB fragments despite sufficient credit and a larger negotiated frame limit.

Every operation checks stream IDs, status, complete payload bytes, and END_STREAM. Every server request checks the same
socket identity. Wire buffers and payload-validation arrays are reused, avoiding client buffer allocation for each DATA
frame. `BOUND_SETUP` and `BOUND_ITERATION` diagnostics report DATA-frame counts, stream-credit updates, handler overlap,
and completed batches. Iteration rows distinguish warmup from measurement; use only measurement rows for normalization.

After installing repository artifacts as described above, run from `tests/benchmark/jmh`:

```shell
mvn -B -ntp -Ptests -DskipTests package dependency:build-classpath \
    -Dmdep.outputFile=target/runtime-classpath.txt
java -cp "target/classes:$(cat target/runtime-classpath.txt)" org.openjdk.jmh.Main \
    '.*Http2BoundServerJmhBenchmark.downloadBatch' \
    -p scenario=credited16k,stalled16k,credited1m -p streams=1,4 \
    -t 1 -f 4 -wi 5 -i 8 -w 1s -r 1s -bm thrpt -tu s -foe true \
    -jvmArgs '-Xms1g -Xmx1g -XX:+UseG1GC' -prof gc \
    -rf json -rff target/http2-bound-server.json
```

The class ends in `Benchmark`, so the ordinary method-name-only `JmhTest` baseline runner does not select this parameter
matrix. JMH operations are **batches**: multiply throughput by `streams` for responses/second and divide normalized
allocation by `streams` for bytes/response. Compare exact base and candidate with identical benchmark source, dependency
versions, JVM configuration, and workload parameters. Alternate their fork order and retain all valid forks. Use short
single-fork trials only for functional smoke checks.

Results include the raw client, loopback transport, HPACK, payload validation, server dispatch, handler barrier, and writer
work. The barrier and client credit pacing are part of both variants. More DATA frames add client parsing calls as well as
server work, even though client buffers are reused. GC allocation is a JVM-wide estimate, not server-only allocation.
Use separate matched JFR allocation and scheduling/lock profiles to inspect the server path and distinguish native credit
waits, watchdog workers, and fixture-barrier waits. This workload does not measure TLS, remote-network latency, or gRPC
serialization, and reports no fairness or independent-arrival latency metric.

## Troubleshooting

When tests fails repeatedly without any code change, try regenerating baseline file
with `mvn clean install -Pjmh -Dwebserver.jmh.resetBaseline=true`. If that doesn't help, you can also set different error margin (in
percents) with
`mvn clean install -Pjmh -Dwebserver.jmh.errorMargin=15`.
