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

## Adding JMH tests

New JMH tests classes should be created in `benchmarks/jmh/src/main/java/io/helidon/tests/benchmark/jmh/`
with simple name ending with `JMHTest`.

The blocking TLS handshake benchmark measures a fresh TLS 1.3 connection and a small HTTP/1 response.
It runs with `x25519` and includes `X25519MLKEM768` when the configured TLS provider reports support.
Each group runs with the listener using its default TLS parameters and with the listener restricted to
the client's protocol, cipher suite, and group. For hybrid measurements, use a supporting provider,
such as SunJSSE on Oracle JDK 25.0.5 or JDK 27.

```shell
mvn test -Ptests,jmh -pl :helidon-tests-benchmark-jmh -Dtest=TlsBlockingHandshakeJmhRunnerTest
```

`ConnectionKeyJmhTest` compares connection-key hashing, a cache hit with a prebuilt key, and key creation
followed by a cache hit. Each workload uses enabled TLS with provider-default groups and with the ordered
`X25519MLKEM768`, `x25519` group policy. The cache uses `ConcurrentHashMap`, matching the source workloads.
The existing `JunitJmhRunnerTest` campaign discovers these six methods through its `.*JmhTest` include.

## HTTP/2 header decoding and scheme validation

`Http2HeadersJmhBenchmark` measures pre-encoded HPACK request and response decoding together with semantic validation,
and separately measures URI scheme validation. Requests cover `http`, `https`, and a custom scheme; responses cover
status 200 and 299. The common request fields use static indexes; custom scheme and status 299 values use indexed names
with literal values. The initial-header fixtures do not insert dynamic-table entries. Request trailers contain two
ordinary fields; response trailers cover a single `grpc-status` and three trailing metadata fields. Trailer setup
primes the dynamic table once, and the measured blocks reuse those indexed entries without inserting more. Decoding
reuses thread-local input buffers and decoder state, and includes allocations performed by decoding and validation.
Encoding, network, TLS, routing, connection locks, and the complete stream lifecycle are excluded. This is a
decoder/validation microbenchmark, not a full connection or throughput benchmark.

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

For the 4.x baseline lacking `validateTrailers`, overlay the same benchmark, fixtures and runner, then adapt only the
two trailer validation statements in the benchmark: omit `headers.validateTrailers()` in `decodeRequestTrailers`
(retaining `headers.method()`), and replace `headers.validateTrailers()` with `headers.method()` in
`decodeResponseTrailers`. These are the respective baseline call boundaries. Run both `comparableFixtures` and
`trailerFixtures` for the baseline fixture check; the default runner includes both trailer methods. This explicit
adaptation means the validation operations differ, while the encoded workload and harness remain the same.

```shell
mvn test -Ptests,jmh -pl tests/benchmark/jmh '-Dtest=Http2HeadersJmhFixtureTest#comparableFixtures+trailerFixtures'
```

## Troubleshooting

When tests fails repeatedly without any code change, try regenerating baseline file
with `mvn clean install -Pjmh -Dwebserver.jmh.resetBaseline=true`. If that doesn't help, you can also set different error margin (in
percents) with
`mvn clean install -Pjmh -Dwebserver.jmh.errorMargin=15`.
