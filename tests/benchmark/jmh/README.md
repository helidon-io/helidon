Benchmarks
---

# JMH

JMH tests are being executed with maven profile `mvn clean install -Pjmh`, baseline result is created if
file `benchmarks/jmh/jmh-baseline.json` doesn't exist. Baseline is used for current result comparison, if regression larger than
error margin(15% by default)
is detected, build fails.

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

## HTTP/2 server writer comparison

`Http2ServerWriterJmhRunnerTest` runs the existing `HttpJmhTest.http2MultiplexedSmallResponse` workload against a
real local server. Each operation makes one synchronous HTTP/2 prior-knowledge GET to `/http2-small`, consumes and
closes the response, and rejects any status other than 200 or body other than the 13 UTF-8 bytes `Hello, World!`.
Response validation is inside the measured operation on both trees; errors fail the run rather than count as throughput.

On the adapted 27.x server, the handler's terminal `send(byte[])` reaches
`Http2ServerStream.writeHeadersWithData` and `Http2Connection.ConnectionWriter.writeHeaders`. This registers a
`Http2OutboundFlowControl.WriteState` and retains it in the server connection writer for failure translation and
cleanup, including when credit is already available. Core owns stalled-fragment observation; no observer is passed
to the combined HEADERS/DATA writer. The 13-byte body stays below the separate-DATA
threshold. The target tree runs its original response path with the same fixture. Synthetic writer benchmarks and
separate-DATA benchmarks do not measure this server lifecycle adaptation.

### Workload and interpretation

- The ordinary baseline runner uses the historical `maxConcurrentStreams=1` default, producing one result per
  benchmark method. This dedicated runner explicitly selects both `1` and `64` and writes separate JMH result files
  instead of using the ordinary runner's method-only baseline map.
- Eight JMH workers share one Helidon client and server per trial. Each worker has at most one outstanding request;
  eight workers do not establish eight simultaneously active server streams.
- `maxConcurrentStreams=1` and `64` are **per-connection limits**, not measured concurrency. The client tries cached
  connections and can create another when no stream slot is available. A shared client does not guarantee a single
  connection. Limit 1 can use multiple connections; limit 64 permits multiplexing but does not prove eight requests
  occupy one connection. Connection count and simultaneous stream occupancy are not instrumented in this fixture.
- Connection setup occurs lazily and can occur during warmup or later if admission, retirement or connection loss
  requires it. Retain the same cache policy and setup on both trees; do not prewarm just one side. Compare baseline
  and candidate **within each limit**. Comparing limits 1 and 64 also changes connection/admission behavior, so it
  cannot isolate writer contention or establish admission fairness. No per-worker starvation metric is collected.
- The workload measures the whole local client, HPACK, loopback TCP transport, server dispatch, response validation
  and cleanup. TLS, remote-network latency, forced flow-control stalls and large responses are outside its scope.
  Changes anywhere in that path can affect the result; it does not isolate the cost of `WriteState` alone.
- Throughput is completed operations/second. Sampled latency is caller-observed microseconds/operation, including
  client admission, and comes from separate trials. Inspect p50/p90/p99/p99.9 and uncertainty; the closed-loop workers
  do not model an independent arrival rate. `gc.alloc.rate.norm` is the GC profiler's bytes/operation for the forked
  JVM, not server-only or writer-only allocation; its thread accounting depends on the JMH/JDK combination.

### Identical overlays and build isolation

For an exact-target comparison, overlay **both** of these files byte-for-byte from the frozen benchmark source into
the target and final combined worktrees, using paths relative to the repository root:

```text
tests/benchmark/jmh/src/main/java/io/helidon/webserver/benchmark/jmh/HttpJmhTest.java
tests/benchmark/jmh/src/test/java/io/helidon/webserver/benchmark/jmh/Http2ServerWriterJmhRunnerTest.java
```

The target `e44b89e5623f5ec5ad6adf6f1b5cef7e2e21b4e2` lacks the parameterized multiplexed method and dedicated runner.
Copying only the runner is insufficient. Copy this README's comparison section for instructions as needed; no POM,
production code or other benchmark overlay is required for this workload. Do not transplant the mixed recovery
commit `145d7a36d98314e811bf7ff33573de6d1d8aa5e1`. Record both source-file hashes, exact target and combined-tree
revisions, dependency identities, JDK/JMH versions, JVM flags, CPU/affinity and host load with the results.

Build and test each tree with the same toolchain/settings and prevent artifacts with identical snapshot coordinates
from substituting the other tree's classes. The direct-Surefire example below uses separate prepared local repositories
with the required artifacts installed. A reactor run without installation is also usable if the actual JMH fork classpath
proves every changed Helidon class comes from the intended checkout; sharing a third-party cache alone does not prove
this. Record artifact/classpath evidence for both runs and use the same preparation strategy on both sides. The module's
`jmh` profile hardcodes `skipTests=false`; do not rely on `-DskipTests` to suppress benchmark execution when that profile
is active. After freezing the overlays, prepare the target's installed artifacts without the `jmh` profile:

```shell
mvn -B -ntp -Ptests -DskipTests -Dmaven.build.cache.enabled=false \
    -Dmaven.repo.local=/tmp/sec78-g9-m2-base \
    -pl tests/benchmark/jmh -am clean install
```

Run the same preparation in the final combined checkout with
`-Dmaven.repo.local=/tmp/sec78-g9-m2-candidate`. These paths can be independent CoW copies of the dependency cache;
all required tree-specific snapshot artifacts must be rebuilt/installed into their corresponding copy. With `-DskipTests`
and no `jmh` profile, preparation compiles test classes without executing the benchmark runners. For compilation-only
preparation with dependencies already installed for that exact tree, `clean test-compile` is sufficient.

Finish **all** integration/repository builds and benchmark compilation before starting any benchmark run.
Run measurements sequentially, with no concurrent builds or benchmarks; run a fresh target baseline and candidate
and repeat in reverse order if run-order effects or variability remain. Earlier short runs are not final-tree evidence.

### Runner settings and commands

The recovered runner writes separate `-thrpt.json`, `-sample.json`, `-thrpt.log` and `-sample.log` files using the
configured result prefix. JSON retains raw iteration results, score confidence intervals, sampled percentiles and GC
metrics; logs retain warmup/measurement output and fork settings. Parent directories must already exist. Use distinct
absolute prefixes for each tree and repetition; existing files are overwritten. Relative paths resolve in the JMH
module. This runner does not use or update the legacy automatic baseline file.

All configurable properties have the prefix `http2.server.writer.jmh.`:

| Suffix | Default | Meaning |
| --- | --- | --- |
| `result` | `target/http2-server-writer-jmh` | Output prefix, without a mode suffix or extension |
| `threads` | `8` | Synchronous JMH workers |
| `forks` | `3` | Fresh JVMs per mode and stream limit |
| `warmupIterations` | `5` | Warmup iterations per fork |
| `warmupMillis` | `2000` | Duration of each warmup iteration |
| `measurementIterations` | `8` | Measurement iterations per fork |
| `measurementMillis` | `3000` | Duration of each measurement iteration |
| `heap` | `1g` | Identical `-Xms` and `-Xmx` appended to each JMH fork's JVM arguments |

The runner always selects both throughput and sample-time modes, both limits 1/64 and the GC profiler. Use identical
property values on both trees. Three forks, five two-second warmups and eight three-second measurements are the starting
evidence settings; inspect stabilization, individual forks and confidence intervals and lengthen/repeat both sides if
needed. Time pressure does not justify reducing evidence settings. Keep the collector and all other fork JVM flags
identical and verify them in the logs/JSON; avoid conflicting inherited heap options.

For the i7-12800H comparison host, pin both runs to logical CPUs 0-11 (the six P-cores with SMT), excluding E-cores
12-19, with `taskset -c 0-11`. Affinity is inherited by the forked JVMs and applies to the client, server and eight JMH
workers together; these are not eight dedicated physical cores. Keep the reported `performance`/`intel_pstate` policy
and other host conditions unchanged, and record them with each run. Adjust this CPU list only for a different host.

After all builds have finished, run this from the target repository root, replacing the absolute paths with its
prepared local repository and an existing results directory. `surefire:test` runs the already compiled runner without
invoking the build lifecycle. The `tests,jmh` profiles enable the benchmark test:

```shell
taskset -c 0-11 mvn -B -ntp -Ptests,jmh -pl tests/benchmark/jmh \
    -Dmaven.repo.local=/tmp/sec78-g9-m2-base \
    -Dmaven.build.cache.enabled=false \
    -Dtest=Http2ServerWriterJmhRunnerTest \
    -Dhttp2.server.writer.jmh.threads=8 -Dhttp2.server.writer.jmh.forks=3 \
    -Dhttp2.server.writer.jmh.warmupIterations=5 -Dhttp2.server.writer.jmh.warmupMillis=2000 \
    -Dhttp2.server.writer.jmh.measurementIterations=8 -Dhttp2.server.writer.jmh.measurementMillis=3000 \
    -Dhttp2.server.writer.jmh.heap=1g \
    -Dhttp2.server.writer.jmh.result=/absolute/path/results/baseline-r1 \
    -l /absolute/path/results/baseline-r1-maven.log surefire:test
```

Then run the identical command in the final combined repository, changing only the prepared local repository to
`/tmp/sec78-g9-m2-candidate` and output paths to `candidate-r1`. Keep those repositories separate and unchanged during measurement. Each
complete run should contain two parameter results per mode, three forks per result and eight measured iterations per
fork, with `gc.alloc.rate.norm` present. Missing results, failed forks or mismatched settings invalidate the pair.

Before evidence runs, execute a separate smoke run on each prepared tree, sequentially after all sources are frozen
and all builds have finished. Use the same command with distinct `baseline-smoke`/`candidate-smoke` output prefixes,
`forks=1`, `warmupIterations=1`, `warmupMillis=100`, `measurementIterations=1` and `measurementMillis=100`, keeping
the heap, workers and limits unchanged. Smoke runs check execution and response validation only; their timings are
not comparison evidence. Restore the full settings above for fresh measured runs.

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

## HTTP/2 header decoding and scheme validation

`Http2HeadersJmhBenchmark` measures pre-encoded HPACK request and response decoding together with semantic validation,
and separately measures URI scheme validation. Requests cover `http`, `https`, and a custom scheme; responses cover
status 200 and 299. The common request fields use static indexes; custom scheme and status 299 values use indexed names
with literal values. The fixtures do not insert dynamic-table entries. Decoding reuses thread-local input buffers and
decoder state, and includes the allocations performed by decoding and validation. Encoding, TCP, TLS, and routing are
outside the measurement.

After preparing repository artifacts, verify the fixtures and run only this benchmark with:

```shell
mvn test -Ptests,jmh -pl tests/benchmark/jmh -Dtest=Http2HeadersJmhFixtureTest
mvn test -Ptests,jmh -pl tests/benchmark/jmh -Dtest=Http2HeadersJmhRunnerTest \
    -Dhttp2.headers.jmh.result=target/http2-headers-jmh.json
```

The runner defaults to one thread, three forks, three 500 ms warmups, five one-second measurements, a fixed 512 MiB heap,
G1 GC, and the GC profiler. Results report average nanoseconds and normalized allocated bytes per operation. The
`http2.headers.jmh.include`, `result`, `forks`, `warmupIterations`, `warmupMillis`, `measurementIterations`, and
`measurementMillis` properties override the corresponding settings.

Compare identical benchmark source on the base and candidate with separate artifact sets and the same environment.
On a base that rejects literal pseudo-header names, select `Http2HeadersJmhFixtureTest#comparableFixtures` for the
fixture check. The default benchmark selection excludes `decodeLiteralRequest`; its raw and Huffman literal-name cases
can be measured separately on the fixed candidate:

```shell
mvn test -Ptests,jmh -pl tests/benchmark/jmh -Dtest=Http2HeadersJmhRunnerTest \
    '-Dhttp2.headers.jmh.include=^io\.helidon\.http\.http2\.Http2HeadersJmhBenchmark\.decodeLiteralRequest$' \
    -Dhttp2.headers.jmh.result=target/http2-literal-headers-jmh.json
```

Do not compare baseline rejection timing with successful candidate decoding as a throughput improvement.

## Troubleshooting

When tests fails repeatedly without any code change, try regenerating baseline file
with `mvn clean install -Pjmh -Dwebserver.jmh.resetBaseline=true`. If that doesn't help, you can also set different error margin (in
percents) with
`mvn clean install -Pjmh -Dwebserver.jmh.errorMargin=15`.
