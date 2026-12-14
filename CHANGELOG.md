
# Changelog

All notable changes to this project will be documented in this file.

This project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

For Helidon 3.x releases please see [Helidon 3.x CHANGELOG.md](https://github.com/helidon-io/helidon/blob/helidon-3.x/CHANGELOG.md)

For Helidon 2.x releases please see [Helidon 2.x CHANGELOG.md](https://github.com/helidon-io/helidon/blob/helidon-2.x/CHANGELOG.md)

For Helidon 1.x releases please see [Helidon 1.x CHANGELOG.md](https://github.com/helidon-io/helidon/blob/helidon-1.x/CHANGELOG.md)

## [4.5.8]

This patch release of Helidon contains important bug fixes and is strongly recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### NOTABLE CHANGES

- TLS key exchange groups can now be configured with `tls.named-groups`, including requiring hybrid post-quantum key exchange with a supporting provider. See [13309](https://github.com/helidon-io/helidon/pull/13309) for more information.
- OIDC cookies now have the `Secure` attribute by default. The browser-facing connection must use HTTPS, including behind a TLS terminator. For local HTTP development only, set `cookie-secure: false`.
- OIDC login now uses the server-derived original request URI rather than a client-supplied `X_ORIG_URI_HEADER`. The URI preserves raw percent encoding and an empty query. Callbacks require the login state cookie and a matching state value.
- OIDC validates inbound token timestamps with five seconds of clock skew by default. Set `jwt-time-skew` between `PT0S` and `PT5M` to adjust the allowance; values outside that range fail configuration.
- HTTP Digest authentication is deprecated and not recommended. This release has additional behavioral changes:
  - HTTP Digest authentication uses a new nonce encryption format. For mixed-version deployments without sticky routing, temporarily enable both `legacy-nonce-encryption` and `legacy-nonce-fallback`. After removing older instances, disable legacy encryption, wait at least one nonce timeout (24 hours by default), and then disable fallback. See the [nonce migration guidance](docs/se/security/providers.md#http-digest-authentication-provider).
  - HTTP Digest credentials must match the raw request path and query, and absolute Digest URIs must match the request origin. HTTP signatures for absolute-form targets must include a signed `host` matching the target authority.
- In the Jersey security integration, an incoming credential header takes precedence over a query parameter mapped to that header, even if the header is empty or malformed. Query credentials no longer modify request headers.
- Static filesystem handlers now reject files beneath hidden directories with `403 Forbidden`. Only the root-level `.well-known/` directory is allowed by default. Use `hidden-paths` to allow additional hidden paths; custom rules replace the default.
- GraphQL mutations submitted using HTTP GET now return `405 Method Not Allowed`. Submit mutations using POST.
- Blocking TLS listeners (`use-nio: false`) now enforce configured protocols, cipher suites, and client authentication. Helidon-generated TLS parameters use server cipher-suite preference on both transports. Review TLS settings, particularly cipher suites for HTTP/2 over TLS 1.2.
- HTTP/2 requests now have a default limit of 1,024 decoded header fields, including pseudo-headers and repeated fields. Adjust `max-header-field-count` if needed. An outbound `flow-control-timeout` now closes the entire connection, including other active streams.
- JSON conversion to `char` or `Character` now requires a string containing exactly one character; empty and multi-character strings are rejected.
- Yasson now uses `org.eclipse.yasson:yasson:3.0.7`. This is a groupID change from the old `org.eclipse:yasson` coordinates.

### CHANGES

- Config: Backport configuration resource and reload bug fixes [c835cb4b26](https://github.com/helidon-io/helidon/commit/c835cb4b26f72a1d77289153e51d0ed2b33ab876)
- Config: Handle bare filenames in filesystem change watching [9e43cb4810](https://github.com/helidon-io/helidon/commit/9e43cb4810ac420e2307ce86e5d15bcca917e72e)
- Dependencies: Upgrade ClassGraph, MongoDB, Yasson and Netty [13288](https://github.com/helidon-io/helidon/pull/13288)
- Dependencies: Upgrade Commons Codec to 1.23.0 [13303](https://github.com/helidon-io/helidon/pull/13303)
- Dependencies: Upgrade jackson-bom from 2.21.8 to 2.21.9 [13227](https://github.com/helidon-io/helidon/pull/13227)
- Dependencies: Upgrade MongoDB driver to 5.15.0 [13249](https://github.com/helidon-io/helidon/pull/13249)
- Dependencies: Upgrade PostgreSQL JDBC driver to 42.7.15 [13267](https://github.com/helidon-io/helidon/pull/13267)
- Dependencies: Upgrade Typesafe Config to 1.4.10 [13149](https://github.com/helidon-io/helidon/pull/13149)
- Docs: Refresh generated configuration references [66e0ab68ba](https://github.com/helidon-io/helidon/commit/66e0ab68ba521d9bdbca961a4280c6d4cdd7279e)
- Docs: Regenerate HTTP signature configuration reference [06d2461fe9](https://github.com/helidon-io/helidon/commit/06d2461fe9f748bd78b76b9f2db687b9f7b07135)
- GraphQL: Reject GraphQL mutations submitted with GET [1de7d6c3c1](https://github.com/helidon-io/helidon/commit/1de7d6c3c11603a12d108be35625a41dbd1236a9)
- GraphQL: Upgrade GraphQL Java and extended scalars [13255](https://github.com/helidon-io/helidon/pull/13255)
- HTTP: Fix writable header iterator advancement and exhaustion [6cf775e08d](https://github.com/helidon-io/helidon/commit/6cf775e08dcddf1eb98b1352ab5b32bcca44abb0)
- HTTP: Pass the trailing-data callback directly to the gzip decoder [bcd792aff2](https://github.com/helidon-io/helidon/commit/bcd792aff2ff804daf6f6aa8e4e045fda881c435)
- HTTP/2: HTTP/2 credit accounting and stream lifecycle fixes [20195d0b3c](https://github.com/helidon-io/helidon/commit/20195d0b3c09d543baf42ab2c36e5dd26cea42a4)
- JSON Schema: Fix JSON schema object type for map properties [13206](https://github.com/helidon-io/helidon/pull/13206)
- JSON: Require single-character JSON values [b005f11a8f](https://github.com/helidon-io/helidon/commit/b005f11a8f0244b1dfbf662b982ffd6f7093bb72)
- JSON: Use structured type names for JSON converter fields [13176](https://github.com/helidon-io/helidon/pull/13176)
- JUnit: Release JUnit class context after test teardown [13264](https://github.com/helidon-io/helidon/pull/13264)
- Security: Apply listener-specific security defaults to shared handlers [a5d58c2980](https://github.com/helidon-io/helidon/commit/a5d58c298067cc9e5c69ae65ae1ee3cb4568fbf0)
- Security: Avoid logging malformed Basic credentials [3a638f1970](https://github.com/helidon-io/helidon/commit/3a638f1970d08758e07cb6c4a86581688da39730)
- Security: Avoid request-time PBKDF2 in HTTP Digest authentication [1a7a79a31b](https://github.com/helidon-io/helidon/commit/1a7a79a31b08a1643fa7f046207b5986e76dda2e)
- Security: Bind HTTP Digest authentication to the request target [24e0b3ad22](https://github.com/helidon-io/helidon/commit/24e0b3ad2285d893b9315126b52a49b875453877)
- Security: Isolate Jersey query tokens from request headers [7f1056af2c](https://github.com/helidon-io/helidon/commit/7f1056af2c5d65a37383b7ec08c4c5e7b1c7a448)
- Security: Make OIDC JWT clock skew configurable [2e8b548c4e](https://github.com/helidon-io/helidon/commit/2e8b548c4e7eda23dd6fd64d7b47fdb954bfb8fa)
- Security: Preserve inherited Jersey audit configuration [8b4f74824b](https://github.com/helidon-io/helidon/commit/8b4f74824b7bc74ba6e8812dd657c3970f368b56)
- Security: Prevent OIDC redirect target spoofing [e9d2ca2cf8](https://github.com/helidon-io/helidon/commit/e9d2ca2cf81fd4569f268dee56757a1a7b9de5fe)
- Security: Secure OIDC cookies by default [da96af22eb](https://github.com/helidon-io/helidon/commit/da96af22eb8855dcc9afc2a0d1a18feb7cdd9d75)
- Security: Separate path-specific MP security cache entries [2ab464cc3b](https://github.com/helidon-io/helidon/commit/2ab464cc3b5ad1b17d6f5903a16c021a7f2259f8)
- Socket: Allow pending writes after a TLS 1.3 peer half-close [13300](https://github.com/helidon-io/helidon/pull/13300)
- Tests: Configure OIDC integration cookies for local HTTP [f3de6439c3](https://github.com/helidon-io/helidon/commit/f3de6439c3ea4438f301312b644ef68765c682a3)
- TLS: Support configurable TLS named groups [13309](https://github.com/helidon-io/helidon/pull/13309)
- WebClient: Reject WebSocket continuations after completed messages [13180](https://github.com/helidon-io/helidon/pull/13180)
- WebServer: Assert abrupt TLS closure after HTTP/2 shutdown abort [438c07fb59](https://github.com/helidon-io/helidon/commit/438c07fb59b41f89cd4828d3c3d3a7d8fd8057c2)
- WebServer: Bound HTTP/2 header allocation lifetime [310a951c47](https://github.com/helidon-io/helidon/commit/310a951c477c8076aa4c094ca1c3255d274021d6)
- WebServer: Count concurrent server-side HTTP/2 resets atomically [9cf2e87ab0](https://github.com/helidon-io/helidon/commit/9cf2e87ab02592ec1f28f677864b3f7af31c94fe)
- WebServer: Deliver HTTP/1 request chunks incrementally [13294](https://github.com/helidon-io/helidon/pull/13294)
- WebServer: Handle interrupted HTTP/2 reset during connection teardown [4693ce46ef](https://github.com/helidon-io/helidon/commit/4693ce46ef2fc87240bcd8579e1b3c34ec1c79ad)
- WebServer: Reject idle HTTP/2 resets before stream admission [c8f0e328aa](https://github.com/helidon-io/helidon/commit/c8f0e328aad890a33dda53a45b58df0fc7120ea2)
- WebServer: Reject static files beneath hidden directories [0f16d744d9](https://github.com/helidon-io/helidon/commit/0f16d744d903cb8dcb326f73648b69cb2433c0d2)
- WebServer: Restore HTTP/2 decoded cleanup after deferred replay [31cf685670](https://github.com/helidon-io/helidon/commit/31cf6856707ea6ee9a36363c2d863d8d61c25cfd)
- WebServer: Return 400 for malformed encoded request bodies [16af463a78](https://github.com/helidon-io/helidon/commit/16af463a78b3292fa16a88f304359a7cd6d4bdcb)
- WebServer: Stop trailing encoded data consumption during HTTP/2 cleanup [6277716281](https://github.com/helidon-io/helidon/commit/62777162818223d6f73f3659538c09ce19b26d82)
- WebServer: Validate HTTP/2 request schemes and authorities [5952caaa5e](https://github.com/helidon-io/helidon/commit/5952caaa5e1473be73296f3c7673f30bda187d97)
- WebSocket: Make WebSocket conversation and origin tests deterministic [13326](https://github.com/helidon-io/helidon/pull/13326)

## [4.5.7]

This patch release of Helidon contains important bug fixes and is strongly recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### NOTABLE CHANGES

- In-memory entity conversion now has a 1 MiB decoded-input limit by default, including strings, byte arrays, JSON, forms, and buffered multipart parts. Streaming reads are unaffected. Applications that materialize larger entities must increase `max-buffered-entity-size` for the affected HTTP protocol or WebClient protocol.
- The deprecated MicroStream integration has been removed. Applications using its cache, CDI, health, or metrics modules must remove or replace those dependencies.
- OpenTelemetry 1.67.0 removed its Zipkin exporter. Applications configured to export spans to Zipkin through OpenTelemetry should migrate to OTLP.

### CHANGES

- Archetypes: Remove deprecated tracing providers from archetypes [13019](https://github.com/helidon-io/helidon/pull/13019)
- Common: Count queued concurrency-limit rejections [12998](https://github.com/helidon-io/helidon/pull/12998)
- Common: Fix exact binary size formatting [13133](https://github.com/helidon-io/helidon/pull/13133)
- Config: Mask escaped configuration observer keys [0a482fb6cd](https://github.com/helidon-io/helidon/commit/0a482fb6cd1c179bff08a7d240cbf59b7069ea54)
- CORS: Fix CORS preflight header list parsing [12923](https://github.com/helidon-io/helidon/pull/12923)
- Data: Redact password and secret properties in JPA DEBUG logs [98be016cd2](https://github.com/helidon-io/helidon/commit/98be016cd2af975c0a0ee9dffd674b251faf7675)
- Declarative Client: Fix declarative client query and optional header generation [13146](https://github.com/helidon-io/helidon/pull/13146)
- Dependencies: Upgrade Handlebars, ASM, Guava, Byte Buddy, mongodb-driver-sync [12910](https://github.com/helidon-io/helidon/pull/12910)
- Dependencies: Upgrade jackson-bom from 2.21.7 to 2.21.8 [12874](https://github.com/helidon-io/helidon/pull/12874)
- Dependencies: Upgrade Micrometer, Hibernate Validator, and PostgreSQL [13081](https://github.com/helidon-io/helidon/pull/13081)
- Dependencies: Upgrade netty-bom from 4.1.139.Final to 4.1.140.Final [13045](https://github.com/helidon-io/helidon/pull/13045)
- Docs: Refresh generated static-content configuration reference [17ca01c5d4](https://github.com/helidon-io/helidon/commit/17ca01c5d49a20fdc9feccfedfb5ecb61fb341ba)
- Fault Tolerance: Make timeout monitor tests portable across JDK thread states [12881](https://github.com/helidon-io/helidon/pull/12881)
- gRPC: Align gRPC transport-close writer assertions [12945](https://github.com/helidon-io/helidon/pull/12945)
- HTTP: Fix zero cookie max age serialization [13023](https://github.com/helidon-io/helidon/pull/13023)
- HTTP: Limit decoded entities materialized in memory [e034a0456a](https://github.com/helidon-io/helidon/commit/e034a0456add05181fa8ac6f269499f8575af9a0)
- HTTP: Preserve quoted semicolons in content disposition parameters [13112](https://github.com/helidon-io/helidon/pull/13112)
- JSON: Fix JSON parser array tokens and stream buffer handling [13075](https://github.com/helidon-io/helidon/pull/13075)
- JSON: Sanitize generated JSON converter identifiers [13126](https://github.com/helidon-io/helidon/pull/13126)
- JSON Schema: Support enum and time properties in JSON Schema [13101](https://github.com/helidon-io/helidon/pull/13101)
- JUnit: Fix JUnit test context AutoCloseable compatibility [12934](https://github.com/helidon-io/helidon/pull/12934)
- Media: Decode multipart Content-Disposition parameters as UTF-8 [13085](https://github.com/helidon-io/helidon/pull/13085)
- Media: Preserve empty form parameter values [13077](https://github.com/helidon-io/helidon/pull/13077)
- MicroStream: Remove deprecated MicroStream integration [12879](https://github.com/helidon-io/helidon/pull/12879)
- Native Image: Fix annotation analyzer initialization in native images [13041](https://github.com/helidon-io/helidon/pull/13041)
- Security: Authenticate original JWE headers and validate content keys [98fc79b39e](https://github.com/helidon-io/helidon/commit/98fc79b39e708aa16b01be9efa805baeb4b8cc00)
- Security: Redact security data from trace logs [c069c31ff2](https://github.com/helidon-io/helidon/commit/c069c31ff2190ffc358dc2a1f1c374ae4aed2784)
- Service Registry: Preserve service dependencies during shutdown [12861](https://github.com/helidon-io/helidon/pull/12861)
- Socket: Preserve zero bytes during idle socket monitoring [12939](https://github.com/helidon-io/helidon/pull/12939)
- Telemetry: Adopt OpenTelemetry 1.67.0 and remove use of its now-deleted Zipkin exporter [13090](https://github.com/helidon-io/helidon/pull/13090)
- Telemetry: Stabilize OpenTelemetry HTTP metrics test and avoid duplicate SDK creation [12878](https://github.com/helidon-io/helidon/pull/12878)
- Telemetry: Warn once for deprecated telemetry span settings [13054](https://github.com/helidon-io/helidon/pull/13054)
- WebClient: Fix HTTP/1 response framing and completion [d6ec3c8243](https://github.com/helidon-io/helidon/commit/d6ec3c8243b7b0d1deb38e83bdc61ea1bf984eec)
- WebClient: Fix redirects to hosts containing underscores [12960](https://github.com/helidon-io/helidon/pull/12960)
- WebClient: Preserve WebClient request targets [13116](https://github.com/helidon-io/helidon/pull/13116)
- WebClient: Reset the port when a network-path URI replaces the request authority [13073](https://github.com/helidon-io/helidon/pull/13073)
- WebServer: Configure request method in closed-buffer response test [528705470c](https://github.com/helidon-io/helidon/commit/528705470cad3b86b5c70f25ce2de15e3eeb125b)
- WebServer: Prevent static content temporary file leaks [b7b9680dcf](https://github.com/helidon-io/helidon/commit/b7b9680dcff3485a2e587eece45fdf75ebb43b7e)

## [4.5.6]

This patch release of Helidon contains important bug fixes and is strongly recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### CHANGES

- Archetypes: Update archetype option descriptions [12611](https://github.com/helidon-io/helidon/pull/12611)
- Build: Add Dependabot updates for Jackson, Netty, and SnakeYAML [12568](https://github.com/helidon-io/helidon/pull/12568)
- Build: Cache JDK installations across CI jobs [12631](https://github.com/helidon-io/helidon/pull/12631)
- Build: Update scripts to unset CDPATH [12629](https://github.com/helidon-io/helidon/pull/12629)
- Build: Upgrade Helidon build-tools to 4.0.31 [12763](https://github.com/helidon-io/helidon/pull/12763)
- Codegen: Escape generated annotation string literals [12803](https://github.com/helidon-io/helidon/pull/12803)
- Common: Enforce throughput token-bucket capacity [e03f7f9fa7](https://github.com/helidon-io/helidon/commit/e03f7f9fa782ecbba918a1423e5a92d168bdf08f)
- Common: Remove built-in String-to-Class mapping [f41687e231](https://github.com/helidon-io/helidon/commit/f41687e2314d673dfe75a71ed9b03dae0f590cae)
- CORS: Apply CORS rules to opaque origins [0961a044a0](https://github.com/helidon-io/helidon/commit/0961a044a0edb1bfce886004ec4a9e41e5bb7fed)
- Dependencies: Bump io.netty:netty-bom in /dependencies [12757](https://github.com/helidon-io/helidon/pull/12757)
- Dependencies: Bump org.yaml:snakeyaml from 2.6 to 2.7 in /dependencies [12723](https://github.com/helidon-io/helidon/pull/12723)
- Dependencies: Upgrade Jackson, MongoDB driver, OpenNLP override, and Micrometer Prometheus [12619](https://github.com/helidon-io/helidon/pull/12619)
- Dependencies: Upgrade jaxb to 4.0.9 [12635](https://github.com/helidon-io/helidon/pull/12635)
- Docs: Complete generated OIDC configuration reference [c68b5220c1](https://github.com/helidon-io/helidon/commit/c68b5220c1387085f2a15d3ac773c2d598d459f2)
- Docs: Update Jaeger 2 OTLP documentation [12638](https://github.com/helidon-io/helidon/pull/12638)
- Eureka: Fix Eureka registration readiness [12745](https://github.com/helidon-io/helidon/pull/12745)
- Fault Tolerance: Fix fault tolerance config bootstrap [12749](https://github.com/helidon-io/helidon/pull/12749)
- gRPC: Fix gRPC URI retry test and failed-start cancellation [12664](https://github.com/helidon-io/helidon/pull/12664)
- gRPC: Propagate gRPC deadlines [12652](https://github.com/helidon-io/helidon/pull/12652)
- Health: Omit sensitive details from health responses [865ed2d25f](https://github.com/helidon-io/helidon/commit/865ed2d25f4963792a5c3d834a5b28d9608c0e27)
- HTTP: Fix malformed HTTP method error handling [12767](https://github.com/helidon-io/helidon/pull/12767)
- HTTP: Preserve absolute-form scheme and authority in HTTP/1 requested URI [f1127cd137](https://github.com/helidon-io/helidon/commit/f1127cd137e533b7fd9b1ebce13e4080efb0b67a)
- HTTP: Prevent internal details in error responses [d9fc57120e](https://github.com/helidon-io/helidon/commit/d9fc57120e778f0d41d2394209ebc98f86c3146b)
- HTTP/2: Limit HTTP/2 header table growth [c8a0e75b75](https://github.com/helidon-io/helidon/commit/c8a0e75b75c6d605f584b5202199cbfe7f752f23)
- HTTP/2: Prevent reuse of HTTP/2 connection window credit [6096ac1415](https://github.com/helidon-io/helidon/commit/6096ac1415190402f6b809510c28e7945db7e533)
- HTTP/2: Wait for h2spec report generation before copying results [12645](https://github.com/helidon-io/helidon/pull/12645)
- JSON: Preserve delimiters after JSON double parsing [12792](https://github.com/helidon-io/helidon/pull/12792)
- LRA: Avoid serializing unexpected LRA participant errors [664f801c1b](https://github.com/helidon-io/helidon/commit/664f801c1b9ccba0d4fa1d3adbe6f488ceab937f)
- LRA: Make IPv6 coordinator test deterministic [25a0337929](https://github.com/helidon-io/helidon/commit/25a03379299564e10f6640688f3d560e4c817834)
- LRA: Require canonical LRA participant callback URL [00cb3575f9](https://github.com/helidon-io/helidon/commit/00cb3575f913a151542ac8e42916a14eb8768b06)
- Security: Avoid exposing authentication credentials in diagnostics [401e09cd75](https://github.com/helidon-io/helidon/commit/401e09cd75e3ef8747cd098857ec78bcdce1368c)
- Security: Avoid exposing Google token verification details [92d7b94e49](https://github.com/helidon-io/helidon/commit/92d7b94e499db5efce46783d345ed9b1a5b52bdc)
- Security: Avoid exposing mismatched authorization headers [f2311352ce](https://github.com/helidon-io/helidon/commit/f2311352ce9748ccb699adc66a8fc5b5deb11d32)
- Security: Honor security annotations on resource implementations [b0ab862ba0](https://github.com/helidon-io/helidon/commit/b0ab862ba0691202ca2649f4814cd8162b84ce79)
- Security: Preserve discovered OIDC URIs in the security environment [fc5210e3b6](https://github.com/helidon-io/helidon/commit/fc5210e3b64936a89ec6b2550f94ef90bacbb78e)
- Security: Restrict dynamically discovered OIDC frontend origins [678c089d66](https://github.com/helidon-io/helidon/commit/678c089d663982465993b3a79fc85c238308a9ef)
- Socket: Preserve first application write during TLS handshake [12756](https://github.com/helidon-io/helidon/pull/12756)
- Telemetry: Correct OpenTelemetry module metadata [12661](https://github.com/helidon-io/helidon/pull/12661)
- Vault: Prevent Vault credentials from crossing redirect origins [e47e0b481d](https://github.com/helidon-io/helidon/commit/e47e0b481d744b631eb9c26851fb61ca3b80f5ab)
- WebClient: Fix WebClient telemetry request duration units [12740](https://github.com/helidon-io/helidon/pull/12740)
- WebClient: Make round-robin DNS cache bounded and thread safe [a3866f5c59](https://github.com/helidon-io/helidon/commit/a3866f5c590fb69bd606d2fe72a7cb294e581c4f)
- WebClient: Preserve WebClient registered-name authorities [4cc1428ce5](https://github.com/helidon-io/helidon/commit/4cc1428ce5a54b5e71430885b74b924432bee279)
- WebClient: Stream HTTP/1 response chunks incrementally [46ebf5629a](https://github.com/helidon-io/helidon/commit/46ebf5629ab7bf5b00f0e156df6f7bede7541fb6)
- WebClient: Validate HTTP/1 response chunk delimiters [f98712b99b](https://github.com/helidon-io/helidon/commit/f98712b99b114ca4023d4c80540ae4bca136ec08)
- WebServer: Avoid duplex deadlock in output stream framing tests [12670](https://github.com/helidon-io/helidon/pull/12670)
- WebServer: Preserve response headers across status changes [12818](https://github.com/helidon-io/helidon/pull/12818)
- WebSocket: Bound WebSocket client frame payloads [2ce346bcb5](https://github.com/helidon-io/helidon/commit/2ce346bcb537c9b8b7667a471f327d8645696012)
- WebSocket: Keep WebSocket listener errors out of close reasons [72a0749871](https://github.com/helidon-io/helidon/commit/72a0749871f905f23324956d29f3a26e52e9f0ee)
- WebSocket: Use typed WebSocket client frame sizes [abeb809cc2](https://github.com/helidon-io/helidon/commit/abeb809cc24be06bb8230b9529b8b421d4adb36b)

## [4.5.5]

This patch release of Helidon contains important bug fixes and is strongly recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### NOTABLE CHANGES

- WebServer listeners can opt into case-sensitive HTTP/1.1 and HTTP/2 method parsing with
  `case-sensitive-methods: true`. Compatibility normalization remains the default. We recommend enabling the option and
  updating ordinary built-in method names in configuration to their standard uppercase form, such as `GET` instead of
  `get`, to align applications with future Helidon versions.

### CHANGES

- Builders: Enforce HTTP header size limits consistently [b17e082484](https://github.com/helidon-io/helidon/commit/b17e082484c8066305da5bcbf0cc7d7c9504302b)
- Common: Add non-mutating LRU cache lookup [12381](https://github.com/helidon-io/helidon/pull/12381)
- Common: Fix byte-range sends and buffer diagnostics [12574](https://github.com/helidon-io/helidon/pull/12574)
- Common: Protect cached HTTP header bytes [30fbcfaaf4](https://github.com/helidon-io/helidon/commit/30fbcfaaf4b03d06f78d969242e7029ec603113f)
- Common: Validate custom HTTP status reason phrases [060ed6d755](https://github.com/helidon-io/helidon/commit/060ed6d7555b4115ee875fd52e505288c881a11c)
- CORS: Restore default-port CORS origin matching [12512](https://github.com/helidon-io/helidon/pull/12512)
- DBClient: Validate MongoDB numeric statement parameters [32eac7a31c](https://github.com/helidon-io/helidon/commit/32eac7a31c3af1061669a3eaabb2369dc9f44623)
- gRPC: Make gRPC deframing independent of HTTP/2 DATA boundaries [9a48497f58](https://github.com/helidon-io/helidon/commit/9a48497f5841cbdfa2294cfcd5091cf331b57277)
- HTTP: Fix HTTP parsing and redirect handling [12532](https://github.com/helidon-io/helidon/pull/12532)
- JSON: Bound JSON BigInteger materialization [a7b595aa8a](https://github.com/helidon-io/helidon/commit/a7b595aa8ae56c359a403d84ca5a18c9633bb6f5)
- LC4J: Bump LangChain4j to 1.18.1 [12252](https://github.com/helidon-io/helidon/pull/12252)
- LRA: Fix LRA coordinator target validation [d7fdfc9818](https://github.com/helidon-io/helidon/commit/d7fdfc98185076c86e769f1521a917760e656f4d)
- Metrics: Mark metrics.prometheus.histogramFlavor as deprecated [12496](https://github.com/helidon-io/helidon/pull/12496)
- Neo4j: Enable Neo4j hostname verification by default [fdd0dc1d15](https://github.com/helidon-io/helidon/commit/fdd0dc1d15b7c88bb13064783e3d1dd4cc521067)
- OCI: Support OCI-managed private-key certificate bundles [12297](https://github.com/helidon-io/helidon/pull/12297)
- Security: Honor path-specific MP security configuration [7423801034](https://github.com/helidon-io/helidon/commit/74238010342fc093eff584b5467df8016dc222a6)
- Security: Preserve subject types in IDCS role mapping [522d4d51bb](https://github.com/helidon-io/helidon/commit/522d4d51bbfe45d4fba37562198c52fde89b18bf)
- Telemetry: Allow MP Telemetry span to include response write [12350](https://github.com/helidon-io/helidon/pull/12350)
- WebClient: Normalize WebClient URI schemes before transport selection [1ac526ecdb](https://github.com/helidon-io/helidon/commit/1ac526ecdb83aa2cdfc4aa063c68e32075e1ae9a)
- WebClient: Use cached shared header constants [12396](https://github.com/helidon-io/helidon/pull/12396)
- WebServer: Clamp static content byte ranges [d210b03e4e](https://github.com/helidon-io/helidon/commit/d210b03e4e81dc2a02fe1934fbed6282bbdcef5c)
- WebServer: Harden PROXY protocol trusted proxy handling [29a4743ab4](https://github.com/helidon-io/helidon/commit/29a4743ab4a15f5641f5f49162daf41727d16cd1)
- WebServer: Keep selected PROXY handling within the method length limit [123093956f](https://github.com/helidon-io/helidon/commit/123093956fe9073da3981ee86ac10fc6657b3577)
- WebServer: Log expected WebServer connection termination at trace [12541](https://github.com/helidon-io/helidon/pull/12541)
- WebSocket: Limit buffered WebSocket message size [3ffd517479](https://github.com/helidon-io/helidon/commit/3ffd5174799ec86082b9d8182dd027989d77aa9b)
- WebServer: Preserve case-sensitive HTTP request methods [0ac0cef846](https://github.com/helidon-io/helidon/commit/0ac0cef846a20164bd95af1e57da8fbf73ebb639)
- Dependencies: Upgrade Netty to 4.1.138.Final [12566](https://github.com/helidon-io/helidon/pull/12566)
- Dependencies: Upgrade Protobuf to 4.36.0 [12394](https://github.com/helidon-io/helidon/pull/12394)
- Docs: Backport documentation release and Javadoc fixes [12475](https://github.com/helidon-io/helidon/pull/12475)
- Docs: Document application.yaml as a default MP Config source [12559](https://github.com/helidon-io/helidon/pull/12559)
- Docs: Fix config docs logging initialization [12501](https://github.com/helidon-io/helidon/pull/12501)
- Docs: Regenerate configuration reference for selected fixes [4067b0ae08](https://github.com/helidon-io/helidon/commit/4067b0ae0822eec6144bd42fc3cc4fbbb4873d9a)
- Build: Fix Maven Invoker split repository handling [12516](https://github.com/helidon-io/helidon/pull/12516)
- Build: Fix SCM connection URL in parent pom [12563](https://github.com/helidon-io/helidon/pull/12563)
- Build: When building examples use helidon-N.x branch and update version [12474](https://github.com/helidon-io/helidon/pull/12474)

## [4.5.4]

This patch release of Helidon contains important bug fixes and is strongly recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### NOTABLE CHANGES

Helidon's OpenTelemetry Zipkin exporter integration is deprecated. Users should move to the OTLP exporter. See [12318](https://github.com/helidon-io/helidon/pull/12318)

### CHANGES

- Config: Support char[] in @Configuration.Value injection [12303](https://github.com/helidon-io/helidon/pull/12303)
- Telemetry: Deprecate OpenTelemetry Zipkin exporter in Helidon [12318](https://github.com/helidon-io/helidon/pull/12318)
- Validation: Fix nullable cascading validation [12376](https://github.com/helidon-io/helidon/pull/12376)
- WebServer: Close HTTP/1.1 connections after Connection: close [12326](https://github.com/helidon-io/helidon/pull/12326)
- WebServer: Reject relative HTTP/1.1 origin-form request-targets with 400 [12329](https://github.com/helidon-io/helidon/pull/12329)
- Security: Avoid CDI tracing lookup during OIDC metadata load [12286](https://github.com/helidon-io/helidon/pull/12286)
- Dependencies: Upgrade Jackson to 2.21.6. [12306](https://github.com/helidon-io/helidon/pull/12306)
- Dependencies: Upgrade OCI SDK to 3.95.0 [12336](https://github.com/helidon-io/helidon/pull/12336)
- Tests: IDCS startup test module version [12311](https://github.com/helidon-io/helidon/pull/12311)

## [4.5.3]

This patch release of Helidon contains important bug fixes and is strongly recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### NOTABLE CHANGES

- LRA participant callback URLs must now come from trusted configuration. Applications with JAX-RS or non-JAX-RS participant callbacks must configure `mp.lra.participant.url`; JAX-RS participant callbacks exposed through multiple application roots, named listeners, or external paths must also configure matching `mp.lra.participant.endpoints` entries. Non-JAX-RS callbacks additionally require `lra.participant.non-jax-rs.callback-auth.secret`; use `lra.participant.non-jax-rs.callback-auth.compatibility-mode` only temporarily during a rolling upgrade as described in the LRA documentation.
- Helidon JSON parsers now reject documents containing more than 1,000 nested object and array structures.
- WebServer PROXY protocol support now requires explicit trusted proxy configuration. Existing users of `enable-proxy-protocol: true` or programmatic `enableProxyProtocol(true)` must configure `proxy-protocol.trusted-proxies`; use `proxy-protocol.trusted-proxies.allow.all: true` only when every peer that can connect to the listener is trusted to send proxy protocol headers. The `enable-proxy-protocol` option is deprecated. When PROXY protocol data is accepted, Helidon replaces client-supplied `X-Forwarded-For` and `X-Forwarded-Port` request headers with the PROXY source address and destination port, when available.

### CHANGES

- Build: Add Apple Silicon support to the ShellCheck script [12233](https://github.com/helidon-io/helidon/pull/12233)
- Build: Stabilize Maven installation caching [12216](https://github.com/helidon-io/helidon/pull/12216)
- Config: Balance Javadoc HTML in generated config schema descriptions [12213](https://github.com/helidon-io/helidon/pull/12213)
- Dependencies: Force upgrade OpenNLP Tools to 2.5.11 and update Dependency-Check [12230](https://github.com/helidon-io/helidon/pull/12230)
- Dependencies: Upgrade Netty to 4.1.137.Final [12269](https://github.com/helidon-io/helidon/pull/12269)
- Dependencies: Upgrade PostgreSQL JDBC driver to 42.7.13 [12201](https://github.com/helidon-io/helidon/pull/12201)
- Docs: Convert documentation source from AsciiDoc to Markdown [12220](https://github.com/helidon-io/helidon/pull/12220)
- Docs: Fix unresolved placeholder in the metrics guide [12235](https://github.com/helidon-io/helidon/pull/12235)
- HTTP: Skip unsupported HTTP/2 settings values [12278](https://github.com/helidon-io/helidon/pull/12278)
- JSON: Limit parser nesting depth [48c331fcab](https://github.com/helidon-io/helidon/commit/48c331fcab1ff79b8ebf57f4ac6bf77e4c62228b)
- LRA: Authenticate non-JAX-RS participant callbacks [d0ebe4e55f](https://github.com/helidon-io/helidon/commit/d0ebe4e55f08e423b5fb4383c0d4d0d99129735d)
- LRA: Clarify coordinator test-only scope [7bf39bcb09](https://github.com/helidon-io/helidon/commit/7bf39bcb09d219b5df5424310b7a9e80d9440f8f)
- Metrics: Restrict non-standard HTTP method usage [12245](https://github.com/helidon-io/helidon/pull/12245)
- Tracing: Register the Jersey client filter only when CDI can resolve the Helidon tracer [12212](https://github.com/helidon-io/helidon/pull/12212)
- WebClient: Fix resolved URI query parameters [12228](https://github.com/helidon-io/helidon/pull/12228)
- WebServer: Require trusted proxies for PROXY protocol support

## [4.5.2]

This patch release of Helidon contains important bug fixes and is strongly recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### NOTABLE CHANGES

The OIDC security provider has been updated to support compression of token cookies. This is enabled
by default for `server-type=idcs` and disabled by default for other server types. For more information
see [PR 12218](https://github.com/helidon-io/helidon/pull/12218).

### CHANGES

- Metrics: Support OpenTelemetry HTTP server metrics semantic conventions from MP [12070](https://github.com/helidon-io/helidon/pull/12070)
- Security: OIDC cookie compression [12218](https://github.com/helidon-io/helidon/pull/12218)
- Security: Preserve OIDC authorization and logout endpoint query parameters [12207](https://github.com/helidon-io/helidon/pull/12207)
- Security: Use request scheme for WebClient security transport [12203](https://github.com/helidon-io/helidon/pull/12203)
- Tests: Use stable Eclipse URLs for Jakarta EE TCK downloads [12191](https://github.com/helidon-io/helidon/pull/12191)

## [4.5.1]

This patch release of Helidon contains important bug and security fixes and is strongly recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### NOTABLE CHANGES

- GraphQL requests now require authentication by default and query depth and complexity are limited by default. Set `graphql.permit-all` to `true` to restore unauthenticated access, and tune `graphql.max-query-depth` and `graphql.max-query-complexity` when applications intentionally accept larger queries.
- OIDC access-token cookies are now encrypted by default, and unknown tenant IDs are rejected by default. Rolling upgrades can temporarily disable cookie encryption with `cookie-encryption-enabled: false`; set `fallback-to-default-tenant-enabled: true` only when unknown tenants should retain the previous fallback behavior.
- WebClient now strips cookies as well as authorization headers on cross-origin redirects, and rejects cross-origin `307` and `308` redirects that would replay a request entity. Set `follow-cross-origin-entity-redirects: true` only for trusted redirect targets that require the previous behavior.
- Config observer secret masking now covers additional common secret names.
- Password-encrypted OIDC cookies and Config Vault values now use versioned ciphertext, and the default PBKDF2 iteration count used by SymmetricCipher increased from 10,000 to 600,000. OIDC users should use legacy-cookie-encryption and legacy-cookie-fallback during rolling migration; Config Vault provides legacy-encryption and legacy-fallback. Direct SymmetricCipher users must explicitly decrypt data using the previous 10,000-iteration setting and migrate it.

### CHANGES

- Codegen: Fix API stability record constructor processing [12133](https://github.com/helidon-io/helidon/pull/12133)
- Config: Expand config observer secret masking defaults [c962284df0](https://github.com/helidon-io/helidon/commit/c962284df068a9b9225957c4f38c3c7f5d69601e)
- Config: Fix HOCON included self-reference resolution [12120](https://github.com/helidon-io/helidon/pull/12120)
- Config: Preserve generic config value mapper types [12137](https://github.com/helidon-io/helidon/pull/12137)
- Declarative: Fix inherited declarative contract annotations [12122](https://github.com/helidon-io/helidon/pull/12122)
- Declarative: Fix missing request entity handling [12148](https://github.com/helidon-io/helidon/pull/12148)
- Declarative: Fix `ServerResponse` handling [12145](https://github.com/helidon-io/helidon/pull/12145)
- Dependencies: Upgrade Handlebars to 4.5.2 and Micrometer to 1.15.12 [12129](https://github.com/helidon-io/helidon/pull/12129)
- Dependencies: Downgrade Jersey MP Rest Client to 3.1.10 [12181](https://github.com/helidon-io/helidon/pull/12181)
- Dependencies: Upgrade Jackson to 2.21.5 and Parsson to 1.1.9 [12168](https://github.com/helidon-io/helidon/pull/12168)
- Dependencies: Upgrade Log4j to 2.25.5 [12175](https://github.com/helidon-io/helidon/pull/12175)
- GraphQL: Fix query depth and complexity limits [00c924ea91](https://github.com/helidon-io/helidon/commit/00c924ea915b18bcf52c4c73631b7e72b37a75ce)
- GraphQL: Remove the invalid MP flavor from the WebServer GraphQL module [12084](https://github.com/helidon-io/helidon/pull/12084)
- GraphQL: Require authentication by default [c91e6096fb](https://github.com/helidon-io/helidon/commit/c91e6096fbd5921e4c5986a0f3d3ea7c83cf5df2)
- HTTP/2: Fix split header block serialization [12139](https://github.com/helidon-io/helidon/pull/12139)
- HTTP/2: Reject oversized initial window sizes [885f0110d9](https://github.com/helidon-io/helidon/commit/885f0110d9a071119eebc2273031c9cc99b855d8)
- Jersey: Fix multipart boundary handling [12155](https://github.com/helidon-io/helidon/pull/12155)
- JSON: Defer number replay token derivation [12165](https://github.com/helidon-io/helidon/pull/12165)
- JSON: Reject null object keys [12163](https://github.com/helidon-io/helidon/pull/12163)
- Metrics: Update metrics factory documentation [12138](https://github.com/helidon-io/helidon/pull/12138)
- MicroProfile: Fix Fault Tolerance request scope retention [12154](https://github.com/helidon-io/helidon/pull/12154)
- Security: Encrypt OIDC access-token cookies by default [8f186102e7](https://github.com/helidon-io/helidon/commit/8f186102e7be7417c76721d75a1e5d9b851d9114)
- Security: Redact IDCS application access tokens from logs [32dcf288a1](https://github.com/helidon-io/helidon/commit/32dcf288a114e010f6faffdc9c1cef32b9836600)
- Security: Reject unknown OIDC tenants before metadata discovery [1289a24ae3](https://github.com/helidon-io/helidon/commit/1289a24ae386f0957d209a53e473e8581bf7ff21)
- WebClient: Block cross-origin redirect entity replay by default [a5f602d463](https://github.com/helidon-io/helidon/commit/a5f602d46326216e39ccc46cda5b2c3578071e9c)
- WebClient: Stop propagating cookies across redirect origins [76a48d6c49](https://github.com/helidon-io/helidon/commit/76a48d6c492c4ccf3917bd8c3552a4d96fa933e3)

## [4.5.0]

This release of Helidon contains important bug, security and performance fixes and is strongly recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### NOTABLE CHANGES

- Config: Hardened shared-secret configuration value encryption. New encrypted config values should use the `${ENC=...}` format generated with the `helidon-config-encryption` tool; existing legacy `${GCM=...}` values remain supported for compatibility.

### CHANGES

- API stability annotations follow up (4.x) [11783](https://github.com/helidon-io/helidon/pull/11783)
- Builder method setValues adjusted [11777](https://github.com/helidon-io/helidon/pull/11777)
- Builder: Fix builder generic type variable handling (4.x) [11816](https://github.com/helidon-io/helidon/pull/11816)
- Builders: Apply container semantics to TypeHandlerOptional (4.x) [11970](https://github.com/helidon-io/helidon/pull/11970)
- Builders: Fix Configured config key Javadoc (4.x) [11959](https://github.com/helidon-io/helidon/pull/11959)
- Codegen: Fix codegen TypeName annotation handling (4.x) [11870](https://github.com/helidon-io/helidon/pull/11870)
- Codegen: Fix generic contract annotation merging (4.x) [11955](https://github.com/helidon-io/helidon/pull/11955)
- Codegen: Fix validated interface codegen switch (4.x) [11863](https://github.com/helidon-io/helidon/pull/11863)
- Common: Defensively copy TLS SSL parameters (4.x) [11890](https://github.com/helidon-io/helidon/pull/11890)
- Common: Fix BufferData lastIndexOf index handling (4.x) [11903](https://github.com/helidon-io/helidon/pull/11903)
- Common: Fix invalid feature flavor metadata (4.x) [11898](https://github.com/helidon-io/helidon/pull/11898)
- Common: Fix ListContext unregister identity handling (4.x) [11907](https://github.com/helidon-io/helidon/pull/11907)
- Common: Fix thread pool keep-alive duration conversion (4.x) [11881](https://github.com/helidon-io/helidon/pull/11881)
- Common: Fix TLS reload without initial managers (4.x) [11885](https://github.com/helidon-io/helidon/pull/11885)
- Common: Fix writeTo(OutputStream) writing excess bytes after partial read [11739](https://github.com/helidon-io/helidon/pull/11739)
- Common: Preserve malformed percent sequences in URI decoding (4.x) [11910](https://github.com/helidon-io/helidon/pull/11910)
- Common: Resolve deprecations in module helidon-common-mapper (4.x) [11549](https://github.com/helidon-io/helidon/pull/11549)
- Common: Guard null context classloaders [12078](https://github.com/helidon-io/helidon/pull/12078)
- Common: Reject malformed HPACK integers [dfd75c8120](https://github.com/helidon-io/helidon/commit/dfd75c81209f655b0d08ffbe36a41da4c0303674)
- Common: Sanitize content disposition filenames [0deb918d47](https://github.com/helidon-io/helidon/commit/0deb918d477390ab2d3b11237fe7441a3f012f02)
- Common: Use generic internal error response [06ac02fc7b](https://github.com/helidon-io/helidon/commit/06ac02fc7b54954bb880a4e8d351369ac00e4a60)
- Config: Fix helidon-config-metadata modules (4.x) [11767](https://github.com/helidon-io/helidon/pull/11767)
- Config: Fix MP config service registry warning (4.x) [12042](https://github.com/helidon-io/helidon/pull/12042)
- Config: Remove MP-generated config schema pages [11655](https://github.com/helidon-io/helidon/pull/11655)
- Config: Use context class loader to locate mp-meta-config (4.x) [11792](https://github.com/helidon-io/helidon/pull/11792)
- Config: Config value encryption format strengthened [98810f6c4d](https://github.com/helidon-io/helidon/commit/98810f6c4d068b31f6c20d53314dd64fd5468521)
- Config: Constrain Git config source paths [73f70f834a](https://github.com/helidon-io/helidon/commit/73f70f834a95f94a3465ccc17028c726975fa399)
- Config: Make config observer secret masking case-insensitive [900b2ec0ae](https://github.com/helidon-io/helidon/commit/900b2ec0aed6157d55b8174f6d88c9351f7d6af9)
- Config: Mask unsafe config observe values [d3573b552e](https://github.com/helidon-io/helidon/commit/d3573b552e0de78fbee717a997e333c9d707a01a)
- CORS: Backport CORS wildcard credentials guard [c0fbde1a08](https://github.com/helidon-io/helidon/commit/c0fbde1a08d7ff1d9510b2d11ddbe32d1b2fdb18)
- Data: Fix generated data repository deprecation warning (4.x) [11809](https://github.com/helidon-io/helidon/pull/11809)
- DBClient: Helidon JSON DBClient mapper and provider added [11929](https://github.com/helidon-io/helidon/pull/11929)
- DBClient: Mongodb Helidon JSON integration [11932](https://github.com/helidon-io/helidon/pull/11932)
- Declarative API stability (4.x) [11727](https://github.com/helidon-io/helidon/pull/11727)
- Declarative: Apply declarative validation constraints from service interfaces (4.x) [11931](https://github.com/helidon-io/helidon/pull/11931)
- Declarative: Fix declarative request parameter codegen (4.x) [11763](https://github.com/helidon-io/helidon/pull/11763)
- Declarative: Fix explicit classloader loading for HTTP parameter providers [11664](https://github.com/helidon-io/helidon/pull/11664)
- Declarative: Move declarative configuration to preview and support @Configuration.Value expressions (4.x) [11808](https://github.com/helidon-io/helidon/pull/11808)
- Declarative: Move declarative data APIs to preview (4.x) [11859](https://github.com/helidon-io/helidon/pull/11859)
- FT: Fix timeout current-thread completion logging (4.x) [11899](https://github.com/helidon-io/helidon/pull/11899)
- gRPC: Send te: trailers on every gRPC client request [11833](https://github.com/helidon-io/helidon/pull/11833)
- gRPC: Add gRPC security integration [174ee890cf](https://github.com/helidon-io/helidon/commit/174ee890cf3a9b64ca4038e8d8bd4b60002689b9)
- gRPC: Isolate gRPC reflection routing state [7a33bf7b3a](https://github.com/helidon-io/helidon/commit/7a33bf7b3ae4e789dbc1aa805b79691c51ca814c)
- HTTP: Fix Content-Location header constant (4.x) [11922](https://github.com/helidon-io/helidon/pull/11922)
- HTTP: Handle tokenized HTTP header values and fix HTTP/1 redirect probe framing (4.x) [11641](https://github.com/helidon-io/helidon/pull/11641)
- HTTP: Fix rebase follow-up failures [612e79b62c](https://github.com/helidon-io/helidon/commit/612e79b62c4c6a56f65dcc33172c8bd4c9ee8628)
- HTTP: Guard HPACK string length decoding [f817e4fc8b](https://github.com/helidon-io/helidon/commit/f817e4fc8b3824e788fadd1d11b5484ba0c234eb)
- HTTP: Require strict request content length parsing [34cb31d4f7](https://github.com/helidon-io/helidon/commit/34cb31d4f75aeb771929e5b50a0eee1333881b1f)
- HTTP: Require trusted proxy entry for forwarded URI discovery [fcc999c9ef](https://github.com/helidon-io/helidon/commit/fcc999c9efb425a2851842948c7c64ce8bdbdf24)
- HTTP: Strip client certificate header from requests [5b7e002158](https://github.com/helidon-io/helidon/commit/5b7e0021589678f6cd89698f1eff1284c60e31b8)
- HTTP: Validate HTTP/1 response headers by default [b39cbbddcf](https://github.com/helidon-io/helidon/commit/b39cbbddcf210c265240be913c34a28c691d2cf1)
- HTTP: Harden HTTP protocol logging [d6aa0ee873](https://github.com/helidon-io/helidon/commit/d6aa0ee8736d256e39e948ab137f783c5b4ff205)
- HTTP: Tighten HTTP signature validation [cbac593a51](https://github.com/helidon-io/helidon/commit/cbac593a51575278d1cec3265cb537c8934a2f92)
- HTTP/2: Fix HTTP/2 concurrent stream accounting [13fb9357ab](https://github.com/helidon-io/helidon/commit/13fb9357ab099859b4bd538454a1bb8d21b07c62)
- Integrations: Deprecate helidon-integrations-oci-sdk-cdi [11594](https://github.com/helidon-io/helidon/pull/11594)
- Integrations: Deprecate Micronaut integrations (4.x) [11689](https://github.com/helidon-io/helidon/pull/11689)
- JSON: Common REST uses Helidon JSON now [11709](https://github.com/helidon-io/helidon/pull/11709)
- JSON: Eureka integration JSON-P removal [11743](https://github.com/helidon-io/helidon/pull/11743)
- JSON: Eureka provider Helidon JSON rework [11714](https://github.com/helidon-io/helidon/pull/11714)
- JSON: Fix JSON stream parser buffer compaction [12064](https://github.com/helidon-io/helidon/pull/12064)
- JSON: Helidon JSON modules stability updates [11744](https://github.com/helidon-io/helidon/pull/11744)
- JSON: Helidon JSON used in helidon-lra-coordinator-server [11750](https://github.com/helidon-io/helidon/pull/11750)
- JSON: integrations-oci JSON-P deprecation [11675](https://github.com/helidon-io/helidon/pull/11675)
- JSON: Json Schema changed to use Helidon JSON [11770](https://github.com/helidon-io/helidon/pull/11770)
- JSON: JSON-P removed from the JSON-RPC (4.x) [11769](https://github.com/helidon-io/helidon/pull/11769)
- JSON: JSON-P replaced in helidon-security-jwt [11644](https://github.com/helidon-io/helidon/pull/11644)
- JSON: JSON-P replaced in Observe Info [11611](https://github.com/helidon-io/helidon/pull/11611)
- JSON: JSON-P replaced in Webserver Observer Log [11593](https://github.com/helidon-io/helidon/pull/11593)
- JSON: Missing JsonObject.Builder methods added [11952](https://github.com/helidon-io/helidon/pull/11952)
- JSON: OIDC and IDCS JSON-P deprecation [11681](https://github.com/helidon-io/helidon/pull/11681)
- JSON: Replace JSON-P with Helidon JSON in helidon-webserver-observe-metrics [11605](https://github.com/helidon-io/helidon/pull/11605)
- JSON: Telemetry tracing test JSON-P removed [11679](https://github.com/helidon-io/helidon/pull/11679)
- JSON: Document Helidon JSON DB Client support [005cfbe5a4](https://github.com/helidon-io/helidon/commit/005cfbe5a498a07802465e9880e2a1002a23608f)
- Mechanism to specify and enforce API stability (4.x) [11564](https://github.com/helidon-io/helidon/pull/11564)
- Media Support: Ignore multipart part Content-Length [d79ef9ac02](https://github.com/helidon-io/helidon/commit/d79ef9ac02777c11192cce6de5a317e86dd980a1)
- Media Support: Limit multipart part count [02caf625fe](https://github.com/helidon-io/helidon/commit/02caf625fe6765bcda967984309e804765002abf)
- Metrics: Avoid duplicate metrics registry init in declarative apps (4.x) [11810](https://github.com/helidon-io/helidon/pull/11810)
- Metrics: Deprecate Prometheus metrics API integration (4.x) [11755](https://github.com/helidon-io/helidon/pull/11755)
- Metrics: Deprecate Services.get replacement accessors (4.x) [11857](https://github.com/helidon-io/helidon/pull/11857)
- Metrics: Fix MP metrics thread deadlock (4.x) [11753](https://github.com/helidon-io/helidon/pull/11753)
- Metrics: Prepare publishers during `createMeterRegistry` as well as during `globalRegistry` [11828](https://github.com/helidon-io/helidon/pull/11828)
- Metrics: Restore Metrics interface compatibility (4.x) [11785](https://github.com/helidon-io/helidon/pull/11785)
- MicroProfile: Discover and register HttpFeature to the server [11640](https://github.com/helidon-io/helidon/pull/11640)
- MicroProfile: Tighten LRA participant callback dispatch [77fd844663](https://github.com/helidon-io/helidon/commit/77fd84466307c3b2c84b370a4097600f00dbf24e)
- OpenAPI: Protect OpenAPI service routes when authorization is required [4114b24f46](https://github.com/helidon-io/helidon/commit/4114b24f4641ad77e622ad1caffcd116db90af7e)
- Reactive: Fix OutputStreamMulti buffer size for write(byte[], off, len) [11583](https://github.com/helidon-io/helidon/pull/11583)
- Registry: Fix qualified late-binding lock leak (4.x) [12043](https://github.com/helidon-io/helidon/pull/12043)
- Registry: Fix service registry codegen for interface-contract validation (4.x) [11875](https://github.com/helidon-io/helidon/pull/11875)
- Security: Deprecate HTTP Digest Authentication provider (4.x) [11717](https://github.com/helidon-io/helidon/pull/11717)
- Security: Restore ProviderRequest class shape (4.x) [12020](https://github.com/helidon-io/helidon/pull/12020)
- Security: Support custom JWT groups paths (4.x) [11961](https://github.com/helidon-io/helidon/pull/11961)
- Security: Support disabling OIDC redirect attempt param  [11992](https://github.com/helidon-io/helidon/pull/11992)
- Security: Avoid logging digest credential values [19617b5d1c](https://github.com/helidon-io/helidon/commit/19617b5d1cf232d8b4ce24b70c000aca211f7747)
- Security: Fix IDCS mapper token request setup [3ad30c7787](https://github.com/helidon-io/helidon/commit/3ad30c778742c1df54d60f05c5838dd71db6b17b)
- Security: Harden OIDC fallback secret file [423584ec56](https://github.com/helidon-io/helidon/commit/423584ec565025562eb4be07c74b84a0314d69b3)
- Security: Reject invalid OIDC logout state [ab0bd39ea0](https://github.com/helidon-io/helidon/commit/ab0bd39ea038d97c0e064972eba5efa812667ce0)
- Security: Reject RSA1_5 JWE key management [c05807f548](https://github.com/helidon-io/helidon/commit/c05807f548e3e01f0b2a272a05c2f62f067b119a)
- Security: Require JWT claim checks without signatures [4a7e489ae8](https://github.com/helidon-io/helidon/commit/4a7e489ae865b9a6b3469e55eb2dc845f2a3769b)
- Security: Require MP JWT issuer validation [4fc37f9db7](https://github.com/helidon-io/helidon/commit/4fc37f9db73f78cdece69403fbac35877ab67fbf)
- Security: Use constant-time basic auth password comparison [27b8de18b2](https://github.com/helidon-io/helidon/commit/27b8de18b2a3d3e33f174de944952e7b871eed2c)
- Security: Use secure randomness for digest server secret [17de96b7a1](https://github.com/helidon-io/helidon/commit/17de96b7a16ce7943a945261c747b169d5660939)
- Security: Validate OIDC post-login redirects [8fe6702a15](https://github.com/helidon-io/helidon/commit/8fe6702a15fde00f5bfb98f27ab62df2d1af7be0)
- SSE: Neutralize line breaks in SSE fields [a13dbe1d48](https://github.com/helidon-io/helidon/commit/a13dbe1d48552c89c8f5bc883307660d177864ef)
- Services: Mark ServiceLoader constructors internal (4.x) [11688](https://github.com/helidon-io/helidon/pull/11688)
- Telemetry: Allow telemetry to be disabled without startup exception [11969](https://github.com/helidon-io/helidon/pull/11969)
- Telemetry: Remove incorrect double-setting of OTel baggage context in MP [11886](https://github.com/helidon-io/helidon/pull/11886)
- Telemtry: Add missing MDC support to OTel config support [4.x] [11912](https://github.com/helidon-io/helidon/pull/11912)
- TLS: Fix HTTP/2 TLS write race [11659](https://github.com/helidon-io/helidon/pull/11659)
- Tracing: Backward compatible SamplerType configuration [11988](https://github.com/helidon-io/helidon/pull/11988)
- Tracing: Fix MP tracing startup without telemetry config (4.x) [12049](https://github.com/helidon-io/helidon/pull/12049)
- WebClient: Avoid unnecessary DNS resolution without proxy [11837](https://github.com/helidon-io/helidon/pull/11837)
- WebClient: Backport 4.4.1 fixes from release branch (4.x) [11829](https://github.com/helidon-io/helidon/pull/11829)
- WebClient: Deprecate LockingStreamIdSequence constructor [12013](https://github.com/helidon-io/helidon/pull/12013)
- WebClient: Fix HTTP/2 client h2c stalls under load [11991](https://github.com/helidon-io/helidon/pull/11991)
- WebServer: BufferDataInputStream must return -1 at EOF, not 0 or throw [11736](https://github.com/helidon-io/helidon/pull/11736)
- WebServer: Fix flaky observe log level test on Windows (4.x) [11729](https://github.com/helidon-io/helidon/pull/11729)
- WebServer: Fix smart socket writer (4.x) [11895](https://github.com/helidon-io/helidon/pull/11895)
- WebServer: Fix SSE comment-only events [12011](https://github.com/helidon-io/helidon/pull/12011)
- WebServer: Fix Unix address parsing in WebServer and WebClient configuration (4.x) [11856](https://github.com/helidon-io/helidon/pull/11856)
- WebServer: Graceful handling of exceptions when writing to response (4.x) [11684](https://github.com/helidon-io/helidon/pull/11684)
- WebServer: Re-encoding already encoded content (4.x) [11663](https://github.com/helidon-io/helidon/pull/11663)
- WebServer: Remove declarative WebServer startup warning (4.x) [11858](https://github.com/helidon-io/helidon/pull/11858)
- WebServer: Contain filesystem static content symlinks on [419e5324dc](https://github.com/helidon-io/helidon/commit/419e5324dcce286c88d9fb6119992d12a4f45ae2)
- WebServer: Enforce decoded request entity limits [55619c5ff9](https://github.com/helidon-io/helidon/commit/55619c5ff92e987f5ede3cbcc35374c92001d6ed)
- WebServer: Fall back to NIO for valid static content [ce68be5f37](https://github.com/helidon-io/helidon/commit/ce68be5f37ad052cd916072df7600daf5b209522)
- WebServer: Fix MadeYouReset reset accounting [54cdf7c253](https://github.com/helidon-io/helidon/commit/54cdf7c2532dc52a6997d58094abe14ef0f5834c)
- WebServer: Fix rapid reset threshold accounting [afa7384c18](https://github.com/helidon-io/helidon/commit/afa7384c18205c58b3b5d638583e1aaeaf176f5c)
- WebServer: Honor secure handler role hints in secure routes [9ea76e7bec](https://github.com/helidon-io/helidon/commit/9ea76e7bec997abe0101f6c36fffac9b27cbdc7f)
- WebServer: Release connection permits on setup failure [aad4b72ac4](https://github.com/helidon-io/helidon/commit/aad4b72ac4de021ad42c94521fe0cf0c26155d82)
- WebSocket: Secure routed WebSocket upgrades on [e33561bca0](https://github.com/helidon-io/helidon/commit/e33561bca0093942969cfe450d45d67de3997f0d)
- WebSocket: Fix WsSession.send race (4.x) [11795](https://github.com/helidon-io/helidon/pull/11795)
- Build: dependency check updates [11975](https://github.com/helidon-io/helidon/pull/11975)
- Build: Use deployment id for accessing staged artifacts from sonatype [11630](https://github.com/helidon-io/helidon/pull/11630)
- Dependencies: Adopt OpenTelemetry 1.62.0 [11981](https://github.com/helidon-io/helidon/pull/11981)
- Dependencies: Upgrade Jackson to 2.21.3 [11996](https://github.com/helidon-io/helidon/pull/11996)
- Dependencies: Upgrade log4j to 2.25.4 [11818](https://github.com/helidon-io/helidon/pull/11818)
- Dependencies: Upgrade maven api to 3.9.15 [11730](https://github.com/helidon-io/helidon/pull/11730)
- Dependencies: Upgrade micronaut to 4.10.23 [11976](https://github.com/helidon-io/helidon/pull/11976)
- Dependencies: Upgrade Netty to 4.1.135.Final [12089](https://github.com/helidon-io/helidon/pull/12089)
- Dependencies: Upgrade Handlebars to 4.5.1, Opennlp to 2.5.9 [11924](https://github.com/helidon-io/helidon/pull/11924)
- Dependencies: Upgrade OCI SDK to 3.86.2 [11995](https://github.com/helidon-io/helidon/pull/11995)
- Dependencies: upgrade postgres jdbc driver to 42.7.11 [11850](https://github.com/helidon-io/helidon/pull/11850)
- Dependencies: Upgrade snakeyaml to 2.6 [11993](https://github.com/helidon-io/helidon/pull/11993)
- Dependencies: Upgrade typesafe to 1.4.8 [11994](https://github.com/helidon-io/helidon/pull/11994)
- Docs: Document max-tcp-connections admission semantics (4.x) [11944](https://github.com/helidon-io/helidon/pull/11944)
- Docs: tree-ify config reference documentation [11642](https://github.com/helidon-io/helidon/pull/11642)

## [4.4.1]

This release of Helidon contains important bug and performance fixes and is strongly recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### CHANGES

- Codegen: Honor record components and type mappers in codegen APT [11579](https://github.com/helidon-io/helidon/pull/11579)
- Config: Fix for ProvidedUtil ordering [11334](https://github.com/helidon-io/helidon/pull/11334)
- Config: Restore env-backed nested config nodes [11545](https://github.com/helidon-io/helidon/pull/11545)
- DBClient: Apply DbMapper to MongoDB DML statements [11405](https://github.com/helidon-io/helidon/pull/11405)
- Declarative: Fix problems enabling request scope in the Webserver [11368](https://github.com/helidon-io/helidon/pull/11368)
- Declarative: Fix raw types in declarative code generator [11559](https://github.com/helidon-io/helidon/pull/11559)
- Declarative: Declarative websocket client without path params generates invalid factory code [11589](https://github.com/helidon-io/helidon/pull/11589)
- Declarative: Fix declarative websocket client primitive text listeners [11596](https://github.com/helidon-io/helidon/pull/11596)
- Declarative: Use parameter type for declarative query defaults [11600](https://github.com/helidon-io/helidon/pull/11600)
- Declarative: Reject private declarative fallback methods [11608](https://github.com/helidon-io/helidon/pull/11608)
- Discovery: Discover services not working in inherited blueprints [11438](https://github.com/helidon-io/helidon/pull/11438)
- FT: Fix bulkhead waiting metric accounting [11571](https://github.com/helidon-io/helidon/pull/11571)
- HTTP: 11435: Prevent extra data requests on zero-length reads [11436](https://github.com/helidon-io/helidon/pull/11436)
- HTTP: Avoid expansion of bit set [11390](https://github.com/helidon-io/helidon/pull/11390)
- HTTP: Handle tokenized HTTP header values and fix HTTP/1 redirect probe framing
- HTTP: Make keep-alive response header configurable [11448](https://github.com/helidon-io/helidon/pull/11448)
- HTTP/2: Add support for SSE over HTTP/2 [11506](https://github.com/helidon-io/helidon/pull/11506)
- HTTP/2: Fix HTTP/2 client ping handling [11442](https://github.com/helidon-io/helidon/pull/11442)
- HTTP/2: Fix HTTP/2 Set-Cookie header folding [11544](https://github.com/helidon-io/helidon/pull/11544)
- JSON: Double and BigDecimal parsing fixed for streams [11329](https://github.com/helidon-io/helidon/pull/11329)
- JSON: HTTP Media Support JSON Smile rename [11566](https://github.com/helidon-io/helidon/pull/11566)
- JSON: Json improvements and fixes [11451](https://github.com/helidon-io/helidon/pull/11451)
- JSON: Smile format implementation [11318](https://github.com/helidon-io/helidon/pull/11318)
- JWT Provider: Issuer validation fix
- LC4J: Add TLS support to LangChain4j MCP client config [11363](https://github.com/helidon-io/helidon/pull/11363)
- Media: Fix MapperManager service caching [11402](https://github.com/helidon-io/helidon/pull/11402)
- Messaging: KafkaMessage.of missing producer nack support [11609](https://github.com/helidon-io/helidon/pull/11609)
- Metrics: backport options metrics feature fix [11314](https://github.com/helidon-io/helidon/pull/11314)
- Metrics: Enroll auto HTTP metrics provider filters only once [11618](https://github.com/helidon-io/helidon/pull/11618)
- Telemetry: Avoid multiple assignments of global OpenTelemetry instance [11572](https://github.com/helidon-io/helidon/pull/11572)
- Tracing: Change 'requires' to 'requires static' for features API [11392](https://github.com/helidon-io/helidon/pull/11392)
- Validation: Add validation support for MultipleOf constraints [11615](https://github.com/helidon-io/helidon/pull/11615)
- WebClient: Header propagation fix
- WebServer: Fix access log year format. [11375](https://github.com/helidon-io/helidon/pull/11375)
- WebServer: NioSocket partial read [11384](https://github.com/helidon-io/helidon/pull/11384)
- WebSocket: Correctly handle default origin logic in Websockets [11421](https://github.com/helidon-io/helidon/pull/11421)
- WebSocket: Preserve Tyrus handshake rejection headers in websocket upgrade failu… [11530](https://github.com/helidon-io/helidon/pull/11530)
- WebSocket: Proper handling of server-rejected WS upgrades [11385](https://github.com/helidon-io/helidon/pull/11385)
- Cleanup: Replace internal usage of Config.map and Config.mapList [11304](https://github.com/helidon-io/helidon/pull/11304)
- Dependencies: Upgrade Netty to 4.1.132.Final [11416](https://github.com/helidon-io/helidon/pull/11416)
- Docs: Add documentation for declarative Health. [11371](https://github.com/helidon-io/helidon/pull/11371)
- Docs: Lc4j provider docs [11332](https://github.com/helidon-io/helidon/pull/11332)
- Tests: Add request delay filter for optional metrics async TCK endpoint [11297](https://github.com/helidon-io/helidon/pull/11297)
- Tests: Add test to make sure validation fails when constraint is declared on private element [11374](https://github.com/helidon-io/helidon/pull/11374)
- Tests: Intermittent DbClient MapperTest failure [11437](https://github.com/helidon-io/helidon/pull/11437)
- Tests: Replace usage of io.helidon.build.common.test.utils.JUnitLauncher with EngineKit [11351](https://github.com/helidon-io/helidon/pull/11351)
- Tests: Stabilize HTTP/2 ContentLengthTest [11411](https://github.com/helidon-io/helidon/pull/11411)
- Tests: Stabilize JMS AckMpTest redelivery test [11327](https://github.com/helidon-io/helidon/pull/11327)

## [4.4.0]

This minor release of Helidon contains important bugfixes and enhancements and is recommended for all users of Helidon 4.
This release is API compatible with 4.3.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### NEW FEATURES

Helidon 4.4.0 introduces new features including the following:

- LC4J 1.11.0 with Agentic (Preview)
- Helidon Declarative for WebClient, WebSocket, Health Checks, Telemetry, Metrics, CORS, Security (Preview)
- Helidon JSON: fast, compile time JSON (Incubating)
- Improved support for Open Telemetry
- Automatic AOT Cache creation when building jlink image with Java 25+

### NOTABLE CHANGES

#### Tracing: Jaeger Exporter Deprecation

Helidon 4.4 upgrades OpenTelemetry to a version that no longer provides a Jaeger exporter. Therefore
Helidon's Jaeger tracing provider is now deprecated. Users are encouraged to switch to the
OpenTelemtry OTLP exporter. For more details see [11069](https://github.com/helidon-io/helidon/issues/11069).

#### LangChain4j Config Changes (Preview Feature)

The configuration for Helidon's LangChain4j support (preview feature) has changed. If you use this
feature you will need to update your configuration. For more information see Helidon's
[LangChain4j documentation](https://helidon.io/docs/v4/se/ai/langchain4j/langchain4j)


#### CORS Configuration

CORS configuration has moved from feature specific section to a centralized top level configuration.
The feature level configuration is deprecated, but will continue to be supported in Helidon 4 for backwards compatability.

#### JSON Media Support

JSON Media Support has been enhanced and made consistent for JSON providers (Helidon JSON, Jackson, JSON-P, JSON-B):

* Providers can be configured with a custom Content-Type to set when not configured by the user
* Providers can be configured with a list of Content-Type values that will be accepted for reading
* Added validation against Accept header of the request, if the content type is not accepted, the media support will not provide a writer (only server writer)
* All providers now have application/json and application/json-patch+json as accepted types
* JSON-P continues to accept text/plain if read as a JsonObject
* Charset is now consistently processed if configured on the Content-Type. There may be changes as each support had slightly different implementation, now it is all consistent

#### New Blueprint Dependency

If you use Helidon’s Blueprint Prototype feature (via the `Prototype.Configure` API) then you now need
to add an optional compile time dependency on `helidon-config-metadata` for your generated blueprint code to compile.
We expect this case to be rare.


### CHANGES

- Builders: Annotations properly generated with the Blueprint [11016](https://github.com/helidon-io/helidon/pull/11016)
- Builders: Builder extensibility [10838](https://github.com/helidon-io/helidon/pull/10838)
- Builders: Correctly discover parent configured blueprints even when from a different module [10985](https://github.com/helidon-io/helidon/pull/10985)
- Builders: Default methods on blueprint now generate backward compatible prototypes. [11061](https://github.com/helidon-io/helidon/pull/11061)
- Builders: Ensure that decorator methods for Set and List are called with correctly types values [11244](https://github.com/helidon-io/helidon/pull/11244)
- Builders: Fix a problem where we kept bad candidates for builder methods. [10897](https://github.com/helidon-io/helidon/pull/10897)
- Builders: Fix builder regression - generate singular setter with consumer of prototype builder [11252](https://github.com/helidon-io/helidon/pull/11252)
- Builders: Generate service descriptors without deprecated code for annotations. [11183](https://github.com/helidon-io/helidon/pull/11183)
- Builders: helidon-builder-processor as a shim of helidon-builder-codegen [11278](https://github.com/helidon-io/helidon/pull/11278)
- Builders: Improve annotation processing diagnostics [11281](https://github.com/helidon-io/helidon/pull/11281)
- Builders: Update builders to support third party types as runtime types. [11113](https://github.com/helidon-io/helidon/pull/11113)
- Builders: Update documentation of classValue in Annotation [11228](https://github.com/helidon-io/helidon/pull/11228)
- Codegen: Add support for enum and record types to class model. [11071](https://github.com/helidon-io/helidon/pull/11071)
- Codegen: Codegen Unit Testing [11283](https://github.com/helidon-io/helidon/pull/11283)
- Codegen: Fix addContentLiteral in content builder in class model [11249](https://github.com/helidon-io/helidon/pull/11249)
- Codegen: Prettify class-model annotation rendering and support nested annotations [11282](https://github.com/helidon-io/helidon/pull/11282)
- Common: Fix weight comparator. [11129](https://github.com/helidon-io/helidon/pull/11129)
- Config: Changes in handling environment variables in SE config. [11049](https://github.com/helidon-io/helidon/pull/11049)
- Config: Common config alternatives [11261](https://github.com/helidon-io/helidon/pull/11261)
- Config: Create config from text and media type. [11138](https://github.com/helidon-io/helidon/pull/11138)
- Config: File ConfigSource fails generating MD5 digest. [11233](https://github.com/helidon-io/helidon/pull/11233)
- Config: Fix a bug in config expression resolution, where the `:` separating c… [11200](https://github.com/helidon-io/helidon/pull/11200)
- Config: Fixes for Javadoc when building on Java 26 EA [11174](https://github.com/helidon-io/helidon/pull/11174)
- Config: helidon-config-metadata-processor as a shim of helidon-config-metadata-codegen [11279](https://github.com/helidon-io/helidon/pull/11279)
- Config: Log setup of configuration - filters, config sources, parsers etc. [11140](https://github.com/helidon-io/helidon/pull/11140)
- Config: Merged config [11072](https://github.com/helidon-io/helidon/pull/11072)
- Config: Meta config can now use config sources provided via service registry [10842](https://github.com/helidon-io/helidon/pull/10842)
- Config: Move MP config encryption from SE module. [11097](https://github.com/helidon-io/helidon/pull/11097)
- Config: Prevent recursion when getting global config in the deprecated way. [11171](https://github.com/helidon-io/helidon/pull/11171)
- CORS: updated and declarative CORS [11155](https://github.com/helidon-io/helidon/pull/11155)
- Data: Fix codegen to generate a for cycle instead of a for-each lambda [11203](https://github.com/helidon-io/helidon/pull/11203)
- Declarative metrics. [10869](https://github.com/helidon-io/helidon/pull/10869)
- Declarative security [10701](https://github.com/helidon-io/helidon/pull/10701)
- Declarative tracing [10934](https://github.com/helidon-io/helidon/pull/10934)
- Declarative Validation [10755](https://github.com/helidon-io/helidon/pull/10755)
- Declarative WebSocket [11050](https://github.com/helidon-io/helidon/pull/11050)
- Declarative: Fix handling of generic type for client response. [11300](https://github.com/helidon-io/helidon/pull/11300)
- Declarative: Fix validation codegen to generate validation in order of declaration. [11142](https://github.com/helidon-io/helidon/pull/11142)
- Declarative: WebSocket Client [11081](https://github.com/helidon-io/helidon/pull/11081)
- Discovery: Web Client Discovery integration [10786](https://github.com/helidon-io/helidon/pull/10786)
- FT: Terminate monitor thread created by the timeout implementation when supplier returns [10833](https://github.com/helidon-io/helidon/pull/10833)
- gRPC: Fix "typo" in header name construction [10987](https://github.com/helidon-io/helidon/pull/10987)
- gRPC: Fix problem handling server-side gRPC errors. Handles grpc-status hea… [10890](https://github.com/helidon-io/helidon/pull/10890)
- gRPC: Update gRPC reflection service to support imports [11075](https://github.com/helidon-io/helidon/pull/11075)
- JSON-RPC: Add support for SSE event sources to JsonRpcResponse [11031](https://github.com/helidon-io/helidon/pull/11031)
- JSON: Compile-time JSON implementation [10961](https://github.com/helidon-io/helidon/pull/10961)
- JSON: Helidon JSON media support for JsonValue subclasses. [11176](https://github.com/helidon-io/helidon/pull/11176)
- JSON: Helidon JSON polymorphism support [11187](https://github.com/helidon-io/helidon/pull/11187)
- JSON: Helidon JSON serialization loop fix [11218](https://github.com/helidon-io/helidon/pull/11218)
- JSON: Insufficient number parsing fixed [11227](https://github.com/helidon-io/helidon/pull/11227)
- JSON: Json API fixes [11286](https://github.com/helidon-io/helidon/pull/11286)
- JSON: JSON generator fixes [11074](https://github.com/helidon-io/helidon/pull/11074)
- JSON: Object deserialization fix [11236](https://github.com/helidon-io/helidon/pull/11236)
- JSON: Remove incubating from Helidon JSON module [11219](https://github.com/helidon-io/helidon/pull/11219)
- JSON: Use Helidon JSON instead of JSON-P for Config observer. [11264](https://github.com/helidon-io/helidon/pull/11264)
- LC4J: Agentic [10972](https://github.com/helidon-io/helidon/pull/10972)
- LC4J: Agentic MCP [11190](https://github.com/helidon-io/helidon/pull/11190)
- LC4J: Add LangChain4j Mock ChatModel provider [10966](https://github.com/helidon-io/helidon/pull/10966)
- LC4J: Add warning for incompatible langchain4j config keys [11287](https://github.com/helidon-io/helidon/pull/11287)
- LC4J: documentation update. Bump version to 1.12.1 [11275](https://github.com/helidon-io/helidon/pull/11275)
- LC4J: Fix MockStreamingChatModel cofig root [11277](https://github.com/helidon-io/helidon/pull/11277)
- LC4J: Support injection in guardrails #10714 [11024](https://github.com/helidon-io/helidon/pull/11024)
- Media Support: Update of JSON media supports [11234](https://github.com/helidon-io/helidon/pull/11234)
- Media: Add custom `Gson` type adapter factories during runtime [10437](https://github.com/helidon-io/helidon/pull/10437)
- Media: Add support for buffering entities [11151](https://github.com/helidon-io/helidon/pull/11151)
- Messaging: Add config-metadata support to JMS, AQ & Kafka connectors #5227 [10863](https://github.com/helidon-io/helidon/pull/10863)
- MetaData: Fix loading of metadata when we have a split package [11170](https://github.com/helidon-io/helidon/pull/11170)
- MetaData: Fixes a bug in metadata discovery, where we failed to call next() before remove() on iterator [11202](https://github.com/helidon-io/helidon/pull/11202)
- Metrics: Improve handling and doc of `baseUnit` for `Timer` [10881](https://github.com/helidon-io/helidon/pull/10881)
- Metrics: Improve Prometheus output performance [10850](https://github.com/helidon-io/helidon/pull/10850)
- Metrics: Log warnings (if not configured to suppress) upon multiple instantiations of `MMeterRegistry` [10859](https://github.com/helidon-io/helidon/pull/10859)
- Native-image: Changes for native image to work with GraalVM 25 for a simple application [10862](https://github.com/helidon-io/helidon/pull/10862)
- OCI: Fully deprecate old OCI SE support [10899](https://github.com/helidon-io/helidon/pull/10899)
- OpenAPI: Export package from OpenAPI UI integration module; with integration test [10902](https://github.com/helidon-io/helidon/pull/10902)
- OpenAPI: Fix incorrect config examples and text for customizing UI settings in SE [10884](https://github.com/helidon-io/helidon/pull/10884)
- OTel: Add support for exporting Helidon metrics via OTLP [11231](https://github.com/helidon-io/helidon/pull/11231)
- OTel: Adopt later OpenTelemetry release [11066](https://github.com/helidon-io/helidon/pull/11066)
- OTel: Allow and document how users control SE tracing for OpenTelemetry using Helidon config under `tracing` [10791](https://github.com/helidon-io/helidon/pull/10791)
- OTel: Support OpenTelemetry logging set-up using Helidon configuration [11260](https://github.com/helidon-io/helidon/pull/11260)
- Registry: Allow service registry injected ConfigSources to work in Helidon MP [11029](https://github.com/helidon-io/helidon/pull/11029)
- Registry: If System.exit is called from post construct method, do not deadlock [11060](https://github.com/helidon-io/helidon/pull/11060)
- Registry: Remove preview flag from service registry. [10907](https://github.com/helidon-io/helidon/pull/10907)
- Registry: Set all contracts when calling Services.set [10816](https://github.com/helidon-io/helidon/pull/10816)
- Scheduling: Add configurable enabled flag for scheduling tasks (#10812) [10825](https://github.com/helidon-io/helidon/pull/10825)
- Scheduling: Configurable MP Scheduling #11004 [11005](https://github.com/helidon-io/helidon/pull/11005)
- Scheduling: Helidon SE Scheduling: Add ZoneId support in cron builder [11000](https://github.com/helidon-io/helidon/pull/11000)
- Scheduling: Make sure we do not fail validation of scheduling in MP [10846](https://github.com/helidon-io/helidon/pull/10846)
- Scheduling: Scheduling fixes [10837](https://github.com/helidon-io/helidon/pull/10837)
- Security: Allow creation of ProviderRequest by changing it to an interface [11047](https://github.com/helidon-io/helidon/pull/11047)
- Security: Backward compatible fix for common config in SecurityProviderService [11046](https://github.com/helidon-io/helidon/pull/11046)
- SSE: Add support for content encoding in SSE [11273](https://github.com/helidon-io/helidon/pull/11273)
- Telemetry: Add support for OpenTelemetry metrics configuration using Helidon config [11044](https://github.com/helidon-io/helidon/pull/11044)
- Telemetry: Provide equivalent of OTel's Jaeger exporter for Helidon compatibility [11112](https://github.com/helidon-io/helidon/pull/11112)
- Telemetry: Support OpenTelemetry metrics and tracing semantic conventions for web clients [11065](https://github.com/helidon-io/helidon/pull/11065)
- Telemetry: Support OpenTelemetry server HTTP semantic conventions metrics [11168](https://github.com/helidon-io/helidon/pull/11168)
- Testing: Fix testcontainers logging [11181](https://github.com/helidon-io/helidon/pull/11181)
- Testing: Require CDI qualifier(s) to resolve JUnit method parameter from CDI [11247](https://github.com/helidon-io/helidon/pull/11247)
- Tracing: Fix tracer factory to use a global tracer instead of a no-op tracer [11010](https://github.com/helidon-io/helidon/pull/11010)
- WebClient: Add ConnectionListener interface to WebClient config to enable writing Proxy Protocol information [11179](https://github.com/helidon-io/helidon/pull/11179)
- WebClient: Convert webclient OTel metrics sem. conv. to OTel API instead of Helidon metrics API [11172](https://github.com/helidon-io/helidon/pull/11172)
- WebClient: Do not switch to chunked encoding in webclient when the length is known [10828](https://github.com/helidon-io/helidon/pull/10828)
- WebClient: Remove duplicate Http/2 frame split in client #10815 [10829](https://github.com/helidon-io/helidon/pull/10829)
- WebServer: Add support for extrracting TLV information from Proxy Protocol V2 [11152](https://github.com/helidon-io/helidon/pull/11152)
- WebServer: Deprecated public constructor of DataReader, replaced with static create method [10867](https://github.com/helidon-io/helidon/pull/10867)
- WebServer: Do not use timeout on offering return of a connection to the pool. [10880](https://github.com/helidon-io/helidon/pull/10880)
- WebServer: Expose TLS reload methods in MP #10773 [10841](https://github.com/helidon-io/helidon/pull/10841)
- WebServer: Filters invoked twice when Http1DirectJunitExtension [11059](https://github.com/helidon-io/helidon/pull/11059)
- WebServer: Fix issues with trailers in HTTP/2 [10997](https://github.com/helidon-io/helidon/pull/10997)
- WebServer: Fixed a case where we may return a negative number from an input stream in multipart. [10875](https://github.com/helidon-io/helidon/pull/10875)
- WebServer: Fixed parsing of HTTP prologue for big endian machines [11051](https://github.com/helidon-io/helidon/pull/11051)
- WebServer: HTTP/2 hasEntity() [10885](https://github.com/helidon-io/helidon/pull/10885)
- WebServer: Prevent double compression when handler has already set content encoding [10887](https://github.com/helidon-io/helidon/pull/10887)
- WebServer: Throughput rate limiting feature [10969](https://github.com/helidon-io/helidon/pull/10969)
- WebServer: UNIX Domain Socket support [10894](https://github.com/helidon-io/helidon/pull/10894)
- WebServer: Validate HTTP/2 MAX_FRAME_SIZE before applying client settings [11291](https://github.com/helidon-io/helidon/pull/11291)
- Build: Attempt to fix intermittent compilation failures. [11165](https://github.com/helidon-io/helidon/pull/11165)
- Build: bundles-apt added to the bom [11220](https://github.com/helidon-io/helidon/pull/11220)
- Build: Fix dependency:analyze-only for http-media-json [11077](https://github.com/helidon-io/helidon/pull/11077)
- Build: Fix issue when a maven build does compilation without clean. [11193](https://github.com/helidon-io/helidon/pull/11193)
- Build: Fix schema location for pom files. [11006](https://github.com/helidon-io/helidon/pull/11006)
- Build: Free disk space in tests job [10851](https://github.com/helidon-io/helidon/pull/10851)
- Build: Make sure we have a plugin dependency for features codegen and codegen apt [10954](https://github.com/helidon-io/helidon/pull/10954)
- Build: removes jaxb-impl from jpa-cdi/pom.xml [10898](https://github.com/helidon-io/helidon/pull/10898)
- Build: Use a new profile `long-tests` for tests that use testcontainers [11132](https://github.com/helidon-io/helidon/pull/11132)
- Dependencies: Bump com.oracle.oci.sdk:oci-java-sdk-bom from 3.77.2 to 3.78.1 in /dependencies [11067](https://github.com/helidon-io/helidon/pull/11067)
- Dependencies: Bump-up LangChain4j to 1.10.0 [10955](https://github.com/helidon-io/helidon/pull/10955)
- Dependencies: Force upgrade jinjava to 2.8.3 [11166](https://github.com/helidon-io/helidon/pull/11166)
- Dependencies: Micronaut Data cannot build on Java 24 with the current MN versi… [10883](https://github.com/helidon-io/helidon/pull/10883)
- Dependencies: Upgrade apache commons-text to 1.15.0 [10976](https://github.com/helidon-io/helidon/pull/10976)
- Dependencies: Upgrade build-tools to 4.0.25 [11246](https://github.com/helidon-io/helidon/pull/11246)
- Dependencies: Upgrade commons-logging to 1.3.5 [11084](https://github.com/helidon-io/helidon/pull/11084)
- Dependencies: Upgrade GSON to 2.13.2 [11082](https://github.com/helidon-io/helidon/pull/11082)
- Dependencies: Upgrade guava to 33.3.1-jre. Exclude some troublesome google artifacts from dep convergence [10839](https://github.com/helidon-io/helidon/pull/10839)
- Dependencies: Upgrade Jackson to 2.21.0 [11052](https://github.com/helidon-io/helidon/pull/11052)
- Dependencies: Upgrade Jackson to 2.21.1 [11239](https://github.com/helidon-io/helidon/pull/11239)
- Dependencies: Upgrade Jersey to 3.1.11 [10970](https://github.com/helidon-io/helidon/pull/10970)
- Dependencies: Upgrade junit to 5.12.2 [11177](https://github.com/helidon-io/helidon/pull/11177)
- Dependencies: Upgrade Kafka client to 3.9.2 [11207](https://github.com/helidon-io/helidon/pull/11207)
- Dependencies: Upgrade log4j to 2.25.3 [10518](https://github.com/helidon-io/helidon/pull/10518)
- Dependencies: Upgrade Netty to 4.1.130.Final [10973](https://github.com/helidon-io/helidon/pull/10973)
- Dependencies: Upgrade slf4j to 2.0.17 [11083](https://github.com/helidon-io/helidon/pull/11083)
- Dependencies: Upgrade test-containers to 1.21.4 [11164](https://github.com/helidon-io/helidon/pull/11164)
- Dependencies: Upgrades Byte Buddy to 1.18.5 [11189](https://github.com/helidon-io/helidon/pull/11189)
- Dependencies: Upgrades Narayana to 7.1.0.Final [10900](https://github.com/helidon-io/helidon/pull/10900)
- Dependencies: Upgrades Oracle drivers to latest version [11271](https://github.com/helidon-io/helidon/pull/11271)
- Dependencies: Upgrades version.lib.ojdbc to 23.26.0.0.0 [10872](https://github.com/helidon-io/helidon/pull/10872)
- Docs: Add reference to oci guide [11109](https://github.com/helidon-io/helidon/pull/11109)
- Docs: Compile time json documentation [11055](https://github.com/helidon-io/helidon/pull/11055)
- Docs: Config reference docs updates [11284](https://github.com/helidon-io/helidon/pull/11284)
- Docs: Declarative security docs [10865](https://github.com/helidon-io/helidon/pull/10865)
- Docs: Doc for using the OTel API directly from a Helidon app [11235](https://github.com/helidon-io/helidon/pull/11235)
- Docs: Document support for service registry through Testing.Test annotation. [11243](https://github.com/helidon-io/helidon/pull/11243)
- Docs: Exclude src/it from aggregated javadocs [11122](https://github.com/helidon-io/helidon/pull/11122)
- Docs: Remove /#/ from helidon.io docs links [10960](https://github.com/helidon-io/helidon/pull/10960)
- Docs: Remove MCP page and its reference in MP docs [11013](https://github.com/helidon-io/helidon/pull/11013)
- Docs: Update docs to mention support for AOT Cache in custom jlink images [11226](https://github.com/helidon-io/helidon/pull/11226)
- Docs: Update documentation with support for configuration expressions in scheduling [11169](https://github.com/helidon-io/helidon/pull/11169)
- Docs: Update Helidon introduction page [11250](https://github.com/helidon-io/helidon/pull/11250)
- Docs: Update LangChain4j docs for new provider/model config [11225](https://github.com/helidon-io/helidon/pull/11225)
- Docs: Update OCI Integration documentation for SE [11032](https://github.com/helidon-io/helidon/pull/11032)
- Docs: Update quick start (and related) documentation [11208](https://github.com/helidon-io/helidon/pull/11208)
- Docs: Updates to SE and MP Upgrade Guides [11272](https://github.com/helidon-io/helidon/pull/11272)
- Examples: Add OpenTelemetry as archetype tracing choice, make it default, remove Jaeger [11274](https://github.com/helidon-io/helidon/pull/11274)
- Examples: Remove usage of Config.global in the archetypes [11162](https://github.com/helidon-io/helidon/pull/11162)
- Tests: Accounts for Hibernate 6.6 and future versions' unique interpretation of an area of the JPA spec [11188](https://github.com/helidon-io/helidon/pull/11188)
- Tests: Enable microprofile/tests/tck/tck-config/src/test/tck-suite.xml tests [8173](https://github.com/helidon-io/helidon/pull/8173)
- Tests: Fix AckMPTest RC when delayed ack asks offset of the next message [10831](https://github.com/helidon-io/helidon/pull/10831)
- Tests: Fix concurrent update problem in test log handler [10823](https://github.com/helidon-io/helidon/pull/10823)
- Tests: Fix timeout duration in test [11040](https://github.com/helidon-io/helidon/pull/11040)
- Tests: Isolate tests modules with -Ptests [11280](https://github.com/helidon-io/helidon/pull/11280)
- Tests: Java 25 test fixes [11293](https://github.com/helidon-io/helidon/pull/11293)
- Tests: Remove flaky HTTP/2 CutConnectionTest [11296](https://github.com/helidon-io/helidon/pull/11296)
- Tests: Remove unused types from gson test. [10992](https://github.com/helidon-io/helidon/pull/10992)
- Tests: Remove usage of local environment variables in test. [10878](https://github.com/helidon-io/helidon/pull/10878)
- Tests: Tolerate test log tracing output that has attributes with no value [11085](https://github.com/helidon-io/helidon/pull/11085)


## [4.3.4]

This release contains bugfixes and dependency upgrades and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### CHANGES

- JSON-RPC: Add support for SSE event sources to JsonRpcResponse [11092](https://github.com/helidon-io/helidon/pull/11092)
- Metrics: Log warnings (if not configured to suppress) upon multiple instantiations of `MMeterRegistry` [11090](https://github.com/helidon-io/helidon/pull/11090)
- Tracing: Tolerate test log tracing output that has attributes with no value [11102](https://github.com/helidon-io/helidon/pull/11102)
- WebServer: Fix issues with trailers in HTTP/2 [11088](https://github.com/helidon-io/helidon/pull/11088)
- WebServer: Fixed parsing of HTTP prologue for big endian machines [11089](https://github.com/helidon-io/helidon/pull/11089)
- Dependencies: Upgrade commons-logging to 1.3.5 [11103](https://github.com/helidon-io/helidon/pull/11103)
- Dependencies: Upgrade GSON to 2.13.2  [11101](https://github.com/helidon-io/helidon/pull/11101)
- Dependencies: Upgrade slf4j to 2.0.17 [11100](https://github.com/helidon-io/helidon/pull/11100)
- Dependencies: Upgrade Jackson to 2.21.0 [11099](https://github.com/helidon-io/helidon/pull/11099)
- Dependencies: Upgrade OCI SDK to 3.78.1 [11095](https://github.com/helidon-io/helidon/pull/11095)
- Dependencies: Upgrade log4j to 2.25.3 [11094](https://github.com/helidon-io/helidon/pull/11094)
- Docs: Remove MCP page and its reference in MP docs [11091](https://github.com/helidon-io/helidon/pull/11091)
- Docs: Update OCI Integration documentation for SE [11093](https://github.com/helidon-io/helidon/pull/11093)

## [4.3.3]

This release contains bugfixes and dependency upgrades and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### CHANGES

- Builders: Correctly discover parent configured blueprints even when from a different module [10986](https://github.com/helidon-io/helidon/pull/10986)
- Fault Tolerance: Terminate monitor thread created by the timeout implementation when supplier returns [10855](https://github.com/helidon-io/helidon/pull/10855)
- gRPC: Fix problem handling server-side gRPC errors. Handles grpc-status headers [10958](https://github.com/helidon-io/helidon/pull/10958)
- gRPC: Fix "typo" in header name construction. Use the correct create method [10989](https://github.com/helidon-io/helidon/pull/10989)
- Metrics: Improve Prometheus output performance [10856](https://github.com/helidon-io/helidon/pull/10856)
- OCI: Fully deprecate old OCI SE support [10971](https://github.com/helidon-io/helidon/pull/10971)
- OpenAPI: Export package from OpenAPI UI integration module [10988](https://github.com/helidon-io/helidon/pull/10988)
- OpenAPI: Fix incorrect config examples and text for customizing UI settings in SE [10957](https://github.com/helidon-io/helidon/pull/10957)
- OTel: Fix concurrent update problem in test log handler [10959](https://github.com/helidon-io/helidon/pull/10959)
- WebClient: Do not switch to chunked encoding in webclient when the length is known [10854](https://github.com/helidon-io/helidon/pull/10854)
- Build: Make sure we have a plugin dependency for features codegen annotation processor path. [10982](https://github.com/helidon-io/helidon/pull/10982)
- Dependencies: Upgrade apache commons-text to 1.15.0 (#10976) [10980](https://github.com/helidon-io/helidon/pull/10980)
- Dependencies: Upgrade Netty to 4.1.130.Final [10981](https://github.com/helidon-io/helidon/pull/10981)
- Tests: Free disk space in tests job [10852](https://github.com/helidon-io/helidon/pull/10852)

## [4.3.2]

This release contains bugfixes and dependency upgrades and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### CHANGES

- Declarative: Update to web server observability features to support Helidon declarative [10764](https://github.com/helidon-io/helidon/pull/10764)
- gRPC: improvements and a bug fix for large data uploads [10797](https://github.com/helidon-io/helidon/pull/10797)
- gRPC: New gRPC server SPI and gRPC tracing refactoring [10771](https://github.com/helidon-io/helidon/pull/10771)
- HTTP/2: Create correct HTTP/2 settings for a new stream in gRPC client [10814](https://github.com/helidon-io/helidon/pull/10814)
- HTTP/2: Fix dynamic table cpu burn #10472 [10806](https://github.com/helidon-io/helidon/pull/10806)
- HTTP/2: Fix http2 client dynamic table RC [10821](https://github.com/helidon-io/helidon/pull/10821)
- HTTP/2: Infinite loop during webservice request in io.helidon.http.http2.Http2Headers.DynamicTable#add #10472 [10502](https://github.com/helidon-io/helidon/pull/10502)
- Security: JwtProvider expected audience is no longer mandatory [10778](https://github.com/helidon-io/helidon/pull/10778)
- Security: OIDC JWE support [10760](https://github.com/helidon-io/helidon/pull/10760)
- WebClient: ClientRequestBase incorrectly rejects non-lowercase schemes #10752 [10780](https://github.com/helidon-io/helidon/pull/10780)
- WebServer: Add beforeSend method to server response [10770](https://github.com/helidon-io/helidon/pull/10770)
- WebServer: Do not set an initial value for SO_RCVBUF [10801](https://github.com/helidon-io/helidon/pull/10801)
- Build: Do not deploy helidon-data-sql-testing [10818](https://github.com/helidon-io/helidon/pull/10818)
- Build: Remove unused plugin declaration for helidon-service-maven-plugin [10737](https://github.com/helidon-io/helidon/pull/10737)
- Dependencies: Bump com.oracle.oci.sdk:oci-java-sdk-bom from 3.73.1 to 3.75.0 in /dependencies [10796](https://github.com/helidon-io/helidon/pull/10796)
- Dependencies: Fix warnings logged from SnakeYAML; update SnakeYAML to 2.5 [10754](https://github.com/helidon-io/helidon/pull/10754)
- Dependencies: Remove direct dependency on commons-text [10804](https://github.com/helidon-io/helidon/pull/10804)
- Dependencies: Update Jackson to 2.20.0. Update owasp dependency check [10776](https://github.com/helidon-io/helidon/pull/10776)
- Dependencies: Upgrade antlr to 4.13.2 [10803](https://github.com/helidon-io/helidon/pull/10803)
- Dependencies: Upgrade google-api-client to 2.8.1 [10793](https://github.com/helidon-io/helidon/pull/10793)
- Dependencies: Upgrade H2 to 2.4.240 [10758](https://github.com/helidon-io/helidon/pull/10758)
- Docs: Added support for `@value` javadoc reference to resolve into value in docs [10759](https://github.com/helidon-io/helidon/pull/10759)
- Docs: Do not replace `#` sign for "href" links in `@see` [10772](https://github.com/helidon-io/helidon/pull/10772)
- Docs: Fix bad links in generated documentation. [10779](https://github.com/helidon-io/helidon/pull/10779)
- Docs: JSON Schema documentation [10748](https://github.com/helidon-io/helidon/pull/10748)
- Docs: Several gRPC server doc improvements [10750](https://github.com/helidon-io/helidon/pull/10750)
- Examples: Fix casing in Docketfile mustache templates [10766](https://github.com/helidon-io/helidon/pull/10766)
- Tests: Shard-off Helidon Data tests [10799](https://github.com/helidon-io/helidon/pull/10799)

## [4.3.1]

This release contains bugfixes and dependency upgrades and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### CHANGES

- Config: Use requires transitive for service.registry [10744](https://github.com/helidon-io/helidon/pull/10744)
- JSON-RPC: Include the JSON-RPC ID in all error responses when available [10740](https://github.com/helidon-io/helidon/pull/10740)
- LC4J: Add JSON Schema and lc4j codegens to apt bundle #10723 [10747](https://github.com/helidon-io/helidon/pull/10747)
- Dependencies: Bump lc4j to 1.6.0 [10746](https://github.com/helidon-io/helidon/pull/10746)


## [4.3.0]

This minor release of Helidon contains important bugfixes and enhancements and is recommended for all users of Helidon 4.
This release is API compatible with 4.2 with the exception of a change to the builder API that we believe is rarely used. See below.

A minimum of Java 21 is required to use Helidon 4. Java 25 is recommended.

### NOTABLE CHANGES

Helidon 4.3.0 introduces new preview features (as preview features these APIs are subject to change):

- Helidon Declarative for HTTP, Fault Tolerance and Scheduling 
- Helidon Data 
- LC4J 1.5.0 support with additional providers
- JSON-RPC support
- Eureka Discovery support
- JSON Schema support (incubating)

### BREAKING CHANGES

#### Configured Builders

This change only impacts you if you have implemented configured builders using the following annotations from the `io.helidon.builder.api` package:

- `@Prototype.Configured`
- `@Option.Configured`

We expect this situation to be rare. If you have implemented a configured builder then be aware of the following:

- If your configured builder has a dependency on `io.helidon.common.config:helidon-common-config` then you must replace that dependency with `io.helidon.config:helidon-config`
- Configured builders generated with Helidon 4.3.0 will not work with older versions of Helidon 4.
- Configured builders generated with Helidon 4.2.4+ will work with Helidon 4.3.0.
- Configured builders generated with Helidon 4.2.3 or earlier will not work with 4.3.0, and must be re-generated.

### DEPRECATIONS

- `io.helidon.common.config.Config` is deprecated. This class was not typically used by end user applications. Any use of `io.helidon.common.config.Config` should be replaced with `io.helidon.config.Config` (which is fully compatible with io.helidon.common.config.Config).

### CHANGES

- Builders: Allow full customization of singular setter for collections and maps. [10511](https://github.com/helidon-io/helidon/pull/10511)
- Builders: Builder fix for not-configured providers [10296](https://github.com/helidon-io/helidon/pull/10296)
- Builders: Check supertypes during validation of runtime types. Added test [10273](https://github.com/helidon-io/helidon/pull/10273)
- Builders: Fix wrong method generated for factory methods in builder [10522](https://github.com/helidon-io/helidon/pull/10522)
- Builders: Support for nested types with generics in configured options in blueprints [10262](https://github.com/helidon-io/helidon/pull/10262)
- Builders: Support for varargs in common types [10228](https://github.com/helidon-io/helidon/pull/10228)
- Builders: TypeName multidimensional array support added [10236](https://github.com/helidon-io/helidon/pull/10236)
- Builders: Updated parsing of annotations from String for class model and builder [10318](https://github.com/helidon-io/helidon/pull/10318)
- Codegen updates [10069](https://github.com/helidon-io/helidon/pull/10069)
- Codegen: Fixed regexp for identifying class tokens to be replaced with imports in class model. [10180](https://github.com/helidon-io/helidon/pull/10180)
- Common: Avoid recursive update in TypeStash [10649](https://github.com/helidon-io/helidon/pull/10649)
- Config provider fix default profiled config sources [10169](https://github.com/helidon-io/helidon/pull/10169)
- Config: Adjusts OCI vault config sources to read only secret versions that are extant and in the Current rotation state [10035](https://github.com/helidon-io/helidon/pull/10035)
- Config: Change occurrences of `"${AES"` to `"${GCM"` [10659](https://github.com/helidon-io/helidon/pull/10659)
- Config: Common config now has a config factory [10427](https://github.com/helidon-io/helidon/pull/10427)
- Config: Config.global() updates [10170](https://github.com/helidon-io/helidon/pull/10170)
- Config: Deprecate common config and replace its usages [10489](https://github.com/helidon-io/helidon/pull/10489)
- Config: Do not warn about setting a config to registry when using Config.global [10367](https://github.com/helidon-io/helidon/pull/10367)
- Config: Fix `asMap` method in MP config on SE config delegate for empty values [10038](https://github.com/helidon-io/helidon/pull/10038)
- Config: Fix change event support for lazy config sources. [10697](https://github.com/helidon-io/helidon/pull/10697)
- Config: Global config now works consistent with Testing.Test and global service registry [10648](https://github.com/helidon-io/helidon/pull/10648)
- Config: Rename TestFilterService to FilterServiceTest so it is run [10656](https://github.com/helidon-io/helidon/pull/10656)
- Config: Services.set for config will set both config contracts [10473](https://github.com/helidon-io/helidon/pull/10473)
- Config: Set addClasspath to true so config encryption jar is runnable [10658](https://github.com/helidon-io/helidon/pull/10658)
- Context propagation over HTTP [10200](https://github.com/helidon-io/helidon/pull/10200)
- CORS: For MP CORS, suppress explanation of rejection in response; log it instead [10655](https://github.com/helidon-io/helidon/pull/10655)
- CORS: In MP CORS do not add CORS headers if request is rejected [10676](https://github.com/helidon-io/helidon/pull/10676)
- CORS: Reduce text in CORS response status [10631](https://github.com/helidon-io/helidon/pull/10631)
- Data: Helidon Data documentation fixes. [10696](https://github.com/helidon-io/helidon/pull/10696)
- Data: Helidon data Repository [9993](https://github.com/helidon-io/helidon/pull/9993)
- DbClient - return generated IDs from INSERT statement. [9081](https://github.com/helidon-io/helidon/pull/9081)
- Declarative: Add default value for config property. [10290](https://github.com/helidon-io/helidon/pull/10290)
- Declarative: Class model constants in annotations [10238](https://github.com/helidon-io/helidon/pull/10238)
- Declarative: Codegen and supporting types for runtime of Helidon Declarative APIs [10215](https://github.com/helidon-io/helidon/pull/10215)
- Declarative: configuration expression [10491](https://github.com/helidon-io/helidon/pull/10491)
- Declarative: Fixed missing required query and header parameters in declarative [10668](https://github.com/helidon-io/helidon/pull/10668)
- Declarative: Introduction of APIs for Helidon Declarative [10136](https://github.com/helidon-io/helidon/pull/10136)
- Declarative: Use get instead of getString in declarative HTTP, as it bypasses usage of Mappers. [10618](https://github.com/helidon-io/helidon/pull/10618)
- Discovery: Adds requested cross references in Discovery documentation [10605](https://github.com/helidon-io/helidon/pull/10605)
- Discovery: Introduces a Eureka-backed Discovery implementation [10554](https://github.com/helidon-io/helidon/pull/10554)
- Discovery: Introduces Discovery [10476](https://github.com/helidon-io/helidon/pull/10476)
- Feature metadata now uses a JSON based format [9966](https://github.com/helidon-io/helidon/pull/9966)
- Features: Use `SetUpFeatures` annotation [10037](https://github.com/helidon-io/helidon/pull/10037)
- FT: Fault Tolerance API update for declarative [10074](https://github.com/helidon-io/helidon/pull/10074)
- gRPC: Adds support for a gRPC reflection service [10014](https://github.com/helidon-io/helidon/pull/10014)
- gRPC: Adds support for gRPC reflection service version v1alpha  [10122](https://github.com/helidon-io/helidon/pull/10122)
- gRPC: Adds support for new gRPC MP annotation  [10276](https://github.com/helidon-io/helidon/pull/10276)
- gRPC: Adds support for tracing to gRPC client [10314](https://github.com/helidon-io/helidon/pull/10314)
- gRPC: Decrease log level severity when a stream timeout is retried [10445](https://github.com/helidon-io/helidon/pull/10445)
- gRPC: Ensures gRPC client calls pass metadata as headers [10301](https://github.com/helidon-io/helidon/pull/10301)
- gRPC: Fix gRPC ALPN negotiation by advertising h2 protocol [10439](https://github.com/helidon-io/helidon/pull/10439)
- gRPC: Fixes problems cancelling a client-streaming gRPC call [10128](https://github.com/helidon-io/helidon/pull/10128)
- gRPC: Fixes problems converting HTTP/2 headers to Metadata [10300](https://github.com/helidon-io/helidon/pull/10300)
- gRPC: grpc changes for proper event notification and tracing span propagation [10403](https://github.com/helidon-io/helidon/pull/10403)
- gRPC: Improvements [10147](https://github.com/helidon-io/helidon/pull/10147)
- gRPC: Improves support for new gRPC V2 blocking stub calls [10453](https://github.com/helidon-io/helidon/pull/10453)
- gRPC: Proper handling of ACK frames and long gRPC data frames [10303](https://github.com/helidon-io/helidon/pull/10303)
- gRPC: Refactors code that handles gRPC interceptors in webserver [10089](https://github.com/helidon-io/helidon/pull/10089)
- gRPC: Replaces TODOs with proper argument validation  [10112](https://github.com/helidon-io/helidon/pull/10112)
- Grpc: Small fix for grpc deprecation [10606](https://github.com/helidon-io/helidon/pull/10606)
- gRPC: Support for gRPC server metrics [10098](https://github.com/helidon-io/helidon/pull/10098)
- gRPC: Support for metrics in gRPC client [10101](https://github.com/helidon-io/helidon/pull/10101)
- Health: Add ability to exclude health checks by name; clarify doc [10379](https://github.com/helidon-io/helidon/pull/10379)
- HTTP: Allow option for adding Iterable<String> header values [10331](https://github.com/helidon-io/helidon/pull/10331)
- HTTP: Check consistency of x-forwarded- headers; fix incorrect port assignment in compatibility helper [10336](https://github.com/helidon-io/helidon/pull/10336)
- HTTP: http module updates (constants for annotations, dependency plugin, javadocs fail on warning) [10088](https://github.com/helidon-io/helidon/pull/10088)
- HTTP/2: Connection checks update [10549](https://github.com/helidon-io/helidon/pull/10549)
- JSON Schema: incubating feature flag [10716](https://github.com/helidon-io/helidon/pull/10716)
- JSON Schema: Json schema support [10686](https://github.com/helidon-io/helidon/pull/10686)
- JSON-RPC: Add support for exception mappers to JSON-RPC [10663](https://github.com/helidon-io/helidon/pull/10663)
- JSON-RPC: Make request context available in JSON-RPC request [10712](https://github.com/helidon-io/helidon/pull/10712)
- JSON-RPC: Allow a JsonRpcResponse to obtain an SSE sink [10619](https://github.com/helidon-io/helidon/pull/10619)
- LC4J: Add Coherence ChatMemory Store Support [10438](https://github.com/helidon-io/helidon/pull/10438)
- LC4J: Add Coherence Embedding Store Support [10419](https://github.com/helidon-io/helidon/pull/10419)
- LC4J: LangChain4j integration update [10362](https://github.com/helidon-io/helidon/pull/10362)
- LC4J: Add Observability support around LangChain4J API calls [10446](https://github.com/helidon-io/helidon/pull/10446)
- LC4J: Fix empty collection set on lc4j builders [10609](https://github.com/helidon-io/helidon/pull/10609)
- LC4J: Fix NPE in ChatModelListener [10705](https://github.com/helidon-io/helidon/pull/10705)
- LC4J: Fix the metric tags to match the MP standard restrictions [10604](https://github.com/helidon-io/helidon/pull/10604)
- LC4J: McpClient and ToolProvider support added [10533](https://github.com/helidon-io/helidon/pull/10533)
- LC4J: Package private lc4j model factories [10678](https://github.com/helidon-io/helidon/pull/10678)
- MDC: Enhance MDC to allow mapping a key to a supplier of string; enhance tracing to add `trace_id`  [10143](https://github.com/helidon-io/helidon/pull/10143)
- Media: Add Gson Support [10265](https://github.com/helidon-io/helidon/pull/10265)
- Media: Fix Jackson when charset is used for Accept header. [10270](https://github.com/helidon-io/helidon/pull/10270)
- Media: JSON-P/B configuration methods added [10242](https://github.com/helidon-io/helidon/pull/10242)
- Metrics: Add support for `metrics.rest-request.enabled` (with dot instead of hyphen) in SE metrics config [10177](https://github.com/helidon-io/helidon/pull/10177)
- Metrics: Fix error in checking for out-of-order values in configured customizations [10573](https://github.com/helidon-io/helidon/pull/10573)
- Metrics: Manage REST request metrics for resource methods on a superclass [10198](https://github.com/helidon-io/helidon/pull/10198)
- Metrics: Move feature info from metrics API to Micrometer implementation component [10672](https://github.com/helidon-io/helidon/pull/10672)
- Metrics: Use common config instead of config with `Services.get` [10365](https://github.com/helidon-io/helidon/pull/10365)
- Metrics: Use Services.get(Config.class) instead of global config [10339](https://github.com/helidon-io/helidon/pull/10339)
- Modules: Move from old feature annotations and processor to new ones and codegen [10634](https://github.com/helidon-io/helidon/pull/10634)
- Native image: Update to h2 database native image support [10443](https://github.com/helidon-io/helidon/pull/10443)
- Native image: Automatically add classes from service.loader for reflection. [10560](https://github.com/helidon-io/helidon/pull/10560)
- OTel: Coordinate the OpenTelemetry tracing provider init with the new config-based init [10624](https://github.com/helidon-io/helidon/pull/10624)
- OTel: Fix assignment of `http.route`; do it during end-of-span processing because `matchingPattern` is not available earlier [10615](https://github.com/helidon-io/helidon/pull/10615)
- Performance: Use an instance of mappers when creating Headers, path, UriQuery etc. [10635](https://github.com/helidon-io/helidon/pull/10635)
- Scheduling: Support for tracking scheduled tasks. [10289](https://github.com/helidon-io/helidon/pull/10289)
- Scheduling: Update annotation design for scheduling to align with "namespace" classes [10073](https://github.com/helidon-io/helidon/pull/10073)
- Scheduling: Use helidon-common-features-codegen processor in helidon-scheduling [10500](https://github.com/helidon-io/helidon/pull/10500)
- Security: Deprecate Google Login Security Provider [10375](https://github.com/helidon-io/helidon/pull/10375)
- Security: JwtAuthProvider correct errors reported now [10458](https://github.com/helidon-io/helidon/pull/10458)
- Security: Leftover dependencies on jersey client removed from the OIDC [10643](https://github.com/helidon-io/helidon/pull/10643)
- Security: OIDC Client credentials flow fix [10709](https://github.com/helidon-io/helidon/pull/10709)
- Security: PKCE and Client credential flow added to the OIDC [9930](https://github.com/helidon-io/helidon/pull/9930)
- Security: Removed default header when abstain [10145](https://github.com/helidon-io/helidon/pull/10145)
- Security: Updated TLS implementation to handle endpoint identification algorithm for server [10532](https://github.com/helidon-io/helidon/pull/10532)
- Service Registry: CDI bridge for service registry + config factory improvements [9845](https://github.com/helidon-io/helidon/pull/9845)
- Service Registry: Fix issue with invalid registry if global registry is shutdown [10376](https://github.com/helidon-io/helidon/pull/10376)
- Service Registry: Remove unused code from AbstractRegistry and Registry [10428](https://github.com/helidon-io/helidon/pull/10428)
- Service Registry: Add debug logging when instantiating a service (resolves #10530) [10531](https://github.com/helidon-io/helidon/pull/10531)
- Service Registry: Adds service registry-sourced beans as selected alternatives to fix #10096 [10313](https://github.com/helidon-io/helidon/pull/10313)
- Service Registry: Update to ServiceRegistry API to add helper methods for qualified instances [10324](https://github.com/helidon-io/helidon/pull/10324)
- Service Registry: Improve performance of Services.get(Class). [10627](https://github.com/helidon-io/helidon/pull/10627)
- SSE: Adds support for multi-line SSE event [10406](https://github.com/helidon-io/helidon/pull/10406)
- Telemetry: Reusable telemetry tracing test utilities [10684](https://github.com/helidon-io/helidon/pull/10684)
- Testing: io.helidon.microprofile.testing.AddConfig* do not require a reset [10583](https://github.com/helidon-io/helidon/pull/10583)
- Testing: JUnit5 testing module is now marked as `open`, so we can run test on module path [10661](https://github.com/helidon-io/helidon/pull/10661)
- Tracing: Add config support for retry policy on OTLP exporters [10590](https://github.com/helidon-io/helidon/pull/10590)
- Tracing: Add missing assignment of value from config to OTel class for Zipkin exporter [10585](https://github.com/helidon-io/helidon/pull/10585)
- Tracing: Allow configuring OpenTelemetry overall and tracing using Helidon builders and config [10548](https://github.com/helidon-io/helidon/pull/10548)
- Tracing: Handle single baggage header with multiple assignments; add test [10470](https://github.com/helidon-io/helidon/pull/10470)
- Tracing: Make span limits configurable (add accidentally omitted `@Option.Configured` annotations) [10577](https://github.com/helidon-io/helidon/pull/10577)
- Tracing: Record limit outcomes, using them to build limit-related spans with correct parent [10464](https://github.com/helidon-io/helidon/pull/10464)
- Tracing: Remove duplicate assignment of OTel global instance [10611](https://github.com/helidon-io/helidon/pull/10611)
- Tracing: Update sampler type options in JaegerTracerBuilder. [9257](https://github.com/helidon-io/helidon/pull/9257)
- Util: Leverages SequencedMap semantic methods in common LruCache (#10000) [10002](https://github.com/helidon-io/helidon/pull/10002)
- WebClient: Compares values of the Upgrade header ignoring case in WebClient [10115](https://github.com/helidon-io/helidon/pull/10115)
- WebClient: Content decoders are now properly used with chunked transfer [10448](https://github.com/helidon-io/helidon/pull/10448)
- WebClient: Copies underlying byte buffer passed from application  [10358](https://github.com/helidon-io/helidon/pull/10358)
- WebClient: Full debugging possible for HTTP client requests [10231](https://github.com/helidon-io/helidon/pull/10231)
- WebClient: Read timeout deprecated in the ConnectionKey [10353](https://github.com/helidon-io/helidon/pull/10353)
- WebClient: SecurityEnvironment query propagation [10213](https://github.com/helidon-io/helidon/pull/10213)
- WebServer: Add header to metrics, health, OpenAPI, info, and config output to discourage browsers from sniffing data to infer the content type [10116](https://github.com/helidon-io/helidon/pull/10116)
- WebServer: Add tracing support to concurrenty limits [10189](https://github.com/helidon-io/helidon/pull/10189)
- WebServer: Adds support for JSON-RPC client and server APIs [10244](https://github.com/helidon-io/helidon/pull/10244)
- WebServer: Drop prefix in singular map methods generated from JsonRpcHandlersBlueprint [10541](https://github.com/helidon-io/helidon/pull/10541)
- WebServer: Ensure exception is not lost if thrown after data was written and there is an exception handler [10675](https://github.com/helidon-io/helidon/pull/10675)
- WebServer: Error handling no longer resets headers on response [10581](https://github.com/helidon-io/helidon/pull/10581)
- WebServer: Fix 10124 UnknownFormatConversionException in log statement [10211](https://github.com/helidon-io/helidon/pull/10211)
- WebServer: Fix content type handling in server request headers. [10191](https://github.com/helidon-io/helidon/pull/10191)
- WebServer: Fix for #10154 Graceful shutdown [10158](https://github.com/helidon-io/helidon/pull/10158)
- WebServer: Optimizations on hot path of the webserver [10621](https://github.com/helidon-io/helidon/pull/10621)
- WebServer: Path pattern fix for WebServer [10162](https://github.com/helidon-io/helidon/pull/10162)
- WebServer: Provides access to matching pattern in ServerRequest [10032](https://github.com/helidon-io/helidon/pull/10032)
- WebServer: route can match based on request headers [10070](https://github.com/helidon-io/helidon/pull/10070)
- WebServer: Shutdown services in reverse order (fixes issue #10239) [10240](https://github.com/helidon-io/helidon/pull/10240)
- WebServer: Shutdown services in reverse order when using `Weight` (fixes issue #10267) [10268](https://github.com/helidon-io/helidon/pull/10268)
- WebServer: Static content service a single resource from classpath [10558](https://github.com/helidon-io/helidon/pull/10558)
- WebServer: Use ofNullable for matching pattern [10054](https://github.com/helidon-io/helidon/pull/10054)
- WebServer: Validate that a webserver filter behaves correctly, throw an exception if not [10703](https://github.com/helidon-io/helidon/pull/10703)
- WebServer: Validate that named routing has an existing named listener. [10087](https://github.com/helidon-io/helidon/pull/10087)
- WebSocket: Propagate low-level exceptions WsListener [10571](https://github.com/helidon-io/helidon/pull/10571)
- WebSocket: Use rawQuery() instead of query() in Tyrus integration code [10492](https://github.com/helidon-io/helidon/pull/10492)
- Build: Add checkstyle rules to forbid `assert` keyword and fixme/todo comments [10067](https://github.com/helidon-io/helidon/pull/10067)
- Build: Add project names to langchain4j modules. Add urls to application poms. [10182](https://github.com/helidon-io/helidon/pull/10182)
- Build: Ensure aggregated javadocs are built as part of release profile [10498](https://github.com/helidon-io/helidon/pull/10498)
- Build: Increase Linux runner free disk space [10043](https://github.com/helidon-io/helidon/pull/10043)
- Build: Metadata module and loading of files compatible with single jars [10660](https://github.com/helidon-io/helidon/pull/10660)
- Build: migrate release workflow to use Central Publishing Portal [10114](https://github.com/helidon-io/helidon/pull/10114)
- Build: Pipeline - Run build and test on latest stable java version [9892](https://github.com/helidon-io/helidon/pull/9892)
- Build: Update cache-config.xml [10319](https://github.com/helidon-io/helidon/pull/10319)
- Cleanup: Remove unused class EWMA [10480](https://github.com/helidon-io/helidon/pull/10480)
- Cleanup: Remove unused class InterceptorBase and his subclass [10495](https://github.com/helidon-io/helidon/pull/10495)
- Cleanup: Remove unused class io.helidon.microprofile.metrics.ExemplarServiceManager [10591](https://github.com/helidon-io/helidon/pull/10591)
- Cleanup: Remove unused classes from webclient/http2 [10568](https://github.com/helidon-io/helidon/pull/10568)
- Cleanup: Remove unused code from HelidonGauge and MetricStore [10316](https://github.com/helidon-io/helidon/pull/10316)
- Cleanup: Remove unused code from io.helidon.metrics.providers.micrometer.MMeter [10281](https://github.com/helidon-io/helidon/pull/10281)
- Cleanup: Removed unnecessary modifier protected of utility methods in SchemaGeneratorHelper [10309](https://github.com/helidon-io/helidon/pull/10309)
- Cleanup: Removed unused classes from microprofile/metrics [10405](https://github.com/helidon-io/helidon/pull/10405)
- Cleanup: Removed unused code from FaultToleranceMetrics [10308](https://github.com/helidon-io/helidon/pull/10308)
- Dependencies: Add helidon-data-codegen to helidon-bundles-apt [10566](https://github.com/helidon-io/helidon/pull/10566)
- Dependencies: Adopt Micrometer 1.15.2 [10451](https://github.com/helidon-io/helidon/pull/10451)
- Dependencies: Align ojdbc version [10692](https://github.com/helidon-io/helidon/pull/10692)
- Dependencies: Bump com.oracle.oci.sdk:oci-java-sdk-bom from 3.72.0 to 3.73.1 in /dependencies [10695](https://github.com/helidon-io/helidon/pull/10695)
- Dependencies: Bump up lc4j to 1.3.0 [10567](https://github.com/helidon-io/helidon/pull/10567)
- Dependencies: Bump-up lc4j 1.3.0 -> 1.5.0 [10683](https://github.com/helidon-io/helidon/pull/10683)
- Dependencies: commons lang 3.18.0 [10387](https://github.com/helidon-io/helidon/pull/10387)
- Dependencies: Force upgrade jinjava fourth party dependency to 2.8.1 [10689](https://github.com/helidon-io/helidon/pull/10689)
- Dependencies: Micro Upgrades to microprofile lra, reactive messaging, reactive operators [10436](https://github.com/helidon-io/helidon/pull/10436)
- Dependencies: Update Jakarta EL implementation to org.glassfish.expressly:expressly:5.0.0 [10378](https://github.com/helidon-io/helidon/pull/10378)
- Dependencies: Update jandex-maven-plugin version to match that of jandex lib [10178](https://github.com/helidon-io/helidon/pull/10178)
- Dependencies: Update MP OpenAPI to 3.1.2 [10076](https://github.com/helidon-io/helidon/pull/10076)
- Dependencies: Update to Jandex 3.3.0 [10080](https://github.com/helidon-io/helidon/pull/10080)
- Dependencies: Upgrade eclipselink to 4.0.7 [10287](https://github.com/helidon-io/helidon/pull/10287)
- Dependencies: Upgrade google-api-java-client to 2.7.2 and address dep convergence [10019](https://github.com/helidon-io/helidon/pull/10019)
- Dependencies: Upgrade gson to 2.13.1 [10407](https://github.com/helidon-io/helidon/pull/10407)
- Dependencies: Upgrade hibernate-validator to 8.0.2 [10053](https://github.com/helidon-io/helidon/pull/10053)
- Dependencies: Upgrade jaxb-core, -impl, -runtime [10513](https://github.com/helidon-io/helidon/pull/10513)
- Dependencies: Upgrade jgit to 7.3.0 [10602](https://github.com/helidon-io/helidon/pull/10602)
- Dependencies: Upgrade kafka-clients to 3.9.1 [10282](https://github.com/helidon-io/helidon/pull/10282)
- Dependencies: Upgrade netty to 4.1.126.Final [10644](https://github.com/helidon-io/helidon/pull/10644)
- Dependencies: Upgrade okhttp3 to 4.12.0. Do a little cleanup. [10529](https://github.com/helidon-io/helidon/pull/10529)
- Dependencies: Upgrade typesafe-config to 1.4.4 [10442](https://github.com/helidon-io/helidon/pull/10442)
- Dependencies: Upgrade Weld [10484](https://github.com/helidon-io/helidon/pull/10484)
- Dependencies: Upgrades apache commons lang to 3.18.0 [10528](https://github.com/helidon-io/helidon/pull/10528)
- Dependencies: Upgrades ojdbc* and ucp* artifacts to 23.9.0.25.07 [10620](https://github.com/helidon-io/helidon/pull/10620)
- Dependencies: Upgrades protobuf dependency to 4.31.1 [10462](https://github.com/helidon-io/helidon/pull/10462)
- Dependencies: Upgrades to gRPC 1.73.0 and removes reflection proto files [10412](https://github.com/helidon-io/helidon/pull/10412)
- Dependencies: Uptake build-tools 4.0.22 [10597](https://github.com/helidon-io/helidon/pull/10597)
- Dependencies: uses the 17 variants of ojdbc and ucp artifacts [10640](https://github.com/helidon-io/helidon/pull/10640)
- Docs: Adds documentation for Discovery [10569](https://github.com/helidon-io/helidon/pull/10569)
- Docs: Adds documentation for new JSON-RPC client and server APIs [10389](https://github.com/helidon-io/helidon/pull/10389)
- Docs: Changed example request method in WebClient docs [10557](https://github.com/helidon-io/helidon/pull/10557)
- Docs: Clarify javadoc of io.helidon.microprofile.server.Server start/stop (#8275) [10266](https://github.com/helidon-io/helidon/pull/10266)
- Docs: dependency fix for GraphQL server. [10218](https://github.com/helidon-io/helidon/pull/10218)
- Docs: describes interaction HelidonTest with MicroProfile Config profiles (#8849) [10306](https://github.com/helidon-io/helidon/pull/10306)
- Docs: Doc for Helidon config of OpenTelemetry [10587](https://github.com/helidon-io/helidon/pull/10587)
- Docs: Docs: remove use of Config.global(config) setter [10477](https://github.com/helidon-io/helidon/pull/10477)
- Docs: Fix error in link to OTel semantic conventions [10594](https://github.com/helidon-io/helidon/pull/10594)
- Docs: Fix typo in webserver docs [10061](https://github.com/helidon-io/helidon/pull/10061)
- Docs: fixes typo in REST.request configuration option [10173](https://github.com/helidon-io/helidon/pull/10173)
- Docs: Helidon Data docs [10534](https://github.com/helidon-io/helidon/pull/10534)
- Docs: Helidon MP app on OCI Guide (8353) [10079](https://github.com/helidon-io/helidon/pull/10079)
- Docs: Improvements to gRPC SE and MP docs [10347](https://github.com/helidon-io/helidon/pull/10347)
- Docs: Initial documentation for Helidon Declarative [10691](https://github.com/helidon-io/helidon/pull/10691)
- Docs: Javadoc on blueprint can now contain simple references to other methods. [10562](https://github.com/helidon-io/helidon/pull/10562)
- Docs: Lc4j doc update [10674](https://github.com/helidon-io/helidon/pull/10674)
- Docs: Recommend Java 25 [10681](https://github.com/helidon-io/helidon/pull/10681)
- Docs: Remove asciidoc collapsible as it's unsupported [10269](https://github.com/helidon-io/helidon/pull/10269)
- Docs: specify version of gen ai metrics specs [10613](https://github.com/helidon-io/helidon/pull/10613)
- Docs: Top-level bullets for AI in the docs [10693](https://github.com/helidon-io/helidon/pull/10693)
- Docs: Update doc for removal of RequestPredicate in [10210](https://github.com/helidon-io/helidon/pull/10210)
- Docs: Update Helidon SE WebClient Guide to match Helidon quickstart [10600](https://github.com/helidon-io/helidon/pull/10600)
- Docs: Update to documentation of internal features [10393](https://github.com/helidon-io/helidon/pull/10393)
- Docs: Update to security documentation to clarify a statement [10251](https://github.com/helidon-io/helidon/pull/10251)
- Docs: Updates class comment dropping remark about interal use only [10351](https://github.com/helidon-io/helidon/pull/10351)
- Docs: Updates to gRPC documentation [10108](https://github.com/helidon-io/helidon/pull/10108)
- Tests: Disable only the slowest test in FileSystemWatcherTest [9682](https://github.com/helidon-io/helidon/pull/9682)
- Tests: Fix failing CRaC integration test [10523](https://github.com/helidon-io/helidon/pull/10523)
- Tests: Fix intermittent AckMpTest #7011 [10524](https://github.com/helidon-io/helidon/pull/10524)
- Tests: Fix test problems with REST client metrics; also fix lack of support for on-demand registration of REST client metrics [10274](https://github.com/helidon-io/helidon/pull/10274)
- Tests: Fixes a timing issue in EurekaDiscoveryIT.java [10574](https://github.com/helidon-io/helidon/pull/10574)
- Tests: Insulate metrics update test from possible timing issues [10288](https://github.com/helidon-io/helidon/pull/10288)
- Tests: Quickly and temporarily fixes intermittent Eureka integration test failures [10584](https://github.com/helidon-io/helidon/pull/10584)
- Tests: Runs gRPC metric enable/disable tests in separate VMs [10164](https://github.com/helidon-io/helidon/pull/10164)
- Tests: Simplify ready loop in WebClient proxy tests [10120](https://github.com/helidon-io/helidon/pull/10120)
- Tests: Update test OEL based docker images [10027](https://github.com/helidon-io/helidon/pull/10027)


# [4.2.7]

This release contains important bugfixes and dependency upgrades and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

- For MP CORS, suppress explanation of rejection in response; log it instead [10671](https://github.com/helidon-io/helidon/pull/10671)
- Reduce text in CORS response status [10670](https://github.com/helidon-io/helidon/pull/10670)
- Set addClasspath to true so config encryption jar is runnable [10669](https://github.com/helidon-io/helidon/pull/10669)
- Upgrade jgit to 7.3.0 [10653](https://github.com/helidon-io/helidon/pull/10653)
- Upgrade netty to 4.1.126.Final [10652](https://github.com/helidon-io/helidon/pull/10652)
- Upgrade oci sdk to 3.72.0 [10652](https://github.com/helidon-io/helidon/pull/10652)

# [4.2.6]

This release contains important bugfixes and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

- WebServer: Connection checks update [10539](https://github.com/helidon-io/helidon/pull/10539)
- Dependencies: Upgrade jaxb-core, -impl, -runtime [10537](https://github.com/helidon-io/helidon/pull/10537)
- Build: Ensure aggregated javadocs are built as part of release profile [10536](https://github.com/helidon-io/helidon/pull/10536)

## [4.2.5]

This release contains important bugfixes and enhancements and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

- Config: Common config now has a config factory [10474](https://github.com/helidon-io/helidon/pull/10474)
- Config: Remove deprecation of Config.global() getter [10392](https://github.com/helidon-io/helidon/pull/10392)
- Config: Services.set for config will set both config contracts [10475](https://github.com/helidon-io/helidon/pull/10475)
- Config: Update to correctly handle global config without issuing a warning [10444](https://github.com/helidon-io/helidon/pull/10444)
- gRPC: Decrease log level severity when a stream timeout is retried [10467](https://github.com/helidon-io/helidon/pull/10467)
- gRPC: grpc changes for proper event notification and tracing span propagation [10466](https://github.com/helidon-io/helidon/pull/10466)
- Health: Add ability to exclude health checks by name; clarify doc [10465](https://github.com/helidon-io/helidon/pull/10465)
- Native Image: Update to h2 database native image support [10468](https://github.com/helidon-io/helidon/pull/10468)
- Tracing: Handle single baggage header with multiple assignments; add test [10479](https://github.com/helidon-io/helidon/pull/10479)
- Dependencies: commons lang 3.18.0 [10417](https://github.com/helidon-io/helidon/pull/10417)
- Dependencies: Upgrade gson to 2.13.1  [10418](https://github.com/helidon-io/helidon/pull/10418)
- Dependencies: Upgrade protobuf to 3.25.8 [10461](https://github.com/helidon-io/helidon/pull/10461)
- Dependencies: Uptake build-tools 4.0.20 (#10481) [10482](https://github.com/helidon-io/helidon/pull/10482)
- Docs: remove use of Config.global(config) setter [10478](https://github.com/helidon-io/helidon/pull/10478)

## [4.2.4]

This release contains important bugfixes and enhancements and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

- gRPC: gRPC bug fixes and enhancements [10330](https://github.com/helidon-io/helidon/pull/10330)
- Http: Check consistency of x-forwarded- headers; fix incorrect port assignment in compatibility helper [10349](https://github.com/helidon-io/helidon/pull/10349)
- Metrics: Fix test problems with REST client metrics; also fix lack of support for on-demand registration of REST client metrics [10333](https://github.com/helidon-io/helidon/pull/10333)
- Metrics: Use Services.get(Config.class) instead of global config [10350](https://github.com/helidon-io/helidon/pull/10350)
- Media: Add Gson Support [10344](https://github.com/helidon-io/helidon/pull/10344)
- Media: Fix Jackson when charset is used for Accept header. [10343](https://github.com/helidon-io/helidon/pull/10343)
- MicroProfile: Adds service registry-sourced beans as selected alternatives to fix #10096 [10341](https://github.com/helidon-io/helidon/pull/10341)
- Security: PKCE and Client credential flow added to the OIDC [10348](https://github.com/helidon-io/helidon/pull/10348)
- WebClient: Full debugging possible for HTTP client requests [10346](https://github.com/helidon-io/helidon/pull/10346)
- WebClient: Read timeout deprecated in the ConnectionKey [10366](https://github.com/helidon-io/helidon/pull/10366)
- WebServer: Shutdown services in reverse order (fixes issue #10239) [10332](https://github.com/helidon-io/helidon/pull/10332)
- WebServer: Shutdown services in reverse order when using `Weight` (fixes issue #10267) [10340](https://github.com/helidon-io/helidon/pull/10340)
- Build: Update cache-config.xml [10356](https://github.com/helidon-io/helidon/pull/10356)
- Build: Use Maven 3.9.9 [10329](https://github.com/helidon-io/helidon/pull/10329)
- Dependencies: Bump com.oracle.oci.sdk:oci-java-sdk-bom to 3.68.0 in /dependencies [10359](https://github.com/helidon-io/helidon/pull/10359)
- Dependencies: Upgrade eclipselink to 4.0.7 [10334](https://github.com/helidon-io/helidon/pull/10334)
- Dependencies: Upgrade kafka-clients to 3.9.1 [10328](https://github.com/helidon-io/helidon/pull/10328)
- Docs: Helidon MP app on OCI Guide (8353) [10342](https://github.com/helidon-io/helidon/pull/10342)
- Docs: Improvements to gRPC SE and MP docs [10357](https://github.com/helidon-io/helidon/pull/10357)
- Docs: Update to security documentation to clarify a statement [10345](https://github.com/helidon-io/helidon/pull/10345)

## [4.2.3]

This release contains important bugfixes and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

- Metrics: Add support for `metrics.rest-request.enabled` (with dot instead of hyphen) in SE metrics config [10208](https://github.com/helidon-io/helidon/pull/10208)
- Metrics: Manage REST request metrics for resource methods on a superclass [10216](https://github.com/helidon-io/helidon/pull/10216)
- Observability: Add header to metrics, health, OpenAPI, info, and config output to discourage browsers from sniffing data to infer the content type [10140](https://github.com/helidon-io/helidon/pull/10140)
- Security: Removed default header when abstain [10221](https://github.com/helidon-io/helidon/pull/10221)
- Security: SecurityEnvironment query propagation [10222](https://github.com/helidon-io/helidon/pull/10222)
- WebServer: Fix 10124 UnknownFormatConversionException in log statement [10212](https://github.com/helidon-io/helidon/pull/10212)
- WebServer: Fix content type handling in server request headers. [10209](https://github.com/helidon-io/helidon/pull/10209)
- WebServer: Path pattern fix for WebServer [10206](https://github.com/helidon-io/helidon/pull/10206)
- Build: Add project names to langchain4j modules. Add urls to application poms [10185](https://github.com/helidon-io/helidon/pull/10185)
- Build: migrate release workflow to use Central Publishing Portal [10188](https://github.com/helidon-io/helidon/pull/10188)
- Dependencies: Upgrade jgit to 7.2.1 [10205](https://github.com/helidon-io/helidon/pull/10205)
- Docs: dependency fix for GraphQL server. [10220](https://github.com/helidon-io/helidon/pull/10220)
- Docs: fixes typo in REST.request configuration option [10207](https://github.com/helidon-io/helidon/pull/10207)

## [4.2.2]

This release contains important bugfixes and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

- Config: Adjusts OCI vault config sources to read only secret versions that are extant and in the Current rotation state [10094](https://github.com/helidon-io/helidon/pull/10094)
- Config: Ensures SecretBundleNodeConfigSource can actually be polled [10091](https://github.com/helidon-io/helidon/pull/10091)
- Config: Fix `asMap` method in MP config on SE config delegate for empty values [10092](https://github.com/helidon-io/helidon/pull/10092)
- Testing: Use `SetUpFeatures` annotation [10093](https://github.com/helidon-io/helidon/pull/10093)
- Build: Update test OEL based docker images [10046](https://github.com/helidon-io/helidon/pull/10046)
- Build: Increase Linux runner free disk space [10045](https://github.com/helidon-io/helidon/pull/10045)

## [4.2.1]

This release contains important bugfixes and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

- Builders: Fix usage of types with static builder method that does not return Builder class [9953](https://github.com/helidon-io/helidon/pull/9953)
- Config: Make sure Config.asMap() returns all nodes with values [9876](https://github.com/helidon-io/helidon/pull/9876)
- CORS: Encode paths before using `UriPath` in preparing `CrossOriginConfigMatchable` [9982](https://github.com/helidon-io/helidon/pull/9982)
- DBClient: Update DB Column to support null values correctly. [10005](https://github.com/helidon-io/helidon/pull/10005)
- JAX-RS: Adds config flag to disable header copying in JaxRsService [9990](https://github.com/helidon-io/helidon/pull/9990)
- Metrics: Apply config setting for built-in meter name case to extended KPI meter names [9800](https://github.com/helidon-io/helidon/pull/9800)
- Metrics: Use `Timer` base units to format `Timer#toString` and JSON output [9980](https://github.com/helidon-io/helidon/pull/9980)
- Metrics: Tolerate if `PostRequestMetricsSupport` is missing from request context [10010](https://github.com/helidon-io/helidon/pull/10010)
- Rest Client: Connector configuration improvements [9891](https://github.com/helidon-io/helidon/pull/9891)
- Security: OIDC Certificate bound access token [9922](https://github.com/helidon-io/helidon/pull/9922)
- Service Registry: Make sure service registry manager start works with empty binding [9852](https://github.com/helidon-io/helidon/pull/9852)
- Services Registry: Use runtime dependencies in Service Maven Plugin [9868](https://github.com/helidon-io/helidon/pull/9868)
- Tracing: Fix problems in tracing with headers that appear multiple times in an incoming request [9924](https://github.com/helidon-io/helidon/pull/9924)
- WebClient: Adds configurable buffering support to TcpClientConnection [9893](https://github.com/helidon-io/helidon/pull/9893)
- WebServer: Accepts colon ':' as a valid character in a URI as mandated by RFC 3986 [9864](https://github.com/helidon-io/helidon/pull/9864)
- WebServer: Adds support for new request processing event called beforeTrailers [9931](https://github.com/helidon-io/helidon/pull/9931)
- WebServer: Allow user error handling of `BadRequestException` when thrown from routing [9972](https://github.com/helidon-io/helidon/pull/9972)
- WebServer: Fix static content handling, where jar file was closed when it should… [9943](https://github.com/helidon-io/helidon/pull/9943)
- WebServer: H2 with IPv6 URI fix #9590 [9961](https://github.com/helidon-io/helidon/pull/9961)
- WebServer: Make `StaticContentFeature` weight mutable [9952](https://github.com/helidon-io/helidon/pull/9952)
- WebServer: Support Jersey on Helidon SE WebServer [9985](https://github.com/helidon-io/helidon/pull/9985)
- WebServer: Update path matchers to honor quantifiers in Regular expressions [9976](https://github.com/helidon-io/helidon/pull/9976)
- Archetypes: Update Coherence version to 25.03 [9983](https://github.com/helidon-io/helidon/pull/9983)
- Build: Update all module to be compilable and testable with Java 24. [9865](https://github.com/helidon-io/helidon/pull/9865)
- Cleanup: Remove unnecessary check in BiConsumerChain [9803](https://github.com/helidon-io/helidon/pull/9803)
- Cleanup: Remove unused class io.helidon.dbclient.jdbc.JdbcClientServiceContext [9926](https://github.com/helidon-io/helidon/pull/9926)
- Cleanup: Remove unused code from io.helidon.codegen.classmodel.Type [9874](https://github.com/helidon-io/helidon/pull/9874)
- Config: Ensures that Helidon does not violate the CDI specification by implementing jakarta.enterprise.inject.Instance or jakarta.inject.Provider [10017](https://github.com/helidon-io/helidon/pull/10017)
- Dependencies: Bump com.oracle.oci.sdk:oci-java-sdk-bom from 3.62.0 to 3.62.1 in /dependencies [9975](https://github.com/helidon-io/helidon/pull/9975)
- Dependencies: Upgrade byte-buddy to 1.17.5 and asm to 9.8 for Java 25 support [9964](https://github.com/helidon-io/helidon/pull/9964)
- Dependencies: Upgrade langchain4j to 0.36.2 [9954](https://github.com/helidon-io/helidon/pull/9954)
- Dependencies: Upgrade neo4j driver to 5.28.3 [9895](https://github.com/helidon-io/helidon/pull/9895)
- Dependencies: Upgrade parsson to 1.1.7 [9996](https://github.com/helidon-io/helidon/pull/9996)
- Deprecation of Microstream modules. [9871](https://github.com/helidon-io/helidon/pull/9871)
- Docs: Add docs about ability to use HelidonTest in a meta-annotation (#9944) [9978](https://github.com/helidon-io/helidon/pull/9978)
- Docs: Add Note for Preview features [9878](https://github.com/helidon-io/helidon/pull/9878)
- Docs: Broken doc link #9366 [9937](https://github.com/helidon-io/helidon/pull/9937)
- Docs: Clarifies configuration of concurrency limits [9917](https://github.com/helidon-io/helidon/pull/9917)
- Docs: Clarifies that FT metrics can only be enabled programmatically  [9916](https://github.com/helidon-io/helidon/pull/9916)
- Docs: Clarify docs about built-in healthchecks and Graal VM (#9021) [9807](https://github.com/helidon-io/helidon/pull/9807)
- Docs: Fix messaging documentation snippets (#9856) [9919](https://github.com/helidon-io/helidon/pull/9919)
- Docs: Minor change in the docs [9404](https://github.com/helidon-io/helidon/pull/9404)
- Docs: Revise OpenAPI doc page for controlling OpenAPI behavior [9977](https://github.com/helidon-io/helidon/pull/9977)
- Test: Adding missing test for OracleEmbeddingStoreConfig [9963](https://github.com/helidon-io/helidon/pull/9963)
- Test: Fixes race condition in BeforeTrailersTest [9984](https://github.com/helidon-io/helidon/pull/9984)
- Test: Make MP test annotations ordering deterministic [9904](https://github.com/helidon-io/helidon/pull/9904)
- Test: New gRPC test that uses the repeated keyword [9880](https://github.com/helidon-io/helidon/pull/9880)
- Test: Restore existing configuration on test container close [9988](https://github.com/helidon-io/helidon/pull/9988)

## [4.2.0]

This minor release of Helidon contains important bugfixes and enhancements and is recommended for all users of Helidon 4. It is API compatible with Helidon 4.1.X.

### Notable Changes

- Preview feature: Helidon Inject and Service Registry
- Preview feature: LangChain4J integration
- Preview feature: CRaC support

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

In addition to the changes listed below, 4.2.0 contains all fixes through Helidon 4.1.7.

- AI: Langchain4j integration [9733](https://github.com/helidon-io/helidon/pull/9733)
- AI: Add support for Ollama Langchain4j models [9749](https://github.com/helidon-io/helidon/pull/9749)
- AI: Langchain4j - adds support for Langchain4j Cohere provider. [9753](https://github.com/helidon-io/helidon/pull/9753)
- AI: Removed max retries from OpenAI streaming chat model [9767](https://github.com/helidon-io/helidon/pull/9767)
- CORS: CORS support helper change log level. [9846](https://github.com/helidon-io/helidon/pull/9846)
- Config: Deprecation of old config options now replaced by SocketOptions [9709](https://github.com/helidon-io/helidon/pull/9709)
- Config: Meta-configuration fixes [9233](https://github.com/helidon-io/helidon/pull/9233)
- Config: Use Helidon gRPC client in Config Etcd module [9674](https://github.com/helidon-io/helidon/pull/9674)
- Config: Use newly defined exception to report problems while processing meta config [9390](https://github.com/helidon-io/helidon/pull/9390)
- Config: Fix empty config values propagation #9506 [9750](https://github.com/helidon-io/helidon/pull/9750)
- CRaC support [9643](https://github.com/helidon-io/helidon/pull/9643)
- Cleanup: Remove unused code from ResourceUtil [9779](https://github.com/helidon-io/helidon/pull/9779)
- Fault Tolerance: Metrics support for FT SE [9654](https://github.com/helidon-io/helidon/pull/9654)
- Health: Restore setting of no-cache header in health HTTP responses; add test [9671](https://github.com/helidon-io/helidon/pull/9671)
- Health: fix status from deadlock health check if invoking the MBean fails [9694](https://github.com/helidon-io/helidon/pull/9694)
- Inject: Helidon inject collateral 5 [9244](https://github.com/helidon-io/helidon/pull/9244)
- Inject: Inject fixes [9515](https://github.com/helidon-io/helidon/pull/9515)
- Inject: Introduction of Helidon Service Inject. [9249](https://github.com/helidon-io/helidon/pull/9249)
- Inject: Maven plugin for Helidon Service Inject [9461](https://github.com/helidon-io/helidon/pull/9461)
- Inject: Only generate scope constants for custom scopes. [9504](https://github.com/helidon-io/helidon/pull/9504)
- Inject: Remove deprecated Helidon Inject [9642](https://github.com/helidon-io/helidon/pull/9642)
- Inject: Support for service lifecycle [9198](https://github.com/helidon-io/helidon/pull/9198)
- Inject: Custom main class support for Helidon Inject with full ApplicationBinding [9840](https://github.com/helidon-io/helidon/pull/9840)
- Integration: Fix Micronaut integration [8230](https://github.com/helidon-io/helidon/pull/8230)
- JAX-RS: Have JaxRsService save response headers and, if Jersey does not handle the request, restore the saved headers [9683](https://github.com/helidon-io/helidon/pull/9683)
- JAX-RS: Makes ApplicationPath a bean defining annotation [9582](https://github.com/helidon-io/helidon/pull/9582)
- Logging: Fixes apparent omission of String.format calls in Http1ConnectionCache.java [9797](https://github.com/helidon-io/helidon/pull/9797)
- MP RestClient: Add MP metrics annotation support to MP REST clients [9534](https://github.com/helidon-io/helidon/pull/9534)
- MP RestClient: Fix possible NPE if user code creates a REST client 'early' [9554](https://github.com/helidon-io/helidon/pull/9554)
- Media: Faster Jackson default settings [9335](https://github.com/helidon-io/helidon/pull/9335)
- Media: Support for application/json-patch+json media type [9684](https://github.com/helidon-io/helidon/pull/9684)
- Metrics: Add ability for users to configure settings related to virtual threads meters [9653](https://github.com/helidon-io/helidon/pull/9653)
- Metrics: Add metrics related to virtual threads [9619](https://github.com/helidon-io/helidon/pull/9619)
- Metrics: Allow colon in Prometheus meter name; add test [9689](https://github.com/helidon-io/helidon/pull/9689)
- Metrics: Change virtual threads metrics default to disabled; remove count-leve enable/disable; update tests and doc [9701](https://github.com/helidon-io/helidon/pull/9701)
- Metrics: Close recording stream on shutdown [9705](https://github.com/helidon-io/helidon/pull/9705)
- Metrics: fix pinned meter type [9657](https://github.com/helidon-io/helidon/pull/9657)
- Metrics: metrics app name tag fix [9665](https://github.com/helidon-io/helidon/pull/9665)
- MicroProfile: silence jersey warnings [9613](https://github.com/helidon-io/helidon/pull/9613)
- Native image: Add additional eclipselink native image configuration [9382](https://github.com/helidon-io/helidon/pull/9382)
- Native image: Add additional postgresql + hibernate native-image configuration [9393](https://github.com/helidon-io/helidon/pull/9393)
- Performance: Optimize compareNotNull and compareNotNullSigned Methods in BitsSubstitution Class [9379](https://github.com/helidon-io/helidon/pull/9379)
- Scheduling: Replace deprecated method Scheduling.fixedRateBuilder() on Scheduling.fixedRate() in CoordinatorService [9458](https://github.com/helidon-io/helidon/pull/9458)
- Security: JWT module description changed [9405](https://github.com/helidon-io/helidon/pull/9405)
- Security: Policy statement method matching added [9501](https://github.com/helidon-io/helidon/pull/9501)
- Service Registry: Fix for external delegates. [9810](https://github.com/helidon-io/helidon/pull/9810)
- Service Registry: Registry services factory fix [9768](https://github.com/helidon-io/helidon/pull/9768)
- Service Registry: Remove GlobalServiceRegistry context qualifier constants [9827](https://github.com/helidon-io/helidon/pull/9827)
- Testing: Ability to use HelidonTest in a meta-annotation #4918 [8759](https://github.com/helidon-io/helidon/pull/8759)
- Testing: Fix MockBean to work with argument matchers [9398](https://github.com/helidon-io/helidon/pull/9398)
- Testing: Improved Helidon MP testing [9695](https://github.com/helidon-io/helidon/pull/9695)
- Testing: Integrate pinning detection to @HelidonTest [9593](https://github.com/helidon-io/helidon/pull/9593)
- Testing: MicroProfile Testing AddConfigSource annotation [9743](https://github.com/helidon-io/helidon/pull/9743)
- Tracing: Fix warning message; add test [9631](https://github.com/helidon-io/helidon/pull/9631)
- Tracing: Support for callback-enabled OTel types [9718](https://github.com/helidon-io/helidon/pull/9718)
- Tracing: fix span nesting in filter [9788](https://github.com/helidon-io/helidon/pull/9788)
- WebClient: Make ClientRequestBase mock friendly [9281](https://github.com/helidon-io/helidon/pull/9281)
- WebClient: WebClient optional reason phrase #9646 [9647](https://github.com/helidon-io/helidon/pull/9647)
- WebClient: Combines prologue and headers into a single write in WebClient [9842](https://github.com/helidon-io/helidon/pull/9842)
- WebServer: Gracefully reject HTTP 1.0 connections  [9715](https://github.com/helidon-io/helidon/pull/9715)
- WebServer: Update to static content [9502](https://github.com/helidon-io/helidon/pull/9502)
- WebServer: Adds afterStart(WebServer) implementations to various delegating ServerLifecycle implementations that were missing it [9820](https://github.com/helidon-io/helidon/pull/9820)
- WebServer: Adds an afterStart pseudo-event to LoomServer observable by Router implementations [9655](https://github.com/helidon-io/helidon/pull/9655
- WebServer: Config to prevent reflection of user input when reporting errors [9811](https://github.com/helidon-io/helidon/pull/9811)
- WebServer: Enhancements to support queue with AIMD and new metrics [9605](https://github.com/helidon-io/helidon/pull/9605)
- WebServer: Improves handling of cookies in server responses [9751](https://github.com/helidon-io/helidon/pull/9751)
- WebServer: Introduces EurekaRegistrationFeature [9789](https://github.com/helidon-io/helidon/pull/9789)
- Archetypes: Remove Verrazzano option from archetype [9829](https://github.com/helidon-io/helidon/pull/9829)
- Archetypes: archetype - Fixes code format in generated files [9847](https://github.com/helidon-io/helidon/pull/9847)
- Archetypes: archetype - Update Helidon console handler [9830](https://github.com/helidon-io/helidon/pull/9830)
- Archetypes: archetypes: add coherence caching option [9824](https://github.com/helidon-io/helidon/pull/9824)
- Build: Add Windows OS Github Worflow [7227](https://github.com/helidon-io/helidon/pull/7227)
- Build: Add new `helidon-microprofile-rest-client-metrics` component to all/pom.xml [9556](https://github.com/helidon-io/helidon/pull/9556)
- Build: Add smoke tests to release workflow [9236](https://github.com/helidon-io/helidon/pull/9236)
- Build: Get annotation processing going with Eclipse Compiler for Java [8913](https://github.com/helidon-io/helidon/pull/8913)
- Build: Rename MAVEN_ARGS to MVN_ARGS [9660](https://github.com/helidon-io/helidon/pull/9660)
- Build: Replace ${helidon.version} with ${project.version} in service/tests poms [9692](https://github.com/helidon-io/helidon/pull/9692)
- Build: Lc4j integration - added missing bom pom and all pom entries. [9752](https://github.com/helidon-io/helidon/pull/9752)
- Build: Uptake Helidon Build Tools v4.0.16 [9844](https://github.com/helidon-io/helidon/pull/9844)
- Cleanup: Remove duplicated methods from CustomScalars [9474](https://github.com/helidon-io/helidon/pull/9474)
- Cleanup: Remove unnecessary logging from HoconMpConfigIncluder [9223](https://github.com/helidon-io/helidon/pull/9223)
- Cleanup: Remove unused code from  ClasspathSourceHelper [9611](https://github.com/helidon-io/helidon/pull/9611)
- Cleanup: Remove unused code from  ConfigAsciidocGenerator [9617](https://github.com/helidon-io/helidon/pull/9617)
- Cleanup: Remove unused code from  EncryptionUtil [9608](https://github.com/helidon-io/helidon/pull/9608)
- Cleanup: Remove unused code from SystemTagsManagerImpl [9532](https://github.com/helidon-io/helidon/pull/9532)
- Cleanup: Remove unused code from io.helidon.http.Utils [9623](https://github.com/helidon-io/helidon/pull/9623)
- Cleanup: Remove unused method ConfigMapperManager.mapper [9622](https://github.com/helidon-io/helidon/pull/9622)
- Cleanup: Remove unused method NativeUtil.findResources [9580](https://github.com/helidon-io/helidon/pull/9580)
- Cleanup: Remove unused methods 'produce' and 'dispose' from PersistenceExtension.ReferenceCountingProducer [8872](https://github.com/helidon-io/helidon/pull/8872)
- Cleanup: Remove unused private static classes from io.helidon.config.BuilderImpl [9197](https://github.com/helidon-io/helidon/pull/9197)
- Cleanup: Remove workaround for Parsson unicode detection issue (#8260) [9472](https://github.com/helidon-io/helidon/pull/9472)
- Cleanup: Replace manual casts on pattern with instanceof in helidon/config modules [9230](https://github.com/helidon-io/helidon/pull/9230)
- Cleanup: Replace manual casts on pattern with instanceof in helidon/messaging modules [9242](https://github.com/helidon-io/helidon/pull/9242)
- Cleanup: Replace manual casts on pattern with instanceof in yaml config modules [9427](https://github.com/helidon-io/helidon/pull/9427)
- Dependencies: Bump com.oracle.oci.sdk:oci-java-sdk-bom from 3.55.3 to 3.56.0 in /dependencies [9720](https://github.com/helidon-io/helidon/pull/9720)
- Dependencies: Bump commons-io:commons-io from 2.11.0 to 2.14.0 [9319](https://github.com/helidon-io/helidon/pull/9319)
- Dependencies: Don't manage logback version. Use slf4j-bom. [9649](https://github.com/helidon-io/helidon/pull/9649)
- Dependencies: Update Micrometer Prometheus release [9225](https://github.com/helidon-io/helidon/pull/9225)
- Dependencies: Upgrade Jersey to 3.1.10 [9641](https://github.com/helidon-io/helidon/pull/9641)
- Dependencies: Bump com.oracle.oci.sdk:oci-java-sdk-bom from 3.57.1 to 3.57.2 in /dependencies [9823](https://github.com/helidon-io/helidon/pull/9823)
- Dependencies: Upgrade snakeyaml to 2.4 [9838](https://github.com/helidon-io/helidon/pull/9838)
- Docs: Add documentation for server.base-path [9677](https://github.com/helidon-io/helidon/pull/9677)
- Docs: Add jsonb dependency to migration guide [9512](https://github.com/helidon-io/helidon/pull/9512)
- Docs: Add missing dependencies from OIDC guides [9478](https://github.com/helidon-io/helidon/pull/9478)
- Docs: Do not use --short with kubectl version [9614](https://github.com/helidon-io/helidon/pull/9614)
- Docs: Document ServerLifecycle beforeStart and afterStop [9629](https://github.com/helidon-io/helidon/pull/9629)
- Docs: Enhance metrics doc and Javadoc on Helidon metrics API types [9635](https://github.com/helidon-io/helidon/pull/9635)
- Docs: Expand Jandex indexing discussion and link to new example [9419](https://github.com/helidon-io/helidon/pull/9419)
- Docs: Fix MP OIDC guide configuration [9543](https://github.com/helidon-io/helidon/pull/9543)
- Docs: Fix formatting [9621](https://github.com/helidon-io/helidon/pull/9621)
- Docs: Fix typo @Provided -> @Provider in jaxrs-applications.adoc [9632](https://github.com/helidon-io/helidon/pull/9632)
- Docs: Fix typo in jbatch documentation [9537](https://github.com/helidon-io/helidon/pull/9537)
- Docs: Fixes a link in MP Config documentation [9637](https://github.com/helidon-io/helidon/pull/9637)
- Docs: Remove note stating that webclient is experimental [9714](https://github.com/helidon-io/helidon/pull/9714)
- Docs: Replace deprecated VM memory flags in docs for building container images (#8876) [9479](https://github.com/helidon-io/helidon/pull/9479)
- Docs: Updates to builder documentation. [9487](https://github.com/helidon-io/helidon/pull/9487)
- Docs: Add more javadoc for AddConfigBlock annotations (#9697) [9761](https://github.com/helidon-io/helidon/pull/9761)
- Docs: Adds new sections that describe direct handlers in docs [9836](https://github.com/helidon-io/helidon/pull/9836)
- Docs: Helidon Builder docs [9544](https://github.com/helidon-io/helidon/pull/9544)
- Docs: Helidon Inject documentation [9742](https://github.com/helidon-io/helidon/pull/9742)
- Docs: Javadoc update [9792](https://github.com/helidon-io/helidon/pull/9792)
- Docs: LangChain4J documentation [9802](https://github.com/helidon-io/helidon/pull/9802)
- Docs: New doc describing the concurrency limit support in webserver [9725](https://github.com/helidon-io/helidon/pull/9725)
- Docs: Update instructions for generation docs in README.md (#9759) [9760](https://github.com/helidon-io/helidon/pull/9760)
- Docs: improvement of generated config docs from blueprints [9809](https://github.com/helidon-io/helidon/pull/9809)
- Tests: Add metrics tests for disabling using config [9310](https://github.com/helidon-io/helidon/pull/9310)
- Tests: Add unit tests for BitsSubstitution class [9416](https://github.com/helidon-io/helidon/pull/9416)
- Tests: Adds test in jpa-cdi to prove that application- and container-managed EntityManagers can co-exist [9145](https://github.com/helidon-io/helidon/pull/9145)
- Tests: Fixes unresolved dependency issue with TestApplicationAndContainerManagedInjections [9318](https://github.com/helidon-io/helidon/pull/9318)
- Tests: Global Service Registry support in tests [9656](https://github.com/helidon-io/helidon/pull/9656)
- Tests: JPA testing-related improvements [9131](https://github.com/helidon-io/helidon/pull/9131)
- Tests: Refactor assertions to use `assertThat` with appropriate matchers [9503](https://github.com/helidon-io/helidon/pull/9503)
- Tests: Use 3 startup attempts for Oracle Testcontainer [9662](https://github.com/helidon-io/helidon/pull/9662)
- Tests: Avoid cross-test config contamination in `microprofile/telemetry` tests [9685](https://github.com/helidon-io/helidon/pull/9685)
- Tests: Refactor JPA integration tests [9754](https://github.com/helidon-io/helidon/pull/9754)
- 
## [4.1.7]

This release contains important bugfixes and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

- Health: fix status from deadlock health check if invoking the MBean fails [9764](https://github.com/helidon-io/helidon/pull/9764)
- Health: Restore setting of no-cache header in health HTTP responses; add test [9756](https://github.com/helidon-io/helidon/pull/9756)
- Security: Use helidon.oci prefix for OCI Config and allow some oci auth types to accept federation-endpoint and tenancy-id [9765](https://github.com/helidon-io/helidon/pull/9765)
- WebClient: Adds support for per-request send100Continue flag [9835](https://github.com/helidon-io/helidon/pull/9835)
- WebClient: Connection cache 100 continue [9837](https://github.com/helidon-io/helidon/pull/9837)
- Metrics: Allow colon in Prometheus meter name; add test [9763](https://github.com/helidon-io/helidon/pull/9763)
- Dependencies: Upgrade OCI SDK to 3.57.1 [9798](https://github.com/helidon-io/helidon/pull/9798)
- Dependencies: Upgrade Yasson to 3.0.4 [9786](https://github.com/helidon-io/helidon/pull/9786)
- Dependencies: Upgrade Netty to 4.1.118.Final [9774](https://github.com/helidon-io/helidon/pull/9774)
- Docs: Fix MP OIDC guide configuration [9755](https://github.com/helidon-io/helidon/pull/9755)
- Build: Use actions/cache v4.2.0 [9757](https://github.com/helidon-io/helidon/pull/9757)
- Build: upgrade ubuntu workflow image to 22.04, upgrade dependency check plugin [9816](https://github.com/helidon-io/helidon/pull/9816)
- Tests: Avoid cross-test config contamination in `microprofile/telemetry` tests [9758](https://github.com/helidon-io/helidon/pull/9758)
- Tests: Segregate tests that use special global tracer  [9799](https://github.com/helidon-io/helidon/pull/9799)
- 
## [4.1.6]

This release contains important bugfixes in the area of HTTP/2 compliance.

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

- WebServer: Http/2 revamp  [9599](https://github.com/helidon-io/helidon/pull/9599)
- Docs: Add xref to telemetry feature from tracing deprecation warning [9602](https://github.com/helidon-io/helidon/pull/9602)

## [4.1.5]

This release contains important bugfixes and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

- FT: Creates FT executor using our ThreadPoolSupplier to ensure context propagation [9567](https://github.com/helidon-io/helidon/pull/9567)
- gRPC: Removes repeated warning when method name cannot be determined from annotation [9562](https://github.com/helidon-io/helidon/pull/9562)
- gRPC: compatiblity fixes [9559](https://github.com/helidon-io/helidon/pull/9559)
- MP: Adds support for async on @ExecuteOn methods [9566](https://github.com/helidon-io/helidon/pull/9566)
- Metrics: Initialize distribution customizations even before config is applied [9564](https://github.com/helidon-io/helidon/pull/9564)
- Tracing: Add telemetry filter helper feature so developer code can influence automatic span creation [9581](https://github.com/helidon-io/helidon/pull/9581)
- Tracing: Fix incorrect throw of exception in global tracer assignment [9588](https://github.com/helidon-io/helidon/pull/9588)
- Tracing: Fully initialize OpenTelemetry items during start-up  [9553](https://github.com/helidon-io/helidon/pull/9553)
- WebServer: Adds support for send(byte[],int,int) to server responses [9575](https://github.com/helidon-io/helidon/pull/9575)
- WebServer: Enables support to turn on/off proxy protocol in config [9579](https://github.com/helidon-io/helidon/pull/9579)
- Dependencies: Upgrade ASM and Byte Buddy for Java 24 support (#9571) [9573](https://github.com/helidon-io/helidon/pull/9573)
- Dependencies: Upgrade kafka-clients to 3.8.1 [9563](https://github.com/helidon-io/helidon/pull/9563)
- Dependencies: Upgrades ojdbc to the latest version of 23 as of this writing [9574](https://github.com/helidon-io/helidon/pull/9574)
- Dependencies: upgrade Netty to 4.1.115 [9557](https://github.com/helidon-io/helidon/pull/9557)
- Docs: Fix to correctly create references for config documentation provider implementations [9561](https://github.com/helidon-io/helidon/pull/9561)
- Docs: New paragraph describing how to explicitly turn off TLS on an MP gRPC client [9560](https://github.com/helidon-io/helidon/pull/9560)
- Docs: mp telemetry doc typo [9584](https://github.com/helidon-io/helidon/pull/9584)

## [4.1.4]

This release contains important bugfixes and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

- Config: Use replace instead of replaceAll for string replacement  [9464](https://github.com/helidon-io/helidon/pull/9464)
- WebServer: Attempt to fix infinite await in Jersey output writer [9468](https://github.com/helidon-io/helidon/pull/9468)
- WebServer: URI Validation updates [9476](https://github.com/helidon-io/helidon/pull/9476)
- Dependencies: Adopt MP metrics 5.1.2  [9463](https://github.com/helidon-io/helidon/pull/9463)
- Dependencies: Update jackson to 2.18.1 [9467](https://github.com/helidon-io/helidon/pull/9467)
- Docs: Adds documentation for gRPC Client in SE.  [9462](https://github.com/helidon-io/helidon/pull/9462)
- Docs: Adds link to config table for gRPC protocol and to example.  [9465](https://github.com/helidon-io/helidon/pull/9465)
- Docs: Fix doc bug about configuring metrics or health alternate port (#9438) [9457](https://github.com/helidon-io/helidon/pull/9457)
- Examples: clean up warning messages from archetype generated projects  [9466](https://github.com/helidon-io/helidon/pull/9466)

## [4.1.3]

This release contains important bugfixes and enhancements and is recommended for all users of Helidon 4.

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

- Jersey Client: Adds support to control 100-Continue requests in the Helidon connector [9371](https://github.com/helidon-io/helidon/pull/9371)
- Metrics: Allow config to set camel (default) or snake case for built-in meter names [9434](https://github.com/helidon-io/helidon/pull/9434)
- Tracing: Add context propagation to the Zipkin tracing provider (#9119) [9385](https://github.com/helidon-io/helidon/pull/9385)
- WebServer: AIMD limit now correctly releases permits when token is used [9425](https://github.com/helidon-io/helidon/pull/9425)
- WebServer: Concurrency limits module, and support in Helidon WebServer [9384](https://github.com/helidon-io/helidon/pull/9384)
- WebServer: Ensures chunked encoding is enabled in all cases when there are trailers [9370](https://github.com/helidon-io/helidon/pull/9370)
- WebServer: Explicitly sets the content length to zero when a 204 or related status code is returned [9433](https://github.com/helidon-io/helidon/pull/9433)
- WebServer: Fix DataReader.findNewLine with multiple lone EOL character  [9391](https://github.com/helidon-io/helidon/pull/9391)
- WebServer: Host header validation for server request [9369](https://github.com/helidon-io/helidon/pull/9369)
- WebServer: Ignore protocol upgrades when initial request contains a payload [9412](https://github.com/helidon-io/helidon/pull/9412)
- Dependencies: Upgrade jersey to 3.1.9 [9426](https://github.com/helidon-io/helidon/pull/9426)
- Dependencies: Upgrades Oracle Database artifacts to 21.15.0.0 [9387](https://github.com/helidon-io/helidon/pull/9387)
- Dependencies: Uptake build-tools 4.0.14  [9386](https://github.com/helidon-io/helidon/pull/9386)
- Docs: Correct doc error: incorrect config key for compatibility of OTel span names [9374](https://github.com/helidon-io/helidon/pull/9374)
- Docs: Ensures there is no trailing whitespace in Java properties lines in persistence.adoc with Asciidoctor callouts at the expense of visual cleanliness [9372](https://github.com/helidon-io/helidon/pull/9372)
- Tests: Use a fixed version of GraalVM [9407](https://github.com/helidon-io/helidon/pull/9407)

## [4.1.2]

This release contains important bugfixes and enhancements and is recommended for all users of Helidon 4. 

A minimum of Java 21 is required to use Helidon 4.

### CHANGES

- gRPC: Adds support to iterate over URIs when connecting to a gRPC service [9300](https://github.com/helidon-io/helidon/pull/9300)
- LRA: LRA testing feature [9320](https://github.com/helidon-io/helidon/pull/9320)
- Logging: JSON Formatter for JUL  [9301](https://github.com/helidon-io/helidon/pull/9301)
- Security: Policy validator configurable per endpoint in config (#9248) [9308](https://github.com/helidon-io/helidon/pull/9308)
- WebServer: Allows the webserver's write buffer size to be set to 0  [9314](https://github.com/helidon-io/helidon/pull/9314)
- WebServer: Fix DataReader.findNewLine with lone EOL character [9327](https://github.com/helidon-io/helidon/pull/9327)
- WebServer: Grouping Executors related methods into a single class [9298](https://github.com/helidon-io/helidon/pull/9298)
- WebServer: New implementation for SSE in webserver [9297](https://github.com/helidon-io/helidon/pull/9297)
- WebServer: Smart async writer in webserver [9292](https://github.com/helidon-io/helidon/pull/9292)
- Dependencies: Upgrade Jersey to 3.1.8  [9303](https://github.com/helidon-io/helidon/pull/9303)
- Dependencies: Upgrades protobuf to 3.25.5 [9299](https://github.com/helidon-io/helidon/pull/9299)
- Dependencies: Uptake build-tools 4.0.12 (fixes [9305](https://github.com/helidon-io/helidon/issues/9305)) [9323](https://github.com/helidon-io/helidon/pull/9323)
- Docs: Add emphasis on including an OTel exporter and configuring  [9312](https://github.com/helidon-io/helidon/pull/9312)
- Docs: Document work-around for maven archetype issue (#9316) [9324](https://github.com/helidon-io/helidon/pull/9324)
- Tests: Fix DbClient PostgreSQL tests [9293](https://github.com/helidon-io/helidon/pull/9293)

## [4.1.1]

This release contains important bugfixes and enhancements and is recommended for all users of Helidon 4. It is compatible with Helidon 4.0.X.

A minimum of Java 21 is required to use Helidon 4.

### Notable Changes

- Implement gRPC MP Client [9026](https://github.com/helidon-io/helidon/pull/9026)

### CHANGES

- CORS: Remove headers that do not affect CORS decision-making from request adapter logging output [9178](https://github.com/helidon-io/helidon/pull/9178)
- Codegen: Add support for additional modifiers [9201](https://github.com/helidon-io/helidon/pull/9201)
- Codegen: Fix generation of annotations, including lists, nested annotations etc. [9182](https://github.com/helidon-io/helidon/pull/9182)
- Codegen: Handling enum and type values in a consistent way in code generation. [9167](https://github.com/helidon-io/helidon/pull/9167)
- Codegen: Support for validation of Duration and URI default values. [9166](https://github.com/helidon-io/helidon/pull/9166)
- Codegen: Udpates to types and annotation processing [9168](https://github.com/helidon-io/helidon/pull/9168)
- Config: Replace manual casts on pattern with instanceof in HoconConfigParser [9209](https://github.com/helidon-io/helidon/pull/9209)
- LRA: Replace deprecated method Scheduling.fixedRateBuilder() [9098](https://github.com/helidon-io/helidon/pull/9098)
- Security: Required authorization propagated from the class level now [9137](https://github.com/helidon-io/helidon/pull/9137)
- Tracing: Allow users to direct Helidon to use an existing global `OpenTelemetry` instance rather than create its own [9205](https://github.com/helidon-io/helidon/pull/9205)
- WebServer: Allows the creation of empty SSE events [9207](https://github.com/helidon-io/helidon/pull/9207)
- WebServer: Increases default value of write-buffer-size to 4K [9190](https://github.com/helidon-io/helidon/pull/9190)
- WebServer: UncheckedIOException no longer a special case [9206](https://github.com/helidon-io/helidon/pull/9206)
- gRPC: Downgrades version of protobuf for backwards compatibility [9162](https://github.com/helidon-io/helidon/pull/9162)
- gRPC: Implements support for client gRPC channel injections [9155](https://github.com/helidon-io/helidon/pull/9155)
- gRPC: Implements the gRPC MP Client API [9026](https://github.com/helidon-io/helidon/pull/9026)
- gRPC: Renames package-private Grpc type to GrpcRouteHandler [9173](https://github.com/helidon-io/helidon/pull/9173)
- Build: Fix nightly script [9221](https://github.com/helidon-io/helidon/pull/9221)
- Build: Update release workflows [9210](https://github.com/helidon-io/helidon/pull/9210)
- Dependencies: Upgrade microprofile-cdi-tck to 4.0.13 [9141](https://github.com/helidon-io/helidon/pull/9141)
- Dependencies: Upgrade oci sdk to 3.46.1 [9179](https://github.com/helidon-io/helidon/pull/9179)
- Dependencies: Upgrade slf4j to 2.0.16 [9143](https://github.com/helidon-io/helidon/pull/9143)
- Deprecation: deprecate old injection integration for oci [9184](https://github.com/helidon-io/helidon/pull/9184)
- Docs: Clarify description of config profiles [9188](https://github.com/helidon-io/helidon/pull/9188)
- Docs: Documents gRPC MP Client API [9150](https://github.com/helidon-io/helidon/pull/9150)
- Tests: Builder tests that confidential options are not printed in toString() [9154](https://github.com/helidon-io/helidon/pull/9154)

## [4.1.0]

This release contains important bugfixes and enhancements and is recommended for all users of Helidon 4. It is compatible with Helidon 4.0.X.

A minimum of Java 21 is required to use Helidon 4.

### Notable Changes
 
- Support for MicroProfile 6.1 [8704](https://github.com/helidon-io/helidon/issues/8704)
- gRPC support [5418](https://github.com/helidon-io/helidon/issues/5418)
- Support for Java 22 and Java 23

### CHANGES

- Builders: Fixed configuration metadata of blueprints that are configured and provide a service [8891](https://github.com/helidon-io/helidon/pull/8891)
- Common: Convert `ConcurrentHashMap` which does service loading to `HashMap` with `ReentrantLock` [8977](https://github.com/helidon-io/helidon/pull/8977)
- Common: Fix SetCookie to work for client side as well [9029](https://github.com/helidon-io/helidon/pull/9029)
- Common: Improved parsing of HTTP/1 prologue and headers. [8890](https://github.com/helidon-io/helidon/pull/8890)
- Common: Introduction of HSON library to write and parse Helidon metadata files. [9050](https://github.com/helidon-io/helidon/pull/9050)
- Common: Mapper manager cache key fix [9121](https://github.com/helidon-io/helidon/pull/9121)
- Common: Methods to retrieve optional typed entity [8939](https://github.com/helidon-io/helidon/pull/8939)
- Common: Remove unused parameters from JsonpWriter [8979](https://github.com/helidon-io/helidon/pull/8979)
- Common: Replace deprecated method Header.value() on Header.get() [8873](https://github.com/helidon-io/helidon/pull/8873)
- Common: Update UriEncoding.decode to expose a decodeQuery method [9006](https://github.com/helidon-io/helidon/pull/9006)
- Common: Use Helidon metadata format (HSON) for service registry generated file. [9061](https://github.com/helidon-io/helidon/pull/9061)
- Common: Use Hson.Struct instead of Hson.Object to prevent confusion with java.lang.Object [9080](https://github.com/helidon-io/helidon/pull/9080)
- Common: Use System.Logger instead of JUL where applicable #7792 [8791](https://github.com/helidon-io/helidon/pull/8791)
- Common: Use string constructor of BigDecimal to avoid bad decimals in output. [9074](https://github.com/helidon-io/helidon/pull/9074)
- Config: Upgrade to MP Config 3.1 and fix an issue with profile specific properties [8757](https://github.com/helidon-io/helidon/pull/8757)
- DBClient: Add uses io.helidon.dbclient.jdbc.spi.JdbcConnectionPoolProvider to io.helidon.dbclient.jdbc module (#8237) [8850](https://github.com/helidon-io/helidon/pull/8850)
- DBClient: Consider missing named parameters values in the parameters Map as null [9035](https://github.com/helidon-io/helidon/pull/9035)
- DBClient: Fix DbClientService for Mongo DbClient [9102](https://github.com/helidon-io/helidon/pull/9102)
- FT: Fix confusing log message on breach of overallTimeout duration [8936](https://github.com/helidon-io/helidon/pull/8936)
- FT: Remove unused constructor parameter from io.helidon.faulttolerance.AsyncImpl [9020](https://github.com/helidon-io/helidon/pull/9020)
- FT: Use correct exception when retrying in FT [8983](https://github.com/helidon-io/helidon/pull/8983)
- gRPC: Client Implementation [8423](https://github.com/helidon-io/helidon/pull/8423)
- gRPC: MP Implementation [8878](https://github.com/helidon-io/helidon/pull/8878)
- JEP290: forward port of serial-config fix [8814](https://github.com/helidon-io/helidon/pull/8814)
- JTA: Refactors JtaConnection to allow status enforcement by JTA implementation [8479](https://github.com/helidon-io/helidon/pull/8479)
- JTA: Removes usage of ConcurrentHashMap in LocalXAResource.java to avoid thread pinning in JDKs of version 22 and lower [8900](https://github.com/helidon-io/helidon/pull/8900)
- Logging: Bugfixes log builder [9051](https://github.com/helidon-io/helidon/pull/9051)
- MDC: propagation without context [8957](https://github.com/helidon-io/helidon/pull/8957)
- Metrics: Add RW locking to better manage concurrency [8997](https://github.com/helidon-io/helidon/pull/8997)
- Metrics: Add deprecation logging and mention in Micrometer integration doc pages [9100](https://github.com/helidon-io/helidon/pull/9100)
- Metrics: MP Metrics 5.1 support [9032](https://github.com/helidon-io/helidon/pull/9032)
- Metrics: Mark deprecations for Micrometer integration component [9085](https://github.com/helidon-io/helidon/pull/9085)
- Metrics: Properly handle disabled metrics in MP [8908](https://github.com/helidon-io/helidon/pull/8908)
- Metrics: Update metrics config default for `rest-request-enabled` and add doc text explaining SE vs. MP defaults for some values [8912](https://github.com/helidon-io/helidon/pull/8912)
- Native image fixes (required for Java 22) [9028](https://github.com/helidon-io/helidon/pull/9028)
- Native image: Add required reflection configuration for EclipseLink [8871](https://github.com/helidon-io/helidon/pull/8871)
- Native image: to support latest dev release of GraalVM native image [8838](https://github.com/helidon-io/helidon/pull/8838)
- OCI: Add Imds data retriever as a service provider [8928](https://github.com/helidon-io/helidon/pull/8928)
- OCI: Oci integration fixes [8927](https://github.com/helidon-io/helidon/pull/8927)
- OCI: Service registry OCI integration update [8921](https://github.com/helidon-io/helidon/pull/8921)
- OCI: Support for OKE Workload identity in OCI integration for Service registry [8862](https://github.com/helidon-io/helidon/pull/8862)
- OCI: Update oci.auth-strategy values in generated OCI archetype to avoid UnsatisfiedResolutionException [9073](https://github.com/helidon-io/helidon/pull/9073)
- SSE mediaType comes null after first consumed event [8922](https://github.com/helidon-io/helidon/pull/8922)
- Security: ConcurrentHashMap guarding added [9114](https://github.com/helidon-io/helidon/pull/9114)
- Security: Correctly guard concurrent access to hash map [9031](https://github.com/helidon-io/helidon/pull/9031)
- Security: Fixed concurrent access to identity hash map with reentrant lock. [9030](https://github.com/helidon-io/helidon/pull/9030)
- Security: Jwt improvements [8865](https://github.com/helidon-io/helidon/pull/8865)
- Service Registry [8766](https://github.com/helidon-io/helidon/pull/8766)
- Tracing: Adopt MP Telemetry 1.1 [8984](https://github.com/helidon-io/helidon/pull/8984)
- Tracing: After retrieval check baggage entry for null before dereferencing it [8885](https://github.com/helidon-io/helidon/pull/8885)
- Tracing: Fix tracer information propagation across threads using Helidon context [8841](https://github.com/helidon-io/helidon/pull/8841)
- Tracing: Reorder checking of delegate vs. wrapper in OTel tracer unwrap [8855](https://github.com/helidon-io/helidon/pull/8855)
- Tracing: Replace deprecated method Span.baggage(key) on Span.baggage().get(key) [9042](https://github.com/helidon-io/helidon/pull/9042)
- WebClient: Attempt to read an unconsumed response entity to allow connection caching [8943](https://github.com/helidon-io/helidon/pull/8943)
- WebClient: Client connection properly returned to the cache [9115](https://github.com/helidon-io/helidon/pull/9115)
- WebClient: Fix multi-value query string parsing [8889](https://github.com/helidon-io/helidon/pull/8889)
- WebClient: Moves client protocol ID caching from HttpClientRequest to WebClient [8933](https://github.com/helidon-io/helidon/pull/8933)
- WebClient: Remove unnecessary field length from ContentLengthInputStream [8915](https://github.com/helidon-io/helidon/pull/8915)
- WebClient: not routing the requests through proxy configured using Proxy Builder. #9022 [9023](https://github.com/helidon-io/helidon/pull/9023)
- WebServer: Avoids running the encoders (such as GZIP) when no data is written [9117](https://github.com/helidon-io/helidon/pull/9117)
- WebServer: Fix problem where throwing an Error would close connection but send keep-alive [9014](https://github.com/helidon-io/helidon/pull/9014)
- WebServer: HTTP2-Settings needs to be encoded/decoded to Base64 with url dialect [8845](https://github.com/helidon-io/helidon/pull/8845)
- WebServer: Replaces ConcurrentHashMap to avoid potential thread pinning [8995](https://github.com/helidon-io/helidon/pull/8995)
- WebServer: Retrieve the correct requested URI info path value, indpt of the routing path used to locate the handler [8823](https://github.com/helidon-io/helidon/pull/8823)
- WebServer: Return correct status on too long prologue [9001](https://github.com/helidon-io/helidon/pull/9001)
- WebServer: Server TLS - Add path key description [8937](https://github.com/helidon-io/helidon/pull/8937)
- WebServer: Skips content encoding of empty entities [9000](https://github.com/helidon-io/helidon/pull/9000)
- WebServer: Update max-prologue-length from 2048 to 4096 to align with 3.x [9007](https://github.com/helidon-io/helidon/pull/9007)
- WebServer: improvement of header parsing error handling [8831](https://github.com/helidon-io/helidon/pull/8831)
- WebServer: register routing in weighted order of Server and HTTP Features [8826](https://github.com/helidon-io/helidon/pull/8826)
- WebSocket: Makes SocketContext available to a WsSession [8944](https://github.com/helidon-io/helidon/pull/8944)
- Archetype: Remove unused config property from generated code [8965](https://github.com/helidon-io/helidon/pull/8965)
- Archetype: fix Native image build for `quickstart` with `jackson` [8835](https://github.com/helidon-io/helidon/pull/8835)
- Archetype: fix database app-type typo [8963](https://github.com/helidon-io/helidon/pull/8963)
- Build: Add post pr merge workflow to support continuous snapshot deployments [8919](https://github.com/helidon-io/helidon/pull/8919) [8924](https://github.com/helidon-io/helidon/pull/8924) [8923](https://github.com/helidon-io/helidon/pull/8923)
- Build: Cleanup validate workflow [9108](https://github.com/helidon-io/helidon/pull/9108)
- Build: Fix release.sh [9087](https://github.com/helidon-io/helidon/pull/9087)
- Build: POM cleanups [9110](https://github.com/helidon-io/helidon/pull/9110)
- Build: Parallelized pipelines [9111](https://github.com/helidon-io/helidon/pull/9111)
- Build: ShellCheck [9078](https://github.com/helidon-io/helidon/pull/9078)
- Build: Uptake Helidon Build Tools v4.0.9 [9086](https://github.com/helidon-io/helidon/pull/9086)
- Dependencies: Bump up cron-utils [9120](https://github.com/helidon-io/helidon/pull/9120)
- Dependencies: GraphQL upgrade [9109](https://github.com/helidon-io/helidon/pull/9109)
- Dependencies: Java 22 support. Upgrade ASM, byte-buddy, and eclipselink [8956](https://github.com/helidon-io/helidon/pull/8956)
- Dependencies: Update eclipselink to 4.0.4 [9015](https://github.com/helidon-io/helidon/pull/9015)
- Dependencies: Upgrade oci-sdk to 3.45.0 [9083](https://github.com/helidon-io/helidon/pull/9083)
- Dependencies: Upgrade snakeyaml to 2.2 [9072](https://github.com/helidon-io/helidon/pull/9072)
- Dependencies: Upgrades gRPC dependencies to latest versions [9105](https://github.com/helidon-io/helidon/pull/9105)
- Dependencies: jakarta ee upgrades [9089](https://github.com/helidon-io/helidon/pull/9089)
- Docs: Add back and enhance the page describing OpenAPI generation for Helidon 4 [9052](https://github.com/helidon-io/helidon/pull/9052)
- Docs: Clarify javadoc for HealthCheckResponse.Builder.status(boolean) [9043](https://github.com/helidon-io/helidon/pull/9043)
- Docs: Cleanup prerequisites and use of prereq table [9063](https://github.com/helidon-io/helidon/pull/9063)
- Docs: Config reference documentation [9053](https://github.com/helidon-io/helidon/pull/9053)
- Docs: Correct the ordering of whenSent in doc snippet [8884](https://github.com/helidon-io/helidon/pull/8884)
- Docs: Doc for @AddConfigBlock #8807 [8825](https://github.com/helidon-io/helidon/pull/8825)
- Docs: Document supported GraalVM version for native-image [8938](https://github.com/helidon-io/helidon/pull/8938)
- Docs: Documents the gRPC MP server API [9123](https://github.com/helidon-io/helidon/pull/9123)
- Docs: Excluding generated service descriptors from javadoc plugin(s). [9082](https://github.com/helidon-io/helidon/pull/9082)
- Docs: Generate config docs during build [9103](https://github.com/helidon-io/helidon/pull/9103)
- Docs: Mocking documentation [8787](https://github.com/helidon-io/helidon/pull/8787)
- Docs: Update Keycloak version to 24 in OIDC guide [8868](https://github.com/helidon-io/helidon/pull/8868)
- Docs: Update generated config reference [8852](https://github.com/helidon-io/helidon/pull/8852)
- Docs: Update microprofile spec versions in docs [9095](https://github.com/helidon-io/helidon/pull/9095)
- Docs: Updates links to examples that are in documentation to point to the `helidon-examples` repository. [9094](https://github.com/helidon-io/helidon/pull/9094)
- Examples: Fix example to use the configured values. [8994](https://github.com/helidon-io/helidon/pull/8994)
- Examples: Skip test if InstancePrincipal UT if Imds is available [8985](https://github.com/helidon-io/helidon/pull/8985)
- Examples: Updates versions of beans.xml resources to 4.0 [9038](https://github.com/helidon-io/helidon/pull/9038)
- Examples: examples removal [9034](https://github.com/helidon-io/helidon/pull/9034)
- Test: add helidon-logging-jul as a test dependency to some modules #779 [8810](https://github.com/helidon-io/helidon/pull/8810)
- Test: Add `classesDirectory` configuration to failsafe plugin [9059](https://github.com/helidon-io/helidon/pull/9059)
- Test: DbClient IT tests job [9107](https://github.com/helidon-io/helidon/pull/9107)
- Test: Packaging Integration Tests [9106](https://github.com/helidon-io/helidon/pull/9106)
- Test: Re-add tck-fault-tolerance module in the reactor [9112](https://github.com/helidon-io/helidon/pull/9112)
- Test: Reenables failing JPA test [9037](https://github.com/helidon-io/helidon/pull/9037)
- Test: Refactor DbClient integration tests [9104](https://github.com/helidon-io/helidon/pull/9104)
- Test: Restored test TenantTest#test2 after changes in FT [8832](https://github.com/helidon-io/helidon/pull/8832)
- Test: Update microprofile tck artifact install [9077](https://github.com/helidon-io/helidon/pull/9077)
- Test: Use Hamcrest assertions instead of JUnit in common/buffers (#1749) [8883](https://github.com/helidon-io/helidon/pull/8883)
- Test: Use Hamcrest assertions instead of JUnit in dbclient/mongodb  (#1749) [8934](https://github.com/helidon-io/helidon/pull/8934)
- Test: Use Hamcrest assertions instead of JUnit in webclient/http1 (#1749) [8914](https://github.com/helidon-io/helidon/pull/8914)


## [4.0.11]

This release contains important bugfixes and is recommended for all users of Helidon 4. 

Java 21 is required to use Helidon 4

### CHANGES

- Common: Update UriEncoding.decode to expose a decodeQuery method [9009](https://github.com/helidon-io/helidon/pull/9009)
- JTA: Removes usage of ConcurrentHashMap in LocalXAResource.java  [8988](https://github.com/helidon-io/helidon/pull/8988)
- Metrics: Add RW locking to better manage concurrency [8999](https://github.com/helidon-io/helidon/pull/8999)
- Metrics: Properly handle disabled metrics in MP [8976](https://github.com/helidon-io/helidon/pull/8976)
- Observability: Convert `ConcurrentHashMap` which does service loading to `HashMap` with reentrant lock [8991](https://github.com/helidon-io/helidon/pull/8991)
- Tracing: After retrieval check baggage entry for null before dereferencing it [8975](https://github.com/helidon-io/helidon/pull/8975)
- WebClient: Attempt to read an unconsumed response entity to allow connection caching [8996](https://github.com/helidon-io/helidon/pull/8996)
- WebClient: Moves client protocol ID caching from HttpClientRequest to WebClient [8987](https://github.com/helidon-io/helidon/pull/8987)
- WebServer: Fix problem where throwing an Error would close connection but send keep-alive [9016](https://github.com/helidon-io/helidon/pull/9016)
- WebServer: Skips content encoding of empty entities.  [9008](https://github.com/helidon-io/helidon/pull/9008)
- WebServer: Update max-prologue-length from 2048 to 4096 to align with 3.x [9010](https://github.com/helidon-io/helidon/pull/9010)
- Dependencies: Update eclipselink to 4.0.4 [9017](https://github.com/helidon-io/helidon/pull/9017)
- Dependencies: Upgrade oci-sdk to 3.43.2 [8961](https://github.com/helidon-io/helidon/pull/8961)
- Examples: Archetype: Remove unused config property from generated code [8990](https://github.com/helidon-io/helidon/pull/8990)
- Examples: Archetype: fix database app-type typo (#8963) [8989](https://github.com/helidon-io/helidon/pull/8989)
- Testing: Skip test if InstancePrincipal UT if Imds is available [8992](https://github.com/helidon-io/helidon/pull/8992)

## [4.0.10]

This release contains important bugfixes and enhancements and is recommended for all users of Helidon 4. 

Java 21 is required to use Helidon 4.0.10.

### CHANGES

- Fault Tolerance: implement a new method caching strategy in fault tolerance. [8842](https://github.com/helidon-io/helidon/pull/8842)
- Tracing: Reorder checking of delegate vs. wrapper in OTel tracer unwrap ( [8859](https://github.com/helidon-io/helidon/pull/8859)
- Tracing: tracer information propagation across threads using Helidon context [8847](https://github.com/helidon-io/helidon/pull/8847)
- WebServer: HTTP2-Settings needs to be encoded/decoded to Base64 with url dialect [8853](https://github.com/helidon-io/helidon/pull/8853)
- WebServer: Fix handling of invalid end of line in HTTP header parsing. Added tests [8843](https://github.com/helidon-io/helidon/pull/8843)
- WebServer: Retrieve the correct requested URI info path value, indpt of the routing path used to locate the handler [8844](https://github.com/helidon-io/helidon/pull/8844)
- WebServer: register routing in weighted order of Server and HTTP Features [8840](https://github.com/helidon-io/helidon/pull/8840)
- Native Image: Updates to support latest dev release of GraalVM native image [8838](https://github.com/helidon-io/helidon/pull/8838)
- Security: JWT improvements [8865](https://github.com/helidon-io/helidon/pull/8865)

## [4.0.9]

This release contains important bugfixes and ehancements and is recommended for all users of Helidon 4. 

Java 21 is required to use Helidon 4.0.9.

### CHANGES

- Common: Parameters.first(String) generates java.lang.IndexOutOfB… [8723](https://github.com/helidon-io/helidon/pull/8723)
- Config: Cannot read config from environment with environment modules variables [8786](https://github.com/helidon-io/helidon/pull/8786)
- Config: LazyConfigSource is now queried when an unknown node is requested [8707](https://github.com/helidon-io/helidon/pull/8707)
- Config: Switched implementation of MpEnvironmentVariablesSource to use an LRU cache [8768](https://github.com/helidon-io/helidon/pull/8768)
- Config: fix `getOrdinal` for system property and environment variable config sources  [8744](https://github.com/helidon-io/helidon/pull/8744)
- gRPC: Improvements to gRPC server-side support [8765](https://github.com/helidon-io/helidon/pull/8765)
- MP Threading: New annotation @ExecuteOn  [8643](https://github.com/helidon-io/helidon/pull/8643)
- Native image: AbstractConfigurableExtension native-image fix [8771](https://github.com/helidon-io/helidon/pull/8771)
- Native image: Force hibernate to use no-op bytecode provider with native-image [8740](https://github.com/helidon-io/helidon/pull/8740)
- Native image: Register additional hibernate classes for reflection [8758](https://github.com/helidon-io/helidon/pull/8758)
- Native-image: Fix native-image properties layout. [8808](https://github.com/helidon-io/helidon/pull/8808)
- Native-image: Use native-image:compile-no-fork instead of native-image:compile [8802](https://github.com/helidon-io/helidon/pull/8802)
- OCI: Refactor OCI metrics library a bit [8745](https://github.com/helidon-io/helidon/pull/8745)
- Testing: @HelidonTest / @AddConfig* Provide a config parser by type #8718  [8721](https://github.com/helidon-io/helidon/pull/8721)
- Testing: Ability to Inject MockBeans in Helidon #7694 [8674](https://github.com/helidon-io/helidon/pull/8674)
- Testing: Add text block support [8655](https://github.com/helidon-io/helidon/pull/8655)
- Tracing: Associate tracer-level tags with Jaeger process level (instead of span level) [8764](https://github.com/helidon-io/helidon/pull/8764)
- Tracing: Fix problems with tracing data propagation [8742](https://github.com/helidon-io/helidon/pull/8742)
- Tracing: Harden WebClientSecurity against absent or disabled tracing [8809](https://github.com/helidon-io/helidon/pull/8809)
- Tracing: Use Helidon tracer, span builder, span types instead of OTel ones so we can trigger span listeners [8778](https://github.com/helidon-io/helidon/pull/8778)
- Build: Plugin updates [8687](https://github.com/helidon-io/helidon/pull/8687)
- Build: Update setup-java for snapshot workflow [8788](https://github.com/helidon-io/helidon/pull/8788)
- Build: cleanup helidon-bom and helidon-all [8783](https://github.com/helidon-io/helidon/pull/8783)
- Build: helidon-common sources JAR contains absolute paths #8761 [8762](https://github.com/helidon-io/helidon/pull/8762)
- Build: upgrade MacOS runner to 14 and fix protoc version [8717](https://github.com/helidon-io/helidon/pull/8717)
- Dependencies: Bump deploy plugin to 3.1.1 [8790](https://github.com/helidon-io/helidon/pull/8790)
- Dependencies: Upgrade microprofile rest client to 3.0.1 [8730](https://github.com/helidon-io/helidon/pull/8730)
- Dependencies: Upgrades to Jersey to 3.1.7 [8798](https://github.com/helidon-io/helidon/pull/8798)
- Docs: New document that describes the ExecuteOn annotation [8756](https://github.com/helidon-io/helidon/pull/8756)
- Docs: include SE upgrade guide in docs navbar [8795](https://github.com/helidon-io/helidon/pull/8795)
- Examples: Capitalized received message in io.helidon.examples.webserver.websocket.MessageBoardEndpoint (#8725) [8731](https://github.com/helidon-io/helidon/pull/8731)
- Examples: Update Dockerfiles to use jdk-no-fee-term instead of openjdk [8733](https://github.com/helidon-io/helidon/pull/8733)
- Examples: Use LevelChangePropagator in examples/logging/slf4j (#7737) [8656](https://github.com/helidon-io/helidon/pull/8656)
- Examples: Archetype - Add SLF4J dependency [8792](https://github.com/helidon-io/helidon/pull/8792)
- Tests: Add tests for building native-image for quickstart examples [8719](https://github.com/helidon-io/helidon/pull/8719)
- Tests: Fix tests/integration/native-image/mp-2 [8801](https://github.com/helidon-io/helidon/pull/8801)

## [4.0.8]

This release contains important bugfixes and ehancements and is recommended for all users of Helidon 4. 

Java 21 is required to use Helidon 4.0.8.

### CHANGES

- Builders: Generated builders honor service discovery from copied instance [8648](https://github.com/helidon-io/helidon/pull/8648)
- Common: Properly handles an empty input stream in GrowingBufferData [8694](https://github.com/helidon-io/helidon/pull/8694)
- DBClient: Closeable jdbc pool [8571](https://github.com/helidon-io/helidon/pull/8571)
- DBClient: Remove unnecessary comments [8658](https://github.com/helidon-io/helidon/pull/8658)
- Datasource: Addresses a shortcoming of the UCP pool creation logic in certain test scenarios [8642](https://github.com/helidon-io/helidon/pull/8642)
- Health: Preserve stability in details JSON output [8697](https://github.com/helidon-io/helidon/pull/8697)
- OCI: Fixes bug in OkeWorkloadIdentityAdpSupplier.available() method [8689](https://github.com/helidon-io/helidon/pull/8689)
- OCI: Retires dependency of ...cdi.OciExtension on ...runtime.OciExtension [8486](https://github.com/helidon-io/helidon/pull/8486)
- OIDC: double outbound fix [8680](https://github.com/helidon-io/helidon/pull/8680)
- OIDC: original uri resolving query fix [8701](https://github.com/helidon-io/helidon/pull/8701)
- Tracing: Clear default propagator when one is explicitly added [8695](https://github.com/helidon-io/helidon/pull/8695)
- Tracing: Support span event listeners [8619](https://github.com/helidon-io/helidon/pull/8619)
- WebClient: Allows transition from HEADERS to END in HTTP2 client stream [8702](https://github.com/helidon-io/helidon/pull/8702)
- WebClient: Client header duplication fixed [8628](https://github.com/helidon-io/helidon/pull/8628)
- WebClient: WsClient accept `Connection` header with `upgrade` value lowercase [8675](https://github.com/helidon-io/helidon/pull/8675)
- WebServer: Add shutdown handler to control shutdown sequence in a deterministic … [8684](https://github.com/helidon-io/helidon/pull/8684)
- WebServer: ErrorHandlers class swallows exception object if response can't be reset [8634](https://github.com/helidon-io/helidon/pull/8634)
- WebServer: Proper handling of invalid Accept types [8669](https://github.com/helidon-io/helidon/pull/8669)
- WebServer: Use delegation instead of inheritance from BufferedOutputStream [8662](https://github.com/helidon-io/helidon/pull/8662)
- Dependencies: Remove dependency on jakarta.activation-api as no longer needed [8650](https://github.com/helidon-io/helidon/pull/8650)
- Dependencies: Upgrade kafka-clients to 3.6.2 [8665](https://github.com/helidon-io/helidon/pull/8665)
- Deprecation: Add deprecation to helidon-inject modules in prep for service registry [8678](https://github.com/helidon-io/helidon/pull/8678)
- Docs: Fix wrong description for bean validation annotations (#8505) [8556](https://github.com/helidon-io/helidon/pull/8556)
- Docs: Move example WebClient code into a snippet [8699](https://github.com/helidon-io/helidon/pull/8699)
- Examples: Archetype - Add intellij configuration file for MP projects [8609](https://github.com/helidon-io/helidon/pull/8609)
- Examples: Archetype - Implement MP JSON and metrics combination [8629](https://github.com/helidon-io/helidon/pull/8629)
- Tests: Remove unused private methods from HelloWorldAsyncResponseWithRestRequestTest [8624](https://github.com/helidon-io/helidon/pull/8624)


## [4.0.7]

This release contains important bugfixes and ehancements and is recommended for all users of Helidon 4. 

Java 21 is required to use Helidon 4.0.7.

### CHANGES

- Builders: Avoid using replicated default values for Lists when creating from builder or instance [8428](https://github.com/helidon-io/helidon/pull/8428)
- CORS: Properly handle opaque origin ("null") in CORS processing [8537](https://github.com/helidon-io/helidon/pull/8537)
- JAX-RS: Fix failure with input stream obtained more than once for post with more than one JAX-RS app [8558](https://github.com/helidon-io/helidon/pull/8558)
- Metrics: Add `unwrap` support to metrics builders [8588](https://github.com/helidon-io/helidon/pull/8588)
- Observability: Observers now inherit weight of the ObserveFeature. [8554](https://github.com/helidon-io/helidon/pull/8554)
- Security: Disabled OidcFeature no longer throws an NPE. [8520](https://github.com/helidon-io/helidon/pull/8520)
- Security: If there is no configuration of oidc provider, it is considered disabled [8603](https://github.com/helidon-io/helidon/pull/8603)
- Security: Support for disabling security providers through configuration. [8521](https://github.com/helidon-io/helidon/pull/8521)
- TLS: Fixed method that compares SSLParameters for equality [8570](https://github.com/helidon-io/helidon/pull/8570)
- Tracing: Fix baggage propagation from current active span [8512](https://github.com/helidon-io/helidon/pull/8512)
- Tracing: Properly return Optional.empty() for current span if there is no current OTel span [8583](https://github.com/helidon-io/helidon/pull/8583)
- WebServer: Fix static content sending 304 with entity. [8599](https://github.com/helidon-io/helidon/pull/8599)
- WebServer: Make HttpRouting an interface [8523](https://github.com/helidon-io/helidon/pull/8523)
- WebServer: Validate that header has at least one value when list is used. [8489](https://github.com/helidon-io/helidon/pull/8489)
- Build: Add version check to release script [8481](https://github.com/helidon-io/helidon/pull/8481)
- Build: Upgrade upload-artifact to v4 [8610](https://github.com/helidon-io/helidon/pull/8610)
- Dependencies: Integrate Helidon Build Tools v4.0.6 [8476](https://github.com/helidon-io/helidon/pull/8476)
- Dependencies: Upgrade netty to 4.1.108.Final [8532](https://github.com/helidon-io/helidon/pull/8532)
- Dependencies: Upgrade oci-sdk to 3.39.0 [8611](https://github.com/helidon-io/helidon/pull/8611)
- Docs: Add MP observability page; discuss weight setting to resolve some routing conflicts [8580](https://github.com/helidon-io/helidon/pull/8580)
- Docs: Clarify ordinal definition of meta-config [8581](https://github.com/helidon-io/helidon/pull/8581)
- Docs: Fix SE Health endpoint path to match code snippet [8587](https://github.com/helidon-io/helidon/pull/8587)
- Docs: Fix wrong example for Config.onChange (#8607) [8608](https://github.com/helidon-io/helidon/pull/8608)
- Examples: Archetype - Add opens WEB to module info for multipart [8506](https://github.com/helidon-io/helidon/pull/8506)
- Examples: Archetype - Fix Json code duplication [8507](https://github.com/helidon-io/helidon/pull/8507)
- Examples: Archetype - Kubernetes uses `ClusterIP` instead of `NodePort` [8488](https://github.com/helidon-io/helidon/pull/8488)
- Examples: Update streaming example so it starts and downloads last uploaded file [8515](https://github.com/helidon-io/helidon/pull/8515)
- Examples: remove netty logging config from logging.properties [8534](https://github.com/helidon-io/helidon/pull/8534)
- Examples: threading example [8576](https://github.com/helidon-io/helidon/pull/8576)
- Tests: Avoid implementing the OCI Monitoring interface. [8474](https://github.com/helidon-io/helidon/pull/8474)
- Tests: Introducing a test to validate that combination of config annotations… [8491](https://github.com/helidon-io/helidon/pull/8491)
- Tests: Upgrade core profile tests to version 10.0.3 [8606](https://github.com/helidon-io/helidon/pull/8606)

## [4.0.6]

This release contains important bugfixes and ehancements and is recommended for all users of Helidon 4. 

Java 21 is required to use Helidon 4.0.6.

### CHANGES

- Builders: Fixes for problems discovered in service registry work [8403](https://github.com/helidon-io/helidon/pull/8403)
- Config: Config encryption improvements [8440](https://github.com/helidon-io/helidon/pull/8440)
- DBClient: Fix for #8344 - Incorrect SQL Type for null Parameters in JDBC Parameter Binding [8342](https://github.com/helidon-io/helidon/pull/8342)
- DataSource: Adds support for injecting UniversalConnectionPool instances [8378](https://github.com/helidon-io/helidon/pull/8378)
- DataSource: Installs a convenient default for connectionPoolName in UCPBackedDataSourceExtension when appropriate [8359](https://github.com/helidon-io/helidon/pull/8359)
- HTTP: Enhance Status.java with Additional Standard HTTP Status Codes [8444](https://github.com/helidon-io/helidon/pull/8444)
- LRA: Replace deprecated classInfo.classAnnotation(DotName) on classInfo.declaredAnnotation(DotName) [8417](https://github.com/helidon-io/helidon/pull/8417)
- Media: Multipart fixes (streaming, consume) [8375](https://github.com/helidon-io/helidon/pull/8375)
- Media: Replace deprecated MediaType.fullType() on MediaType.text() [8340](https://github.com/helidon-io/helidon/pull/8340)
- Metrics: More carefully handle re-creation of global meter registry [8389](https://github.com/helidon-io/helidon/pull/8389)
- Neo4J: Replace deprecated session.writeTransaction on session.executeWrite in Neo4jHealthCheck [8397](https://github.com/helidon-io/helidon/pull/8397)
- OCI: Generalize the creation of the `OciMetricsSupport` instance from CDI [8431](https://github.com/helidon-io/helidon/pull/8431)
- OIDC: OIDC hostname handling [8456](https://github.com/helidon-io/helidon/pull/8456)
- OIDC: OIDC updates [8387](https://github.com/helidon-io/helidon/pull/8387)
- OIDC: check file system support posix before setting permission [8296](https://github.com/helidon-io/helidon/pull/8296)
- OIDC: refresh token optionality fix [8336](https://github.com/helidon-io/helidon/pull/8336)
- Reactive: Replace deprecated  Awaitable.await(long, TimeUnit) on Awaitable.await(Duration) [8334](https://github.com/helidon-io/helidon/pull/8334)
- Tracing: Add baggage API and allow access to baggage via `SpanContext` (as well as `Span`) [8320](https://github.com/helidon-io/helidon/pull/8320)
- Tracing: Suppress Helidon handling of OpenTelemetry annotations if OTel Java agent is present [8360](https://github.com/helidon-io/helidon/pull/8360)
- Tracing: Use OTel AgentDetector instead of just system property - review comments from earlier PR [8374](https://github.com/helidon-io/helidon/pull/8374)
- WebServer: Adds support for sending websocket CLOSE frames without a payload [8408](https://github.com/helidon-io/helidon/pull/8408)
- WebServer: Fix buffering of content in our Jersey integration. [8461](https://github.com/helidon-io/helidon/pull/8461)
- WebServer: Include requested URI config in ListenerConfig; fix config keys [8371](https://github.com/helidon-io/helidon/pull/8371)
- WebServer: Releasing entity count down latch even if connection is set to close. [8376](https://github.com/helidon-io/helidon/pull/8376)
- WebServer: Return 500 when 204 with entity is sent from routing. [8357](https://github.com/helidon-io/helidon/pull/8357)
- WebServer: TLS Revocation config [8425](https://github.com/helidon-io/helidon/pull/8425)
- WebServer: TLS peer certs performance [8316](https://github.com/helidon-io/helidon/pull/8316)
- Build:  Upgrade GitHub actions [8442](https://github.com/helidon-io/helidon/pull/8442)
- Dependencies: Bump com.oracle.oci.sdk:oci-java-sdk-bom from 3.34.0 to 3.35.0 in /dependencies [8421](https://github.com/helidon-io/helidon/pull/8421)
- Dependencies: PostgreSQL JDBC driver updated to 42.7.2. [8413](https://github.com/helidon-io/helidon/pull/8413)
- Dependencies: Upgrades Oracle database libraries to version 21.9.0.0. Adds tests under datasource-ucp CDI integration. [8221](https://github.com/helidon-io/helidon/pull/8221)
- Docs: Externalize and compile documentation java snippets [8294](https://github.com/helidon-io/helidon/pull/8294)
- Docs: Replace deprecated session.readTransaction on session.executeRead [8420](https://github.com/helidon-io/helidon/pull/8420)
- Docs: Update `context-root` config documentation [8427](https://github.com/helidon-io/helidon/pull/8427)
- Docs: Update javadocs of Meter builders to cross reference MeterRegistry.getOrCreate() [8381](https://github.com/helidon-io/helidon/pull/8381)
- Docs: doc examples snippets cleanup [8439](https://github.com/helidon-io/helidon/pull/8439)
- Examples: Align README.md vs functionality [8380](https://github.com/helidon-io/helidon/pull/8380)
- Examples: Archetype - Fix sql script for oracle database [8426](https://github.com/helidon-io/helidon/pull/8426)
- Examples: Fix WebServer Mutual TLS example [8409](https://github.com/helidon-io/helidon/pull/8409)
- Examples: archetype cleanup  [8445](https://github.com/helidon-io/helidon/pull/8445)
- Examples: examples cleanup [8433](https://github.com/helidon-io/helidon/pull/8433)
- Examples: generate a .gitignore files from archetype [8401](https://github.com/helidon-io/helidon/pull/8401)
- Tests: Also catch UncheckedIOException in test to handle broken pipes [8462](https://github.com/helidon-io/helidon/pull/8462)
- Tests: Fix OTel agent detector test that was polluting the JVM for later tests [8449](https://github.com/helidon-io/helidon/pull/8449)
- Tests: Improve examples test coverage [8338](https://github.com/helidon-io/helidon/pull/8338)
- Tests: Make test execution conditional to IPv6 being configured for localhost [8388](https://github.com/helidon-io/helidon/pull/8388)
- Tests: Replace deprecated API for configuring ObjectMapper [8395](https://github.com/helidon-io/helidon/pull/8395)
- Tests: Replace deprecated Multi.from(Stream) on Multi.create(Stream) [8424](https://github.com/helidon-io/helidon/pull/8424)
- Tests: Replace deprecated OutputStreamMultiBuilder.timeout(long,TimeUnit) on OutputStreamMultiBuilder.timeout(Duration) [8404](https://github.com/helidon-io/helidon/pull/8404)
- Tests: Replace deprecated java.util.Locale constructors on factory methods [8355](https://github.com/helidon-io/helidon/pull/8355)
- Tests: Restfull tck 3.1.5 [8368](https://github.com/helidon-io/helidon/pull/8368)
- Tests: Updates test to handle IOException if connection was closed [8457](https://github.com/helidon-io/helidon/pull/8457)


## [4.0.5]

This release contains important bugfixes and ehancements and is recommended for all users of Helidon 4. 

Java 21 is required to use Helidon 4.0.5.

### CHANGES

- Builders: Use vararg instead of optional (as a name). [8301](https://github.com/helidon-io/helidon/pull/8301)
- HTTP: Fixes a few problems handling character encodings in URIs [8327](https://github.com/helidon-io/helidon/pull/8327)
- Metrics: Remove clear-out of registries from extension; do it in TCK-only shutdown observer; update doc [8292](https://github.com/helidon-io/helidon/pull/8292)
- Security: OIDC improvement [8323](https://github.com/helidon-io/helidon/pull/8323)
- Tracing: Add null check for resource path in filter [8312](https://github.com/helidon-io/helidon/pull/8312)
- Tracing: Fix unwrap methods to return cast delegates rather than cast 'this' [8298](https://github.com/helidon-io/helidon/pull/8298)
- Tracing: Set incoming baggage from parent on Span [8303](https://github.com/helidon-io/helidon/pull/8303)
- Dependencies: Upgrade OCI SDK to 3.31.1 [8304](https://github.com/helidon-io/helidon/pull/8304)
- Test: Fix KafkaSeTest on Windows [8322](https://github.com/helidon-io/helidon/pull/8322)
- Test: Fix CachedHandlerTest.testFsFromInMemory on Windows [8318](https://github.com/helidon-io/helidon/pull/8318)

## [4.0.4]

This release contains bugfixes and ehancements and is recommended for all users of Helidon 4. In particular
this release contains a fix for issue [8250](https://github.com/helidon-io/helidon/issues/8250) which can occur
when running previous releases of Helidon 4 on Java 21.0.2 or newer.

Java 21 is required to use Helidon 4.0.4.

### CHANGES

- JPA: Ensures that the enabled flag is honored in JpaExtension's observer methods [8235](https://github.com/helidon-io/helidon/pull/8235)
- Media: JSON unicode detection without UTF-32 workaround [8253](https://github.com/helidon-io/helidon/pull/8253)
- RestClient: TLS replace in HelidonConnector fix [8247](https://github.com/helidon-io/helidon/pull/8247)
- Security: Authorized set to false fix [8295](https://github.com/helidon-io/helidon/pull/8295)
- Security: Security propagation is now disabled with not configured [8239](https://github.com/helidon-io/helidon/pull/8239)
- Tracing: Guard against NPE during early invocation of Span.current() [8257](https://github.com/helidon-io/helidon/pull/8257)
- Tracing: Slight clean-up of recent baggage and span scope fix [8258](https://github.com/helidon-io/helidon/pull/8258)
- WebClient: Cleans up and simplifies logic to determine which type of IP addresses to consider [8280](https://github.com/helidon-io/helidon/pull/8280)
- WebClient: Http client protocol creation not honoring disabled service discovery [8284](https://github.com/helidon-io/helidon/pull/8284)
- WebClient: Set weight for `WebClientTracing` provider greater than that for `WebClientSecurity` provider [8274](https://github.com/helidon-io/helidon/pull/8274)
- WebServer: Fix for buffer data when created with an offset. [8251](https://github.com/helidon-io/helidon/pull/8251)
- WebServer: Some minor optimizations in WebServer [8242](https://github.com/helidon-io/helidon/pull/8242)
- Build: Change backport action to accept target versions for porting via checkboxes and select current issue's version from a list [8236](https://github.com/helidon-io/helidon/pull/8236)
- Dependencies: Upgrade Yasson to 3.0.3 [8272](https://github.com/helidon-io/helidon/pull/8272)
- Dependencies: Upgrading to latest Tyrus 2.1.5 [8278](https://github.com/helidon-io/helidon/pull/8278)
- Docs: broken link fix [8259](https://github.com/helidon-io/helidon/pull/8259)
- Docs: change WebServer.Builder to WebServerConfig.Builder. [8261](https://github.com/helidon-io/helidon/pull/8261)
- Docs: fix broken documentation links Part 2 [8300](https://github.com/helidon-io/helidon/pull/8300)
- Examples: Remove unnecessary GreetingProvider from example custom liveness health check [8184](https://github.com/helidon-io/helidon/pull/8184)
- Tests: Add back span name test containing an explicit Application bean [8238](https://github.com/helidon-io/helidon/pull/8238)
- Tests: Fix vault tests [8279](https://github.com/helidon-io/helidon/pull/8279)

## [4.0.3]

This release contains bugfixes and ehancements and is recommended for all users of Helidon 4.

Java 21 is required to use Helidon 4.0.3.

### CHANGES

- Builders: Support for Map<String, String> in configured builders. [8231](https://github.com/helidon-io/helidon/pull/8231)
- CORS: Add a little logic to CORS config processing and significantly update the CORS doc [8212](https://github.com/helidon-io/helidon/pull/8212)
- CORS: Include scheme and port of origin and host in deciding whether to classify a request as CORS or not [8166](https://github.com/helidon-io/helidon/pull/8166)
- Metrics: Allow programmatic look-up of MetricRegistry via CDI without NPE [8210](https://github.com/helidon-io/helidon/pull/8210)
- Metrics: Make `RegistryFactory` and its `getInstance` and `getRegistry` methods public [8175](https://github.com/helidon-io/helidon/pull/8175)
- OCI: Fix issue for checking if app is running in an OCI instance which causes Instance Principal auth to fail [8197](https://github.com/helidon-io/helidon/pull/8197)
- RestClient: Prevent Helidon connector from re-encoding URI  [8232](https://github.com/helidon-io/helidon/pull/8232)
- Security: Fixed IDCS role obtaining [8207](https://github.com/helidon-io/helidon/pull/8207)
- Security: OIDC id token validation and token refresh [8153](https://github.com/helidon-io/helidon/pull/8153)
- Security: TLS default config values [8206](https://github.com/helidon-io/helidon/pull/8206)
- Tracing: Add support for `@SpanAttribute` annotation, use entire path for REST resource span name [8216](https://github.com/helidon-io/helidon/pull/8216)
- Tracing: Manage scopes correctly with baggage; allow baggage to be mutable to honor the Helidon `Span#baggage` semantics [8225](https://github.com/helidon-io/helidon/pull/8225)
- WebClient: The Helidon WS client must include a Connection header [8198](https://github.com/helidon-io/helidon/pull/8198)
- WebClient: WebClientService duplication fix [8224](https://github.com/helidon-io/helidon/pull/8224)
- WebServer: Check result of Integer.parseUnsignedInt() to be non-negative [8215](https://github.com/helidon-io/helidon/pull/8215)
- Dependencies: Jersey 3.1.5 [8174](https://github.com/helidon-io/helidon/pull/8174)
- Dependencies: upgrade jsonp 2.1.3 [8202](https://github.com/helidon-io/helidon/pull/8202)
- Docs: Fix bad include in cors documentation [8220](https://github.com/helidon-io/helidon/pull/8220)
- Docs: Fix image sizing in SE tracing guide [8201](https://github.com/helidon-io/helidon/pull/8201)
- Docs: Realign SE tracing guide to code [8193](https://github.com/helidon-io/helidon/pull/8193)
- Docs: fix broken documentation links Part 1 [8219](https://github.com/helidon-io/helidon/pull/8219)
- Examples: Remove references to any JDK from examples [8213](https://github.com/helidon-io/helidon/pull/8213)

## [4.0.2]

This release contains bugfixes and ehancements and is recommended for all users of Helidon 4.

Java 21 is required to use Helidon 4.0.2.

### CHANGES

- Builders: required fixes to builders and other tooling [8076](https://github.com/helidon-io/helidon/pull/8076)
- Metrics: Fix premature access to RegistryFactory [8118](https://github.com/helidon-io/helidon/pull/8118)
- Metrics: jvm uptime units [8065](https://github.com/helidon-io/helidon/pull/8065)
- Native image: key-utils are missing native image prop [8146](https://github.com/helidon-io/helidon/pull/8146)
- Scheduling: 8059 Delayed fixed rate scheduling [8075](https://github.com/helidon-io/helidon/pull/8075)
- Tracing: Add proper handling of `content-read` and `content-write` logs within `HTTP Request` tracing span [8105](https://github.com/helidon-io/helidon/pull/8105)
- Tracing: MP OpenTelemetry and Helidon Tracing API [8073](https://github.com/helidon-io/helidon/pull/8073)
- Tracing: Several fixes to tracing config [8155](https://github.com/helidon-io/helidon/pull/8155)
- WebClient: #8077 Client keep alive fix [8101](https://github.com/helidon-io/helidon/pull/8101)
- WebServer: Update server's internal state if a listener fails to start [8111](https://github.com/helidon-io/helidon/pull/8111)
- WebSocket: Handle WebSocket frames of longer payload [8134](https://github.com/helidon-io/helidon/pull/8134)
- WebSocket: Make sure a WsListener supplier is called exactly once per connection [8116](https://github.com/helidon-io/helidon/pull/8116)
- Build: Aggregated javadoc and docs URLs updates [8171](https://github.com/helidon-io/helidon/pull/8171)
- Build: Incorporate release branch name in artifact bundle name [8081](https://github.com/helidon-io/helidon/pull/8081)
- Dependencies: 4.x: Upgrade grpc to 1.60.0 [8098](https://github.com/helidon-io/helidon/pull/8098)
- Dependencies: Upgrade slf4j to 2.0.9 and logback to 1.4.14 [8120](https://github.com/helidon-io/helidon/pull/8120)
- Docs: Change doc in the wake of OpenAPI UI service reorg in 4.0 to add the `services` level to the config structure [8100](https://github.com/helidon-io/helidon/pull/8100)
- Docs: Fix health and metrics URLs. Mention health returns 204 [8160](https://github.com/helidon-io/helidon/pull/8160)
- Docs: Remove doc for tags on `content-read` and `content-write` spans; the tags are no longer added by the code in 4.x [8112](https://github.com/helidon-io/helidon/pull/8112)
- Docs: Significant changes and corrections to the SE health doc [8125](https://github.com/helidon-io/helidon/pull/8125)
- Docs: tuning guide update [8140](https://github.com/helidon-io/helidon/pull/8140)
- Examples: Add missing metrics to Pokemons example [8129](https://github.com/helidon-io/helidon/pull/8129)
- Examples: Correct typo in MP health example [8131](https://github.com/helidon-io/helidon/pull/8131)
- Examples: Fix Mongo Dbclient + related example [8130](https://github.com/helidon-io/helidon/pull/8130)
- Examples: Fix and add test to database SE example [8097](https://github.com/helidon-io/helidon/pull/8097)
- Tests: Add @RequestScoped support for testing [7916](https://github.com/helidon-io/helidon/pull/7916)
- Tests: Add Hierarchy tests to MP Telemetry [8089](https://github.com/helidon-io/helidon/pull/8089)
- Tests: Avoid possible test ordering problem [8145](https://github.com/helidon-io/helidon/pull/8145)
- Tests: Disable failing `testNonTransactionalEntityManager` JPA test. [8124](https://github.com/helidon-io/helidon/pull/8124)
- Tests: Enable disabled TCKs [7781](https://github.com/helidon-io/helidon/pull/7781)

## [4.0.1]

This release contains bugfixes and ehancements and is recommended for all users of Helidon 4.

Java 21 is required to use Helidon 4.0.1.

### Notable Changes

- Added PROXY protocol support to Helidon WebServer
- WebServer performance improvements
- `CorsConfig.Builder.enabled()` now returns an `Optional<Boolean>` instead of `boolean`. This change was required to fix a CORS issue and we expect the user impact of this change to be minimal.

### CHANGES

- CORS: Change CorsConfig.enabled to optional and add logic to infer it [8038](https://github.com/helidon-io/helidon/pull/8038)
- Health: Add a new `addCheck` variant allowing the caller to set the health check name; add tests; revise doc [7994](https://github.com/helidon-io/helidon/pull/7994)
- Health: Fix nested config prefix for observer settings [8010](https://github.com/helidon-io/helidon/pull/8010)
- Http2: Graceful client connection close [8051](https://github.com/helidon-io/helidon/pull/8051)
- JPA: Adds a DialectFactory implementation to permit Hibernate to introspect database metadata properly when supporting container-mode JPA [7927](https://github.com/helidon-io/helidon/pull/7927)
- Metrics: Add meter type to JSON metrics metadata output [8057](https://github.com/helidon-io/helidon/pull/8057)
- Metrics: EOF at end of OpenMetrics output [7982](https://github.com/helidon-io/helidon/pull/7982)
- Metrics: Use correct config nodes for metrics settings; when using global meter registry set metrics config correctly [8008](https://github.com/helidon-io/helidon/pull/8008)
- MicroProfile: Update JaxRsService to reset status to 200 when nexting. [8056](https://github.com/helidon-io/helidon/pull/8056)
- OCI: Adds support for Provider-specializing injection points in OciExtension [8006](https://github.com/helidon-io/helidon/pull/8006)
- OpenAPI: Correct errors in how OpenAPI generator config settings are set [7970](https://github.com/helidon-io/helidon/pull/7970)
- WebServer: Fix for access-log feature. [8041](https://github.com/helidon-io/helidon/pull/8041)
- WebServer: GZIP encoder - properly trigger chunked enc [7977](https://github.com/helidon-io/helidon/pull/7977)
- WebServer: Headers on server cannot be set after entity was sent [8042](https://github.com/helidon-io/helidon/pull/8042)
- WebServer: Initial support for proxy protocol V1 and V2 [7829](https://github.com/helidon-io/helidon/pull/7829)
- WebServer: Optimize single provider case [8002](https://github.com/helidon-io/helidon/pull/8002)
- WebServer: Re-enable TCP auto-tuning [7989](https://github.com/helidon-io/helidon/pull/7989)
- WebServer: Updates header type hierarchy to make HeaderValueCached not writeable [8000](https://github.com/helidon-io/helidon/pull/8000)
- WebServer: WS disconnect [7890](https://github.com/helidon-io/helidon/pull/7890)
- WebSocket: Support for longer WebSocket frames [8025](https://github.com/helidon-io/helidon/pull/8025)
- gRPC: Fix repeated pseudo-header field `:status` [7995](https://github.com/helidon-io/helidon/pull/7995)
- native-image: JSON-P native image [8044](https://github.com/helidon-io/helidon/pull/8044)
- Dependencies: Align Websocket API versions with 3.x [7950](https://github.com/helidon-io/helidon/pull/7950)
- Dependencies: Upgrade log4j to 2.21.1 . Use log4j-bom [7900](https://github.com/helidon-io/helidon/pull/7900)
- Dependencies: Upgrade parsson to 1.1.5 [7958](https://github.com/helidon-io/helidon/pull/7958)
- Dependencies: Upgrade to mysql-connector-j 8.2.0 [7988](https://github.com/helidon-io/helidon/pull/7988)
- Dependencies: Upgrades to Tyrus 2.1.4. [7929](https://github.com/helidon-io/helidon/pull/7929)
- Docs: Adds Testing section back to the menu and fix maven coordinates [7992](https://github.com/helidon-io/helidon/pull/7992)
- Docs: Change "Java for cloud" to "Helidon" [8046](https://github.com/helidon-io/helidon/pull/8046)
- Docs: Fix broken link and explicitly state MP uses Helidon WebServer [8043](https://github.com/helidon-io/helidon/pull/8043)
- Docs: Fix telemetry docs [8014](https://github.com/helidon-io/helidon/pull/8014)
- Docs: Fix tracing documentation [7962](https://github.com/helidon-io/helidon/pull/7962)
- Docs: Minor fixes in SE Tracing documentation [7887](https://github.com/helidon-io/helidon/pull/7887)
- Docs: New section describing support for the Proxy Protocol [8007](https://github.com/helidon-io/helidon/pull/8007)
- Docs: SSE doc maven coordinates [7891](https://github.com/helidon-io/helidon/pull/7891)
- Docs: Update Neo4j module to generated config [7997](https://github.com/helidon-io/helidon/pull/7997)
- Docs: Upgrade gradle guide and examples [7910](https://github.com/helidon-io/helidon/pull/7910)
- Docs: WebServer fix req.next typo [8053](https://github.com/helidon-io/helidon/pull/8053)
- Docs: fix Security http basic authentication property [7987](https://github.com/helidon-io/helidon/pull/7987)
- Examples: Archetype - Fix the wrong metrics endpoint for Helidon SE [8020](https://github.com/helidon-io/helidon/pull/8020)
- Examples: Archetype - Generated projects does not contains empty application.yaml [7942](https://github.com/helidon-io/helidon/pull/7942)
- Examples: Corrects a case typo in the custom MP archetype that results in an invalid property being installed on UCP [7924](https://github.com/helidon-io/helidon/pull/7924)
- Examples: Use H2 in-memory in SE archetype [7877](https://github.com/helidon-io/helidon/pull/7877)
- Examples: Use MP OpenTelemetry instead of OpenTracing in archetypes [7993](https://github.com/helidon-io/helidon/pull/7993)
- Examples: archetype fix MP security  [7947](https://github.com/helidon-io/helidon/pull/7947)
- Examples: backport native-image fixes + support -Dnative.image.skip and -Dnative.image.buildStatic [7972](https://github.com/helidon-io/helidon/pull/7972)
- Examples: dockerFiles in examples [7909](https://github.com/helidon-io/helidon/pull/7909)
- Tests: Enable tests that were disabled during renaming to `jakarta` packages work [7949](https://github.com/helidon-io/helidon/pull/7949)

Thanks to @lilac for their contributions.


## [4.0.0]

We are pleased to announce the release of Helidon 4.0.0. The big news in Helidon 4.0.0 is the introduction of Helidon Níma -- a ground up webserver implementation based on JDK Project Loom virtual threads. With Helidon 4 you get the high throughput of a reactive server with the simplicity of thread-per-request style programming.

The Helidon SE API in 4.0.0 has changed significantly from Helidon 3. The use of virtual threads have enabled these APIs to change from asynchronous to blocking. This results in much simpler code that is easier to write, maintain, debug and understand. Existing Helidon SE code will require modification to run on these new APIs. For more information see the [Helidon SE Upgrade Guide](https://helidon.io/docs/v4/se/guides/upgrade_4x).

Helidon 4 supports MicroProfile 6. This means your existing Helidon MP 3.x applications will run on Helidon 4 with only minor modifications. And since Helidon’s MicroProfile server is based on the new Níma WebServer you get all the benefits of running on virtual threads. For more information see the [Helidon MP Upgrade Guide](https://helidon.io/docs/v4/mp/guides/upgrade_4x).

New to Helidon? Then jump in and [get started](https://helidon.io/docs/v4/about/prerequisites).

Java 21 is required to use Helidon 4.0.0.

### CHANGES

- DBClient: Fix DbClient JSON mapping [7844](https://github.com/helidon-io/helidon/pull/7844)
- DBClient: UriQueryEmpty + NoSuchElementException [7869](https://github.com/helidon-io/helidon/pull/7869)
- Http: Remove commented-out code [7868](https://github.com/helidon-io/helidon/pull/7868)
- Metrics: Restore percentile and bucket data to JSON metrics output [7849](https://github.com/helidon-io/helidon/pull/7849)
- Build: remove Jenkinsfile [7839](https://github.com/helidon-io/helidon/pull/7839)
- Dependencies: Update build-tools to 4.0.0 [7872](https://github.com/helidon-io/helidon/pull/7872)
- Dependencies: Upgrade kafka-clients to 3.6.0 [7833](https://github.com/helidon-io/helidon/pull/7833)
- Docs: AOT update, remove aot site, update guides for native image [7859](https://github.com/helidon-io/helidon/pull/7859)
- Docs: Config documentation update [7814](https://github.com/helidon-io/helidon/pull/7814)
- Docs: Final updates intros [7864](https://github.com/helidon-io/helidon/pull/7864)
- Docs: Health doc updates [7828](https://github.com/helidon-io/helidon/pull/7828)
- Docs: JWT Auth configuration properties updated [7816](https://github.com/helidon-io/helidon/pull/7816)
- Docs: Messaging doc update [7837](https://github.com/helidon-io/helidon/pull/7837)
- Docs: Metrics doc update [7851](https://github.com/helidon-io/helidon/pull/7851)
- Docs: Migration guides [7715](https://github.com/helidon-io/helidon/pull/7715)
- Docs: Observability endpoints documentation [7768](https://github.com/helidon-io/helidon/pull/7768)
- Docs: Refreshes persistence.adoc for Helidon 4.x [7834](https://github.com/helidon-io/helidon/pull/7834)
- Docs: Tracing documentation [7813](https://github.com/helidon-io/helidon/pull/7813)
- Docs: Update dbclient docs [7874](https://github.com/helidon-io/helidon/pull/7874)
- Docs: Update Helidon Webclient Guide documentation [7847](https://github.com/helidon-io/helidon/pull/7847)
- Docs: Update to WebServer documentation for Helidon 4 [7817](https://github.com/helidon-io/helidon/pull/7817)
- Docs: Update to gRPC documentation for Helidon 4 [7809](https://github.com/helidon-io/helidon/pull/7809)
- Docs: Update webclient documentation [7812](https://github.com/helidon-io/helidon/pull/7812)
- Docs: Updated OpenAPI and OpenAPI UI doc for 4.0 [7823](https://github.com/helidon-io/helidon/pull/7823)
- Docs: Updates for MP upgrade guide [7863](https://github.com/helidon-io/helidon/pull/7863)
- Docs: fix github links, microprofile version, SE upgrade guide [7871](https://github.com/helidon-io/helidon/pull/7871)
- Docs: json metadata fix [7858](https://github.com/helidon-io/helidon/pull/7858)
- Docs: webclient doc part2 4.x [7845](https://github.com/helidon-io/helidon/pull/7845)
- Examples: Archetype fix application yaml test and some unused import [7860](https://github.com/helidon-io/helidon/pull/7860)
- Examples: Fix Archetype native-image.properties path [7846](https://github.com/helidon-io/helidon/pull/7846)
- Examples: Fix MP quickstart native image build [7826](https://github.com/helidon-io/helidon/pull/7826)
- Examples: Fix java.lang.ClassNotFoundException: io.helidon.logging.jul.HelidonConsoleHandler[7866](https://github.com/helidon-io/helidon/pull/7866)
- Examples: Update archetypes and dbclient examples [7873](https://github.com/helidon-io/helidon/pull/7873)
- Tests: Removes two disabled tests in tests/integration/security/path-params per direction [7832](https://github.com/helidon-io/helidon/pull/7832)

## [4.0.0-RC2]

This is the second RC build of Helidon 4.0.0 and is intended as a preview release only. Do not use this release in production. It is suitable only for experimentation. APIs are subject to change. Documentation is incomplete. And some functionality is experimental.

The big news in Helidon 4.0.0 is the introduction of Helidon Níma -- a ground up webserver implementation based on JDK Project Loom virtual threads. With Helidon 4 you get the high throughput of a reactive server with the simplicity of thread-per-request style programming.

Java 21 is required to use Helidon 4.0.0-RC2.

### CHANGES

- Config: Replace usage of Priority with Weight in helidon-config [7776](https://github.com/helidon-io/helidon/pull/7776)
- JPA: Fixes a jar-only URL resolution bug [7748](https://github.com/helidon-io/helidon/pull/7748)
- JPA: Remove exclusion of jandex dependency now that hibernate has been upgraded [7778](https://github.com/helidon-io/helidon/pull/7778)
- JPA: Switches default JPA CDI portable extension to PersistenceExtension from JpaExtension [7719](https://github.com/helidon-io/helidon/pull/7719)
- Logging: Fix SLF4J binding for annotation processors [7706](https://github.com/helidon-io/helidon/pull/7706)
- Metrics: Reinstate exemplar support [7760](https://github.com/helidon-io/helidon/pull/7760)
- Native-image: Adjusts paths to native-image.properties files in two projects to conform to the native-maven-plugin requirements as reported by the plugin [7746](https://github.com/helidon-io/helidon/pull/7746)
- Native-image: Native image update [7711](https://github.com/helidon-io/helidon/pull/7711)
- OpenAPI: Add openapi-ui submodule directory to the integrations module list [7766](https://github.com/helidon-io/helidon/pull/7766)
- OpenAPI: Renamed openapi/openapi-ui back to integrations/openapi-ui [7761](https://github.com/helidon-io/helidon/pull/7761)
- Remove preview from features that are now considered production [7688](https://github.com/helidon-io/helidon/pull/7688)
- TLS: Partial fix for issue #7698 - TlsManager support for client-side [7699](https://github.com/helidon-io/helidon/pull/7699)
- Tracing: Decrease DEFAULT_SCHEDULE_DELAY time for JaegerTracerBuilder [7726](https://github.com/helidon-io/helidon/pull/7726)
- Tracing: Migrate opentracing to Helidon Tracing [7708](https://github.com/helidon-io/helidon/pull/7708)
- WebServer: Empty path [7770](https://github.com/helidon-io/helidon/pull/7770)
- WebServer: Fix small mistakes [7757](https://github.com/helidon-io/helidon/pull/7757)
- WebServer: HTTP2 concurrent streams check [7697](https://github.com/helidon-io/helidon/pull/7697)
- WebServer: Move SSL handshake logic from listener thread to connection thread [7764](https://github.com/helidon-io/helidon/pull/7764)
- WebServer: Update HttpRules API to not have varargs with generics [7687](https://github.com/helidon-io/helidon/pull/7687)
- WebServer: named routing [7705](https://github.com/helidon-io/helidon/pull/7705)
- WebServer: Server Features [7777](https://github.com/helidon-io/helidon/pull/7777)
- Build: Fix build noise [7740](https://github.com/helidon-io/helidon/pull/7740)
- Build: Java 21 follow up [7732](https://github.com/helidon-io/helidon/pull/7732)
- Build: release updates [7682](https://github.com/helidon-io/helidon/pull/7682)
- Dependencies: Upgrade ASM version used by  plugins to 9.5 [7677](https://github.com/helidon-io/helidon/pull/7677)
- Dependencies: Upgrade Weld and ClassFileWriter [7720](https://github.com/helidon-io/helidon/pull/7720)
- Dependencies: Upgrade okhttp3. Use OCI SDK BOM [7712](https://github.com/helidon-io/helidon/pull/7712)
- Dependencies: Upgrade parsson to 1.1.3 [7691](https://github.com/helidon-io/helidon/pull/7691)
- Dependencies: Upgrade to Microstream 08.01.01-MS-GA and other minor things [7752](https://github.com/helidon-io/helidon/pull/7752)
- Dependencies: Upgrades Hibernate to version 6.3.1.Final [7742](https://github.com/helidon-io/helidon/pull/7742)
- Dependencies: Upgrades ojdbc8 to 21.4.0.0 and fixes JAXP parser conflict [7762](https://github.com/helidon-io/helidon/pull/7762)
- Deprecations: Remove older deprecated methods and types. [7728](https://github.com/helidon-io/helidon/pull/7728)
- Docs: Add Helidon Connector to sitegen.yaml [7767](https://github.com/helidon-io/helidon/pull/7767)
- Docs: global config [7681](https://github.com/helidon-io/helidon/pull/7681)
- Docs: Fix occurences of reactive in the docs [7684](https://github.com/helidon-io/helidon/pull/7684)
- Docs: Fixes user-reported typo in persistence guide [7750](https://github.com/helidon-io/helidon/pull/7750)
- Docs: Initial documentation for the new Helidon connector. [7641](https://github.com/helidon-io/helidon/pull/7641)
- Docs: Makes it more clear in documentation that persistence.xml files are application-level concerns, not component-level concerns [7771](https://github.com/helidon-io/helidon/pull/7771)
- Docs: Reactive streams doc alignment #6458 [7723](https://github.com/helidon-io/helidon/pull/7723)
- Docs: Update maven, gradle, jlink, native-image guides [7704](https://github.com/helidon-io/helidon/pull/7704)
- Docs: updates to the general doc [7673](https://github.com/helidon-io/helidon/pull/7673)
- Examples: Fix several issue in archetype and add `native-image.properties` to generated projects [7731](https://github.com/helidon-io/helidon/pull/7731)
- Examples: Remove unnecessary metrics dependencies MP quickstart archetype  [7710](https://github.com/helidon-io/helidon/pull/7710)
- Examples: Update quickstart examples to use microprofile-core bundle [7772](https://github.com/helidon-io/helidon/pull/7772)
- Examples: Verify Starter with 4.x archetypes [7775](https://github.com/helidon-io/helidon/pull/7775)
- Tests: Move webserver/benchmark/jmh to tests/benchmark/jmh [7690](https://github.com/helidon-io/helidon/pull/7690)
- Tests: Temporarily disable unit test in example due to intermittent pipeline failures [7765](https://github.com/helidon-io/helidon/pull/7765)

## [4.0.0-RC1]

This is the first RC build of Helidon 4.0.0 and is intended as a preview release only. Do not use this release in production. It is suitable only for experimentation. APIs are subject to change. Documentation is incomplete. And some functionality is experimental.

The big news in Helidon 4.0.0 is the introduction of Helidon Nima -- a ground up webserver implementation based on JDK Project Loom virtual threads. With Helidon 4 you get the high throughput of a reactive server with the simplicity of thread-per-request style programming.

Java 21 is required to use Helidon 4.0.0-RC1.

Notable Changes

* Major refactoring of APIs is complete.
* HTTP/2 support complete and other WebServer and WebClient features complete.

### CHANGES

- CORS: Use requested URI info in CORS decision-making [7585](https://github.com/helidon-io/helidon/pull/7585)
- Config: Deprecate support for etcd v2 [7623](https://github.com/helidon-io/helidon/pull/7623)
- DBClient: Fixed DbClient H2 tests. [7639](https://github.com/helidon-io/helidon/pull/7639)
- Inject: Mark inject processor as preview (warning when executed). [7590](https://github.com/helidon-io/helidon/pull/7590)
- Integrations: Removes Jedis integration to reduce technical debt [7654](https://github.com/helidon-io/helidon/pull/7654)
- JPA: Adds zero-argument non-private constructors to NonTransactionalEntityManager and ExtendedEntityManager [7561](https://github.com/helidon-io/helidon/pull/7561)
- Metrics: Make SE metrics default scope application instead of nothing [7666](https://github.com/helidon-io/helidon/pull/7666)
- Metrics: Metrics followup [7547](https://github.com/helidon-io/helidon/pull/7547)
- OCI: Adjusts CDI OciExtension to use runtime OciExtension for certain authentication tasks [7373](https://github.com/helidon-io/helidon/pull/7373)
- OCI: Introduces OciSecretsMpMetaConfigProvider, which adapts OciSecretsConfigSourceProvider to the MpMetaConfigProvider contract [7520](https://github.com/helidon-io/helidon/pull/7520)
- OCI: OciExtension refinements [7563](https://github.com/helidon-io/helidon/pull/7563)
- Observability: metrics and openapi endpoints should be authorized by default [7572](https://github.com/helidon-io/helidon/pull/7572)
- Observability: update APIs [7625](https://github.com/helidon-io/helidon/pull/7625)
- OpenAPI: OpenAPI updates [7669](https://github.com/helidon-io/helidon/pull/7669)
- RestClient: Modifies Helidon Connector to use WebClient and also support HTTP/2 [7582](https://github.com/helidon-io/helidon/pull/7582)
- Security: TargetKeys Map changed to ConcurrentHashMap [7603](https://github.com/helidon-io/helidon/pull/7603)
- Tracing: Move Opentracing to Helidon Tracing API [7678](https://github.com/helidon-io/helidon/pull/7678)
- WebClient: HTTP/2 Client 100 continue [7604](https://github.com/helidon-io/helidon/pull/7604)
- WebClient: HTTP/2.0 Client trailers support #6544 [7516](https://github.com/helidon-io/helidon/pull/7516)
- WebClient: Remove prefetch #7663 [7676](https://github.com/helidon-io/helidon/pull/7676)
- WebClient: double-slash URI issue #7474 [7657](https://github.com/helidon-io/helidon/pull/7657)
- WebClient: Http2 OutputStream redirect support [7637](https://github.com/helidon-io/helidon/pull/7637)
- WebServer: HTTP/2 server 100-continue [7633](https://github.com/helidon-io/helidon/pull/7633)
- WebServer: Introducing request and response stream filters to server. [7608](https://github.com/helidon-io/helidon/pull/7608)
- WebServer: Refactor Http class [7570](https://github.com/helidon-io/helidon/pull/7570)
- WebServer: Server side trailers #7647 [7649](https://github.com/helidon-io/helidon/pull/7649)
- Build: Checkstyle suppression in code [7588](https://github.com/helidon-io/helidon/pull/7588)
- Build: Update workflows to Oracle JDK 21 LTS [7653](https://github.com/helidon-io/helidon/pull/7653)
- Build: release workflow [7569](https://github.com/helidon-io/helidon/pull/7569)
- Dependencies: Updates version of Micronaut libraries [7553](https://github.com/helidon-io/helidon/pull/7553)
- Dependencies: Upgrade Neo4j to v.5 [7636](https://github.com/helidon-io/helidon/pull/7636)
- Dependencies: Upgrade io.dropwizard.metrics:metrics-core to 4.1.36 [7624](https://github.com/helidon-io/helidon/pull/7624)
- Dependencies: Upgrade jboss logging to 3.5.3.Final [7595](https://github.com/helidon-io/helidon/pull/7595)
- Dependencies: Upgrade jgit to 6.7.0 [7586](https://github.com/helidon-io/helidon/pull/7586)
- Dependencies: Upgrade mongodb driver to 4.10.2 [7651](https://github.com/helidon-io/helidon/pull/7651)
- Dependencies: Upgrade zipkin-sender-urlconnection to 2.16.4 [7621](https://github.com/helidon-io/helidon/pull/7621)
- Dependencies: Upgrades Narayana to version 7.0.0.Final [7662](https://github.com/helidon-io/helidon/pull/7662)
- Docs: 4x overview and general intro doc updates [7571](https://github.com/helidon-io/helidon/pull/7571)
- Docs: Config metadata docs [7581](https://github.com/helidon-io/helidon/pull/7581)
- Docs: SE Diffs 3.x to Main .adoc  [7515](https://github.com/helidon-io/helidon/pull/7515)
- Examples: Move archetype metrics under `GreetService` [7612](https://github.com/helidon-io/helidon/pull/7612)
- Examples: Refactor archetype metrics [7556](https://github.com/helidon-io/helidon/pull/7556)
- Examples: Update examples to use Config.global(config) [7655](https://github.com/helidon-io/helidon/pull/7655)
- Examples: demonstrate proper use of GlobalConfig in archetypes [7664](https://github.com/helidon-io/helidon/pull/7664)
- Examples: fix archetypes code formatting [7670](https://github.com/helidon-io/helidon/pull/7670)
- Tests: Allowed cipher suite test added [7587](https://github.com/helidon-io/helidon/pull/7587)
- Tests: Fix MutualTlsTest and related issues [7622](https://github.com/helidon-io/helidon/pull/7622)
- Tests: Intermittent OciCertificatesTlsManagerTest fix [7607](https://github.com/helidon-io/helidon/pull/7607)
- Tests: MP testing refactoring [7548](https://github.com/helidon-io/helidon/pull/7548)
- Tests: Re-enables microprofile/server/ServerSseTest.java [7626](https://github.com/helidon-io/helidon/pull/7626)
- Tests: Restore test of model reader and filter [7579](https://github.com/helidon-io/helidon/pull/7579)


## [4.0.0-M2]


This is the second Milestone build of Helidon 4.0.0 and is intended as a preview release only. Do not use this release in production. It is suitable only for experimentation. APIs are subject to change. Documentation is incomplete. And some functionality is experimental.

The big news in Helidon 4.0.0 is the introduction of Helidon Nima -- a ground up webserver implementation based on JDK Project Loom virtual threads. With Helidon 4 you get the high throughput of a reactive server with the simplicity of thread-per-request style programming.

Java 21 is required to use Helidon 4.0.0-M2.

Any easy way to get started with Helidon 4.0.0-M2 is using the helidon CLI

helidon init --version 4.0.0-M2

Notable Changes

* Java 21 is required for 4.0.0-M2
* Finish integration of Níma WebServer into Helidon 4. This means that the `nima` Java package has been assimilated into the base Helidon packages. 
* Numerous enhancements to WebServer and WebClient to achieve feature parity with Helidon 3

The above is work-in-progress. There are still some gaps, and APIs are subject to change. 

### CHANGES

- WebSocket: Added support for WS endpoints in application scope [7340](https://github.com/helidon-io/helidon/pull/7340)
- WebServer: Support Http.Header.X_HELIDON_CN [7345](https://github.com/helidon-io/helidon/pull/7345)
- WebServer: Resource limits [7302](https://github.com/helidon-io/helidon/pull/7302)
- WebServer: Media Context and streaming [7396](https://github.com/helidon-io/helidon/pull/7396)
- WebServer: Http2Connection should ignore a max concurrent streams setting of zero from the client [7346](https://github.com/helidon-io/helidon/pull/7346)
- WebServer: Additional HTTP status codes. [7408](https://github.com/helidon-io/helidon/pull/7408)
- WebServer: Add configuration support for EXECUTOR_SHUTDOWN_MILLIS [6955](https://github.com/helidon-io/helidon/pull/6955)
- WebClient: include proxy setting for relative uris  4.x [7425](https://github.com/helidon-io/helidon/pull/7425)
- WebClient: Webclient redesign [7255](https://github.com/helidon-io/helidon/pull/7255)
- WebClient: WebClient Follow Up [7341](https://github.com/helidon-io/helidon/pull/7341)
- WebClient: Support for proxy config properties in client and request [7190](https://github.com/helidon-io/helidon/pull/7190)
- WebClient: Output stream redirect support [7366](https://github.com/helidon-io/helidon/pull/7366)
- WebClient: HTTP Proxy TODOs [7287](https://github.com/helidon-io/helidon/pull/7287)
- WebClient: Fixed ClientUri to extract query params when created from a URI [7297](https://github.com/helidon-io/helidon/pull/7297)
- WebClient: Create a different config setting for inbound and outbound HTTP1 header [7362](https://github.com/helidon-io/helidon/pull/7362)
- WebClient: ConcurrentModificationException in Http2ClientConnection.writeWindowsUpdate [7395](https://github.com/helidon-io/helidon/pull/7395)
- WebClient: Change default to SYSTEM proxy in WebClient [7292](https://github.com/helidon-io/helidon/pull/7292)
- WebClient: Cached connection close detection [7398](https://github.com/helidon-io/helidon/pull/7398)
- WebClient: 7301 WebClient - Local connection cache switch [7353](https://github.com/helidon-io/helidon/pull/7353)
- Uplevel Nima [7361](https://github.com/helidon-io/helidon/pull/7361)
- Tracing: Refactor to Tracing providers [7264](https://github.com/helidon-io/helidon/pull/7264)
- Serialization: Make sure JEP-290 is enforced in Níma [7334](https://github.com/helidon-io/helidon/pull/7334)
- Security: Unified constants for configuring outbound id and secret. [7415](https://github.com/helidon-io/helidon/pull/7415)
- Security: Tenant now uses WebClientSecurity module [7394](https://github.com/helidon-io/helidon/pull/7394)
- Security: Make check for audience claim in access token optional in OIDC provider [6959](https://github.com/helidon-io/helidon/pull/6959)
- OCI: Global Config Source [7352](https://github.com/helidon-io/helidon/pull/7352)
- OCI: Follow-up items for OCI Global Config [7387](https://github.com/helidon-io/helidon/pull/7387)
- OCI: Enables OIDC integration tests and fixes a couple of problems in WebClient [7390](https://github.com/helidon-io/helidon/pull/7390)
- OCI: Adds OciSecretsConfigSourceProvider.java [7391](https://github.com/helidon-io/helidon/pull/7391)
- Media: Header and Media type API consistency [7351](https://github.com/helidon-io/helidon/pull/7351)
- Inject: LoomServer parallel listener start [7200](https://github.com/helidon-io/helidon/pull/7200)
- Inject: Interceptor creator now uses TypeName (and related changes) [7420](https://github.com/helidon-io/helidon/pull/7420)
- gRPC: Support creating routes from standard gRPC  bindable services [7384](https://github.com/helidon-io/helidon/pull/7384)
- gRPC: Fix gRPC to calculate the correct class name for method request and response types [7228](https://github.com/helidon-io/helidon/pull/7228)
- DBClient: Issue #7187 - Blocking DBClient Part 2 [7231](https://github.com/helidon-io/helidon/pull/7231)
- DBClient: #7230 - JDBC type specific setters based on EclipseLink [7246](https://github.com/helidon-io/helidon/pull/7246)
- Config: Use common config [7336](https://github.com/helidon-io/helidon/pull/7336)
- Common: Using SE flavor instead of Nima [7338](https://github.com/helidon-io/helidon/pull/7338)
- Common: Remove public constructors from production types. [7335](https://github.com/helidon-io/helidon/pull/7335)
- Common: Remove non-virtual executor support [7324](https://github.com/helidon-io/helidon/pull/7324)
- Common: Remove VirtualExecutorUtil.java [7263](https://github.com/helidon-io/helidon/pull/7263)
- Common: Encode all characters that should be encoded in URI, including % itself. [7314](https://github.com/helidon-io/helidon/pull/7314)
- Builders: Support Supplier<X> in builder setters for types that have a builder. [7284](https://github.com/helidon-io/helidon/pull/7284)
- Builders: Supplier in builder [7402](https://github.com/helidon-io/helidon/pull/7402)
- Builders: Provider support in builders [7365](https://github.com/helidon-io/helidon/pull/7365)
- Builders: Prototype builder update [7281](https://github.com/helidon-io/helidon/pull/7281)
- Builders: Fix references to interceptor. Now using decorator for builders. [7405](https://github.com/helidon-io/helidon/pull/7405)
- Builders: Class model and builder generation reworked [7256](https://github.com/helidon-io/helidon/pull/7256)
- Builders: Allowed values are now checked when validating a builder. [7400](https://github.com/helidon-io/helidon/pull/7400)
- Tests: TCK Tracking: Jakarta EE 10 Core Profile #6799 [6885](https://github.com/helidon-io/helidon/pull/6885)
- Tests: Make OciMetricsDataTest.beforeEach public [7333](https://github.com/helidon-io/helidon/pull/7333)
- Tests: Fix tests disabled during WebClient redesign #7286 [7299](https://github.com/helidon-io/helidon/pull/7299)
- Tests: Fix intermittently failing test. [7379](https://github.com/helidon-io/helidon/pull/7379)
- Test: Helidon Arquillian module should only depend on MP core [7440](https://github.com/helidon-io/helidon/pull/7440)
- Examples: Enable disabled pokemon jpa/hibernate example test [7436](https://github.com/helidon-io/helidon/pull/7436)
- Examples: Archetype: remove unused file [7253](https://github.com/helidon-io/helidon/pull/7253)
- Examples: Archetype: Feature parity with 3.x + renaming from `nima` to `se` [7409](https://github.com/helidon-io/helidon/pull/7409)
- Examples: Archetype : generate module-info file [7232](https://github.com/helidon-io/helidon/pull/7232)
- Examples: Add app.yaml to quickstart [7217](https://github.com/helidon-io/helidon/pull/7217)
- Docs: javadocs: update external cross reference links and offline package-lists [7401](https://github.com/helidon-io/helidon/pull/7401)
- Docs: Update prereqs in Helidon Injection README [7326](https://github.com/helidon-io/helidon/pull/7326)
- Docs: Update development guidelines to include naming rules for builder types. [7148](https://github.com/helidon-io/helidon/pull/7148)
- Docs: PR replaces previous Nima removal PR [7347](https://github.com/helidon-io/helidon/pull/7347)
- Docs: Fix openapi links [7431](https://github.com/helidon-io/helidon/pull/7431)
- Docs: Add white paper to README.MD [7378](https://github.com/helidon-io/helidon/pull/7378)
- Dependencies: upgrade microprofile-openapi-api to 3.1.1 and add direct dependency [7453](https://github.com/helidon-io/helidon/pull/7453)
- Dependencies: Upgrade to OCI SDK 3.12.1 (#7163) [7211](https://github.com/helidon-io/helidon/pull/7211)
- Dependencies: Upgrade okio and oci-sdk [7262](https://github.com/helidon-io/helidon/pull/7262)
- Dependencies: Upgrade microprofile-health to 4.0.1 and microprofile-lra-api to 2.0 [7454](https://github.com/helidon-io/helidon/pull/7454)
- Dependencies: Upgrade microprofile config to 3.0.3 [7434](https://github.com/helidon-io/helidon/pull/7434)
- Dependencies: Upgrade grpc-java to 1.57.1 and remove repackaging of io.grpc [7304](https://github.com/helidon-io/helidon/pull/7304)
- Dependencies: Upgrade eclipselink to 4.0.2 [7435](https://github.com/helidon-io/helidon/pull/7435)
- Dependencies: Upgrade Jersey to 3.1.3 [7258](https://github.com/helidon-io/helidon/pull/7258)
- Dependencies: JMS bumpup 3.0 -> 3.1 [7380](https://github.com/helidon-io/helidon/pull/7380)
- Dependencies: Force upgrade of bytebuddy to 1.14.6 to support Java 21. [7438](https://github.com/helidon-io/helidon/pull/7438)
- Build: remove license headers in archetype generated files [7236](https://github.com/helidon-io/helidon/pull/7236)
- Build: Use Helidon copyright module for generated code [7192](https://github.com/helidon-io/helidon/pull/7192)
- Build: Java 21 [7222](https://github.com/helidon-io/helidon/pull/7222)
- Build: Integrate build tools 4.0.0-M1 [7330](https://github.com/helidon-io/helidon/pull/7330)
- Build: Address maven 3.9.2 plugin issues [7214](https://github.com/helidon-io/helidon/pull/7214)
- Build: Add -proc:full to javac to explicitly enable annotation processing [7452](https://github.com/helidon-io/helidon/pull/7452)


## [4.0.0-M1]

This is the first Milestone build of Helidon 4.0.0 and is intended as a preview release only. Do not use this release in production. It is suitable only for experimentation. APIs are subject to change. Documentation is incomplete. And some functionality is experimental and not fully tested.

The big news in Helidon 4.0.0 is the introduction of Helidon Nima -- a [ground up webserver implementation based on JDK Project Loom virtual threads](https://medium.com/helidon/helidon-n%C3%ADma-helidon-on-virtual-threads-130bb2ea2088). 

Java 20 is required to use Heldon 4.0.0-M1.

Any easy way to get started with Helidon 4.0.0-M1 is using the [helidon CLI](https://github.com/helidon-io/helidon#helidon-cli)

```
helidon init --version 4.0.0-M1
```

### Notable Changes

- Removed the Helidon Reactive WebServer and WebClient that were based on Netty as we fully commit to new implementations based on virtual threads that have a blocking style API (Project Níma).
- Converted other modules with reactive APIs to blocking style APIs. The `io.helidon.common.reactive` APIs will stay as general purpose reactive utilities and operators
- Introduced Helidon Injection, a deterministic, source-code-first, compile time injection framework
- Upgraded MicroProfile support to MicroProfile 6 and Jakarta 10 Core Profile running on the Níma WebServer
- Started adoption of Helidon Builders, a builder code generation framework

The above is work-in-progress. There are still missing features, and APIs are undergoing change. For example
the Grpc implementation is limited and MicroProfile Grpc support is temporarily absent.


### CHANGES

- Config: Config with injection [7080](https://github.com/helidon-io/helidon/pull/7080)
- Config: Generate config metadata fix. [7145](https://github.com/helidon-io/helidon/pull/7145)
- GraphQL: Update GraphQLServiceTest to use @ServerTest and Http1Client [6795](https://github.com/helidon-io/helidon/pull/6795)
- Grpc: Support for grpc proto packages. [7158](https://github.com/helidon-io/helidon/pull/7158)
- Inject: All Pico services should default to a lesser than DEFAULT_WEIGHT [6590](https://github.com/helidon-io/helidon/pull/6590)
- Inject: Allow empty list injection [7160](https://github.com/helidon-io/helidon/pull/7160)
- Inject: Annotation for Named that accepts a class [6779](https://github.com/helidon-io/helidon/pull/6779)
- Inject: Attempt to do type regeneration turned into an error condition instead of being logged [7155](https://github.com/helidon-io/helidon/pull/7155)
- Inject: Constructors are now intercepted with appropriate interceptors only. [6648](https://github.com/helidon-io/helidon/pull/6648)
- Inject: Custom Annotation Processor Refinements [6883](https://github.com/helidon-io/helidon/pull/6883)
- Inject: Fix pico lookup method returning <T> from generic criteria [6582](https://github.com/helidon-io/helidon/pull/6582)
- Inject: Fixes incremental compilation for Pico services and running unit tests from IDE [6863](https://github.com/helidon-io/helidon/pull/6863)
- Inject: Inheritance in DefaulQualifierAndValue [6639](https://github.com/helidon-io/helidon/pull/6639)
- Inject: Interceptor Redo [6658](https://github.com/helidon-io/helidon/pull/6658)
- Inject: Issue 6634 fix - interceptor args [6640](https://github.com/helidon-io/helidon/pull/6640)
- Inject: Pico ConfiguredBy services with abstract base [6589](https://github.com/helidon-io/helidon/pull/6589)
- Inject: Pico anno processor rewrite [6705](https://github.com/helidon-io/helidon/pull/6705)
- Inject: Pico interceptor arguments are now correctly handled. [6642](https://github.com/helidon-io/helidon/pull/6642)
- Inject: Preparation for Pico Extensibility Enhancements [6936](https://github.com/helidon-io/helidon/pull/6936)
- Inject: Rename Pico -> Inject / Injection [7174](https://github.com/helidon-io/helidon/pull/7174) [6682](https://github.com/helidon-io/helidon/pull/6682)
- Inject: TypeInfo and TypedElementName API name tuning [6841](https://github.com/helidon-io/helidon/pull/6841)
- Inject: module-info parsing [7156](https://github.com/helidon-io/helidon/pull/7156)
- LRA: Fix LRA Logging [6734](https://github.com/helidon-io/helidon/pull/6734)
- LRA: LRA coordinator docker fix [6727](https://github.com/helidon-io/helidon/pull/6727)
- LRA: expunge reactive webclient [7112](https://github.com/helidon-io/helidon/pull/7112)
- MP Config: convertToHelidon exception fix [6834](https://github.com/helidon-io/helidon/pull/6834)
- MP Metrics: MP Metrics 5.0 support for 4.x [7139](https://github.com/helidon-io/helidon/pull/7139)
- MP RestClient: Helidon connector configuration and redirects [7169](https://github.com/helidon-io/helidon/pull/7169)
- MP RestClient: Initial implementation of Helidon connector for Jakarta REST client [7039](https://github.com/helidon-io/helidon/pull/7039)
- MP Server: Support for injection of ServerRequest and ServerResponse also via CDI [6784](https://github.com/helidon-io/helidon/pull/6784)
- MP Server: Helidon main class [7136](https://github.com/helidon-io/helidon/pull/7136)
- MP Telemetry: MicroProfile Telemetry Support [6493](https://github.com/helidon-io/helidon/pull/6493)
- MP Telemetry: cleanup dependencies [6815](https://github.com/helidon-io/helidon/pull/6815)
- Media: Fix TODO to handle close call on entity [6501](https://github.com/helidon-io/helidon/pull/6501)
- Media: Move SnakeYAML log suppression to slightly earlier in the code path [6661](https://github.com/helidon-io/helidon/pull/6661)
- Messaging: WLS JMS connector doesn't support named factory bean [6923](https://github.com/helidon-io/helidon/pull/6923)
- Metrics: Convert PrometheusSupport from a reactive WebServer Service to a HelidonFeatureSupport [6837](https://github.com/helidon-io/helidon/pull/6837)
- Metrics: Fix path handling for metrics observe provider [7178](https://github.com/helidon-io/helidon/pull/7178)
- Metrics: MicroMeter contains Nima and SE integration [7090](https://github.com/helidon-io/helidon/pull/7090)
- Neo4j: Alternative implementation of Neo4jHealthCheck based on io.helidon.heath.HealthCheck [6850](https://github.com/helidon-io/helidon/pull/6850)
- Neo4j: Nima support [6909](https://github.com/helidon-io/helidon/pull/6909)
- OCI: Pico extensibility support for the OCI SDK [6982](https://github.com/helidon-io/helidon/pull/6982)
- OpenAPI 3.1 support for 4.x [6954](https://github.com/helidon-io/helidon/pull/6954)
- OpenAPI: OpenApiFeature instead of SeOpenApiFeature [7103](https://github.com/helidon-io/helidon/pull/7103)
- Reactive removal: Module helidon-reactive-webclient-jaxrs is no longer needed [6816](https://github.com/helidon-io/helidon/pull/6816)
- Reactive removal: Remove grpc and MP grpc based on Netty grpc from Helidon [7069](https://github.com/helidon-io/helidon/pull/7069)
- Reactive removal: common/rest and vault [7033](https://github.com/helidon-io/helidon/pull/7033)
- Reactive removal: Remove reactive module and netty and any additional cleanup [7165](https://github.com/helidon-io/helidon/issues/7165)
- Security: rework to synchronous [6230](https://github.com/helidon-io/helidon/pull/6230)
- Telemetry: Remove Microprofile dependencies from SE Telemetry [6998](https://github.com/helidon-io/helidon/pull/6998)
- Tracing: Add Baggage to Helidon Span [6581](https://github.com/helidon-io/helidon/pull/6581)
- Tracing: Support for different propagators for Jaeger OpenTelemetry integration. [6586](https://github.com/helidon-io/helidon/pull/6586)
- WebClient: Add header and config builder method to  webclient builder [7056](https://github.com/helidon-io/helidon/pull/7056)
- WebClient: Add relativeUris configuration to determine if relative or absolute URI will be used in the request [6952](https://github.com/helidon-io/helidon/pull/6952)
- WebClient: Add static factory methods to Http1Client [7119](https://github.com/helidon-io/helidon/pull/7119)
- WebClient: Additional methods for Http1ClientRequest  [6983](https://github.com/helidon-io/helidon/pull/6983)
- WebClient: Keep alive is now configurable per request [7122](https://github.com/helidon-io/helidon/pull/7122)
- WebClient: Shortcuts for media support [6951](https://github.com/helidon-io/helidon/pull/6951)
- WebClient: Skip uri encoding feature [6910](https://github.com/helidon-io/helidon/pull/6910)
- WebClient: Support for lastEndpointUri() in Webclient responses [7113](https://github.com/helidon-io/helidon/pull/7113)
- WebClient: Use current context instead of creating new one in ClientRequest [7014](https://github.com/helidon-io/helidon/pull/7014)
- WebClient: Validate http request and response headers when using the webclient [6515](https://github.com/helidon-io/helidon/pull/6515)
- WebClient: WebClient Proxy Support [6441](https://github.com/helidon-io/helidon/pull/6441)
- WebClient: configuration for timeouts and keepAlive [6971](https://github.com/helidon-io/helidon/pull/6971)
- WebClient: read timeout per request [7135](https://github.com/helidon-io/helidon/pull/7135)
- WebClient: redirect support [6929](https://github.com/helidon-io/helidon/pull/6929)
- WebClient: security propagation module [7109](https://github.com/helidon-io/helidon/pull/7109)
- WebClient: services for Níma client (HTTP/1 only for now). [6752](https://github.com/helidon-io/helidon/pull/6752)
- WebClient: should have a mode that is resilient to bad media/content types [6999](https://github.com/helidon-io/helidon/pull/6999)
- WebClient: support for properties [7028](https://github.com/helidon-io/helidon/pull/7028)
- WebServer: Avoid reflecting back user data in exception messages [6990](https://github.com/helidon-io/helidon/pull/6990)
- WebServer: Convenient method status(int) in ServerResponse.  [6833](https://github.com/helidon-io/helidon/pull/6833)
- WebServer: HTTP/2 header continuation [6907](https://github.com/helidon-io/helidon/pull/6907)
- WebServer: Rename `ServerConfig` to `WebServerConfig` [7108](https://github.com/helidon-io/helidon/pull/7108)
- WebServer: Set running flag to false in shutdownhook [6428](https://github.com/helidon-io/helidon/pull/6428)
- WebServer: TLS reloading fixed [7140](https://github.com/helidon-io/helidon/pull/7140)
- WebServer: Writing to closed socket with a silent error [6887](https://github.com/helidon-io/helidon/pull/6887)
- Builders: updates [6710](https://github.com/helidon-io/helidon/pull/6710)
- Builders: builder `toString` method update [7142](https://github.com/helidon-io/helidon/pull/7142)
- Builders: support lowercase for modifiers names [6844](https://github.com/helidon-io/helidon/pull/6844)
- Builders: ConfigBean not resolving config correctly [6652](https://github.com/helidon-io/helidon/pull/6652)
- Builders: Default prefixed builder types renamed to be suffixed [6796](https://github.com/helidon-io/helidon/pull/6796)
- Builders: Document assumptions about types of current processing round [7072](https://github.com/helidon-io/helidon/pull/7072)
- Builders: Fix error messages in validation task of builder processor. [7070](https://github.com/helidon-io/helidon/pull/7070)
- Builders: Follow up changes for builders PR [7074](https://github.com/helidon-io/helidon/pull/7074)
- Builders: GeneratedConfigBean should be easily available from Config-driven-services  [6680](https://github.com/helidon-io/helidon/pull/6680)
- Builders: New config builders [7008](https://github.com/helidon-io/helidon/pull/7008)
- Builders: Optional Builder methods should default to package private [6593](https://github.com/helidon-io/helidon/pull/6593)
- Builders: Pico cfg driven with additional ctor injection points fix [6612](https://github.com/helidon-io/helidon/pull/6612)
- Builders: TypeInfo and Builder Refinements [6729](https://github.com/helidon-io/helidon/pull/6729)
- Build: Change provided and optional to just optional - iteration 1 (#6495) [6503](https://github.com/helidon-io/helidon/pull/6503)
- Build: Change provided and optional to just optional - iteration 2 (#6495) [6650](https://github.com/helidon-io/helidon/pull/6650)
- Build: Fixed parallel build. [7111](https://github.com/helidon-io/helidon/pull/7111)
- Build: Switch metrics API jar scope to compile from provided [6677](https://github.com/helidon-io/helidon/pull/6677)
- Dependencies: Kafka bump up 2.8.1 > 3.4.0 [6708](https://github.com/helidon-io/helidon/pull/6708)
- Dependencies: Update grpc-java to version 1.54.1 [6693](https://github.com/helidon-io/helidon/pull/6693)
- Dependencies: Upgrade Jakarta Annotations to 2.1.1 [6595](https://github.com/helidon-io/helidon/pull/6595)
- Dependencies: Upgrade Jakarta EL to 5.0.1 [6603](https://github.com/helidon-io/helidon/pull/6603)
- Dependencies: Upgrade Jakarta jsonb to 3.0.0 and jsonp to 2.1.1 [6602](https://github.com/helidon-io/helidon/pull/6602)
- Dependencies: Upgrade graphql-java to 18.x [6965](https://github.com/helidon-io/helidon/pull/6965)
- Dependencies: Upgrade jersey to 3.1.2 [7147](https://github.com/helidon-io/helidon/pull/7147)
- Dependencies: Upgrade to WebSocket 2.1 API [6617](https://github.com/helidon-io/helidon/pull/6617)
- Dependencies: Upgrades JPA to 3.1 [6684](https://github.com/helidon-io/helidon/pull/6684)
- Dependencies: dependency upgrades: grpc, guava, jackson, netty [7162](https://github.com/helidon-io/helidon/pull/7162)
- Docs: MP Telemetry Documentation [6772](https://github.com/helidon-io/helidon/pull/6772)
- Docs: Some minor tweaks to the REST documentation [6686](https://github.com/helidon-io/helidon/pull/6686)
- Docs: Update documentation of composite provider flag. [6597](https://github.com/helidon-io/helidon/pull/6597)
- Docs: improve pico integration docs for oci sdk [7040](https://github.com/helidon-io/helidon/pull/7040)
- Docs: fix links for openapi in 4x [6688](https://github.com/helidon-io/helidon/pull/6688)
- Docs: New document describing the client and server WebSocket APIs in Nima [6578](https://github.com/helidon-io/helidon/pull/6578)
- Examples: Add metrics to quickstarts [7114](https://github.com/helidon-io/helidon/pull/7114)
- Examples: Creates a clean set of Pico examples [6800](https://github.com/helidon-io/helidon/pull/6800)
- Examples: Create file validations [6608](https://github.com/helidon-io/helidon/pull/6608)
- Examples: Fix Helidon Archetype generates broken projects [6722](https://github.com/helidon-io/helidon/pull/6722)
- Examples: Fix archetype build [7177](https://github.com/helidon-io/helidon/pull/7177)
- Examples: Fix params of @ExampleObject annotations in examples (#6791) [6792](https://github.com/helidon-io/helidon/pull/6792)
- Examples: Fix post merge compile error in examples.micrometer.se.MainTest [7115](https://github.com/helidon-io/helidon/pull/7115)
- Examples: MP Telemetry examples [6813](https://github.com/helidon-io/helidon/pull/6813)
- Examples: Nima custom archetype [6327](https://github.com/helidon-io/helidon/pull/6327)
- Examples: OCI examples remove reactive API [6969](https://github.com/helidon-io/helidon/pull/6969)
- Examples: Pico example pre req changes [6801](https://github.com/helidon-io/helidon/pull/6801)
- Examples: Port of static content example to Nima webserver [6778](https://github.com/helidon-io/helidon/pull/6778)
- Examples: Porting of example to Nima and removal of reactive dependencies [6839](https://github.com/helidon-io/helidon/pull/6839)
- Examples: Refactor examples/nima/media into examples/media/multipart [6812](https://github.com/helidon-io/helidon/pull/6812)
- Examples: Relocate Pico Examples [6783](https://github.com/helidon-io/helidon/pull/6783)
- Examples: Removed examples/webserver/jersey [6877](https://github.com/helidon-io/helidon/pull/6877)
- Examples: SE/Reactive archetype removal [6671](https://github.com/helidon-io/helidon/pull/6671)
- Examples: Temporarily remove examples generated by OpenAPITools  [6667](https://github.com/helidon-io/helidon/pull/6667)
- Examples: Update examples/graphql/basics to use Nima [6854](https://github.com/helidon-io/helidon/pull/6854)
- Examples: Update examples/logging to use Nima [6865](https://github.com/helidon-io/helidon/pull/6865) [6862](https://github.com/helidon-io/helidon/pull/6862) [6861](https://github.com/helidon-io/helidon/pull/6861)
- Examples: Update examples/logging/logback-aot to use Nima [6866](https://github.com/helidon-io/helidon/pull/6866)
- Examples: Updates to (standalone) Quickstart SE to use Nima and @ServerTest [6770](https://github.com/helidon-io/helidon/pull/6770)
- Examples: Updates to Quickstart SE to use Nima and @ServerTest [6766](https://github.com/helidon-io/helidon/pull/6766)
- Examples: archetypes generating poorly formatted code [6622](https://github.com/helidon-io/helidon/pull/6622)
- Test: Add @target(ElementType.METHOD) for annotation @mptest [6489](https://github.com/helidon-io/helidon/pull/6489)
- Test: Use Hamcrest assertions instead of JUnit in tests/integration/jms (#1749) [6643](https://github.com/helidon-io/helidon/pull/6643)
- Test: 7097 flaky HTTP/2 bookstore test [7137](https://github.com/helidon-io/helidon/pull/7137)
- Test: Add enum related config bean tests [6592](https://github.com/helidon-io/helidon/pull/6592)
- Test: Convenient flushing on response commit [6673](https://github.com/helidon-io/helidon/pull/6673)
- Test: Disable intermittently-failing async metrics MP test until we understand the failure [6980](https://github.com/helidon-io/helidon/pull/6980)
- Test: Port of tests/functional/config-profiles over to Nima [6826](https://github.com/helidon-io/helidon/pull/6826)
- Test: Re-enables ServerTest.java in nima/openapi [6585](https://github.com/helidon-io/helidon/pull/6585)
- Test: Reenables JerseyPropertiesTest.java in microprofile/server [6594](https://github.com/helidon-io/helidon/pull/6594)
- Test: Removed old bookstore-se app and renamed bookstore-nima to bookstore-se [6790](https://github.com/helidon-io/helidon/pull/6790)
- Test: Removed tests/integration/native-image/se-1 [6882](https://github.com/helidon-io/helidon/pull/6882)
- Test: Update MessagingHealthTest to use Nima WebClient instead of Reactive WebClient [6814](https://github.com/helidon-io/helidon/pull/6814)


## [4.0.0-ALPHA6]

This is the sixth Alpha build of Helidon 4.0.0 and is intended as a preview release only. Do not use this release in production. It is suitable only for experimentation. APIs are subject to change. Documentation is incomplete. And some functionality is experimental and not fully tested.

The big news in Helidon 4.0.0 is the introduction of Helidon Nima -- a [ground up webserver implementation based on JDK Project Loom virtual threads](https://medium.com/helidon/helidon-n%C3%ADma-helidon-on-virtual-threads-130bb2ea2088). Helidon 4.0.0 is a major release that includes significant new features and fixes. As a major release it also includes backward incompatible API changes.

Java 20 or newer is required to use Heldon 4.0.0-ALPHA6.

### CHANGES

- Common: Use helidon-common-config where possible/applicable [6448](https://github.com/helidon-io/helidon/pull/6448)
- Config: Escape the key when copying a config node [6296](https://github.com/helidon-io/helidon/pull/6296)
- Logging: Logging properties file clean up [6367](https://github.com/helidon-io/helidon/pull/6367)
- Logging: Remove FileHandler from logging.properties [6364](https://github.com/helidon-io/helidon/pull/6364)
- Messaging: 6303 JMS JNDI destination support [6305](https://github.com/helidon-io/helidon/pull/6305)
- Pico: Builder define default methods [6294](https://github.com/helidon-io/helidon/pull/6294)
- Pico: Pico and Builder Exception conventions [6525](https://github.com/helidon-io/helidon/pull/6525)
- Pico: no arg constructor support on pico interceptors [6552](https://github.com/helidon-io/helidon/pull/6552)
- Pico: pico runtime services [5750](https://github.com/helidon-io/helidon/pull/5750)
- Pico: renaming pico module names and api package names [6573](https://github.com/helidon-io/helidon/pull/6573)
- WebClient: Complete shortcut methods for all HTTP methods for the WebClient [6358](https://github.com/helidon-io/helidon/pull/6358)
- WebClient: Forward port of DNS resolver for Webclient [6551](https://github.com/helidon-io/helidon/pull/6551)
- WebClient: HTTP/2 Client with flow-control [6399](https://github.com/helidon-io/helidon/pull/6399)
- WebClient: Improve ClientRequestImpl [6208](https://github.com/helidon-io/helidon/pull/6208)
- WebServer: Add requested URI discovery support [6030](https://github.com/helidon-io/helidon/pull/6030)
- WebServer: Added shortcut methods for registering `MediaSupport` [6564](https://github.com/helidon-io/helidon/pull/6564)
- WebServer: Capture and propagate the CCL in ThreadPerTaskExecutor  [6322](https://github.com/helidon-io/helidon/pull/6322)
- WebServer: Complete Webserver HTTP routing shortcut methods [6404](https://github.com/helidon-io/helidon/pull/6404)
- WebServer: Do not split headers and payload into two different buffers [6491](https://github.com/helidon-io/helidon/pull/6491)
- WebServer: Error handling removed from the filter chain [6415](https://github.com/helidon-io/helidon/pull/6415)
- WebServer: Fix artifact ID, typo in name [6494](https://github.com/helidon-io/helidon/pull/6494)
- WebServer: Handle zero or more spaces after commas when parsing Accept-Encoding [6380](https://github.com/helidon-io/helidon/pull/6380)
- WebServer: Issue 5383: Added Content-Encoding header check when content encoding is disabled. [6267](https://github.com/helidon-io/helidon/pull/6267)
- WebServer: Issue 6278: Programmatically control media providers with Nima WebServer [6412](https://github.com/helidon-io/helidon/pull/6412)
- WebServer: Jackson media support for Níma [6432](https://github.com/helidon-io/helidon/pull/6432)
- WebServer: Make size of header buffer independent of payload size [6475](https://github.com/helidon-io/helidon/pull/6475)
- WebServer: Nima media support [6507](https://github.com/helidon-io/helidon/pull/6507)
- WebServer: SSE API and implementation in Nima [6096](https://github.com/helidon-io/helidon/pull/6096)
- WebServer: Wrap underlying output stream with a buffered one whose buffer size is configurable [6509](https://github.com/helidon-io/helidon/pull/6509)
- WebSocket: Renamed receive() method to onMessage() in WsListener [6571](https://github.com/helidon-io/helidon/pull/6571)
- Build: Upgrade Java to 20 GA [6474](https://github.com/helidon-io/helidon/pull/6474)
- Dependencies: Adopt SnakeYAML 2.0; add integration tests for reactive and Nima [6535](https://github.com/helidon-io/helidon/pull/6535)
- Dependencies: JWT-Auth upgrade to 2.1 version [6268](https://github.com/helidon-io/helidon/pull/6268)
- Dependencies: Upgrade graphql-java to 17.5 [6540](https://github.com/helidon-io/helidon/pull/6540)
- Docs: Add new dirs and docs for Nima 4 [6398](https://github.com/helidon-io/helidon/pull/6398)
- Docs: Created Nima dir for docs [6306](https://github.com/helidon-io/helidon/pull/6306)
- Docs: New documenation for FT in Nima [6565](https://github.com/helidon-io/helidon/pull/6565)
- Docs: New document that describes Nima's SSE APIs [6332](https://github.com/helidon-io/helidon/pull/6332)
- Docs: Remove claim that metrics are propagated from server to client [6361](https://github.com/helidon-io/helidon/pull/6361)
- Examples: Add OCI MP Archetype (4.x) [6147](https://github.com/helidon-io/helidon/pull/6147)
- Examples: Update mustache format in archetype files [6286](https://github.com/helidon-io/helidon/pull/6286)
- Tests: Fix RC in JMS error test [6375](https://github.com/helidon-io/helidon/pull/6375)
- Tests: JMS intermittent test fix [6392](https://github.com/helidon-io/helidon/pull/6392)
- Tests: Re-enable tests [6359](https://github.com/helidon-io/helidon/pull/6359) [6355](https://github.com/helidon-io/helidon/pull/6355) [6356](https://github.com/helidon-io/helidon/pull/6356) [6357](https://github.com/helidon-io/helidon/pull/6357)
- Tests: TestDisabledMetrics.java in microprofile/metrics [6436](https://github.com/helidon-io/helidon/pull/6436)
- Tests: TestExtendedKPIMetrics.java from microprofile/metrics as it i… [6437](https://github.com/helidon-io/helidon/pull/6437)
- Tests: Update bookstore test for Nima to add jsonb and jackson media [6577](https://github.com/helidon-io/helidon/pull/6577)
- Tests: Use Hamcrest assertions instead of JUnit in examples/todo-app (#1749) [6293](https://github.com/helidon-io/helidon/pull/6293) and others
- Tests: nima bookstore test [6349](https://github.com/helidon-io/helidon/pull/6349)

## [4.0.0-ALPHA5]

This is the fifth Alpha build of Helidon 4.0.0 and is intended as a preview release only. Do not use this release in production. It is suitable only for experimentation. APIs are subject to change. Documentation is incomplete. And some functionality is experimental and not fully tested.

The big news in Helidon 4.0.0 is the introduction of Helidon Nima -- a [ground up webserver implementation based on JDK Project Loom virtual threads](https://medium.com/helidon/helidon-n%C3%ADma-helidon-on-virtual-threads-130bb2ea2088). 

Helidon 4.0.0 is a major release that includes significant new features and fixes. As a major release it also includes some backward incompatible API changes.

Java 19 or newer is required to use Heldon 4.0.0-ALPHA5.

### CHANGES

- Config: Configuration fixes [6145](https://github.com/helidon-io/helidon/pull/6145)
- Config: Describe disabling config token replacement [6170](https://github.com/helidon-io/helidon/pull/6170)
- FaultTolerance: Reactive FT Module Info fix [6238](https://github.com/helidon-io/helidon/pull/6238)
- HTTP2: Issue 5425:  Added configurable validate-path and max-concurrent-streams to HTTP 2. [5981](https://github.com/helidon-io/helidon/pull/5981)
- Media: Reactive Media Common deprecated cleanup [6098](https://github.com/helidon-io/helidon/pull/6098)
- Messaging: AQ connector @ConnectorAttribute [6038](https://github.com/helidon-io/helidon/pull/6038)
- OCI: Register OciMetricsSupport service only when enable flag is set to true [6053](https://github.com/helidon-io/helidon/pull/6053)
- Security: Nima and Reactive implementation of OIDC provider separated [6055](https://github.com/helidon-io/helidon/pull/6055)
- Security: OIDC logout functionality fixed [6131](https://github.com/helidon-io/helidon/pull/6131)
- Security: Reloadable server TLS KeyStore [5964](https://github.com/helidon-io/helidon/pull/5964)
- Tracing: Fix order of initialization of tracing and security. (#5987) [6034](https://github.com/helidon-io/helidon/pull/6034)
- Tracing: Fix parent handling in OpenTelemetry [6092](https://github.com/helidon-io/helidon/pull/6092)
- WebClient: Need to use a ConcurrentHashMap in DefaultDnsResolver [6207](https://github.com/helidon-io/helidon/pull/6207)
- WebServer: 100 continue request reset fix [6251](https://github.com/helidon-io/helidon/pull/6251)
- WebServer: 100 continue triggered by content request [5965](https://github.com/helidon-io/helidon/pull/5965)
- WebServer: ContentEncodingContext Builder and passing ContentEncodingContext instance from WebServer to Http1Connection. [5921](https://github.com/helidon-io/helidon/pull/5921)
- WebServer: Port to Nima of enhancement to allow WebSocket applications on different ports [6004](https://github.com/helidon-io/helidon/pull/6004)
- WebServer: Proposal to implement a more efficient webserver shutdown strategy [5876](https://github.com/helidon-io/helidon/pull/5876)
- WebServer: Refactor Níma connection context [6109](https://github.com/helidon-io/helidon/pull/6109)
- WebServer: Static content update [6195](https://github.com/helidon-io/helidon/pull/6195)
- WebServer: Switch default back-pressure strategy to AUTO_FLUSH from LINEAR. [5983](https://github.com/helidon-io/helidon/pull/5983)
- WebServer: Update BodyPart to return Optional instead of a nullable String [6101](https://github.com/helidon-io/helidon/pull/6101)
- Webserver: Support for interruption of HTTP/2 connections for efficient shutdowns [6041](https://github.com/helidon-io/helidon/pull/6041)
- Build: Configure helidon-mave-plugin jlink-image to use --enable-preview [6048](https://github.com/helidon-io/helidon/pull/6048)
- Build: Correct arrangement of fields, methods and inner types. [6114](https://github.com/helidon-io/helidon/pull/6114)
- Build: Fix duplicate maven-failsafe-plugin declaration in dbclient integration test [6241](https://github.com/helidon-io/helidon/pull/6241)
- Build: Idea code style [6111](https://github.com/helidon-io/helidon/pull/6111)
- Build: Remove user specific package from the code style. [6144](https://github.com/helidon-io/helidon/pull/6144)
- Build: Use https in pom.xml schemaLocation - iteration 1 (#5657) [6043](https://github.com/helidon-io/helidon/pull/6043) and others
- Dependencies: Cleanup Helidon BOM by removing artifacts that are not deployed [6047](https://github.com/helidon-io/helidon/pull/6047)
- Dependencies: Upgrade Jersey 3.1.1 [6171](https://github.com/helidon-io/helidon/pull/6171)
- Dependencies: Upgrade Weld to 5.x #5815 [5830](https://github.com/helidon-io/helidon/pull/5830)
- Dependencies: jakarta.activation cleanup [6138](https://github.com/helidon-io/helidon/pull/6138)
- Docs: Restore navbar glyphs [6179](https://github.com/helidon-io/helidon/pull/6179)
- Examples: Add application parent pom for Nima applications. Use in nima examples. [6232](https://github.com/helidon-io/helidon/pull/6232)
- Examples: Nima Quickstart Archetype [6229](https://github.com/helidon-io/helidon/pull/6229)
- Tests: Use Hamcrest assertions instead of JUnit [6160](https://github.com/helidon-io/helidon/pull/6160) and others
- Tests: LRA TCK failing randomly #6106 [6107](https://github.com/helidon-io/helidon/pull/6107)
- Tests: intermittent issue on OciMetricsSupportTest [6151](https://github.com/helidon-io/helidon/pull/6151)


## [4.0.0-ALPHA4]

This is the fourth Alpha build of Helidon 4.0.0 and is intended as a preview release only. Do not use this release in production. It is suitable only for experimentation. APIs are subject to change. Documentation is incomplete. And some functionality is experimental and not fully tested.

The big news in Helidon 4.0.0 is the introduction of Helidon Nima -- a [ground up webserver implementation based on JDK Project Loom virtual threads](https://medium.com/helidon/helidon-n%C3%ADma-helidon-on-virtual-threads-130bb2ea2088). 

Helidon 4.0.0 is a major release that includes significant new features and fixes. As a major release it also includes some backward incompatible API changes.

Java 19 or newer is required to use Heldon 4.0.0-ALPHA4.

### MicroProfile Support

4.0.0-ALPHA4 now supports MicroProfile 5 running on Nima WebServer. Please give it a try! If you are upgrading an existing Helidon 3.x MicroProfile application and run into an error concerning `io.common.HelidonConsoleHandler` then change `logging.properties` to use `io.helidon.logging.jul.HelidonConsoleHandler` instead.

### CHANGES

- Logging: Change JUL to System.Logger in most modules  [5936](https://github.com/helidon-io/helidon/pull/5936)
- Messaging: WLS JMS Object-Based Security [5852](https://github.com/helidon-io/helidon/pull/5852)
- MicroProfile: Deprecate MicroProfile Tracing [5909](https://github.com/helidon-io/helidon/pull/5909)
- OCI: Replace OCI Java SDK shaded jar with v3 for OCI integration [5908](https://github.com/helidon-io/helidon/pull/5908)
- OCI: helidon metrics to oci integration [5945](https://github.com/helidon-io/helidon/pull/5945)
- Pico:  Builder updates, fixes and enhancements [5977](https://github.com/helidon-io/helidon/pull/5977)
- Security: Default tenant is not included for propagation [5900](https://github.com/helidon-io/helidon/pull/5900)
- Security: Oidc tenant name now properly escaped [5873](https://github.com/helidon-io/helidon/pull/5873)
- Tests: Dbclient Integration Tests Fixed [4860](https://github.com/helidon-io/helidon/pull/4860)
- WebServer: implement a more efficient webserver shutdown strategy [5876](https://github.com/helidon-io/helidon/pull/5876/)
- WebServer: Shutdown hook alignment Níma and MP. [5913](https://github.com/helidon-io/helidon/pull/5913)
- WebSocket: UriQuery should not support null parameters. [5950](https://github.com/helidon-io/helidon/pull/5950)
- WebSocket: client and testing update [5831](https://github.com/helidon-io/helidon/pull/5831)
- Dependencies: Upgrade OCI SDK to 3.2.1 [5956](https://github.com/helidon-io/helidon/pull/5956)
- Docs: Documentation updates to correct wrong instructions for HOCON config parsing [5975](https://github.com/helidon-io/helidon/pull/5975)
- Examples: examples missing helidon-config-yaml dependency [5919](https://github.com/helidon-io/helidon/pull/5919)
- HTTP/2: Configurable protocols [5883](https://github.com/helidon-io/helidon/pull/5883)

## [4.0.0-ALPHA3]

This is the third Alpha build of Helidon 4.0.0 and is intended as a preview release only. Do not use this release in production. It is suitable only for experimentation. APIs are subject to change. Documentation is incomplete. And some functionality is experimental and not fully tested.

The big news in Helidon 4.0.0 is the introduction of Helidon Nima -- a [ground up webserver implementation based on JDK Project Loom virtual threads](https://medium.com/helidon/helidon-n%C3%ADma-helidon-on-virtual-threads-130bb2ea2088). 

Helidon 4.0.0 is a major release that includes significant new features and fixes. As a major release it also includes some backward incompatible API changes.

Java 19 or newer is required to use Heldon 4.0.0-ALPHA3.

### MicroProfile Support

4.0.0-ALPHA3 now supports MicroProfile 5 running on Nima WebServer. Please give it a try! If you are upgrading an existing Helidon 3.x MicroProfile application and run into an error concerning `io.common.HelidonConsoleHandler` then change `logging.properties` to use `io.helidon.logging.jul.HelidonConsoleHandler` instead.


### CHANGES

- CORS: Fix CORS annotation handling error in certain cases [5105](https://github.com/helidon-io/helidon/pull/5105)
- Common: Add info to CharBuf exceptions  [5376](https://github.com/helidon-io/helidon/pull/5376)
- Common: Features formatting [5765](https://github.com/helidon-io/helidon/pull/5765)
- Common: Fix inconsistent status name. [5641](https://github.com/helidon-io/helidon/pull/5641)
- Common: Name all threads. [5397](https://github.com/helidon-io/helidon/pull/5397)
- Common: builder interceptor support [5591](https://github.com/helidon-io/helidon/pull/5591)
- Common: custom exception for CharBuffer [5505](https://github.com/helidon-io/helidon/pull/5505)
- Config: Add built-in enum config support [5795](https://github.com/helidon-io/helidon/pull/5795)
- Config: Cannot debug in Eclipse IDE Version: 2022-09 (4.25.0) #5706 [5708](https://github.com/helidon-io/helidon/pull/5708)
- Config: Provide MP config profile support for application.yaml (#5565) [5586](https://github.com/helidon-io/helidon/pull/5586)
- DBClient: Handle exception on inTransaction apply [5700](https://github.com/helidon-io/helidon/pull/5700)
- Fault Tolerance: Fixed race condition on bulkhead. [5747](https://github.com/helidon-io/helidon/pull/5747)
- FaultTolerance:Use lazy values to initialized HealthSupport FT handlers [5147](https://github.com/helidon-io/helidon/pull/5147)
- GraalVM: 4836 graalvm 22 4.x [5378](https://github.com/helidon-io/helidon/pull/5378)
- Grpc: Issue 4567 - Grpc component Does not handle package directive in proto files. [5284](https://github.com/helidon-io/helidon/pull/5284)
- Health: Builtin Helidon health features doubling fix [5615](https://github.com/helidon-io/helidon/pull/5615)
- Health: Pass correct config to health providers  [5572](https://github.com/helidon-io/helidon/pull/5572)
- JMS: JMS connector update [5592](https://github.com/helidon-io/helidon/pull/5592)
- LRA: 5405 LRA recovery cycle detection [5778](https://github.com/helidon-io/helidon/pull/5778)
- LRA: LRA false warning [5556](https://github.com/helidon-io/helidon/pull/5556)
- Logging: Observe log [5656](https://github.com/helidon-io/helidon/pull/5656)
- MP Client: Client tracing interceptor no longer clears exception [5620](https://github.com/helidon-io/helidon/pull/5620)
- MP FaultTolerance: Implementation of MP FT over Nima VTs [5271](https://github.com/helidon-io/helidon/pull/5271)
- MP Messaging: Bump-up reactive messaging/ops to 3.0 [5526](https://github.com/helidon-io/helidon/pull/5526)
- MP Metrics: Fix problems causing MP metrics TCK failures [5631](https://github.com/helidon-io/helidon/pull/5631)
- MP Metrics: Move fetch of metrics from endpoint so it too is retried [5143](https://github.com/helidon-io/helidon/pull/5143)
- MP: Add null check to MP Server.Builder.config() (#5363) [5374](https://github.com/helidon-io/helidon/pull/5374)
- Media: Added method hasEntity to readable entity [5602](https://github.com/helidon-io/helidon/pull/5602)
- Media: Support customize encoder and media context in Nima WebServer (#5256) [5257](https://github.com/helidon-io/helidon/pull/5257)
- Messaging: 5510 kafka prod nack 4x [5531](https://github.com/helidon-io/helidon/pull/5531)
- Metrics: Fix improper handling of metrics global tags [5814](https://github.com/helidon-io/helidon/pull/5814)
- Metrics: Fix incorrect tags comparison when trying to match metric IDs [5550](https://github.com/helidon-io/helidon/pull/5550)
- MicroProfile: MP on Níma [5176](https://github.com/helidon-io/helidon/pull/5176)
- OpenAPI: 5650 openapi examples issues [5651](https://github.com/helidon-io/helidon/pull/5651)
- Pico: Introduce Pico ConfigBean Builder Extensions [5482](https://github.com/helidon-io/helidon/pull/5482)
- Pico: Consolidates the pico spi with the api into the new replacement "pico" module [5400](https://github.com/helidon-io/helidon/pull/5400)
- Pico: Extend Builder to support abstract and concrete codegen, and add validation of required attributes during builder().build()  [5228](https://github.com/helidon-io/helidon/pull/5228)
- Pico: Introduce Helidon Pico [5141](https://github.com/helidon-io/helidon/pull/5141)
- Pico: Introduces Pico Builder [5195](https://github.com/helidon-io/helidon/pull/5195)
- Pico: Move bean utils from spi to processor [5448](https://github.com/helidon-io/helidon/pull/5448)
- Pico: Pico Tools - Part 1 of N [5598](https://github.com/helidon-io/helidon/pull/5598)
- Reactive: Multi.forEachCS [5532](https://github.com/helidon-io/helidon/pull/5532)
- Security: Accidentally removed updateRequest method returned [5843](https://github.com/helidon-io/helidon/pull/5843)
- Security: Add relativeUris flag in OidcConfig to allow Oidc webclient to use relative path on the request URI [5336](https://github.com/helidon-io/helidon/pull/5336)
- Security: CipherSuiteTest intermittent failure [5711](https://github.com/helidon-io/helidon/pull/5711)
- Security: Jwt scope handling extended over array support [5573](https://github.com/helidon-io/helidon/pull/5573)
- Security: OIDC multi-tenant and lazy loading implementation [5846](https://github.com/helidon-io/helidon/pull/5846)
- Security: Use only public APIs to read PKCS#1 keys [5240](https://github.com/helidon-io/helidon/pull/5240)
- WebClient: Custom DNS resolvers for Nima [4876](https://github.com/helidon-io/helidon/pull/4876)
- WebServer Nima: Add WebServer.Builder configuration option to support not registering JVM shutdown hook [5739](https://github.com/helidon-io/helidon/pull/5739)
- WebServer: 5409 duration timeout [5709](https://github.com/helidon-io/helidon/pull/5709)
- WebServer: Add Context to Loom Webserver. [5593](https://github.com/helidon-io/helidon/pull/5593)
- WebServer: Add Max Re-Route configurable [5587](https://github.com/helidon-io/helidon/pull/5587)
- WebServer: Add ServerResponse.reset() to support ErrorHandlers [5694](https://github.com/helidon-io/helidon/pull/5694)
- WebServer: AllowThreadLocals configurable [5292](https://github.com/helidon-io/helidon/pull/5292)
- WebServer: Error handling support in HTTP for Nima WebServer. [5436](https://github.com/helidon-io/helidon/pull/5436)
- WebServer: Fix handling of entity length in HTTP/2. [5610](https://github.com/helidon-io/helidon/pull/5610)
- WebServer: Fix handling of optional whitespace at the beginning of headers. [5441](https://github.com/helidon-io/helidon/pull/5441)
- WebServer: Fix user log entry of access log. [5715](https://github.com/helidon-io/helidon/pull/5715)
- WebServer: HTTP upgrade handler for Websockets [5569](https://github.com/helidon-io/helidon/pull/5569)
- WebServer: Níma: Static content handling rework [5543](https://github.com/helidon-io/helidon/pull/5543)
- WebServer: NullPointerException when there is an illegal character in the request (#5470) [5472](https://github.com/helidon-io/helidon/pull/5472)
- WebServer: Support for "raw protocol" string [5575](https://github.com/helidon-io/helidon/pull/5575)
- WebServer: Support for optional entity in Níma. [5200](https://github.com/helidon-io/helidon/pull/5200)
- WebServer: Throw an exception when route does not finish, reroute, or next [5834](https://github.com/helidon-io/helidon/pull/5834)
- WebServer: set transfer encoding as response header [5646](https://github.com/helidon-io/helidon/pull/5646)
- WebSocket: Tyrus integration into Nima [5464](https://github.com/helidon-io/helidon/pull/5464)
- Build: Remove dependency on yaml config from nima module. [5381](https://github.com/helidon-io/helidon/pull/5381)
- Build: Remove license-report from maven lifecycle [5246](https://github.com/helidon-io/helidon/pull/5246)
- Build: Upgrade dependency check plugin to 7.4.4 [5807](https://github.com/helidon-io/helidon/pull/5807)
- Build: cleanup pom files with duplicate declarations of maven-compiler-plugin [5810](https://github.com/helidon-io/helidon/pull/5810)
- Dependencies: Fix Guava version to match that required by the grpc-java libraries [5504](https://github.com/helidon-io/helidon/pull/5504)
- Dependencies: Manage protobuf version using BOM  [5178](https://github.com/helidon-io/helidon/pull/5178)
- Dependencies: Neo4j driver update [5751](https://github.com/helidon-io/helidon/pull/5751)
- Dependencies: Ugrade jersey to 3.0.9 [5789](https://github.com/helidon-io/helidon/pull/5789)
- Dependencies: Upgrade PostgreSQL JDBC driver dependency to 42.4.3 [5561](https://github.com/helidon-io/helidon/pull/5561)
- Dependencies: Upgrade build-tools to 3.0.3, fix hbs template file copyright [5735](https://github.com/helidon-io/helidon/pull/5735)
- Dependencies: Upgrade grpc-java to 1.49.2 [5361](https://github.com/helidon-io/helidon/pull/5361)
- Dependencies: Upgrade netty to 4.1.86.Final and use netty bom [5734](https://github.com/helidon-io/helidon/pull/5734)
- Dependencies: Upgrade protobuf-java [5134](https://github.com/helidon-io/helidon/pull/5134)
- Dependencies: Upgrade to jackson-databind-2.13.4.2 via bom 2.13.4.20221013 [5304](https://github.com/helidon-io/helidon/pull/5304)
- Docs: 5618 flatMapCompletionStage javadoc fix [5624](https://github.com/helidon-io/helidon/pull/5624)
- Docs: Replace deprecated ServerConfiguration.builder() on WebServer.builder() in docs (#5023) [5121](https://github.com/helidon-io/helidon/pull/5121)
- Docs: WLS connector doc typo [5802](https://github.com/helidon-io/helidon/pull/5802)
- Examples: 4269 openapi tools examples [5250](https://github.com/helidon-io/helidon/pull/5250)
- Examples: Make JSON-B a default option for Helidon MP projects [5207](https://github.com/helidon-io/helidon/pull/5207)
- Examples: Use property to skip execution of eclipselink weave [5312](https://github.com/helidon-io/helidon/pull/5312)
- Examples: [Archetypes] database choices should be before packaging [5293](https://github.com/helidon-io/helidon/pull/5293)
- Examples: remove -Ddocker.build=true [5485](https://github.com/helidon-io/helidon/pull/5485)
- Examples:Tracing config updates in archetype [5001](https://github.com/helidon-io/helidon/pull/5001)
- Tests: Intermittent failure (WebClient tracing test) [5755](https://github.com/helidon-io/helidon/pull/5755)
- Tests: Add some retries because post-request metrics updates occur after the response is sent [5122](https://github.com/helidon-io/helidon/pull/5122)
- Tests: Additional testing for Nima's websocket implementation [5595](https://github.com/helidon-io/helidon/pull/5595)
- Tests: Close client after each test to avoid intermittent failures on MacOS [5155](https://github.com/helidon-io/helidon/pull/5155)
- Tests: Fix Intermittent TestJBatchEndpoint.runJob [5542](https://github.com/helidon-io/helidon/pull/5542)
- Tests: Fix Intermittent TestJBatchEndpoint.runJob [5567](https://github.com/helidon-io/helidon/pull/5567)
- Tests: Fix intermittent jBatch test [5249](https://github.com/helidon-io/helidon/pull/5249)
- Tests: Fix problems in tracing e2e test [5280](https://github.com/helidon-io/helidon/pull/5280)
- Tests: Fixed OpentraceableClientE2ETest to be more deterministic [5536](https://github.com/helidon-io/helidon/pull/5536)
- Tests: Log4j integration test [5301](https://github.com/helidon-io/helidon/pull/5301)
- Tests: MP Opentracing TCK  fix [5599](https://github.com/helidon-io/helidon/pull/5599)
- Tests: Make Github pipeline more robust by increasing HTTP ttl and adding a retry [5164](https://github.com/helidon-io/helidon/pull/5164)
- Tests: Named port Nima ServerTest and RoutingTest [5551](https://github.com/helidon-io/helidon/pull/5551)
- Tests: New FT Nima executors and larger multiplier for TCK timeouts in pipeline [5317](https://github.com/helidon-io/helidon/pull/5317)
- Tests: Remove retries from executor metrics test fix; use the pre-existing countdown latch in `GreetService` instead [5109](https://github.com/helidon-io/helidon/pull/5109)
- Tests: Simplify named socket WebTarget injection in Tests [5314](https://github.com/helidon-io/helidon/pull/5314)
- Tests: TempDir support for tests [5508](https://github.com/helidon-io/helidon/pull/5508)
- Tests: Updated bulkhead test to properly wait until Task 1 is enqueued [5562](https://github.com/helidon-io/helidon/pull/5562)
- Tests: Updated test to use in-memory logging handler to avoid problems with flushing [5180](https://github.com/helidon-io/helidon/pull/5180)
- Tests: Various metrics test improvements to avoid intermittent failures [5611](https://github.com/helidon-io/helidon/pull/5611)


## [4.0.0-ALPHA2]

This is the second Alpha build of Helidon 4.0.0 and is intended as a preview release only. Do not use this release in production. It is suitable only for experimentation. APIs are subject to change. Documentation is incomplete. And some functionality is experimental and not fully tested.

The big news in Helidon 4.0.0 is the introduction of Helidon Nima -- a [ground up webserver implementation based on JDK Project Loom](https://medium.com/helidon/helidon-n%C3%ADma-helidon-on-virtual-threads-130bb2ea2088). 

Helidon 4.0.0 is a major release that includes significant new features and fixes. As a major release it also includes some backward incompatible API changes.

Java 19 is required to use Heldon 4.0.0.

### CHANGES

- Common: Refactor HTTP header class names to a more natural approach. [4858](https://github.com/helidon-io/helidon/pull/4858)
- Config: Refactor helidon config 4.0 [4776](https://github.com/helidon-io/helidon/pull/4776)
- Config: Use common Config in common configurable. [5015](https://github.com/helidon-io/helidon/pull/5015)
- Config: fix for issue in handling ConfigProperties using List [4959](https://github.com/helidon-io/helidon/pull/4959)
- DBClient: Helidon DBClient does not trigger an Exception when no sane DB connection can be obtained [4773](https://github.com/helidon-io/helidon/pull/4773)
- Dependencies: Upgrade EclipseLink to 3.0.3 and Hibernate to 6.1.4.Final [5101](https://github.com/helidon-io/helidon/pull/5101)
- Dependencies: Upgrade reactive streams to 1.0.4 [5046](https://github.com/helidon-io/helidon/pull/5046)
- Dependencies: Upgrade snakeyaml to 1.32 [4923](https://github.com/helidon-io/helidon/pull/4923)
- Dependencies: Update graphql-java to 17.4 [4983](https://github.com/helidon-io/helidon/pull/4983)
- FT: retry checkMetricsForExecutorService [5103](https://github.com/helidon-io/helidon/pull/5103)
- JAX-RS: Register a low-priority exception mapper to log internal errors [5082](https://github.com/helidon-io/helidon/pull/5082)
- Logging: Logging refactoring [4825](https://github.com/helidon-io/helidon/pull/4825)
- MicroProfile: Fix identification of parallel startup of CDI [4964](https://github.com/helidon-io/helidon/pull/4964)
- Native Image: remove redundant reflect-config.json [4844](https://github.com/helidon-io/helidon/pull/4844)
- Nima: Context support for Níma WebServer [4867](https://github.com/helidon-io/helidon/pull/4867)
- Nima: Perf improvements [4818](https://github.com/helidon-io/helidon/pull/4818)
- Nima: Port and cleanup of old reactive tests for Nima bulkheads [4823](https://github.com/helidon-io/helidon/pull/4823)
- Nima: Shutdown executors while stopping the server [4819](https://github.com/helidon-io/helidon/pull/4819)
- Reactive: MultiFromBlockingInputStream RC fix 4x [5055](https://github.com/helidon-io/helidon/pull/5055)
- Security: Access token refresh - 4.x backport [4822](https://github.com/helidon-io/helidon/pull/4822)
- WebServer: Default header size increased to 16K for Http1ConnectionProvider in NIMA [5017](https://github.com/helidon-io/helidon/pull/5017)
- WebServer: Use Header.create() for both header names and header values. [4864](https://github.com/helidon-io/helidon/pull/4864)
- WebServer: Watermarked response backpressure 4x [5063](https://github.com/helidon-io/helidon/pull/5063)
- Doc: Fix invalid example in se/config/advanced-configuration.adoc - backport 4.x (#4775) [4944](https://github.com/helidon-io/helidon/pull/4944)
- Doc: Fix misplaced attribute settings [4955](https://github.com/helidon-io/helidon/pull/4955)
- Doc: Formatting of generated Helidon SE quickstart [4967](https://github.com/helidon-io/helidon/pull/4967)
- Doc: Preamble fix [5051](https://github.com/helidon-io/helidon/pull/5051)
- Doc: Ported Access Log documentation to 4.x [5054](https://github.com/helidon-io/helidon/pull/5054)
- Examples: 4834 4835 fix archetype test issues [4841](https://github.com/helidon-io/helidon/pull/4841)
- Examples: Remove module-info files from examples [4895](https://github.com/helidon-io/helidon/pull/4895)
- Examples: WebClient dependency in generated Helidon SE Quickstart should be in test scope [5019](https://github.com/helidon-io/helidon/pull/5019)
- Examples: add serial config required for oracle driver [4961](https://github.com/helidon-io/helidon/pull/4961)
- Examples: fix db issues in Helidon archetype [4805](https://github.com/helidon-io/helidon/pull/4805)
- Examples: k8s and v8o support in archetype [4891](https://github.com/helidon-io/helidon/pull/4891)
- Test: 5068 mock connector beans xml 4x [5070](https://github.com/helidon-io/helidon/pull/5070)
- Test: Ported TestInstance.Lifecycle.PER_CLASS fix to 4.x [5052](https://github.com/helidon-io/helidon/pull/5052)
- Test: Updated intermittently failing CircuitBreakerTest  [5033](https://github.com/helidon-io/helidon/pull/5033)
- Test: Add robustness to some of the timing-susceptible metrics tests; add util matcher with retry [5032](https://github.com/helidon-io/helidon/pull/5032)
- Test: EchoServiceTest timeout [5007](https://github.com/helidon-io/helidon/pull/5007)
- Test: Ported combined FT test to Nima and enhancements to Async [4840](https://github.com/helidon-io/helidon/pull/4840)
- Test: Removed deprecated tests, disabled pipelining test. [5010](https://github.com/helidon-io/helidon/pull/5010)
- Test: Special Windows build Config TCK profile no longer needed - 4.x [4870](https://github.com/helidon-io/helidon/pull/4870)
- Test: Vault tests [5026](https://github.com/helidon-io/helidon/pull/5026)
- Test: integration tests should run on every build [5080](https://github.com/helidon-io/helidon/pull/5080)

## [4.0.0-ALPHA1]

We are pleased to announce Helidon 4.0.0-ALPHA1. This is the first Alpha build of Helidon 4.0.0 and is intended as a preview release only. Do not use this release in production. It is suitable only for experimentation. APIs are subject to change. Documentation is incomplete. And some functionality is experimental and not fully tested.

The big news in this build is the introduction of Helidon Nima -- a ground up webserver implementation based on JDK Project Loom. More information to come.

Helidon 4.0.0 is a major release that includes significant new features and fixes. As a major release it also includes some backward incompatible API changes.

### Notable Changes

- Java 19 early access (with Loom support) as the minimal Java version
- Using System.Logger instead of java util logging (incremental change)
- `HelidonServiceLoader` is now part of `helidon-common` module
- Introduction of `@Weight`, `Weighted` and `Weights` instead of `@Priority` and `Prioritized`, to base ordering on a double (allows to fit a component between any other two components), all modules using priority are refactored (except for MicroProfile where required by specifications).
  - higher weight means a component is more important 
  - moved priority related types to MP config (as that is the lowest level MP module)
  - replaces all instances in SE that use priority with weight (no dependency on Jakarta, predictible and easy to understand behavior)
- Introduction of `MediaType` as the abstraction of any media type, as used by Config, static content and HTTP in general. See `MediaType` and `MediaTypes`
- `MapperManager` now supports mapping qualifiers
- new `helidon-common-parameters` module contains an abstraction of a container that has named values (one or more); this is used in path parameters, query parameters, form parameters etc.
- new `helidon-common-uri` module contains URI abstraction (path with possible parameters, query, and fragment)
- Header processing now uses `HeaderName` and `HeaderValue` types. This allows you to prepare constants with custom names and values that
  are often reused. It also allows us to improve parsing speed of HTTP requests. 

### CHANGES

- Nima: [4748](https://github.com/helidon-io/helidon/pull/4748)
- Nima: a few optimizations [4809](https://github.com/helidon-io/helidon/pull/4809)
- Nima: Config and name [4802](https://github.com/helidon-io/helidon/pull/4802)
- Nima: Use a single SocketHttpClient. [4794](https://github.com/helidon-io/helidon/pull/4794)
- Nima: Http exception refactoring [4804](https://github.com/helidon-io/helidon/pull/4804)
- Nima: Cleaner stack when running HTTP requests. [4768](https://github.com/helidon-io/helidon/pull/4768)
- Nima: Fix query params being lost on upgrade requests. [4796](https://github.com/helidon-io/helidon/pull/4796)
- Common: Move DirectHandler to HTTP common and refactor reactive and Nima [4782](https://github.com/helidon-io/helidon/pull/4782)
- Common: Updates to Helidon Common, Part 1 [4693](https://github.com/helidon-io/helidon/pull/4693)
- Common: Updates to Helidon Common, Part 2 [4718](https://github.com/helidon-io/helidon/pull/4718)
- Config: Unescape the keys when config is returned as a map in Main branch (#4678) [4716](https://github.com/helidon-io/helidon/pull/4716)
- Dependencies: Upgrade Postgre driver to 42.4.1 [4779](https://github.com/helidon-io/helidon/pull/4779)
- Docs: Adopt review comments on doc updates (#4627) [4721](https://github.com/helidon-io/helidon/pull/4721)
- Docs: update old K8s deployment yaml (#4760) [4762](https://github.com/helidon-io/helidon/pull/4762)
- Examples: Fix intermittent failure - archetype build (FT timeout) [4690](https://github.com/helidon-io/helidon/pull/4690)
- MicroProfile: MP path based static content should use index.html (4.x) [4737](https://github.com/helidon-io/helidon/pull/4737)
- Build: 4.0 version and poms [4655](https://github.com/helidon-io/helidon/pull/4655)

[4.5.8]: https://github.com/helidon-io/helidon/compare/4.5.7...4.5.8
[4.5.7]: https://github.com/helidon-io/helidon/compare/4.5.6...4.5.7
[4.5.6]: https://github.com/helidon-io/helidon/compare/4.5.5...4.5.6
[4.5.5]: https://github.com/helidon-io/helidon/compare/4.5.4...4.5.5
[4.5.4]: https://github.com/helidon-io/helidon/compare/4.5.3...4.5.4
[4.5.3]: https://github.com/helidon-io/helidon/compare/4.5.2...4.5.3
[4.5.2]: https://github.com/helidon-io/helidon/compare/4.5.1...4.5.2
[4.5.1]: https://github.com/helidon-io/helidon/compare/4.5.0...4.5.1
[4.5.0]: https://github.com/helidon-io/helidon/compare/4.4.1...4.5.0
[4.4.1]: https://github.com/helidon-io/helidon/compare/4.4.0...4.4.1
[4.4.0]: https://github.com/helidon-io/helidon/compare/4.3.4...4.4.0
[4.3.4]: https://github.com/helidon-io/helidon/compare/4.3.3...4.3.4
[4.3.3]: https://github.com/helidon-io/helidon/compare/4.3.2...4.3.3
[4.3.2]: https://github.com/helidon-io/helidon/compare/4.3.1...4.3.2
[4.3.1]: https://github.com/helidon-io/helidon/compare/4.3.0...4.3.1
[4.3.0]: https://github.com/helidon-io/helidon/compare/4.2.7...4.3.0
[4.2.7]: https://github.com/helidon-io/helidon/compare/4.2.6...4.2.7
[4.2.6]: https://github.com/helidon-io/helidon/compare/4.2.5...4.2.6
[4.2.5]: https://github.com/helidon-io/helidon/compare/4.2.4...4.2.5
[4.2.4]: https://github.com/helidon-io/helidon/compare/4.2.3...4.2.4
[4.2.3]: https://github.com/helidon-io/helidon/compare/4.2.2...4.2.3
[4.2.2]: https://github.com/helidon-io/helidon/compare/4.2.1...4.2.2
[4.2.1]: https://github.com/helidon-io/helidon/compare/4.2.0...4.2.1
[4.2.0]: https://github.com/helidon-io/helidon/compare/4.1.7...4.2.0
[4.1.7]: https://github.com/helidon-io/helidon/compare/4.1.6...4.1.7
[4.1.6]: https://github.com/helidon-io/helidon/compare/4.1.5...4.1.6
[4.1.5]: https://github.com/helidon-io/helidon/compare/4.1.4...4.1.5
[4.1.4]: https://github.com/helidon-io/helidon/compare/4.1.3...4.1.4
[4.1.3]: https://github.com/helidon-io/helidon/compare/4.1.2...4.1.3
[4.1.2]: https://github.com/helidon-io/helidon/compare/4.1.1...4.1.2
[4.1.1]: https://github.com/helidon-io/helidon/compare/4.1.0...4.1.1
[4.1.0]: https://github.com/helidon-io/helidon/compare/4.0.11...4.1.0
[4.0.11]: https://github.com/helidon-io/helidon/compare/4.0.10...4.0.11
[4.0.10]: https://github.com/helidon-io/helidon/compare/4.0.9...4.0.10
[4.0.9]: https://github.com/helidon-io/helidon/compare/4.0.8...4.0.9
[4.0.8]: https://github.com/helidon-io/helidon/compare/4.0.7...4.0.8
[4.0.7]: https://github.com/helidon-io/helidon/compare/4.0.6...4.0.7
[4.0.6]: https://github.com/helidon-io/helidon/compare/4.0.5...4.0.6
[4.0.5]: https://github.com/helidon-io/helidon/compare/4.0.4...4.0.5
[4.0.4]: https://github.com/helidon-io/helidon/compare/4.0.3...4.0.4
[4.0.3]: https://github.com/helidon-io/helidon/compare/4.0.2...4.0.3
[4.0.2]: https://github.com/helidon-io/helidon/compare/4.0.1...4.0.2
[4.0.1]: https://github.com/helidon-io/helidon/compare/4.0.0...4.0.1
[4.0.0]: https://github.com/helidon-io/helidon/compare/4.0.0-RC2...4.0.0
[4.0.0-RC2]: https://github.com/helidon-io/helidon/compare/4.0.0-RC1...4.0.0-RC2
[4.0.0-RC1]: https://github.com/helidon-io/helidon/compare/4.0.0-M2...4.0.0-RC1
[4.0.0-M2]: https://github.com/helidon-io/helidon/compare/4.0.0-M1...4.0.0-M2
[4.0.0-M1]: https://github.com/helidon-io/helidon/compare/4.0.0-ALPHA6...4.0.0-M1
[4.0.0-ALPHA6]: https://github.com/helidon-io/helidon/compare/4.0.0-ALPHA5...4.0.0-ALPHA6
[4.0.0-ALPHA5]: https://github.com/helidon-io/helidon/compare/4.0.0-ALPHA4...4.0.0-ALPHA5
[4.0.0-ALPHA4]: https://github.com/helidon-io/helidon/compare/4.0.0-ALPHA3...4.0.0-ALPHA4
[4.0.0-ALPHA3]: https://github.com/helidon-io/helidon/compare/4.0.0-ALPHA2...4.0.0-ALPHA3
[4.0.0-ALPHA2]: https://github.com/helidon-io/helidon/compare/4.0.0-ALPHA1...4.0.0-ALPHA2
[4.0.0-ALPHA1]: https://github.com/helidon-io/helidon/compare/main...4.0.0-ALPHA1
