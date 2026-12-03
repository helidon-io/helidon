<!--@frontmatter
description: "Configure messaging connectors and implement a transport connector"
-->
# Messaging Connectors

## Configure connectors

Declare named connector instances under `messaging.connector`, then reference those names from external sources under
`messaging.incoming` and external sinks under `messaging.outgoing`. Each connector retains its typed common
configuration and applies channel-specific overrides when creating a channel connection.

First-party connectors from the Helidon Extensions repository use the `helidon-` prefix so they remain distinguishable
from third-party providers. For example, an application using the JMS connector can configure:

```yaml
messaging:
  connector:
    primary:
      type: helidon-jms
      connection-factory: primary-jms

  incoming:
    orders:
      connector: primary
      destination: orders
      destination-type: QUEUE

  outgoing:
    validated-orders:
      connector: primary
      destination: validated-orders
      destination-type: QUEUE
```

The same connector declaration can use a list:

```yaml
messaging:
  connector:
    - name: primary
      type: helidon-jms
      connection-factory: primary-jms
```

`type` selects a `MessagingConnectorProvider`; the object key or list entry's `name` identifies the resulting
`MessagingConnector`. In object form, an omitted `type` defaults to the object key; in list form, an omitted `name`
defaults to `type`. Several named instances can use the same provider type. `MessagingConfig` resolves this connector
list using the Service Registry. Its `incoming` and `outgoing` maps contain `MessagingIncomingConfig` and
`MessagingOutgoingConfig` values from `io.helidon.messaging.spi`. Both extend `MessagingChannelConfig`, which carries
the required connector name, logical channel name, sparse execution overrides, and optional original configuration.
A channel node's `name`, when present, overrides its object key as the logical channel name. `channelName` is typed
metadata, not a configuration option: configuration derives it from the entry, while imperative builders supply it
explicitly.

The runtime uses typed `execution` and incoming `failure` settings, and passes the typed channel configuration to
the connector. The original configuration node is retained for connector setup adapters. The configured connector
applies its own typed common defaults; the runtime does not merge connector configuration trees or inject a direction.
The `failure` subtree belongs to an incoming channel and cannot be placed in connector-wide defaults.
See the selected connector's documentation in the Helidon Extensions repository for its complete configuration.

## Create a connector

A connector module contains a stateless `MessagingConnectorProvider`, a configured `MessagingConnector`, and one new
channel connection for every incoming or outgoing binding. The provider creates named connectors; each connector
retains common configuration and creates its supported channel directions. Types implemented or extended by connector
authors, including the common connector configuration prototype, are in the
exported `io.helidon.messaging.spi` package. Runtime-owned context and delivery handles supplied through those contracts
are in `io.helidon.messaging`; the examples below omit routine imports.

`MessagingConnectorProvider` is the Service Registry contract and extends `ConfiguredProvider<MessagingConnector>`.
`IncomingChannel` and `OutgoingChannel` extend the common `ChannelConnection` lifecycle contract. A named
`MessagingConnector` is a factory, not a channel lifecycle resource; the graph owns the connections attached to it.

### 1. Choose the connector identity and directions

Choose a non-blank connector type that is unique in the application. Helidon connectors use the `helidon-` prefix;
third-party connectors should use a similarly distinctive name. The examples below use `example-acme`.

- Override `MessagingConnector.incoming(MessagingIncomingConfig)` for a source.
- Override `MessagingConnector.outgoing(MessagingOutgoingConfig)` for a sink.
- Override both methods when the transport supports both directions.

The default directional methods return `Optional.empty()`; a connector must support at least one direction. The runtime
rejects duplicate configured connector names and rejects a binding when its selected connector does not support that
direction. Connector names and provider types serve different purposes: a type identifies the implementation, while a
name selects one configured instance of it.

### 2. Create the connector module

Add the core messaging, configuration, builder, and Service Registry APIs. Configuration metadata is optional at
runtime but should be present while compiling a typed connector configuration:

```xml
<dependencies>
    <dependency>
        <groupId>io.helidon.messaging</groupId>
        <artifactId>helidon-messaging</artifactId>
    </dependency>
    <dependency>
        <groupId>io.helidon.config</groupId>
        <artifactId>helidon-config</artifactId>
    </dependency>
    <dependency>
        <groupId>io.helidon.builder</groupId>
        <artifactId>helidon-builder-api</artifactId>
    </dependency>
    <dependency>
        <groupId>io.helidon.config.metadata</groupId>
        <artifactId>helidon-config-metadata</artifactId>
        <optional>true</optional>
    </dependency>
    <dependency>
        <groupId>io.helidon.service</groupId>
        <artifactId>helidon-service-registry</artifactId>
    </dependency>
</dependencies>
```

Also add the transport client used by the connector.

Use the [annotation-processor setup](declarative.md#dependencies-and-code-generation). It generates the configuration prototype and the
Service Registry descriptor for the provider. A JPMS connector module using a generated public configuration typically
has this shape:

```java
module com.example.messaging.connector.acme {
    requires transitive io.helidon.builder.api;
    requires transitive io.helidon.config;
    requires transitive io.helidon.messaging;

    requires io.helidon.service.registry;
    requires com.acme.transport;

    requires static io.helidon.config.metadata;

    exports com.example.messaging.connector.acme;
}
```

The package-private provider is discovered using its generated Helidon Service Registry descriptor. Leave it out of
Java `ServiceLoader` configuration and `module-info.java` `provides` directives. A consuming application adds the
connector artifact and, when modular, requires the connector module.

### 3. Define and validate connector configuration

Extend `MessagingConnectorProviderConfig` to inherit the configured connector instance name and original configuration.
Use `Prototype.Factory` so the generated builder creates the connector:

```java
@Prototype.Blueprint
@Prototype.Configured(value = AcmeConnectorProvider.CONNECTOR_TYPE, root = false)
@Prototype.Provides(MessagingConnectorProvider.class)
interface AcmeConnectorConfigBlueprint extends MessagingConnectorProviderConfig, Prototype.Factory<AcmeConnector> {
    @Option.Required
    @Option.Configured
    String endpoint();
}
```

Define direction-specific configurations extending the corresponding SPI base. The base supplies `connector`,
`channelName`, `execution`, and the retained original `config`; do not redeclare `channelName` as configurable.
Incoming configurations also inherit typed `failure` settings from `MessagingIncomingConfig`.
Options overriding common connector values are optional and have no defaults. Collection options retain their
declared blueprint merge behavior.

```java
@Prototype.Blueprint
@Prototype.Configured
interface AcmeIncomingConfigBlueprint extends MessagingIncomingConfig {
    @Option.Configured
    Optional<String> endpoint();

    @Option.Required
    @Option.Configured
    String destination();
}

@Prototype.Blueprint
@Prototype.Configured
interface AcmeOutgoingConfigBlueprint extends MessagingOutgoingConfig {
    @Option.Configured
    Optional<String> endpoint();

    @Option.Required
    @Option.Configured
    String destination();
}
```

Builder code generation creates `AcmeConnectorConfig`, `AcmeIncomingConfig`, and `AcmeOutgoingConfig`. Add a builder
decorator or custom builder methods for validation involving several options, secrets, mutually exclusive values, or
normalized transport properties. Mark secret options with `@Option.Confidential`, copy mutable values defensively, and
keep them out of diagnostics and `toString()` output.

Setup builds `MessagingConfig` and resolves each named connector through its provider. Graph assembly uses that typed
configuration for each channel binding:

1. Selects the configured connector named by the channel's `connector` property.
2. Applies typed execution overrides and resolves incoming `MessagingFailureConfig` against the declared failure policy.
3. Uses the logical name carried by `channelName()` and retains the original configuration node.
4. Calls `incoming(MessagingIncomingConfig)` or `outgoing(MessagingOutgoingConfig)` with that typed configuration.

The connector accepts its concrete configuration directly, or reads connector-specific values from the retained node
and copies the typed base fields. It then applies common connector defaults. This adaptation stays inside the
directional factory; no separate public conversion step is needed. Creating a configured connector or channel connection
must not open transport connections, create delivery threads, or poll; those actions belong to channel startup.

### 4. Implement the stateless provider

Register the provider as a package-private Service Registry singleton. The connector and its configuration API remain
public. The provider creates a configured connector from the selected node and instance name:

```java
@Service.Singleton
final class AcmeConnectorProvider implements MessagingConnectorProvider {
    static final String CONNECTOR_TYPE = "example-acme";

    @Override
    public String configKey() {
        return CONNECTOR_TYPE;
    }

    @Override
    public AcmeConnector create(Config config, String name) {
        return AcmeConnector.builder()
                .config(config)
                .name(name)
                .build();
    }
}
```

The configured connector keeps the immutable prototype and handles both typed imperative configurations and retained
configuration nodes through the same directional factories:

```java
public final class AcmeConnector implements MessagingConnector, RuntimeType.Api<AcmeConnectorConfig> {
    private final AcmeConnectorConfig config;

    private AcmeConnector(AcmeConnectorConfig config) {
        this.config = Objects.requireNonNull(config);
    }

    public static AcmeConnector create(AcmeConnectorConfig config) {
        return new AcmeConnector(config);
    }

    public static AcmeConnectorConfig.Builder builder() {
        return AcmeConnectorConfig.builder();
    }

    @Override
    public AcmeConnectorConfig prototype() {
        return config;
    }

    @Override
    public String type() {
        return AcmeConnectorProvider.CONNECTOR_TYPE;
    }

    @Override
    public Optional<IncomingChannel> incoming(MessagingIncomingConfig channelConfig) {
        Objects.requireNonNull(channelConfig);
        AcmeIncomingConfig.Builder builder = AcmeIncomingConfig.builder();
        if (channelConfig instanceof AcmeIncomingConfig acmeConfig) {
            builder.from(acmeConfig);
        } else {
            channelConfig.config().ifPresent(builder::config);
            builder.from(channelConfig);
        }
        builder.endpoint(builder.endpoint().orElse(config.endpoint()));
        return Optional.of(new AcmeIncomingChannel(builder.build()));
    }

    @Override
    public Optional<OutgoingChannel> outgoing(MessagingOutgoingConfig channelConfig) {
        Objects.requireNonNull(channelConfig);
        AcmeOutgoingConfig.Builder builder = AcmeOutgoingConfig.builder();
        if (channelConfig instanceof AcmeOutgoingConfig acmeConfig) {
            builder.from(acmeConfig);
        } else {
            channelConfig.config().ifPresent(builder::config);
            builder.from(channelConfig);
        }
        builder.endpoint(builder.endpoint().orElse(config.endpoint()));
        return Optional.of(new AcmeOutgoingChannel(builder.build()));
    }
}
```

The provider may be called for several connectors and graphs. It remains stateless, and each configured connector can
create several independent channel connections. Return a fresh, unstarted connection from every successful channel
factory call and never reuse a transport client or channel lifecycle object between bindings.

### 5. Implement an incoming channel

The runtime invokes `IncomingChannel.run` once on a runtime-owned virtual thread. Establish enough transport state
to report readiness, call `context.awaitRunning()` exactly once, and acquire no delivery until it returns `true`.

Before polling, reading, or otherwise accepting a transport delivery, reserve runtime capacity. Keep the returned
delivery lease until both runtime processing and transport settlement finish. This outline uses transport-specific
placeholder types:

```java
final class AcmeIncomingChannel implements IncomingChannel {
    private final AcmeIncomingConfig config;
    private final AtomicBoolean runStarted = new AtomicBoolean();
    private final AtomicBoolean draining = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AcmeIncomingLifecycle lifecycle = new AcmeIncomingLifecycle();
    private volatile AcmeConsumer consumer;
    private volatile Thread owner;

    AcmeIncomingChannel(AcmeIncomingConfig config) {
        this.config = config;
    }

    @Override
    public void run(IncomingConnectorContext context) {
        if (!runStarted.compareAndSet(false, true)) {
            throw new IllegalStateException("Connector can only be run once");
        }
        if (closed.get() || draining.get()) {
            return;
        }
        owner = Thread.currentThread();
        try {
            if (closed.get() || draining.get()) {
                return;
            }
            AcmeConsumer transport = AcmeConsumer.open(config);
            try (transport) {
                consumer = transport;
                if (closed.get()) {
                    transport.forceClose();
                    return;
                }
                if (!context.awaitRunning() || closed.get() || draining.get()) {
                    return;
                }
                int maxMessages = context.maxDeliveryMessages();
                if (maxMessages <= 0) {
                    throw new MessagingException("Delivery limit must be greater than zero");
                }

                while (!closed.get() && !draining.get()) {
                    try {
                        try (ConnectorDeliveryReservation reservation = context.reserveDelivery()) {
                            if (closed.get() || draining.get()) {
                                break;
                            }

                            AcmeTransportBatch transportBatch =
                                    transport.receive(maxMessages);
                            if (transportBatch.isEmpty()) {
                                continue;
                            }
                            if (closed.get() || draining.get()) {
                                transport.abandon(transportBatch);
                                break;
                            }

                            try {
                                deliverAndSettle(transport,
                                                 transportBatch,
                                                 reservation,
                                                 maxMessages,
                                                 context.channel());
                            } catch (MessagingException e) {
                                if (e.getCause() instanceof InterruptedException
                                        && (closed.get() || draining.get())) {
                                    break;
                                }
                                throw e;
                            }
                        }
                    } catch (MessagingRejectedException e) {
                        boolean lifecycleShutdown = e.reason() == MessagingRejectedException.Reason.SHUTDOWN
                                || ((closed.get() || draining.get())
                                && e.reason() == MessagingRejectedException.Reason.CANCELLED);
                        if (lifecycleShutdown) {
                            break;
                        }
                        throw e;
                    }
                }

                if (!closed.get()) {
                    transport.flushCheckpoint();
                }
            }
        } finally {
            consumer = null;
            owner = null;
        }
    }

    private void deliverAndSettle(AcmeConsumer transport,
                                  AcmeTransportBatch transportBatch,
                                  ConnectorDeliveryReservation reservation,
                                  int maxMessages,
                                  String channel) {
        ConnectorDelivery delivery;
        try {
            if (transportBatch.size() > maxMessages) {
                throw new MessagingRejectedException(
                        channel,
                        MessagingRejectedException.Reason.OVERSIZED,
                        "Transport batch exceeds the runtime message limit");
            }
            delivery = mapAndStart(transportBatch, reservation, channel);
        } catch (RuntimeException | Error failure) {
            abandon(transport, transportBatch, failure);
            throw failure;
        }

        try {
            try (delivery) {
                try {
                    delivery.await();
                    // Commit only after runtime processing, retries, drop, or dead-letter handling succeeds.
                    transport.commit(transportBatch);
                } catch (RuntimeException | Error failure) {
                    if (failure instanceof MessagingException
                            && failure.getCause() instanceof InterruptedException) {
                        delivery.cancel();
                    }
                    abandon(transport, transportBatch, failure);
                    throw failure;
                }
            }
        } finally {
            lifecycle.deliveryFinished(delivery);
        }
    }

    private ConnectorDelivery mapAndStart(AcmeTransportBatch transportBatch,
                                          ConnectorDeliveryReservation reservation,
                                          String channel) {
        MessageBatch<?> batch;
        try {
            batch = toMessageBatch(transportBatch);
        } catch (BatchDeliveryException failure) {
            return lifecycle.startDelivery(() -> reservation.startFailed(failure.batch(), failure), channel);
        }
        return lifecycle.startDelivery(() -> reservation.start(batch), channel);
    }

    private void abandon(AcmeConsumer transport,
                         AcmeTransportBatch transportBatch,
                         Throwable failure) {
        try {
            transport.abandon(transportBatch);
        } catch (RuntimeException | Error abandonFailure) {
            failure.addSuppressed(abandonFailure);
        }
    }

    @Override
    public void drain() {
        draining.set(true);
        lifecycle.drain();
        AcmeConsumer current = consumer;
        if (current != null) {
            // Wake acquisition only; do not interrupt active settlement or checkpointing.
            current.stopAcquisition();
        }
    }

    @Override
    public void forceClose() {
        closed.set(true);
        draining.set(true);
        lifecycle.forceClose();
        Thread currentOwner = owner;
        if (currentOwner != null) {
            currentOwner.interrupt();
        }
        AcmeConsumer current = consumer;
        if (current != null) {
            current.forceClose();
        }
    }

    @Override
    public void close() {
        forceClose();
    }
}
```

`toMessageBatch` maps one envelope per transport record, preserving order. If a record cannot be mapped, the
mapper retains its metadata in an envelope and throws a `BatchDeliveryException` for the complete batch. Its outcomes
identify the unmappable records and the mapped siblings still awaiting dispatch, as described below.

`AcmeIncomingLifecycle` in this outline is a connector-specific helper. Its locked state machine must
atomically prevent new delivery starts during drain, track the supplied start operation, and publish the
returned `ConnectorDelivery`. Forced close marks the gate closed, interrupts an in-progress start, and cancels a
published delivery; a delivery that completes publication after close is cancelled before it is returned. The
`drain()`, `forceClose()`, and `deliveryFinished(...)` helper calls are non-throwing bookkeeping and unblock actions.

The placeholder `AcmeConsumer` lifecycle methods are assumed to be thread-safe and idempotent. A real connector must
serialize resource publication and cleanup so a resource published while close is in progress is closed exactly once.
`stopAcquisition()` must make `receive()` return normally or empty without disturbing active delivery settlement or
checkpointing. Forced cleanup must run every unblock action even when one fails, then aggregate and report failures.

`reserveDelivery()` blocks with bounded pending accounting. A transport that must keep polling for heartbeats should
use `tryReserveDelivery()` and perform maintenance when it returns empty. After acquiring data, it may retry
`reservation.tryStart(batch)` while retaining that exact transport delivery. Do not rebuild a retained batch between
attempts; the admission lease follows the original batch and subsets created with `MessageBatch.subset(...)`.
Repeated `tryReserveDelivery()` and `tryStart()` calls share one admission-timeout budget. Time spent acquiring the
transport data between reservation and start is excluded from that budget.

`ConnectorDelivery.await()` completes after the runtime's portable retry, drop, or dead-letter policy settles. If it
throws, do not acknowledge or commit the transport delivery. Either leave it available for transport redelivery or
apply a documented transport-specific negative acknowledgement. A connector that needs heartbeats while processing
can call timed `await(Duration)` and perform transport maintenance between waits.

If an `await` call is interrupted, the runtime restores the interrupt flag and throws `MessagingException` with the
`InterruptedException` as its cause; the connector still owns cancellation and transport settlement. Connector close
code invoked reentrantly from delivery processing must use `isCurrentThread()` to skip any connector-owned completion
wait that depends on the current delivery returning.

If transport-to-message mapping fails before dispatch, create a metadata-only envelope and call
`reservation.startFailed(batch, failure)`. A transport that must keep polling for heartbeats should instead retry
`reservation.tryStartFailed(batch, failure)` and perform maintenance whenever it returns empty. The runtime does not own
the native transport record or mapper, so it cannot repeat mapping. Bounded policies retain their configured
failure-attempt accounting. An unlimited policy treats the mapping failure as exhausted after its initial attempt so
`await()` always terminates; with `FAIL`, leave the transport delivery available for redelivery so the connector can map
it again.

When mapping fails before a safe payload can be retained, pass a connector-specific immutable metadata envelope only to
`startFailed` or `tryStartFailed`; its `entity()` may throw `MessagingException`. `MessageBatch` retains the envelope and
delivery lineage without reading the entity, while `payloads()` propagates the mapping failure if called. The runtime can
wrap the envelope in a `DeadLetterMessage` and route it to a local dead-letter envelope consumer; ordinary channel
emission still rejects it. An outgoing connector must either support this failed-mapping form or reject it before its
transport success point.

For a partially mapped native batch, pass a root-aligned `BatchDeliveryException`: use `FAILED` or `INDETERMINATE` for
unmappable items and `NOT_ATTEMPTED` for mapped siblings that have not reached application handlers. Never mark an
undispatched item `SUCCEEDED`. The runtime settles the failed subset first. Successful `DROP` or dead-letter settlement
then releases the `NOT_ATTEMPTED` subset into normal dispatch; `FAIL` or failed dead-letter routing terminates before
those deferred items run. Terminal batch outcomes remain aligned to the original retained batch so connectors can
settle native records by original index.

A normal return from `await()` may mean normal handler completion, `DROP`, or successful dead-letter delivery; all are
settled runtime outcomes and the complete source delivery may then be committed. The conservative outline above
abandons the complete transport batch on failure. A connector that supports partial settlement may inspect the terminal
`BatchDeliveryException`, which the runtime aligns to the original retained batch, and settle only `SUCCEEDED` items
while respecting transport ordering constraints such as contiguous committed prefixes. `FAILED`, `NOT_ATTEMPTED`, and
`INDETERMINATE` items remain unsettled. Treat an unstructured exception as indeterminate for the complete batch.

`ConnectorDelivery.close()` releases runtime admission capacity; it does not acknowledge the source. Closing it before
processing terminates requests cancellation, and capacity remains retained until processing actually stops. Commit,
acknowledge, negatively acknowledge, or abandon the transport delivery first, and only then close the lease.

`drain()` stops new acquisition but allows an acquired delivery to settle and checkpoint. `forceClose()` may run
concurrently with startup, readiness, polling, admission, or delivery processing and must promptly unblock all of them.
All close operations must be idempotent.

The runtime owns the incoming `run` virtual thread and delivery tasks. Do not create another executor for messaging
delivery. Transport libraries may still use their normal internal I/O threads. Different connector bindings and
channels can overlap, so shared native resources must be synchronized without coupling sibling connector lifecycles.

### 6. Implement an outgoing channel

`OutgoingChannel.start()` acquires binding-owned transport resources and returns only when sends can begin.
`sendBatch()` is synchronous: it must not return until the connector's documented external success point is reached.

```java
final class AcmeOutgoingChannel implements OutgoingChannel {
    private final AcmeOutgoingConfig config;
    private final AcmeLifecycle lifecycle = new AcmeLifecycle();

    AcmeOutgoingChannel(AcmeOutgoingConfig config) {
        this.config = config;
    }

    @Override
    public void start() {
        lifecycle.startInterruptibly(() -> AcmeProducer.open(config));
    }

    @Override
    public void sendBatch(MessageBatch<?> batch) {
        Objects.requireNonNull(batch);
        AcmeProducer current;
        try {
            current = lifecycle.beginSend();
        } catch (RuntimeException failure) {
            throw beforeAnyAttempt(batch, failure);
        }
        try {
            for (int i = 0; i < batch.size(); i++) {
                try {
                    // Await the transport acknowledgement or other documented success point.
                    current.sendAndAwait(batch.get(i));
                } catch (RuntimeException failure) {
                    throw afterItemFailure(batch, i, failure);
                }
            }
        } finally {
            lifecycle.endSend();
        }
    }

    private static BatchDeliveryException beforeAnyAttempt(MessageBatch<?> batch,
                                                            RuntimeException failure) {
        List<BatchItemOutcome> outcomes = new ArrayList<>(batch.size());
        for (int i = 0; i < batch.size(); i++) {
            outcomes.add(BatchItemOutcome.notAttempted(i));
        }
        return new BatchDeliveryException("Acme send failed before attempting the batch",
                                          failure,
                                          batch,
                                          outcomes);
    }

    private static BatchDeliveryException afterItemFailure(MessageBatch<?> batch,
                                                            int failedIndex,
                                                            RuntimeException failure) {
        List<BatchItemOutcome> outcomes = new ArrayList<>(batch.size());
        for (int i = 0; i < batch.size(); i++) {
            if (i < failedIndex) {
                outcomes.add(BatchItemOutcome.succeeded(i));
            } else if (i == failedIndex) {
                outcomes.add(BatchItemOutcome.indeterminate(i, failure));
            } else {
                outcomes.add(BatchItemOutcome.notAttempted(i));
            }
        }
        return new BatchDeliveryException("Acme send failed at batch index " + failedIndex,
                                          failure,
                                          batch,
                                          outcomes);
    }

    @Override
    public void forceClose() {
        lifecycle.forceClose();
    }

    @Override
    public void close() {
        lifecycle.close();
    }
}
```

`AcmeLifecycle` in this outline is a connector-specific helper, not a core API. Implement it with a lock and a
one-shot `NEW`, `STARTING`, `READY`, `CLOSED` state machine. It must publish or close a resource atomically when close
races startup, track startup and active-send owners, and make `forceClose()` unblock all of them. Repeated or concurrent
close calls must have one cleanup owner. Run every unblock/cleanup action even when one fails, then aggregate and throw
the failures. `beginSend()` must reject non-ready state before any transport attempt. `endSend()` is non-throwing
bookkeeping so it cannot mask a primary delivery failure.

The example reports an interrupted or failed item as indeterminate because the transport may have accepted it before
throwing. Use `BatchItemOutcome.failed` only when the transport proves the item did not reach its success point. For a
failure before any external attempt, construct one `NOT_ATTEMPTED` outcome per item as shown above. When the complete
batch outcome is unknown, construct one `INDETERMINATE` outcome per item. Connector-private helpers may encode these
transport-specific rules, then create `BatchDeliveryException` with the message, primary cause, original batch, and
aligned outcomes.

Preserve the original transport failure as the cause. Make send and startup paths interruptible; `forceClose()` itself
must run promptly to completion and perform every unblock action. Make normal and forced cleanup safe when invoked
concurrently with an active send.

### 7. Map transport messages and enforce limits

- Treat `headers()` as the portable, wire-eligible data plane. `localMetadata()` belongs only to the in-process message
  envelope: it may be retained when the runtime derives another local envelope, but a connector must never generically
  map or serialize it. Publishing a local metadata value requires an explicit application decision to redact, bound,
  and promote it to a portable header.
- Convert each incoming transport record to an immutable `Message<T>` and copy portable headers into globally ordered
  `MessageHeader` entries. Preserve duplicate names, exact spelling, typed values, and immutable binary snapshots when
  the transport exposes them.
- Reject or translate a null transport payload before creating its ordinary message envelope. If no safe payload can be
  retained after mapping fails, preserve native metadata in an immutable connector-specific envelope whose `entity()`
  throws `MessagingException`, and pass it only to `startFailed`.
- Use a connector-specific immutable `Message<T>` subtype when applications need native keys, offsets, destinations,
  protocol-defined properties, or other metadata. `MessageHeaderValue.NativeValue` is an opaque encoded escape hatch for a
  non-portable application header, not a replacement for connector metadata. Document which locally emitted messages
  are accepted by handlers requiring the subtype.
- Outgoing mapping must accept ordinary core `Message` instances; treat a connector-specific subtype as an optional
  richer view rather than a required input.
- Bound every incoming batch by `context.maxDeliveryMessages()` before acquisition. This stable limit includes the
  source channel and every transitively reachable route; it does not promise immediate capacity while other deliveries
  are active. Keep byte, frame, record, and transport request limits in connector configuration; the core runtime
  performs message-count admission only.
- Preserve message order and the exact `MessageBatch` identity through settlement. Use retained subsets rather than
  rebuilding batches during partial failure handling.
- Document null, duplicate, ordering, encoding, native-header, unsupported-value, and payload-type conversion rules.
  Reject an unsupported outbound header unless the connector defines an explicit translation; never silently
  stringify, reorder, or drop it.

The runtime owns portable delivery retry, `DROP`, and dead-letter routing. The connector still owns transport
reconnection, polling, acknowledgements, commits, negative acknowledgements, and checkpoints.
Do not add an independent application-delivery retry loop on top of the runtime policy.

### 8. Configure and exercise the connector

Connector defaults and channel overrides can be combined as follows:

```yaml
messaging:
  connector:
    orders-broker:
      type: example-acme
      endpoint: https://broker.example

  incoming:
    orders:
      connector: orders-broker
      destination: orders-in

  outgoing:
    validated-orders:
      connector: orders-broker
      endpoint: https://outbound-broker.example
      destination: orders-out
```

`orders-broker` names the configured connector instance, while `type: example-acme` selects its provider. The incoming
`orders` channel inherits the connector's endpoint. The outgoing `validated-orders` channel overrides that endpoint
for its connection only. Each channel supplies its own required `destination`.

Add a generated receiver or named emitter for each configured channel, start the Service Registry application, and
verify that the provider is discovered through the Service Registry on both the class path and module path.

### 9. Test the connector contract

At minimum, cover:

- provider type selection, named connector uniqueness, object and list forms, supported directions, typed common
  defaults and channel overrides, typed channel-name metadata, retained source configuration, required values, secrets,
  defensive copying and redaction, and direction rejection;
- Service Registry discovery and fresh, resource-free channel connections from every directional factory call; also
  prove that providers and configured connectors are not lifecycle resources, provider-registry shutdown does not
  close an unattached factory-created connection, and an attached connection is closed by its owning graph;
- incoming readiness, reserve-before-acquire ordering, message-count bounds, empty polls, ordering, immutable message
  snapshots, globally ordered duplicate and typed headers, immutable binary snapshots, exact case-sensitive names,
  oversize post-acquisition rejection, and release of every unused reservation exactly once;
- successful processing followed by transport commit, failed processing without commit, redelivery, drop, dead-letter
  completion, commit or checkpoint failure, and retention of admission through commit, nack, or abandonment;
- `tryReserveDelivery()` saturation and shared repeated-attempt timeout exhaustion, repeated-`tryStart()` budgets,
  transport maintenance while delivery runs, and capacity retention after early cancellation until processing stops;
- outgoing startup, the documented send-completion point, interruption, partial and indeterminate batch outcomes;
  verify ordinary core messages and optional connector-specific message subtypes;
- aligned indexes for `SUCCEEDED`, `FAILED`, `NOT_ATTEMPTED`, and `INDETERMINATE`, preserved primary and suppressed
  causes;
- one-shot start/run, close before start/run, rejected restart, graceful drain, final checkpointing, blocked startup and
  transport calls, drain/force-close while receive returns a buffered batch, late resource publication during
  `forceClose()`, and one shared result from concurrent cleanup;
- simultaneous sibling bindings, including shared-target framing and ordering where needed, with no client, delivery,
  or lifecycle state leaking between them;
- a real-transport integration test for every supported direction, including service discovery on the module path and
  shutdown with no leaked threads or transport resources.

Finally, document connector-specific configuration and completion semantics, record third-party dependencies and
licenses, and run the connector repository's unit, integration, dependency, copyright, and style checks.
