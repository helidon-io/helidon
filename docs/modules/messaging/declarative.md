<!--@frontmatter
description: "Typed channels, batching, and connectors for Helidon Messaging"
-->
# Helidon Messaging

## Overview

Helidon Messaging delivers messages over named, typed channels. A message carries a payload and can include headers.
A connector links a channel in your application to an external system such as a message broker.

Declare channels with annotations and named emitters. Helidon does most of the wiring at build time: it validates
annotated methods and generates registrations for consumers and named emitters. At startup, the runtime combines
those registrations with your configuration to build and validate the messaging graph.

For example, an order can reach a handler in three steps:

1. A producer sends the order to a JMS queue named `orders-in`.
2. The JMS connector reads the message from that queue and delivers it to the `orders` channel. The incoming
   channel configuration maps the broker destination (`orders-in`) to the channel name used in Java (`orders`).
3. Helidon calls the application's [receiver method](#receiving-messages), annotated with
   `@Messaging.ReceiveFrom("orders")`, to process the order.

A channel can have only one incoming connector binding, but application code can also send to it through a named
emitter. A processor can forward messages from another channel using `@Messaging.SendTo("orders")`. On the receiving
side, Helidon invokes each configured output in turn. For example, an order handler and an audit handler can both
receive from `orders`.

In the diagram, `primary` is the name of the JMS connector used in the YAML snippets.

![Java and YAML bindings for the orders channel: incoming connector, emitter, and processor inputs; receiver, processor, and outgoing connector outputs.](../../images/messaging/channel.svg)

To set this up, add the [Messaging dependencies](#maven-coordinates), configure [code generation](#code-generation), and
[configure a connector](connectors.md#configure-connectors) for your broker. See the
[configuration reference](#configuration-reference) for channel and graph settings. To build the graph manually
in Java, see the [Imperative API](imperative.md).

The default delivery and settlement contract is synchronous and at least once. For each delivery, required outputs are
invoked sequentially, and outputs completed before a later failure are not rolled back. Handlers and other
side-effecting code must therefore tolerate duplicate delivery. The `DROP` failure disposition explicitly opts into
discarding an exhausted incoming delivery.

> [!NOTE]
> Helidon Messaging is a preview feature. Its API is supported for external
> use and may change incompatibly between minor releases.

## Maven Coordinates

Add the messaging runtime and the configuration parser your application uses. The Helidon application parent or BOM
normally manages their versions. This example uses YAML:

```xml
<dependencies>
    <dependency>
        <groupId>io.helidon.messaging</groupId>
        <artifactId>helidon-messaging</artifactId>
    </dependency>
    <dependency>
        <groupId>io.helidon.config</groupId>
        <artifactId>helidon-config-yaml</artifactId>
    </dependency>
</dependencies>
```

Concrete Kafka, JMS, and Pulsar connector implementations are in the
[Helidon Extensions repository](https://github.com/helidon-io/helidon-extensions) and are consumed separately once
they are built against this core API. Their artifacts and connector-specific configuration documentation are versioned
there. See [Connectors](connectors.md#connectors) for the artifact and configuration for each connector.
The core runtime discovers connector providers through the Service Registry.

## Code generation

The examples below use `${helidon.version}` for the annotation processor and Maven plugin. Define that property
if your application does not inherit it from a Helidon application parent.

Configure the Helidon annotation-processor bundle on the compiler annotation processor path. The bundle includes the
Service Registry and declarative code generators, including messaging:

```xml
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-compiler-plugin</artifactId>
    <configuration>
        <annotationProcessorPaths>
            <path>
                <groupId>io.helidon.bundles</groupId>
                <artifactId>helidon-bundles-apt</artifactId>
                <version>${helidon.version}</version>
            </path>
        </annotationProcessorPaths>
    </configuration>
</plugin>
```

To generate the `ApplicationBinding` used below, also run the Service Registry application generator:

```xml
<plugin>
    <groupId>io.helidon.service</groupId>
    <artifactId>helidon-service-maven-plugin</artifactId>
    <version>${helidon.version}</version>
    <executions>
        <execution>
            <goals>
                <goal>create-application</goal>
            </goals>
        </execution>
    </executions>
</plugin>
```

By default, `@Service.GenerateBinding` creates an `ApplicationBinding` stub in the annotated class's package.
If the Maven plugin generates the full binding in a different package, `Main` uses the stub and the registry falls
back to runtime service discovery. To align the packages, set this POM property to the package of your annotated
`Main` class. For example, for `com.example.orders.Main`:

```xml
<properties>
    <helidon.codegen.package-name>com.example.orders</helidon.codegen.package-name>
</properties>
```

For the YAML example, add these directives to your application's `module-info.java`. The generated
`ApplicationBinding` references service descriptors in the HTTP and Metrics API modules, so the application
must read those modules as well.

```java
requires io.helidon.config.yaml;
requires io.helidon.http;
requires io.helidon.messaging;
requires io.helidon.metrics.api;
```

Add the connector module required by the chosen extension. Keep the YAML dependency on the compile path because
generated `ApplicationBinding` code references its parser. The code generator is a build-time dependency and does not
need a `requires` directive.

## Starting the application

Generate an application binding and start the Service Registry. The registry discovers the generated messaging
registrations and connector providers, validates the complete topology, and starts the graph:

```java
@Service.GenerateBinding
public final class Main {
    private Main() {
    }

    public static void main(String[] args) {
        ServiceRegistryManager.start(ApplicationBinding.create());
    }
}
```

`ServiceRegistryManager.start()` returns after startup. In a standalone consumer, keep `main` waiting for a
shutdown signal because messaging's virtual threads alone do not keep the JVM alive. A running Helidon WebServer
already keeps the JVM alive.

## Creating messages

`Message<T>` contains a required, non-null payload and immutable, ordered portable headers:

```java
Message<Order> message = Message.builder(order)
        .header("order-id", "ORD-123")
        .header("tenant", tenant)
        .addHeader("category", "electronics")
        .addHeader("category", "sale")
        .header("attempt", MessageHeaderValue.IntegerValue.create(3))
        .build();
```

`Message.builder()` and `Message.builder(payload)` return the generated `MessageConfig.Builder<T>`.
Use `build()` to create an immutable message, or `buildPrototype()` to retain its construction options as a
`MessageConfig<T>` snapshot. Its `headers()` and `localMetadata()` accessors expose an immutable list and map,
respectively. The generated builder accumulates these collections without copying them on each entry update;
snapshots are taken when building. The payload is retained by reference; header and local-metadata changes on the
builder do not affect previously built messages or snapshots. Connector-specific implementations can continue to
implement `Message<T>` directly.

Whole-value `headers(...)` and `localMetadata(...)` setters replace the respective collection, including overloads
accepting `MessageHeaders`, `MessageMetadata`, or their builder callbacks and suppliers. `from(...)` follows the
standard generated collection semantics: existing explicit header entries are retained and incoming entries are
appended; metadata maps are merged with incoming values replacing matching keys. When copying another builder,
its untouched collection defaults do not overwrite explicitly modified destination collections. Use a fresh builder
such as `MessageConfig.builder(snapshot)` for an independent copy of a prototype.

Use `Message.create(order)` when no headers are needed. Header names are exact and case-sensitive.
In the table, `headers` is the `MessageHeaders` returned by `message.headers()`.

| Operation | API | Behavior |
| --- | --- | --- |
| Set a header | `builder.header(name, value)` | Replaces all entries with that name with one value. |
| Add another value | `builder.addHeader(name, value)` | Appends an entry and keeps earlier values with the same name. |
| Look up a typed value | `headers.first(name)`, `headers.last(name)` | Selects the first or last matching value. For `category` above, these are the text values `electronics` and `sale`. |
| Read all values for a name | `headers.all(name)` | Returns every matching value in insertion order. |
| Read a text header | `message.header(name)` | Returns the last value as text, or an empty optional if absent. Throws if the last value has another type. |
| Iterate all entries | `headers.entries()` | Preserves insertion order across all names, including duplicates. |
| Group values by name | `headers.valuesByName()` | Groups matching values together. Use `entries()` when order across names matters. |

Name lookups share a lazily built immutable index. Forwarding or iterating the ordered entries does not build it.
Header values can be null, text, immutable binary, boolean, integer, decimal, 32- or 64-bit floating point,
timestamp, UUID, or opaque connector-encoded values. `MessageHeader.create(name, value)` accepts the corresponding
Java types, including boxed numbers. Use the `MessageHeaderValue` overload for explicit null and opaque values.

`localMetadata()` is a separate, immutable, exact-name map for values that follow the message envelope only inside the
current process. It uses the same closed `MessageHeaderValue` value model, but it is single-valued and is never exposed through
`@Messaging.HeaderParam` or generically mapped by an outgoing connector:

```java
Message<Order> local = Message.builder(order)
        .localMetadata("application.processing.started", MessageHeaderValue.TimestampValue.create(Instant.now()))
        .build();
```

A new message starts with empty local metadata unless its builder or implementation explicitly copies a snapshot. To
publish a value, the application must explicitly redact and bound it and then add it as a portable header or payload
field.

`MessageHeaders` and `MessageMetadata` are sealed read-only interfaces. Sealing prevents lambda implementations, which
cannot provide the required value equality, and keeps immutable snapshots and metadata-safe `toString()` behavior
under Helidon control. Their factories and builders are the only construction path.

## Receiving messages

A receiver is a method Helidon calls when messages arrive on a named channel.

Declare it on a concrete [Service Registry service](../injection/injection.md). A terminal receiver returns `void`:

```java
@Service.Singleton
final class OrderHandler {
    @Messaging.ReceiveFrom("orders")
    void receive(Order order) {
        // Process one order.
    }
}
```

The primary method parameter can expose one of three views of a delivery:

| Parameter | Invocation |
| --- | --- |
| `T` | Once for each message, with its payload. |
| `Message<T>` | Once for each message, with its immutable envelope and portable headers. |
| `MessageBatch<T>` | Once for the complete, ordered delivery batch (see [Batching](#batching)). |

Connector-specific immutable `Message` subtypes, such as the Kafka and JMS message types, can also be declared for
messages originating from that connector. A default message emitted locally does not satisfy a handler that requires
one of those subtypes. In a multi-parameter method, a payload is identified with `@Messaging.Entity`. This explicit
marker selects the payload view even when the parameter type implements `Message`; only an unannotated `Message<T>` or
connector-specific subtype selects the envelope view. Other parameters use `@Messaging.HeaderParam`. Header names are
exact and case-sensitive:

| Parameter type | Selected value | When absent |
| --- | --- | --- |
| `String` | Last value, which must be `MessageHeaderValue.TextValue` | Delivery fails |
| `Optional<String>` | Last value, which must be text when present | `Optional.empty()` |
| `MessageHeaderValue` | Last value of any kind | Delivery fails |
| `Optional<MessageHeaderValue>` | Last value of any kind | `Optional.empty()` |
| `List<MessageHeaderValue>` | Immutable list of all matching values in message-entry order | Empty list |

An explicit `MessageHeaderValue.NullValue` is present data, including as
`Optional.of(MessageHeaderValue.NullValue.create())`. Header values are never converted automatically. A handler can
declare at most one header parameter for each exact name:

```java
@Messaging.ReceiveFrom("orders")
void receive(@Messaging.Entity Order order,
             @Messaging.HeaderParam("tenant") String tenant,
             @Messaging.HeaderParam("order-id") Optional<String> orderId,
             @Messaging.HeaderParam("attempt") MessageHeaderValue attempt,
             @Messaging.HeaderParam("routing") Optional<MessageHeaderValue> routing,
             @Messaging.HeaderParam("category") List<MessageHeaderValue> categories) {
    // Process one order and its selected headers.
}
```

Several services can receive from the same channel. Each receiver is a required output, so the delivery succeeds only
after all of them succeed. One service cannot declare two receivers for the same channel.

## Processing messages

A processor transforms each input message into one result, much like Java’s `Stream.map` transforms each element.
Use `@Messaging.ReceiveFrom` and `@Messaging.SendTo` to declare the input and output channels, then write the
transformation as a synchronous Java method.

![A processor receives an Order from the orders channel and returns a Receipt for the receipt channel.](../../images/messaging/processor.svg)

Suppose a message on `orders` has the text header `order-id: ORD-123`. The following examples show two alternatives
for the same processor.

Return the validated `Order` when only the payload is needed downstream. Helidon wraps it in a new message,
so the receiver on `validated-orders` gets the order with no headers.

```java
@Messaging.ReceiveFrom("orders")
@Messaging.SendTo("validated-orders")
Order validate(Message<Order> incoming) {
    return validateOrder(incoming.entity());
}
```

To keep the order ID, return a `Message<Order>` and copy the header into it. With the same input, the receiver on
`validated-orders` now gets the validated order with `order-id: ORD-123`.

```java
@Messaging.ReceiveFrom("orders")
@Messaging.SendTo("validated-orders")
Message<Order> validate(Message<Order> incoming) {
    var result = Message.builder(validateOrder(incoming.entity()));
    incoming.header("order-id").ifPresent(id -> result.header("order-id", id));
    return result.build();
}
```

A processor return type that implements `Message` is always treated as an envelope. To produce a message-valued
payload `P`, wrap it in an outer `Message<P>`. Asynchronous
return types and reactive publishers are not supported.

## Sending messages

An `Emitter<T>` lets application code send messages with payloads of type `T` to a named channel.

**Valid injection.** Specify exactly one named channel and a concrete payload type. This service can send
`Order` messages to the `orders` channel:

```java
@Service.Singleton
final class OrderPublisher {
    @Service.Inject
    @Service.Named("orders")
    Emitter<Order> orders;
}
```

**Rejected at build time.** Replacing the field above with this declaration leaves the payload type unknown.
Helidon rejects wildcard types, raw emitters, and unresolved type variables during code generation.

```java
@Service.Inject
@Service.Named("orders")
Emitter<?> orders;
```

### Emitter overloads

Java selects the overload from the declared emitter and argument types. With the injected `Emitter<Order>` above,
each line below sends one delivery:

```java
void sendExamples(Order order, Message<Order> message, MessageBatch<Order> batch) {
    orders.emit(order);   // Wraps the payload in a new message with no headers.
    orders.emit(message); // Sends the supplied envelope with its headers and metadata.
    orders.emit(batch);   // Sends the entire ordered batch as one delivery.
}
```

If a `Message` or `MessageBatch` object is itself the intended payload and a structural overload would otherwise apply,
make the nesting explicit with an outer message, for example `emitter.emit(Message.create(messagePayload))`. All three
overloads reject null; an uncast null literal is ambiguous among the overloads, so use a typed variable or cast when
validating null handling.

Emitter calls are synchronous. A successful return means every required local receiver, processor route, and outgoing
connector completed. The target channel must have at least one receiver or configured outgoing connector.

## Batching

A `MessageBatch<T>` is an ordered group of one or more messages delivered together on a channel.
Batching can substantially improve throughput when a connector supports bulk reads or writes. An incoming connector
can fetch several records in one broker request, and an outgoing connector can send several in one request.
In both cases, the messages share the cost of a network round trip.

Sending a single payload or message creates a one-item batch.
To send two orders together through an `Emitter<Order>` named `orders`:

```java
MessageBatch<Order> batch = MessageBatch.create(List.of(firstMessage, secondMessage));
orders.emit(batch);
```

![Three orders arrive in one batch. A per-message receiver is called for A, then B, then C. A batch receiver is called once with all three.](../../images/messaging/batching.svg)

Choose the receiver parameter to match the work. If you process each order independently, accept `Order` or
`Message<Order>` and Helidon calls the method once per item. If your store supports bulk writes, accept
`MessageBatch<Order>` so the store can send one bulk request instead of a separate request for each order:

```java
@Messaging.ReceiveFrom("orders")
void storeOrders(MessageBatch<Order> batch) {
    orderStore.saveAll(batch.payloads());
}
```

A batch receiver returns `void` and cannot use `@Messaging.SendTo`.

`payloads()` initializes an immutable payload snapshot lazily. Calls that overlap before publication may each read every
message entity; message accessors must therefore support repeated concurrent invocation and return stable values.
The first successfully published snapshot is retained and returned to every successful caller. A failed candidate is not
retained, so a later call can retry.

A batch alone does not make the bulk write atomic. When batch delivery fails,
`BatchDeliveryException` describes each item as `SUCCEEDED`, `FAILED`, `NOT_ATTEMPTED`, or `INDETERMINATE`.

## Failure handling

For a configured incoming connector channel, use `@Messaging.OnFailure` on a receiver or set
`messaging.incoming.<channel>.failure` in configuration. The policy covers the entire delivery, including other
receivers on the same channel and downstream outputs. If several receivers declare a policy, their effective
policies must agree.

When retries are exhausted, the default `FAIL` disposition propagates the failure and leaves the transport delivery
unsettled. Choose `DROP` to discard failed messages or `DEAD_LETTER` to route them to another channel. Calls to a
local `Emitter` return delivery failures directly. For programmatic configuration, see
[Configuring an incoming failure policy](imperative.md#configuring-an-incoming-failure-policy).

### Retry

Use retry for a delivery that might succeed on a later attempt. For example,
`@Messaging.OnFailure(maxAttempts = 3, retryDelay = "PT0.25S")` allows up to three attempts **including the first**
and waits 250 milliseconds before the first retry.

Messaging uses `io.helidon.faulttolerance.Retry`. Its shared messaging default allows `Integer.MAX_VALUE` calls
with a one-second initial delay, factor-two exponential backoff, a one-minute maximum delay, and an overall timeout
of about 292 years. The annotation's `maxAttempts = 0` keeps the default call limit.

To override retry in configuration, set `failure.retry` on the incoming channel. It accepts the fault tolerance
options `calls`, `delay`, `delay-factor`, `jitter`, `jitter-factor`, `max-delay`, `overall-timeout`, and
`enable-metrics`. An explicit `retry` replaces the declared retry instance as a whole. Omitted options use the
fault tolerance defaults, including three calls, a 200-millisecond initial delay, and a one-second overall timeout.
Without a `retry` override, the runtime uses the receiver's declared retry policy or the shared messaging default.

Messaging retries `RuntimeException` by default and never retries `Error` or `MessagingRejectedException`. For a
structured batch failure, the runtime uses the application cause to decide whether to retry the failed subset.
Failed and deferred subsets share the original delivery's overall timeout. A transport mapping failure reported
through `startFailed` or `tryStartFailed` is exhausted after the first attempt because only the connector can repeat
the mapping.

### Drop

Choose `DROP` when discarding a failed message is acceptable. The runtime logs the failure and marks the failed
items as settled. After `ConnectorDelivery.await()` returns successfully, the incoming connector can acknowledge
or commit the delivery to the broker. This example makes one attempt and drops the message if it fails:

```yaml
messaging:
  incoming:
    orders:
      connector: primary
      destination: orders-in
      destination-type: QUEUE
      failure:
        retry:
          calls: 1
        on-exhausted: DROP
```

Configuration selects the retry instance, exhaustion disposition, and dead-letter target independently. Here,
`calls: 1` disables retries. Selecting `DROP` also clears any dead-letter target inherited from an annotation.

### Dead-letter queue (DLQ)

Choose `DEAD_LETTER` when failed messages need to be inspected or processed separately. Helidon routes a
`DeadLetterMessage<T>` containing the original envelope to a distinct logical channel. That channel can have a local
receiver, as below, or an outgoing connector bound to a broker queue. The source delivery settles only after
dead-letter delivery succeeds.

![Order A succeeds. After order B fails on all three attempts, Helidon routes it to orders-dlq. Once that delivery succeeds, order C proceeds normally.](../../images/messaging/dead-letter.svg)

```java
@Messaging.ReceiveFrom("orders")
@Messaging.OnFailure(
        retryDelay = "PT0.25S",
        maxAttempts = 3,
        onExhausted = FailureDisposition.DEAD_LETTER,
        deadLetterChannel = "orders-dlq")
void receive(Order order) {
    process(order); // Throws IllegalArgumentException for an invalid order.
}

@Messaging.ReceiveFrom("orders-dlq")
void deadLetter(DeadLetterMessage<Order> failed) {
    System.err.printf("Order from %s failed after %d attempts%n",
                      failed.sourceChannel(), failed.attempts());
}
```

The target channel must have an output and use the source payload type. Local receivers on the target must accept
`DeadLetterMessage<T>` or a compatible `Message<T>` envelope. Dead-letter routes cannot form cycles. Helidon validates
these constraints before the graph starts. The failure policy represents the target as an optional `DeadLetterConfig`.

Portable dead-letter headers contain the source channel and attempt count. Failure type and message are stored in the
dead-letter envelope's `localMetadata()` under `FAILURE_TYPE_METADATA` and `FAILURE_MESSAGE_METADATA`; the convenience
accessors `failureType()` and `failureMessage()` read those values. The original message's other local metadata is
retained, but a connector never maps local metadata to the wire. Failure diagnostics may expose sensitive implementation
details or unbounded exception text. To publish them, a local dead-letter consumer must create a new message with
explicitly redacted and bounded application headers.

## Execution limits

Execution limits bound how much work can accumulate when producers send messages faster than a channel can process
them. In Reactive Streams, a subscriber applies backpressure by requesting only as many elements as it can receive
with `Subscription.request(n)`. Helidon checks the channel’s available capacity on each send.
When capacity runs out, a send can wait for space or fail.

Each channel processes one delivery at a time. If its handler is busy, `queue-capacity` limits how many additional
deliveries the channel can accept into its queue. A batch takes one queue slot, but each message in the batch
counts toward `max-in-flight-messages`. For incoming connectors, that count includes deliveries still awaiting
transport settlement.

Set defaults under `messaging` and override them for a channel under `messaging.incoming.<channel>.execution` or
`messaging.outgoing.<channel>.execution`.

```yaml
messaging:
  queue-capacity: 0
  max-pending-admissions: 64
  max-pending-messages: 1024
  max-in-flight-messages: 1024
  admission-timeout: PT5S
  shutdown-timeout: PT10S

  incoming:
    orders:
      connector: primary
      destination: orders
      execution:
        queue-capacity: 32
```

![An open valve admits orders. At 1,024 messages in flight, the inlet closes while the handler continues to drain the channel.](../../images/messaging/execution-limits.svg)

In this example, channels use no internal queue by default, while `orders` can queue up to 32 deliveries.
A batch larger than the 1,024-message in-flight limit is rejected immediately with reason `OVERSIZED`.
When the queue is full or the next batch would exceed the remaining in-flight capacity, a top-level `emit` call
can wait. Waiting callers and open connector reservations share the per-channel limits of 64 pending admissions
and 1,024 pending messages. If those limits are exhausted or the dispatcher is too busy to register the caller,
`emit` throws `MessagingRejectedException` with reason `SATURATED`. After the five-second admission timeout expires,
the caller gets `TIMEOUT` if the dispatcher still cannot admit the delivery when it rechecks. The timeout applies
only to admission.

A handler that emits synchronously to another channel cannot wait for capacity there. If that channel cannot
start the delivery immediately, the nested call fails with `SATURATED`.

If a logical channel appears in both maps, its incoming configuration supplies the execution overrides. Unconfigured
fields inherit the root settings; they do not fall back to the outgoing entry. A channel without either connection
configuration uses the root settings.

Admitted deliveries execute sequentially in FIFO order within each channel, so messaging methods handling that channel
are never invoked concurrently. Different channels have independent dispatchers, so deliveries on different channels
may execute at the same time. `shutdown-timeout` is configured only under `messaging` and applies only to shutdown or
failed-startup rollback; it does not bound connector startup or readiness. Configure transport connection
and startup limits on the connector. Capacity, timeout, cancellation, and shutdown admission failures are reported as
`MessagingRejectedException` with a typed reason.

Every delivery runs with a Helidon context. A local emitter captures the caller's active context, or creates a fresh
one when none is active. Connector and stream-source deliveries always receive a fresh context; connector deliveries
never inherit a context accidentally bound to the connector source thread. Synchronous processors, routes, handlers,
interceptors, retries, dead-letter routing, and outgoing sends retain the same delivery context.

Synchronous work moved to a directly created child thread retains delivery ancestry when that thread inherits
thread-local state. Its emissions use nested admission, so an emission back into any channel already on the active path
fails instead of waiting on the parent delivery. Existing executor workers, common-pool tasks, and threads that disable
inheritable state do not retain this ancestry and are indistinguishable from unrelated top-level callers. A handler
must not wait for such work to emit to a channel on the handler's active delivery path; without an admission timeout,
the parent and child could otherwise wait indefinitely.

For generated receiver and emitter examples, see `ChannelMessagingTypes.java` in the
[declarative messaging acceptance tests](https://github.com/helidon-io/helidon/tree/helidon-27.x/declarative/tests/messaging).

## Configuration reference

- [Messaging graph](../../config/io.helidon.messaging.MessagingGraph.md)
- [Channel execution](../../config/io.helidon.messaging.MessagingExecutionConfig.md)
- [Failure policy](../../config/io.helidon.messaging.MessagingFailureConfig.md)
- [Incoming connector](../../config/io.helidon.messaging.spi.MessagingIncomingConfig.md)
- [Outgoing connector](../../config/io.helidon.messaging.spi.MessagingOutgoingConfig.md)
