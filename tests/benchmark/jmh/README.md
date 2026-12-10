Benchmarks
---

# JMH

JMH campaigns run when the Maven `jmh` profile is enabled. `JunitJmhRunnerTest` compares the webserver suite against
`tests/benchmark/jmh/jmh-baseline.json`; `HttpObservationJmhRunnerTest` also compares its HTTP filter/write cases
automatically, using a separate baseline. Both use the shared Java `BaseLine` and `Histogram` infrastructure.

Baseline creation or replacement requires `-Dwebserver.jmh.resetBaseline=true`. Verification fails if a baseline is missing,
incompatible, or lacks any selected method/mode/parameter combination; it never creates or updates a baseline implicitly.
Both runners protect both retained baselines from every configured result output, including cross-runner aliases.
The general and observation baselines must also identify different files.
Baseline and raw-result paths must identify different files; this is checked before JMH opens its outputs, including
relative paths, symbolic links, and hard links. Explicit baseline replacement writes and closes a sibling temporary file,
then atomically replaces the retained snapshot. If atomic replacement is unsupported or publication fails, verification
fails rather than falling back to an unsafe overwrite. Numeric scores and both confidence bounds are required, including
for zero allocation; omitted numbers are not treated as measured zeroes.
Legacy baselines must be regenerated explicitly because they lack mode/parameter/configuration/confidence information.
`webserver.jmh.baseline` selects the general webserver suite's baseline file.

The comparison treats higher throughput and lower average, sampled, or single-shot time as improvements. It retains the
existing timing tolerance: `webserver.jmh.errorMargin`, 15% of the **current** score by default. For these suites, benchmarks
with a GC profiler also compare `gc.alloc.rate.norm` using `webserver.jmh.allocationMargin`, an absolute allowance of
8 B/op by default. These configurable guardrails are not blanket acceptance of smaller regressions. An over-budget mean fails even
when confidence intervals overlap; the failure distinguishes an established regression from an inconclusive comparison
requiring more measurements. Units, mode, JVM/version/options, thread/fork counts, iteration settings, and parameter
coverage must agree. Configuration violations are collected and reported without echoing JVM option values.

Deterministic runner/fixture tests execute with the ordinary `tests` profile. Performance campaigns and comparisons run
automatically for these two suites with `jmh`, on a host with a deliberately established baseline; no separate comparison
command is needed. Other subsystem runners retain their existing behavior.
The profile is not enabled in ordinary PR CI. It uses a separate Surefire JVM for each test class so Helidon bootstrap
in another test cannot install a process-wide serialization filter that blocks JMH communication. Use a controlled
performance host for timing gates.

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

## HTTP filter completion and response byte accounting

`HttpObservationJmhBenchmark` measures the real filter/error-handler dispatch with 0, 1, 4, and 16 pass-through
filters, plus direct, buffered, and flushed/chunked HTTP/1 writes with 32-byte and 16-KiB payloads. It uses real native
requests/responses and a consuming in-memory writer, excluding sockets, client scheduling, and mocks from the measured
operations. Setup checks a completed 200 response and the expected entity before measurement. The GC profiler reports
allocation per operation. These are successful-request hot-path measurements; correctness tests cover failing requests.

`CorsFilterJmhBenchmark` additionally measures an allowed cross-origin OPTIONS request through the actual CORS filter
and native HTTP/1 response completion. Each operation creates a fresh request and response, including requested-URI
processing; setup verifies the allow-origin header and complete 200 response. It shares the in-memory transport fixture,
without sockets or proxy requests. Accepted preflight classification is retained from validation so the filter does not
repeat origin/host normalization. Parameters cover implicit/default-explicit origin ports and an existing before-send
listener, which writes a checked response header. The fallback applies only to an unhandled `NotFoundException`; deliberate
application and registered error-handler responses remain unchanged.

After installing the appropriate baseline webserver and CORS artifacts and other prerequisites, establish a baseline explicitly:

```shell
mvn -ntp -nsu -f tests/benchmark/jmh/pom.xml -Ptests,jmh \
    -Dtest=HttpObservationJmhRunnerTest \
    -Dhttp.observation.jmh.baseline=/path/to/reviewed-http-baseline.json \
    -Dwebserver.jmh.resetBaseline=true test
```

Install the candidate webserver and CORS artifacts, then run the same benchmark code and dependencies against that baseline:

```shell
mvn -ntp -nsu -f tests/benchmark/jmh/pom.xml -Ptests,jmh \
    -Dtest=HttpObservationJmhRunnerTest \
    -Dhttp.observation.jmh.baseline=/path/to/reviewed-http-baseline.json test
```

The second command measures **and checks** timing/allocation for all fourteen cases (four filter counts, six response writes, and four CORS preflights): 28 comparisons. In a full module test
run with `-Ptests,jmh`, Surefire selects this runner automatically alongside the existing runners; `-Dtest` above merely
limits the campaign. Missing baselines fail before the campaign starts. Baseline establishment is explicitly identified
as setup, not regression verification. Keep the baseline outside `target` so `clean` preserves it. The default file is
`http-observation-jmh-baseline.json` in the benchmark module and is ignored by Git.

Use the same machine, JDK, benchmark bytecode, dependency versions, and measurement settings for both campaigns. Install
baseline and candidate webserver/CORS artifacts in turn from their respective checkouts, or use isolated Maven repositories;
Maven dependency selection determines which server is measured. Retain the exact artifacts and raw JMH JSON with the
reviewed result. This runner does not swap artifacts or establish that two separate machines are comparable.

The default campaign uses three JVM forks, five one-second warmup iterations, eight one-second measurement iterations,
one benchmark thread, a fixed 512-MiB heap, and the GC profiler. The properties `http.observation.jmh.forks`,
`http.observation.jmh.threads`, `http.observation.jmh.warmupIterations`, `http.observation.jmh.measurementIterations`, and
`http.observation.jmh.iterationMillis` override measurement settings. `http.observation.jmh.result` selects the raw JSON
output (default `target/http-observation-jmh.json`); `http.observation.jmh.baseline` selects the saved baseline.
Baseline metadata records the settings, parameter values, score units, confidence intervals, and normalized allocation.
Every HTTP observation case requires the allocation measurement; unavailable allocation data fails verification.

Repeat borderline results with the run order reversed on an otherwise idle machine. CPU frequency scaling, thermal drift,
and other workloads affect these microbenchmarks; they do not measure network throughput or tail latency under load.

## Adding JMH tests

New JMH benchmark classes should be created under `src/main/java` using a package appropriate for the subsystem being measured.
Benchmarks that use the legacy webserver baseline runner end with `JmhTest`; subsystem benchmarks can instead provide a dedicated
JUnit runner under `src/test/java`.

Before running any module-scoped benchmark command below from a clean checkout, install the repository artifacts from
the repository root:

```shell
mvn -ntp clean install -DskipTests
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

## Troubleshooting

When comparisons fail, inspect the reported configuration mismatch, budget regression, or inconclusive measurement first.
Repeat measurements on the same idle performance host when appropriate. Replace a baseline only after reviewing and
accepting the change, using `-Dwebserver.jmh.resetBaseline=true`; that invocation establishes a baseline and does not verify
performance against the old one. `webserver.jmh.errorMargin` and `webserver.jmh.allocationMargin` configure the timing
and allocation budgets respectively.
