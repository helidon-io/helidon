<!--@frontmatter
description: "Logging to a Caller-Supplied OpenTelemetry Instance"
-->
# OpenTelemetry Logging Adapters

Helidon provides optional adapters that capture records from a native logging
backend and forward them to an `OpenTelemetry` instance supplied by the caller.
The adapters work independently of SDK construction, configuration, and ownership.
They neither select a global SDK nor configure exporters or close the SDK.

Add one matching adapter using group ID `io.helidon.telemetry`:

| Backend | Artifact ID |
|---------|-------------|
| Java Util Logging | `helidon-telemetry-logging-jul` |
| Log4j 2 | `helidon-telemetry-logging-log4j2` |
| Logback through SLF4J | `helidon-telemetry-logging-logback` |

The adapters depend on `helidon-telemetry-logging`, which contains the contracts
and discovery API. The ordinary Helidon logging integration artifacts do not
acquire OpenTelemetry dependencies. The Logback adapter selects a specific SLF4J
backend; the ordinary SLF4J integration remains backend-independent.

## Supplying Telemetry and Publication Admission

Extend `io.helidon.telemetry.logging.LogBridgeContext`, passing the caller-selected
`OpenTelemetry` instance to its constructor. That instance remains fixed for the
registration lifetime; SDK replacement requires a new context and bridge.

Implement `runIfActive(Runnable)` as a synchronous admission boundary. Retain the
SDK and other required resources until the operation returns, or decline work
when the application is stopping. Release reservations in a `finally` block.
The final `telemetry()` method returns the fixed instance supplied at construction.

Native adapters call the context's final `publish(String, Runnable)` method. It
suppresses recursive publication and OpenTelemetry diagnostic loggers before
calling `runIfActive`. Formatting and emission happen
inside that boundary. `publishing()` reports whether this context is publishing
on the current thread; shutdown that drains active operations must reject calls
from its own publication to avoid waiting for itself.

The adapters preserve timestamps, severity, exceptions, and trace correlation.
JUL uses the record's logger name as its instrumentation scope, with
`io.helidon.telemetry.logging` as the fallback for unnamed records. Its fine-grained
levels retain numerical ordering: `FINEST`, `FINER`, `FINE`, and `CONFIG` map to
`TRACE`, `DEBUG`, `DEBUG2`, and `DEBUG3`.
`System.Logger` records are captured when routed through the matching Helidon
logging integration.

### Log4j 2 Bootstrap

Log4j 2 must select Helidon's context-data injector or one that delegates to it
before Log4j initializes. This preserves producer context and export suppression
with asynchronous loggers. The adapter supplies a `log4j2.component.properties`
resource that selects
`io.helidon.telemetry.logging.log4j2.LogBridgeContextDataInjector`. Make both the
resource and injector class visible to Log4j at bootstrap. If a parent class
loader loads Log4j, placing the adapter only in a child application loader can
leave the resource or class invisible during selection.

If more than one resource sets the injector property, select the intended
class explicitly with the `log4j2.ContextDataInjector` JVM system property.
For example, if `com.example.logging.ApplicationContextDataInjector` delegates
to Helidon's injector, start the JVM with:

```shell
-Dlog4j2.ContextDataInjector=com.example.logging.ApplicationContextDataInjector
```

The custom injector must retain Helidon's captured event data and delegate
native lookups through `getValue`. Captured producer context renders as an
opaque value in ordinary MDC layouts. Log4j continues to render application MDC
entries as supplied. The adapter does not enable optional MDC or source-location
attributes in exported records.

## Explicit Record Origin

Callers can attach execution origin with
`LogBridgeContext.withOrigin(context, LogBridgeContext.Origin.APPLICATION)` or
`Origin.RUNTIME`, and establish or propagate the returned OpenTelemetry context.
`LogBridgeContext.origin(context)` returns `UNKNOWN` when no origin was established.
Native producer-context capture preserves origin across asynchronous delivery.
The admission callback sees the restored producer context and can use origin for
routing without guessing from logger names or consumer threads.

Origin metadata does not enable capture, select an SDK, or impose a routing policy.
Those decisions remain with the caller. To send work to another thread while
preserving its explicit origin:

```java
Context application = LogBridgeContext.withOrigin(Context.current(), LogBridgeContext.Origin.APPLICATION);
executor.execute(application.wrap(task));
```

Here `Context` is `io.opentelemetry.context.Context` and `LogBridgeContext` is
`io.helidon.telemetry.logging.LogBridgeContext`.

## Export-Time Suppression

Add `io.helidon.telemetry:helidon-telemetry-logging-sdk` alongside the native
logging adapter to use either automatic or programmatic exporter suppression.
This dependency provides `LogRecordExporters` for the example below. For
OpenTelemetry's property-based autoconfiguration, it registers a customizer that
decorates log exporters without constructing or owning the SDK.

In OpenTelemetry Java 1.67.0, the SDK's declarative file path (`OTEL_CONFIG_FILE`)
returns before loading autoconfiguration customizers. Helidon's declarative
OpenTelemetry logging configuration builds processors and exporters directly.
Both paths require explicit exporter suppression when using native log capture.

To install suppression programmatically, wrap each exporter before constructing
its processor. Install suppression as the outermost decorator. Repeated
decoration is harmless.

```java
LogRecordExporter protectedExporter = LogRecordExporters.suppressLogging(exporter);
BatchLogRecordProcessor processor = BatchLogRecordProcessor.builder(protectedExporter).build();
```

Add the protected processors to the SDK's logger provider, or supply them with
`OpenTelemetryLoggingConfig.Builder.addProcessor(...)` if using Helidon's logging
configuration. In the Helidon configuration, omit declarative entries under
`processors` when supplying processors this way. Helidon adds declarative
processors alongside programmatic ones. A declarative processor with no
available exporter uses the default OTLP HTTP exporter, even if the configuration
omits `exporters`.

Export-time suppression covers batch-worker callbacks and is carried through
native async logging queues. Custom exporters launching their own asynchronous
work must propagate `Context.current()` to those tasks. The decorator forwards
export, flush, shutdown, and close to the underlying exporter and preserves their
results and failures. A borrowed SDK must have this protection installed by its
owner; a bridge never reconfigures an existing SDK or agent.

## Discovery and Lifecycle

`io.helidon.telemetry.logging.LogBridges.findProvider(ClassLoader)` discovers an
optional `LogBridgeProvider` through the supplied class loader. It validates that
there is at most one adapter and that it matches the provider selected by
`LogConfig`. With a visible adapter, discovery can be the first use of `LogConfig`,
which initializes and configures the native backend. In JUL, loading a
`logging.properties` file can replace handlers previously installed programmatically.
Call `LogConfig.configureRuntime()` before installing custom native handlers when
that ordering matters. Discovery does not create a bridge or attach its hooks.
Without an adapter, the caller can continue using OpenTelemetry APIs normally.

Pass the context to `LogBridgeProvider.create(context)`. For Log4j 2, establish the
application's thread context class loader for this call; the adapter selects that
loader's `LoggerContext` and retains it for the registration lifetime.
Retain the returned,
unstarted `LogBridge` before calling `start()`, so partially attached hooks can
be cleaned up even if startup fails. Preserve startup failures and suppress any
cleanup failures behind the original exception; retain the bridge for retry when
cleanup fails.

During shutdown:

1. Stop admitting new publications through the caller's context.
2. Call `stop()` to detach the adapter's hooks, keeping resources needed by
   admitted callbacks available.
3. Drain admitted operations in the caller's lifecycle.
4. Call `close()` to release the adapter's resources.
5. Close a caller-owned SDK after all its users have finished. Leave borrowed
   SDKs and application-owned logging contexts open.

Start is permitted once, and `active()` reports whether the registration is active.
A failed start or stop keeps the registration stopping, with reattachment
disabled. Stop and close are idempotent after success and retryable after
failure. Shutdown removes only integration-owned hooks and listeners.

If the application configures its backend programmatically, finish the initial
Log4j 2 configuration or Logback reset and configuration before starting the
bridge. During normal operation, keep the bridge active across an in-place
Log4j 2 reconfiguration or Logback reset. The bridge attaches to the new
Log4j 2 configuration while the old configuration drains its queue (for example,
with `AsyncRoot`). It reattaches after a Logback reset. If a reconfiguration or
reset is part of shutdown, stop the bridge first so its hook stays detached.
Before replacing or stopping the native context, shut down the bridge using the
sequence above. If the Logback context stops first, its registration becomes
inactive. Close it and create a fresh bridge after restarting the backend.

A standalone JUL `LogManager.reset()` removes handlers without notifying configuration
listeners: capture stops and `active()` reports false until a configuration read or
update notifies the registration and restores its handler. The adapter does not
replace JUL's log manager or poll for reset; use a configuration read/update when
continued capture is required.
Native logging queues remain application-owned: draining admitted callbacks does
not imply that every record queued in an asynchronous backend has been delivered.

Capture follows the backend's root logging route and respects its filtering and
logger propagation. Loggers that do not propagate to the root require their own
integration. Callers using a shared process-wide logging context must coordinate
registrations for different SDKs to avoid duplicate capture or cross-application
routing. Likewise, coordinate with manually installed OpenTelemetry appenders and
Java agents; adapter discovery does not decide whether an agent already owns
instrumentation.

## Runnable Example

The examples repository's `examples/telemetry/otel/otel-logging` example shows
caller-owned SDK setup, a fixed bridge context, partial-startup cleanup, admission
closure, draining, interruption, and retryable shutdown. It exports correlated
logs and spans to the console and needs no collector. The application owner
retains its bridge before start and remains available for cleanup retries.
