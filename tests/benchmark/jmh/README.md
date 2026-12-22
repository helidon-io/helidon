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

Before running a manual module-scoped benchmark command below from a clean checkout, install the repository artifacts from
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

## JDBC batch capture

[`JdbcBatchCaptureJmhBenchmark`](src/main/java/io/helidon/data/jdbc/JdbcBatchCaptureJmhBenchmark.java)
measures batch capture before connection acquisition. Each invocation holds the complete set of captured bindings until
it returns. Trial setup prepares application buffers and named SQL metadata.

| Method | Implementation | Workload |
| --- | --- | --- |
| `productionIndexedBinary` | Production bindings | Repeats the same binary input at multiple indexed markers within each item. |
| `productionNamedBinary` | Production bindings | Binds one binary input to repeated named markers. |
| `indexedBinary` | Legacy control | Repeats the same binary input at multiple indexed markers within each item. |
| `namedBinary` | Legacy control | Binds one binary input to repeated named markers. |
| `indexedScalar` | Legacy control | Repeats an immutable string as a scalar control. |
| `indexedMutatingBinary` | Legacy control | Mutates the final byte of the same array before each indexed bind. |
| `indexedIndependentBinary` | Legacy control | Uses a distinct array for each indexed binary marker. |

The production methods create fresh runtime snapshot state for every invocation and fresh bindings for each row.
Their inputs use distinct arrays across rows, so the binary comparison exercises reuse within a row. The legacy
methods preserve the benchmark-local binding implementation as comparison controls. Production methods include
capture-state overhead, so differences from the legacy controls do not isolate cloning costs alone.

Each item also binds a scalar identifier. The following parameters control the captured inputs:

| Parameter | Default values | Meaning |
| --- | --- | --- |
| `rowCount` | `32` | The number of items captured per invocation. |
| `repetitions` | `1,8` | The number of physical markers for the binary or string input in each item. |
| `payloadBytes` | `64,65536` | The length of each application byte array. This parameter does not affect the string control. |

The default Maven benchmark runners do not select this class. Run it through the JMH command line. From the repository
root, install the prerequisites and build the benchmark:

```shell
mvn -ntp -Ptests,-long-tests -pl tests/benchmark/jmh -am -DskipTests -DskipITs clean install
mvn -ntp -f tests/benchmark/jmh/pom.xml -DskipTests=false \
    -Dtest=JdbcBatchCaptureJmhBenchmarkTest test dependency:build-classpath \
    -Dmdep.outputFile=target/jdbc-batch-capture-classpath
JDBC_BATCH_CLASSPATH="tests/benchmark/jmh/target/classes:$(cat tests/benchmark/jmh/target/jdbc-batch-capture-classpath)"
```

Run all seven methods with the default input parameters, one thread, three forks, a fixed 256 MiB heap, and the GC profiler:

```shell
java -cp "$JDBC_BATCH_CLASSPATH" org.openjdk.jmh.Main \
    '^io\.helidon\.data\.jdbc\.JdbcBatchCaptureJmhBenchmark\.(productionIndexedBinary|productionNamedBinary|indexedBinary|namedBinary|indexedScalar|indexedMutatingBinary|indexedIndependentBinary)$' \
    -t 1 -f 3 -wi 5 -w 1s -i 5 -r 1s -jvmArgs '-Xms256m -Xmx256m' \
    -prof gc -rf json -rff tests/benchmark/jmh/target/jdbc-batch-capture.json
```

Override inputs with options such as `-p rowCount=1,32,128`. To check that the production workloads run, select only
`productionIndexedBinary` and `productionNamedBinary` and use
`-p rowCount=1 -p repetitions=8 -p payloadBytes=64 -f 1 -wi 1 -w 100ms -i 1 -r 100ms`.
Use full runs for performance comparisons. These within-row controls have smaller inputs and separate settings.
Use the cross-row procedure below to validate snapshot reuse across rows.

For comparisons, use identical benchmark source, JDKs, JVM settings, parameters, forks, and iteration settings across
revisions. Rebuild and install the JDBC runtime in each checkout before building its benchmark. Save each revision's JSON
under a separate result name. Use the production methods to compare runtime revisions and the legacy methods as
controls. Both runtime revisions must support the final harness. Changes confined to production snapshot reuse will
not appear in the legacy controls. The legacy baseline file, reset option, and automatic regression checks described
elsewhere in this README do not apply to these direct JMH runs.

JMH reports average microseconds per capture. The GC profiler's `gc.alloc.rate.norm` reports bytes allocated per capture.
For non-empty inputs, divide either number by `rowCount` for the cost per item. Report empty inputs per invocation.
These direct binding measurements include binding creation, capture, completion, and expiry. They preallocate the row
list and exclude public-terminal staging, generated adaptation, submission sizing, JDBC execution, driver buffering,
and transaction completion. Use separate measurements for retained or peak heap usage.

### Binary inputs reused across rows

The cross-row methods compare one unchanged array, distinct arrays with equal contents, and one array mutated before
each row. `payloadBytes` and `rowCount` retain their meanings above. The new `workload` parameter accepts `unchanged`,
`distinct`, or `mutating`. Additional controls are `first`, `last`, `restoring`, `alternating`, `columns` and `scalar`.
Inputs and identifiers are prepared outside measurement. `mutating` writes both boundaries, `first` and `last` change
one boundary, and `restoring` cycles the first byte through 1, 9 and 1. These writes occur inside measurement.
`alternating` visits two independent arrays in turn. `columns` binds an array filled with 7 at position two and an array
filled with 9 at position three on every row in both capture-only and generated execution.
`scalar` binds an unchanged String and supplies a control with no binary snapshots.

| Method | Measured operation |
| --- | --- |
| `crossRowBinary` | Captures indexed bindings independently for each row and returns all captured rows. It excludes generated adaptation and JDBC dispatch. |
| `generatedCrossRowBinary` | Executes the public terminal through a generated repository. Unchanged and mutating single-array inputs use a scalar, non-varargs `byte[]` constant. An identifier iterator performs mutations between rows. Distinct and alternating inputs use a per-row binary source. |
| `generatedCrossRowSource` | Uses a two-source declaration for single-payload binary workloads. Compare its unchanged case with the scalar constant to identify adaptation costs. Column and scalar controls retain their own declarations. |
| `generatedCapturePhase` | Executes the generated terminal while recording elapsed nanoseconds and thread allocation from invocation dispatch through the first connection request. |

For `generatedCapturePhase`, divide `captureNanos` by `captures`, then by the row count, for nanoseconds per row.
Divide `captureBytes` by `allocationReadings`, then by the row count, for allocated bytes per row. Zero successful
allocation readings means the measurement is unavailable. Empty input has no acquisition checkpoint, so use the
primary per-invocation time and GC allocation for that case. Phase instrumentation adds clock and counter reads.
Compare ordinary generated execution separately to assess that instrumentation cost.

The pre-acquisition interval includes generated staging, adaptation, complete runtime capture and result accumulator
setup. The GC profiler covers the complete invocation, including JDBC double dispatch and result handling.
The independent per-row binding control retains its original snapshot policy and serves as an unchanged control when
production capture gains reuse across rows.

The capture-only control calls the per-row bindings directly and preallocates its result list. Production capture grows
its list as it traverses the sources. Use the generated measurements for the complete public execution path, including
that list growth and the generated adapter.

Generated runs accept `configured=false,true` and `batchSize=0,128`. Zero chooses the unsized terminal. The sized
declarations use `@Jdbc.BatchSize(128)`. JDBC doubles observe every identifier and payload boundary, validate physical
binding order and submission sizes, and return exact counts including zero for the first row. Trial setup checks every
payload byte and exercises the scalar constant where applicable as well as the matching source declaration.
Each invocation checks counts, acquisition, cleanup and submission
boundaries. Generated scores include JDBC double dispatch, result construction and total-count reading. They do not
measure database throughput.

After building the classpath above, run the capture and generated methods:

```shell
mkdir -p tests/benchmark/jmh/target/cross-row
java -cp "$JDBC_BATCH_CLASSPATH" org.openjdk.jmh.Main \
    '^io\.helidon\.data\.jdbc\.JdbcBatchCaptureJmhBenchmark\.crossRowBinary$' \
    -p workload=unchanged,distinct,mutating -p rowCount=32,4096 -p payloadBytes=64,65536 \
    -t 1 -f 3 -wi 5 -w 1s -i 5 -r 1s -jvmArgs '-Xms2g -Xmx2g -XX:+UseG1GC' \
    -prof gc -rf json -rff tests/benchmark/jmh/target/cross-row/capture.json
java -cp "$JDBC_BATCH_CLASSPATH" org.openjdk.jmh.Main \
    '^io\.helidon\.data\.jdbc\.JdbcBatchCaptureJmhBenchmark\.generatedCrossRowBinary$' \
    -p workload=unchanged,distinct,mutating -p rowCount=32,4096 -p payloadBytes=64,65536 \
    -p configured=false,true -p batchSize=0,128 \
    -t 1 -f 3 -wi 5 -w 1s -i 5 -r 1s -jvmArgs '-Xms2g -Xmx2g -XX:+UseG1GC' \
    -prof gc -rf json -rff tests/benchmark/jmh/target/cross-row/generated.json
```

Use a new results directory for each comparison. Preserve the source hashes, JDK and JMH versions, complete commands,
logs and per-fork JSON. Run `generatedCrossRowSource` with the same settings as a matched shape control. Do not run builds,
tests or heap profiling concurrently with timed measurements. Inspect individual forks and extend unstable cases.
Divide the primary time and normalized allocation by `rowCount` to report cost per row. Setup avoids allocating unused
distinct buffers for unchanged or mutating input. Consequently, distinct input has a larger application-owned live set.
Report that input footprint separately when comparing retained memory.

For 4,096 rows with a 64 KiB payload, copying every row retains 256 MiB of provider payload before JDBC,
in addition to array headers, bindings, identifiers and source storage. Reuse within one capture reduces an unchanged
scalar constant to one detached 64 KiB payload. Distinct sources and changing values still require separate snapshots.
The 256 MiB heap in the earlier example is too small for the full comparison. Submission size limits JDBC queuing
and does not bound complete capture.

### Inspecting live capture storage

Run heap inspection separately from JMH. The benchmark's main method pauses once after setup and again when the runner
requests its first connection, after complete capture. Its arguments select workload, rows, bytes, configured SQL,
submission size and a new control directory:

```shell
java -Xms2g -Xmx2g -XX:+UseG1GC -cp "$JDBC_BATCH_CLASSPATH" \
    io.helidon.data.jdbc.JdbcBatchCaptureJmhBenchmark \
    unchanged 4096 65536 false 128 tests/benchmark/jmh/target/cross-row/heap-unchanged
```

In a second terminal, wait for `source.ready` in that directory. It contains the JVM PID. Record a live histogram and
heap dump with the matching JDK, then create `source.release`:

```shell
JDBC_BATCH_HEAP=tests/benchmark/jmh/target/cross-row/heap-unchanged
JDBC_BATCH_PID="$(cat "$JDBC_BATCH_HEAP/source.ready")"
jcmd "$JDBC_BATCH_PID" VM.flags > "$JDBC_BATCH_HEAP/vm-flags.txt"
jcmd "$JDBC_BATCH_PID" GC.class_histogram > "$JDBC_BATCH_HEAP/source.histogram"
jcmd "$JDBC_BATCH_PID" GC.heap_dump "$PWD/$JDBC_BATCH_HEAP/source.hprof"
touch "$JDBC_BATCH_HEAP/source.release"
```

Wait for `captured.ready`, repeat the histogram and heap dump using `captured` filenames, then create `captured.release`.
Each checkpoint has a five-minute deadline. Repeat with `distinct` and `mutating` in separate JVMs and control directories.
Include an unsized unchanged control to check that sizing does not change capture retention.

The default histogram and heap-dump commands request collection and describe live heap at their checkpoints. Inspect
the captured `ArrayList`, its backing array, all row `Bind[]` arrays, and their `Bind.value` payloads in an HPROF analyzer.
Separate application arrays from captured copies by their reference paths. Histograms alone cannot establish ownership.
Preserve object counts, payload lengths and VM layout information with the results.

All captured rows remain reachable at this checkpoint, so it exposes their maximum retained snapshot payload
during capture. Report that payload separately from the complete live JVM heap, which includes application buffers and
infrastructure. Neither checkpoint heap usage nor allocated bytes is a measured process heap high-water mark. These
JDBC doubles retain no driver payloads, and the checkpoint precedes all setters and submissions. Do not infer real-driver
memory usage from this experiment.

## JDBC batch results

The batch runtime uses JDBC `executeLargeBatch()` and retains `long` counts. Result
benchmarks use matching reusable `long[]` driver buffers.
`JdbcBatchCaptureJmhBenchmark` keeps its legacy per-row capture control in the
benchmark module. Compare revisions with the same control and JDBC-double harness.

`JdbcBatchResultJmhBenchmark` measures generated `void` and `BatchResult` methods that call `Statement.executeBatch`.
It covers literal and configured SQL with 0, 1, 32, 129, 4096, and 4097 items. Each item binds a string of 48 characters
and a constant integer. Set `batchSize` to zero to select the overload without a size, or to 128 to select the generated
method annotated with `@Jdbc.BatchSize(128)`.

`discarded` calls the generated `void` method and returns a checksum of JDBC bindings, so the benchmark can observe the
work while the batch result stays unused. `inspected` reads the total and every entry. `totalOnly` reads just the total,
and `firstEntry` reads the first entry when present. `repeatedEntries` reads every entry twice and calls `entries()` on
every indexed read. `evidence` creates a fresh accumulator on each invocation to measure how it records counts and freezes
the result, without capture or JDBC dispatch.

The JDBC doubles report zero for the first logical item and one for every later item. They reuse and overwrite a full
submission buffer and prepare any short final buffer outside measurement. Setup checks each count and its input position.
The execution measurements include proxy dispatch and binding costs. Use a separate database workload to measure throughput,
driver memory use, or transaction costs.

Build the matching runtime, generators, and benchmark from the repository root.

```shell
mvn -ntp -Ptests,-long-tests \
    -pl tests/benchmark/jmh -am -DskipTests install
mvn -ntp -f tests/benchmark/jmh/pom.xml \
    dependency:build-classpath -Dmdep.outputFile=target/jdbc-batch-result-classpath
JDBC_BATCH_RESULT_CLASSPATH="tests/benchmark/jmh/target/classes:$(cat tests/benchmark/jmh/target/jdbc-batch-result-classpath)"
java -cp "$JDBC_BATCH_RESULT_CLASSPATH" org.openjdk.jmh.Main \
    '^io\.helidon\.data\.jdbc\.JdbcBatchResultJmhBenchmark\.(discarded|inspected)$' \
    -p rowCount=1,32,4096 -p configured=false,true -p batchSize=0,128 \
    -t 1 -f 3 -wi 5 -w 1s -i 5 -r 1s -foe true \
    -jvmArgs '-Xms2g -Xmx2g -XX:+UseG1GC' -prof gc -rf json \
    -rff tests/benchmark/jmh/target/jdbc-batch-result-baseline.json
```

Measure the selected baseline before changing result storage. Rebuild the changed runtime and rerun the identical benchmark
with the same JDK, payloads, parameters, JVM settings, and measurement options. Use a separate JSON filename for each candidate.
Record source revisions or content hashes for every runtime variant and the unchanged benchmark. When the harness changes,
remeasure the baseline with that harness. Preserve existing local corrections when preparing a comparison baseline.

Divide microseconds per invocation and `gc.alloc.rate.norm` bytes per invocation by `rowCount` to report the cost per item.
Report costs per invocation for empty batches. Check variation across forks and extend runs when results are unstable.
Compare the reading controls as well as `discarded` to see whether a change shifts work to `entries()` or indexed reads.
Use separate measurements for retained or peak heap usage.

Run controls for empty batches and short final submissions with `-p rowCount=0,129,4097`. Before measuring variants,
check that every workload runs with `-f 0 -wi 0 -i 1 -r 20ms`. Use the full measurement settings to compare performance.
Measure the reading controls on small and bulk inputs:

```shell
java -cp "$JDBC_BATCH_RESULT_CLASSPATH" org.openjdk.jmh.Main \
    '^io\.helidon\.data\.jdbc\.JdbcBatchResultJmhBenchmark\.(totalOnly|firstEntry|repeatedEntries)$' \
    -p configured=false -p batchSize=0 -p rowCount=1,4096 -t 1 -f 3 -wi 5 -w 1s -i 5 -r 1s \
    -foe true -jvmArgs '-Xms2g -Xmx2g -XX:+UseG1GC' -prof gc -rf json \
    -rff tests/benchmark/jmh/target/jdbc-batch-reading-baseline.json
```

Run the isolated control separately to avoid repeating it for configuration and submission settings that it does not use:

```shell
java -cp "$JDBC_BATCH_RESULT_CLASSPATH" org.openjdk.jmh.Main \
    '^io\.helidon\.data\.jdbc\.JdbcBatchResultJmhBenchmark\.evidence$' \
    -p configured=false -p batchSize=0 -p rowCount=1,32,4096 -t 1 -f 3 -wi 5 -w 1s -i 5 -r 1s \
    -foe true -jvmArgs '-Xms2g -Xmx2g -XX:+UseG1GC' -prof gc -rf json \
    -rff tests/benchmark/jmh/target/jdbc-batch-evidence-baseline.json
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
