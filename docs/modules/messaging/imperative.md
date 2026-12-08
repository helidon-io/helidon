<!--@frontmatter
description: "Build and run a messaging graph in Java"
-->
# Imperative API

The imperative API builds and owns a typed messaging graph directly in Java. It uses the
`helidon-messaging` runtime dependency but does not require messaging code generation.
Both imperative builders and declarative registrations produce `MessagingConfig` and use the same graph assembly
and lifecycle. `MessagingGraph.builder()` returns a `MessagingConfig.Builder`, which can also load configuration with
`.config(config.get("messaging"))`.

During declarative setup, the configuration provider combines the root configuration, owning Service Registry, and
consumer and emitter registrations into a typed `MessagingConfig`. `ChannelRegistry` receives that configuration and
builds the graph with `config.build()`. Delivery and failure handling use typed objects rather than configuration-tree
lookups.

## Building and running a graph

A messaging graph connects named channels to the code that processes their messages. In this example, an emitter
sends `"hello"` to the `input` channel. A processor converts the payload to uppercase and sends it to the
`output` channel, where a sink prints `HELLO`.

```java
MessagingChannel<String> input = MessagingChannel.create("input", String.class);
MessagingChannel<String> output = MessagingChannel.create("output", String.class);

MessagingConfig.Builder builder = MessagingGraph.builder()
        .channel(input)
        .channel(output)
        .messageProcessor(input, output, message -> {
            var result = Message.builder(message.entity().toUpperCase());
            message.header("order-id").ifPresent(id -> result.header("order-id", id));
            return result.build();
        })
        .messageSink(output, message -> System.out.println(message.entity()));

try (MessagingGraph graph = builder.build()) {
    graph.start();

    Emitter<String> emitter = graph.emitter(input);
    emitter.emit(Message.builder("hello")
                         .header("order-id", "ORD-123")
                         .build());
}
```

`MessagingChannel<T>` is a typed logical channel handle. Create it with `MessagingChannel.create`, using `Class<T>` for
a simple payload type or `GenericType<T>` to retain a parameterized payload type. Register each handle with
`builder.channel(handle)` before adding sources, sinks, or routes that use it. `build()` freezes and validates the
topology, and `start()` must complete before an emitter can emit.

Create a fresh builder for every graph. After a build attempt, successful or failed, do not reuse the builder or its
configuration to build another graph. A `buildPrototype()` snapshot taken before the attempt shares the same streams
and channel connections, so it cannot be used to build a second graph.

## Build a topology

The builder supports these elements:

| Method | Purpose |
| --- | --- |
| `channel` | Register a typed `MessagingChannel<T>` handle. |
| `payloadSource` | Feed payloads from a graph-owned `Stream`. |
| `messageSource` | Feed message envelopes from a graph-owned `Stream`. |
| `route` | Forward a batch unchanged between channels of the same payload type. |
| `payloadProcessor` | Transform each payload; input headers are not propagated. |
| `messageProcessor` | Transform each message and explicitly control the resulting headers. |
| `payloadSink` | Consume each payload. |
| `messageSink` | Consume each message envelope. |
| `batchSink` | Consume a complete batch once. |
| `incomingChannel` | Add a graph-owned `IncomingChannel` as a source. |
| `outgoingChannel` | Add a graph-owned `OutgoingChannel` as a required output. |

Every channel must have at least one output. Synchronous routing cycles are rejected. A channel can have at most one
stream source, and downstream paths from distinct stream sources cannot converge.

Use the builder to register connectors and configure their incoming and outgoing channels.
The built graph exposes typed emitters for application-originated input and owns registered streams and channel
connections. It manages channel startup, incoming delivery admission, draining, and shutdown. Generated consumer
registrations contribute annotation-based `@Messaging.OnFailure` policies to the same graph.

For example, the Kafka extension provides typed configuration for both directions:

```java
KafkaConnector kafka = KafkaConnector.builder()
        .name("primary")
        .addBootstrapServer("localhost:9092")
        .build();

MessagingChannel<String> orders = MessagingChannel.create("orders", String.class);
MessagingChannel<String> outgoing = MessagingChannel.create("outgoing", String.class);

KafkaIncomingConfig ordersConfig = KafkaIncomingConfig.builder()
        .connector(kafka.name())
        .channelName(orders.name())
        .execution(execution -> execution.maxInFlightMessages(64))
        .topic("orders")
        .groupId("inventory-service")
        .build();
KafkaOutgoingConfig outgoingConfig = KafkaOutgoingConfig.builder()
        .connector(kafka.name())
        .channelName(outgoing.name())
        .topic("orders")
        .build();

MessagingConfig.Builder builder = MessagingGraph.builder()
        .channel(orders)
        .channel(outgoing)
        .addConnector(kafka)
        .incoming(Map.of(orders.name(), ordersConfig))
        .outgoing(Map.of(outgoing.name(), outgoingConfig))
        .messageSink(orders, message -> System.out.println(message.entity()));

try (MessagingGraph graph = builder.build()) {
    graph.start();
    graph.emitter(outgoing).emit(Message.create("new order"));
    // Keep the graph running for the application's lifetime.
}
```

The configured `KafkaConnector` supplies the shared bootstrap servers. The graph reads execution overrides from the
typed configurations, then asks the connector to create fresh channel connections whose resources belong to the graph.

## Configuring an incoming failure policy

Pass a `MessagingFailureConfig` to the incoming channel configuration builder's `failure(failure)` method.
For example, to drop a delivery after one failed attempt:

```java
Retry retry = Retry.builder().calls(1).build();
MessagingFailureConfig failure = MessagingFailureConfig.builder()
        .retry(retry)
        .onExhausted(FailureDisposition.DROP)
        .build();
```

`MessagingIncomingConfig.failure()` exposes the configured `retry`, `onExhausted`, and `deadLetter` options.
The runtime uses the supplied `Retry` instance directly. When building a `FailurePolicy`, pass it to
`FailurePolicy.Builder.retry`. Use `applyOn` and `skipOn` on the retry builder to select which exceptions to retry.

## Emitting batches

The same `Message<T>`, `MessageBatch<T>`, and `Emitter<T>` contracts are used by both APIs:

```java
MessageBatch<String> batch = MessageBatch.create(List.of(
        Message.create("first"),
        Message.builder("second").header("order-id", "ORD-123").build()));

graph.emitter(input).emit(batch);
```

Payload and message-envelope overloads create singleton batches. The batch overload preserves the supplied delivery
boundary. All emitter calls wait for end-to-end completion. A partial or indeterminate failure throws
`BatchDeliveryException` with an outcome aligned to every original item.

## Configuring execution and lifecycle

Configure graph-wide defaults directly on the graph builder:

```java
MessagingConfig.Builder builder = MessagingGraph.builder()
        .queueCapacity(32)
        .maxInFlightMessages(256)
        .shutdownTimeout(Duration.ofSeconds(10));
```

Set sparse `MessagingExecutionConfig` overrides on the typed incoming or outgoing configuration, as in the Kafka
example above. Register that configuration in the graph's corresponding map so the runtime can apply its admission
and message limits. Unconfigured fields inherit the graph defaults; if both directions name the same logical channel,
only the incoming entry supplies overrides. The shutdown timeout is configured only on the graph. Delivery remains
sequential within every channel, while different channels may execute concurrently.

Closing a running graph stops new external admission, drains admitted work, and closes graph-owned streams and
connections. A failed build also closes registered resources. Failures from asynchronous stream sources are reported
when the graph closes.

An imperative emission has the same at-least-once behavior as a declarative emission: for each delivery, outputs run
sequentially, the first failure prevents later outputs from running, and earlier outputs are not rolled back. Retrying
an unsuccessful or indeterminate delivery can therefore produce duplicates.
