<!--@frontmatter
description: "Configure messaging connectors and implement a transport connector"
-->
# Messaging Connectors

## Overview

A connector links a named Helidon channel to a messaging system. An incoming connector reads from a broker
and delivers messages to a channel. An outgoing connector takes messages from a channel and sends them to a broker.
A single connector instance can serve both directions.

## Connectors

The [Helidon Extensions connector catalog](https://github.com/helidon-io/helidon-extensions/blob/main/extensions/messaging/README.md)
lists the independently versioned connectors. Import the BOM for the connector you use and add its artifact from
the `io.helidon.extensions.messaging.connectors` group.

### Kafka

Apache Kafka is “an open-source distributed event streaming platform”. [Apache Kafka](https://kafka.apache.org/)

Use `helidon-extensions-messaging-connectors-kafka` to consume records from Kafka topics or publish records to them.
Set the connector `type` to `helidon-kafka` and supply the broker addresses in `bootstrap-servers`. Use `topic` to
select the topic and `group-id` to select the consumer group for an incoming channel.

[Kafka setup and configuration](https://github.com/helidon-io/helidon-extensions/blob/main/extensions/messaging/kafka/modules/kafka/README.md) · [Runnable Kafka examples](https://github.com/helidon-io/helidon-extensions/blob/main/extensions/messaging/kafka/examples/README.md)

### Jakarta JMS

“Jakarta Messaging describes a means for Java applications to create, send, and receive messages via loosely coupled,
reliable asynchronous communication services.” [Jakarta Messaging 3.1](https://jakarta.ee/specifications/messaging/3.1/)

Use `helidon-extensions-messaging-connectors-jms` with a provider that supplies a `jakarta.jms.ConnectionFactory`.
Set the connector `type` to `helidon-jms`. The [configuration example](#configure-connectors) uses
`connection-factory` to select a named factory and binds the channels to JMS queues. The connector also supports topics.

The runnable examples use Apache Artemis. For Oracle WebLogic JMS, the standard Thin T3 client supplied with
[WebLogic Server 15.1.1](https://docs.oracle.com/en/middleware/standalone/weblogic-server/15.1.1/intro/compatibility.html) uses `jakarta.jms`.

[Jakarta JMS setup and configuration](https://github.com/helidon-io/helidon-extensions/blob/main/extensions/messaging/jms/modules/jms/README.md) · [Runnable Jakarta JMS examples](https://github.com/helidon-io/helidon-extensions/blob/main/extensions/messaging/jms/examples/README.md)

### Javax JMS

“The Java Message Service is a Java API that allows applications to create, send, receive, and read messages.”
[The Java EE Tutorial: Overview of the JMS API](https://docs.oracle.com/javaee/7/tutorial/jms-concepts001.htm)

Use `helidon-extensions-messaging-connectors-jms-javax` with a JMS 2.0 provider that supplies a `javax.jms.ConnectionFactory`.
Set the connector `type` to `helidon-jms-javax` and bind incoming or outgoing channels to the provider’s queues or topics.

The runnable examples use Apache Artemis with its JMS 2.0 client. For Oracle WebLogic JMS, the standard Thin T3 client
supplied with [WebLogic Server 14.1.2](https://docs.oracle.com/en/middleware/standalone/weblogic-server/15.1.1/intro/compatibility.html) uses `javax.jms`.

[Javax JMS setup and configuration](https://github.com/helidon-io/helidon-extensions/blob/main/extensions/messaging/jms-javax/modules/jms-javax/README.md) · [Runnable Javax JMS examples](https://github.com/helidon-io/helidon-extensions/blob/main/extensions/messaging/jms-javax/examples/README.md)

### Pulsar

“Pulsar is a multi-tenant, high-performance solution for server-to-server messaging.”
[Apache Pulsar overview](https://pulsar.apache.org/docs/next/concepts-overview/)

Use `helidon-extensions-messaging-connectors-pulsar` to consume from or publish to Pulsar topics. Set the connector
`type` to `helidon-pulsar` and supply the broker’s `service-url`. Use `topic` to select the topic. An incoming
channel uses its channel name as the subscription name unless you set `subscription-name`.

[Pulsar setup and configuration](https://github.com/helidon-io/helidon-extensions/blob/main/extensions/messaging/pulsar/modules/pulsar/README.md) · [Runnable Pulsar examples](https://github.com/helidon-io/helidon-extensions/blob/main/extensions/messaging/pulsar/examples/README.md)

## Configure connectors

Declare named connector instances under `messaging.connector`, then reference those names from external sources under
`messaging.incoming` and external sinks under `messaging.outgoing`. Each connector retains its typed common
configuration and applies channel-specific overrides when creating a channel connection.

First-party connectors from the Helidon Extensions repository use the `helidon-` prefix so they remain distinguishable
from third-party providers. For example, an application using the JMS connector can configure:

```yaml
messaging:
  connector:
    primary: # Name of this connector instance
      type: helidon-jms
      connection-factory: primary-jms # JMS ConnectionFactory registered under this name

  incoming:
    orders: # Logical channel used by @Messaging.ReceiveFrom("orders")
      connector: primary # Use the connector instance declared above
      destination: orders-in # JMS queue to read from
      destination-type: QUEUE

  outgoing:
    validated-orders: # Logical channel used by @Messaging.SendTo("validated-orders")
      connector: primary
      destination: orders-out # JMS queue to write to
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
See the [guide for your connector](#connectors) for its complete configuration.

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

Use the [annotation-processor setup](declarative.md#code-generation). It generates the configuration prototype and the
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

The runtime calls `IncomingChannel.run(context)` once on a virtual thread. Open the transport and call
`context.awaitRunning()` before receiving anything. If it returns `true`, repeat the following delivery cycle
until drain or forced close begins. The transport and lifecycle helpers in these excerpts belong to the connector.

#### Receive and settle one batch

Reserve capacity before calling `receive`. Once a delivery starts, keep its lease until the transport has
committed or abandoned that batch.

```java
private void receiveOne(IncomingConnectorContext context, AcmeConsumer transport) {
    try (var reservation = context.reserveDelivery()) {
        if (draining.get()) {
            return;
        }
        int limit = context.maxDeliveryMessages();
        var records = transport.receive(limit);
        if (records.isEmpty()) {
            return;
        }

        ConnectorDelivery delivery = null;
        try {
            if (records.size() > limit) {
                throw new MessagingRejectedException(context.channel(), MessagingRejectedException.Reason.OVERSIZED,
                                                     "Transport batch exceeds the reserved capacity");
            }
            delivery = mapAndStart(reservation, records);
            delivery.await();
            transport.commit(records);
        } catch (RuntimeException | Error failure) {
            if (delivery != null && failure instanceof MessagingException
                    && failure.getCause() instanceof InterruptedException) {
                delivery.cancel();
            }
            abandon(transport, records, failure);
            throw failure;
        } finally {
            if (delivery != null) {
                delivery.close();
                lifecycle.deliveryFinished(delivery);
            }
        }
    }
}
```

Here `abandon` asks the transport to release the batch for redelivery. If cleanup fails, the helper adds that
exception to the original failure as a suppressed exception.

`mapAndStart` uses the same reservation for normal and failed mapping. The mapper preserves record order and
reports a partial failure with a `BatchDeliveryException` aligned to the complete batch. It retains a metadata
envelope for each unmappable record.

```java
private ConnectorDelivery mapAndStart(ConnectorDeliveryReservation reservation, AcmeTransportBatch records) {
    MessageBatch<?> batch;
    try {
        batch = toMessageBatch(records);
    } catch (BatchDeliveryException failure) {
        return lifecycle.startDelivery(() -> reservation.startFailed(failure.batch(), failure));
    }
    return lifecycle.startDelivery(() -> reservation.start(batch));
}
```

#### Drain and forced close

Graceful drain stops new acquisition. If `receive` has already acquired records, it returns them and the delivery
cycle above finishes on its existing reservation, even if drain began during mapping. After the loop exits, `run`
flushes the final transport checkpoint and closes the consumer.

```java
@Override
public void drain() {
    draining.set(true);
    AcmeConsumer current = consumer;
    if (current != null) {
        current.stopAcquisition();
    }
}

@Override
public void forceClose() {
    draining.set(true);
    lifecycle.forceClose();
}
```

`stopAcquisition()` must wake a blocked receive and prevent future acquisition. A receive with no acquired records
returns empty. If the runtime rejects a new reservation with `SHUTDOWN`, exit the loop. Flush the final
checkpoint only on graceful drain. Skip it if the connector has been force-closed.

If forced close interrupts an active delivery wait, exit the receive loop after cancellation, abandonment,
and lease cleanup. Propagate unexpected interruptions.

The connector's `lifecycle.forceClose()` helper also unblocks startup, mapping or admission, and active settlement.
It tracks the owner thread and consumer as they become available. On forced close it marks the connector closed,
interrupts the owner, cancels any active delivery, and force-closes the transport. If startup publishes a consumer after forced
close, close it immediately. Make cleanup idempotent and attempt every unblock action even if one fails.

The connector's `lifecycle.startDelivery` helper coordinates both kinds of start with forced close. It records
the start under a lock, releases the lock while starting, then reacquires it to publish the handle. If forced close
wins the race, reject a new start or cancel a handle published late. Graceful drain permits a reserved start.

#### Admission and failure handling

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
`reservation.tryStartFailed(batch, failure)` and perform maintenance whenever it returns empty. Once the delivery
starts, the runtime applies the incoming channel's exhaustion disposition to the failed items after one attempt,
regardless of the retry call limit. Only the connector can repeat transport mapping. With `FAIL`, leave the
transport delivery available for redelivery so the connector can map it again.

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

`OutgoingChannel.start()` returns when the producer is ready to send. A successful `sendBatch()` returns only
after the batch reaches the connector's documented success point. This example sends one record at a time and
waits for the broker to acknowledge it before sending the next.

For example, suppose a producer sends three records. The broker acknowledges the first, the second times out
waiting for acknowledgment, and the third is never sent. Report outcomes in the original order:

| Record index | Outcome | Reason |
| --- | --- | --- |
| 0 | `SUCCEEDED` | The broker acknowledged the send. |
| 1 | `INDETERMINATE` | The broker might have accepted the record before the timeout. |
| 2 | `NOT_ATTEMPTED` | The loop stopped before sending this record. |

```java
@Override
public void sendBatch(MessageBatch<?> batch) {
    AcmeProducer producer;
    try {
        producer = lifecycle.beginSend();
    } catch (RuntimeException failure) {
        throw beforeAnyAttempt(batch, failure);
    }
    try {
        for (int i = 0; i < batch.size(); i++) {
            try {
                producer.sendAndAwait(batch.get(i));
            } catch (RuntimeException failure) {
                throw afterItemFailure(batch, i, failure);
            }
        }
    } finally {
        lifecycle.endSend();
    }
}
```

Both failure helpers construct a `BatchDeliveryException` with the original batch, the transport exception as its
cause, and one indexed outcome per record. `beforeAnyAttempt` marks every record `NOT_ATTEMPTED`.
`afterItemFailure` marks acknowledged records `SUCCEEDED` and later records `NOT_ATTEMPTED`. For the send that
threw, use `FAILED` only if the transport establishes that it failed before its success point. Otherwise use
`INDETERMINATE`. If the transport reports an unknown outcome for a whole batch, mark every record `INDETERMINATE`.

The connector's lifecycle helper makes the producer available after startup, rejects sends outside its active
lifetime, and tracks in-progress sends. `endSend()` releases that bookkeeping without throwing. Forced close must
promptly unblock startup and active sends. Coordinate resource publication and cleanup so concurrent close calls
and late startup completion close each resource exactly once.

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
