<!--@frontmatter
description: "Helidon OpenTelemetry Support"
-->
# OpenTelemetry

> [!NOTE]
> Helidon support for OpenTelemetry configuration and semantic conventions as
> described below is currently an [`@Features.Preview`][preview-feature]
> feature. We intend to support it going forward, but we might change its
> external API and behavior in backward-incompatible ways across dot releases.

## Overview

Helidon supports OpenTelemetry in several important ways:

- Implements the [neutral Helidon tracing API](../tracing.md) using
  OpenTelemetry
- Allows users to assign OpenTelemetry settings as follows:
  - Declaratively, using Helidon config under the top-level `telemetry` config
    key
  - Programmatically, using the OpenTelemetry SDK API and the Helidon
    OpenTelemetry API
- Conforms to the [OpenTelemetry semantic conventions][opentelemetry-se] for
  automatically-created spans and metrics for HTTP requests
- Allows [publishing Helidon metrics][publishing-helid] to backend systems using
  OTLP using the optional native OTLP publisher or the Micrometer metrics provider.

OpenTelemetry models observability as a set of [*signals*][signals].

Each signal—for example metrics, tracing, and logging—is an origin of monitoring
data, and each has configurable settings which control its behavior.

Helidon’s config support for OpenTelemetry has certain config attributes which
apply to OpenTelemetry as a whole, others which pertain to individual signals,
and still more which describe lower-level elements within a signal.

The Helidon OpenTelemetry configuration format, the Helidon OpenTelemetry API,
and this documentation all follow this hierarchy:

- [Top-level telemetry](#configuration-options)
  - [Resource attributes](#resource-attributes)
  - Signals
    - [Tracing](#tracing-configuration)
    - [Metrics](#metrics-configuration)
    - [Logging](#logging-configuration)

This document describes how to configure each level in the hierarchy and covers
general topics related to Helidon’s support of OpenTelemetry.

## API

There are *two* APIs that might be useful to developers working with
OpenTelemetry:

- The Helidon OpenTelemetry API - useful for mapping configuration sources to
  Helidon builders and, ultimately, OpenTelemetry objects.
- The OpenTelemetry API - useful for creating OpenTelemetry objects apart from
  Helidon configuration sources.

The types in the Helidon OpenTelemetry API correspond closely to the
configuration structures described in later sections of this document.
Application code can use Helidon OpenTelemetry builders to prepare and construct
each of the configurable entities to ultimately prepare an `OpenTelemetry`
instance set up according to the application’s needs.

That said, application code can equally well use the OpenTelemetry API and its
builders to prepare the `OpenTelemetry` instance.

Applications could even use both APIs together, reading configuration to
construct a Helidon builder and then adding to that builder OpenTelemetry
objects created separately using the OpenTelemetry API.

The [Helidon OpenTelemetry API Javadoc][helidon-opentele] page lists the various
types developers can use to prepare OpenTelemetry objects programmatically. As a
starting point, the [`OpenTelemetryConfig`][opentelemetrycon] interface and its
[`Builder`][builder] represents the top-level configuration for OpenTelemetry.
Their Javadoc contains links to other types that compose the top-level object,
and so on.

Later sections in this document also describe the configuration settings
available.

The [OpenTelemetry SDK documentation][opentelemetry-sd] explains its API.

> [!NOTE]
> Many applications do not need to use either the Helidon OpenTelemetry API or
> the OpenTelemetry API directly. They can instead rely completely on
> declarative Helidon configuration of OpenTelemetry.

### Application Instance

Typically, an application uses the same `OpenTelemetry` instance throughout its
execution. Helidon exposes the application `OpenTelemetry` instance and the
corresponding application `Tracer` through the service registry.

In most cases, an application that prepares OpenTelemetry programmatically and
then bypasses Helidon’s OpenTelemetry ownership should initialize both of those
before either contract is requested from the registry, as shown in the
following example.

Setting the service-registry `OpenTelemetry` and `Tracer` instances in Helidon:

```java
import java.util.Map;

import io.helidon.service.registry.Services;
import io.helidon.tracing.Tracer;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;

// Application code using the OpenTelemetry API or the Helidon OpenTelemetry API or both.
OpenTelemetry customOpenTelemetry = prepareOpenTelemetry();

// App code to build any tags to be applied to every span.
Map<String, String> tags = prepareTags();

GlobalOpenTelemetry.set(customOpenTelemetry);
Services.set(OpenTelemetry.class, customOpenTelemetry);
Services.set(Tracer.class,
             io.helidon.tracing.providers.opentelemetry.HelidonOpenTelemetry.create(
                     customOpenTelemetry,
                     customOpenTelemetry.getTracer("your-service-name"),
                     tags));
```

#### Assigning the Application Instance

Using Helidon configuration to prepare the application `OpenTelemetry` instance
has these effects:

- Registers the instance in the Helidon service registry.
- Creates a Helidon `Tracer` using the OpenTelemetry instance and registers that
  tracer in the Helidon service registry.

> [!NOTE]
> Application code should retrieve the Helidon `OpenTelemetry` and `Tracer`
> instances from the service registry, for example using
> `Services.get(OpenTelemetry.class)` and `Services.get(Tracer.class)`.

Some third-party OpenTelemetry instrumentation uses `GlobalOpenTelemetry`
directly. For that interop case, keep `global` set to `true` so Helidon
publishes the selected application `OpenTelemetry` instance to the OpenTelemetry
global.
This must happen before any other code initializes `GlobalOpenTelemetry`;
OpenTelemetry allows the global to be assigned only once. If an OpenTelemetry
global already exists, Helidon leaves it unchanged and uses the existing global
as the application `OpenTelemetry` instance in the service registry.

The `global` setting applies when Helidon’s OpenTelemetry ownership path creates
or adopts the application instance. If application code manually registers both
`OpenTelemetry` and `Tracer` using `Services.set(...)`, then Helidon’s ownership
factories are bypassed; publish the same `OpenTelemetry` instance to
`GlobalOpenTelemetry` directly before anything else initializes the
OpenTelemetry global.

## Maven Coordinates

To enable various aspects of OpenTelemetry Support add one or more of the
following dependencies to your project’s `pom.xml` (see [Managing
Dependencies](../../dependency-management.md)).

### Using the OpenTelemetry Implementation of the Helidon Tracing API

Helidon offers an implementation of its neutral tracing API that uses
OpenTelemetry. Add the following dependency to use OpenTelemetry for tracing.

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.tracing.providers</groupId>
  <artifactId>helidon-tracing-providers-opentelemetry</artifactId>
</dependency>
```

### Adding OpenTelemetry Configuration and Builder Support

To allow deployers and end users to use Helidon configuration to control
OpenTelemetry behavior, add the following dependency.

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.telemetry</groupId>
  <artifactId>helidon-telemetry-opentelemetry-config</artifactId>
</dependency>
```

### Enabling Automatic Spans for HTTP Requests

Helidon’s tracing observability support automatically creates a new tracing
span for each HTTP request if your project includes the following dependency.

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.webserver.observe</groupId>
  <artifactId>helidon-webserver-observe-telemetry-tracing</artifactId>
  <scope>runtime</scope>
</dependency>
```

Automatic HTTP spans use exact, case-sensitive standard method names for the
`http.request.method` attribute. For an unrecognized method, including a case
variant such as `get`, Helidon records `_OTHER`, preserves the received token in
`http.request.method_original`, and uses `HTTP` as the method portion of the
span name as required by the OpenTelemetry semantic conventions.

### Enabling OpenTelemetry Metrics Semantics for HTTP Requests

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.webserver.observe</groupId>
  <artifactId>helidon-webserver-observe-telemetry-metrics</artifactId>
  <scope>runtime</scope>
</dependency>
```

Helidon limits the values recorded for the OpenTelemetry
`http.request.method` attribute, mapping methods not in the configured known
method list to `_OTHER`. The comparison is exact and case-sensitive. See the [automatic HTTP metrics
configuration](../metrics/metrics.md#controlling-http-method-attribute-values)
for the default method list and customization details.

## WebClient Support

Helidon supports the OpenTelemetry semantic conventions for outgoing traffic
which uses the Helidon WebClient. See the [Helidon WebClient
documentation][helidon-webclien].

## Additional Dependencies

Most applications need to declare other runtime dependencies on OpenTelemetry
artifacts because the configuration specifies—or the application code
uses—particular OpenTelemetry types packaged in other artifacts.

For example, OpenTelemetry exporters are packaged individually or as related
groups. See [this section below][this-section-bel] for some specific
dependencies to consider adding for particular exporters.

These exporters transmit telemetry data using a different protocol. (See [this
OpenTelemetry page][this-opentelemet].)

## Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.HelidonOpenTelemetry.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem].
<!--/include-->

Notes:

- OpenTelemetry uses default propagators of `tracecontext` and `baggage`. (See
  the `otel.propagators` property in [this OpenTelemetry
  guide][this-opentelemet-2].)
- Setting `registered` to `true` makes the configured owner active and has the
  effect described in the [section](#assigning-the-application-instance) about
  application instances in the Helidon service registry.
- Setting `global` to `true` publishes that application instance to
  `GlobalOpenTelemetry` for OpenTelemetry instrumentation that reads the
  JVM-wide OpenTelemetry global. If the global already exists, Helidon leaves it
  unchanged and uses the existing global as the application `OpenTelemetry`
  instance.

## Resource Attributes

An OpenTelemetry resource describes the entity producing telemetry. Helidon
always sets `service.name` from the required top-level `telemetry.service`
setting. You can also configure these stable semantic-convention resource
attributes under `telemetry.resource`:

- `service-namespace` sets `service.namespace`.
- `service-instance-id` sets `service.instance.id`.
- `deployment-environment-name` sets `deployment.environment.name`.
- `container-id` sets `container.id`.
- `container-image-name` sets `container.image.name`.
- `container-image-tags` sets `container.image.tags`.
- `container-image-repo-digests` sets `container.image.repo_digests`.

Helidon does not invent values for these optional settings. In particular, it
does not generate a service instance ID or detect container metadata. If a
setting is absent, Helidon does not explicitly add or override that attribute.

### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.OpenTelemetryResourceConfig.md#configuration-options delim=--- offset=3 collapseTables=10 -->
See [Configuration options][io-helidon-telem-resource].
<!--/include-->

The resource `attributes` section accepts scalar values grouped under
`strings`, `longs`, `doubles`, and `booleans`.

```yaml
telemetry:
  service: checkout
  resource:
    service-namespace: retail
    service-instance-id: checkout-7f3a
    deployment-environment-name: production
    container-id: container-123
    container-image-name: registry.example.com/retail/checkout
    container-image-tags: [latest, "2.1"]
    container-image-repo-digests:
      - "registry.example.com/retail/checkout@sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
      - "mirror.example.com/retail/checkout@sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    attributes:
      strings:
        service.version: "2.1"
      longs:
        application.shard: 3
```

The resource attributes apply to every signal provider Helidon constructs.
When the same key is set more than once, the precedence from lowest to highest
is the OpenTelemetry default resource, common `telemetry.resource.attributes`,
the signal-specific `telemetry.signals.<signal>.attributes`, and the
first-class resource settings listed above. The required `telemetry.service`
setting always determines `service.name`.

Applications can configure the same settings programmatically.

```java
OpenTelemetryResourceConfig resourceConfig = OpenTelemetryResourceConfig.builder()
        .serviceNamespace("retail")
        .serviceInstanceId("checkout-7f3a")
        .deploymentEnvironmentName("production")
        .containerId("container-123")
        .containerImageName("registry.example.com/retail/checkout")
        .containerImageTags(List.of("latest", "2.1"))
        .containerImageRepoDigests(List.of(
                "registry.example.com/retail/checkout@sha256:"
                        + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                "mirror.example.com/retail/checkout@sha256:"
                        + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"))
        .attributes(Attributes.builder().put("service.version", "2.1"))
        .build();

OpenTelemetryConfig.Builder telemetryConfigBuilder = OpenTelemetryConfig.builder()
        .service("checkout")
        .resource(resourceConfig);
```

If application code supplies an `OpenTelemetry` instance explicitly to the
Helidon builder, that instance takes precedence over settings which Helidon
would otherwise use to construct the SDK. The application is then responsible
for assigning its resource.

## Signal Attributes

The existing attributes under each signal are resource attributes which apply
only to that signal's provider.

Helidon configuration supports scalar OpenTelemetry attributes of type
`String`, `long`, `double`, and `boolean`.

The Helidon configuration structure groups attributes by type so Helidon can
indicate precisely to OpenTelemetry what type you intend for each attribute.

### Configuration options

You can add attributes to the configuration for any of the signals under the
signal’s `attributes` section.

<!--@include ../../config/io.helidon.telemetry.otelconfig.TypedAttributes.md#configuration-options delim=--- offset=3 collapseTables=10 -->
See [Configuration options][io-helidon-telem-2].
<!--/include-->

The following example shows attribute settings for the tracing signal.

### Configuration Example

```yaml
telemetry:
  service: my-helidon-service
  signals:
    tracing:
      attributes:
        strings:
          attr1: 12
          attr5: "any old thing"
          attr7: something
        longs:
          attr2: 12
        doubles:
          attr3: 24.5
          attr6: 12
        booleans:
          attr4: true
```

## Processors & Readers

Two types of processors and readers are provided:

- `simple`: sends observations upon receive
- `batch`: groups observations into batches

In the table below only the `type` and `exporters` setting apply to `simple`
processors; the other settings are for batch processors.

### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.BatchProcessorConfig.md#configuration-options delim=--- offset=3 collapseTables=10 -->
See [Configuration options][io-helidon-telem-3].
<!--/include-->

## Exporters

Exporter objects in OpenTelemetry are specific to both *how* they transmit
telemetry data and *what* signal they work with. Even so, many exporter settings
are very similar across different signals. This section describes the behavior
and configuration that is common among exporters. Refer to the sections below
that describe each signal to see what additional exporter settings, if any, each
signal adds.

Helidon configuration supports several of the most popular exporters, discussed
below.

### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.OtlpExporterConfig.md#configuration-options delim=--- offset=3 collapseTables=10 -->
See [Configuration options][io-helidon-telem-4].
<!--/include-->


Common Configuration for OTLP exporters:

<table>
<thead>
<tr>
<th>Setting</th>
<th>Protocol</th>
<th>OpenTelemetry default</th>
</tr>
</thead>
<tbody>
<tr>
<td><code>compression</code></td>
<td></td>
<td><code>none</code></td>
</tr>
<tr>
<td rowspan="2"><code>endpoint</code></td>
<td><code>grpc</code></td>
<td><a href="http://localhost:4317">http://localhost:4317</a></td>
</tr>
<tr>
<td><code>http/<wbr>proto</code></td>
<td><a href="http://localhost:4318">http://localhost:4318</a></td>
</tr>
<tr>
<td><code>protocol</code></td>
<td></td>
<td><code>http/<wbr>proto</code></td>
</tr>
<tr>
<td><code>retry-policy</code></td>
<td></td>
<td>OpenTelemetry's default retry policy</td>
</tr>
<tr>
<td><code>timeout</code></td>
<td></td>
<td>10 seconds</td>
</tr>
</tbody>
</table>

For OTLP mutual TLS, configure both `client.key` and `client.certificate`.

### Exporting to Oracle APM

Oracle Application Performance Monitoring (APM) accepts OpenTelemetry data
using OTLP over HTTP. To send Helidon tracing data to Oracle APM, configure an
OTLP exporter using `http/proto`, set the full Oracle APM traces endpoint, and
add the required `Authorization` header using your APM data key.

The following example shows a typical tracing configuration:

```yaml [application.yaml]
telemetry:
  service: "my-helidon-service"
  signals:
    tracing:
      exporters:
        - name: oracle-apm
          endpoint: "${APM_TRACES_ENDPOINT:https://<dataUploadEndpoint>/20200101/opentelemetry/private/v1/traces}"
          headers:
            Authorization: "dataKey ${APM_DATA_KEY:replace-with-your-data-key}"
      processors:
        - type: batch
          exporters: ["oracle-apm"]
```

Set `APM_TRACES_ENDPOINT` to the full Oracle APM traces endpoint. Oracle APM
supports either public or private data keys for traces.

If you want Helidon to create spans automatically for incoming HTTP requests
and emit them using OpenTelemetry semantic conventions, add the dependencies
described earlier in this page for:

- [automatic HTTP request tracing](#enabling-automatic-spans-for-http-requests)
- [Helidon OpenTelemetry configuration][helidon-otel-config-section]
- [the OpenTelemetry tracing provider][otel-provider-section]
- [the OTLP exporter dependency](#additional-dependencies)

### OTLP Retry Policy

You can control how each exporter retries if a transmission to a backend fails.

#### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.RetryPolicyConfig.md#configuration-options delim=--- offset=4 collapseTables=10 -->
See [Configuration options][io-helidon-telem-5].
<!--/include-->


OpenTelemetry provides other exporters, often used for debugging:

- `console`

  Uses `LoggingSpanExporter` for spans, `LoggingMetricExporter` for metrics, and
  `SystemOutLogRecordExporter` for logs.

- `logging_otlp`

  Writes telemetry data in JSON format to the logger for the particular
  OpenTelemetry implementation class (e.g., `OtlpJsonLoggingMetricExporter`).

The `console` and `logging_otlp` exporters have no configuration that is common
across all signals.

> [!NOTE]
> You need to add dependencies to your project for the exporters your
> application uses, even ones supported by Helidon config.

The table below describes the exporter types that Helidon configuration supports
and what dependency your project needs to support them.

If you need to use an exporter that is *not* in the table:

- Add a dependency on the OpenTelemetry artifact that contains that exporter
  type.
- Add application code that prepares the exporter instance.
- Prepare the Helidon OpenTelemetry builders programmatically and add your
  exporter instance to the builder.

In the table below, the Maven artifacts are all in the `io.opentelemetry` group.
See also the [OpenTelemetry exporter documentation](https://opentelemetry.io/docs/languages/java/sdk/#spanexporter).

<table>
<thead>
<tr>
<th>Exporter type</th>
<th>Signal</th>
<th>OpenTelemetry Java type</th>
<th>Artifact ID to add</th>
</tr>
</thead>
<tbody>
<tr>
<td><code>otlp</code></td>
<td>Tracing</td>
<td><code>Otlp<wbr>Grpc<wbr>Span<wbr>Exporter</code>, <code>Otlp<wbr>Http<wbr>Span<wbr>Exporter</code></td>
<td><code>opentelemetry-<wbr>exporter-<wbr>otlp</code></td>
</tr>
<tr>
<td><code>otlp</code></td>
<td>Metrics</td>
<td><code>Otlp<wbr>Grpc<wbr>Metric<wbr>Exporter</code>, <code>Otlp<wbr>Http<wbr>Metric<wbr>Exporter</code></td>
<td><code>opentelemetry-<wbr>exporter-<wbr>otlp</code></td>
</tr>
<tr>
<td><code>otlp</code></td>
<td>Logging</td>
<td><code>Otlp<wbr>Grpc<wbr>Log<wbr>Record<wbr>Exporter</code>, <code>Otlp<wbr>Http<wbr>Log<wbr>Record<wbr>Exporter</code></td>
<td><code>opentelemetry-<wbr>exporter-<wbr>otlp</code></td>
</tr>
<tr>
<td><code>console</code></td>
<td>Tracing</td>
<td><code>Logging<wbr>Span<wbr>Exporter</code></td>
<td><code>opentelemetry-<wbr>exporter-<wbr>logging</code></td>
</tr>
<tr>
<td><code>console</code></td>
<td>Metrics</td>
<td><code>Logging<wbr>Metric<wbr>Exporter</code></td>
<td><code>opentelemetry-<wbr>exporter-<wbr>logging</code></td>
</tr>
<tr>
<td><code>console</code></td>
<td>Logging</td>
<td><code>System<wbr>Out<wbr>Log<wbr>Record<wbr>Exporter</code></td>
<td><code>opentelemetry-<wbr>exporter-<wbr>logging</code></td>
</tr>
<tr>
<td><code>logging_<wbr>otlp</code></td>
<td>Tracing</td>
<td><code>Otlp<wbr>Json<wbr>Logging<wbr>Span<wbr>Exporter</code></td>
<td><code>opentelemetry-<wbr>exporter-<wbr>logging-<wbr>otlp</code></td>
</tr>
<tr>
<td><code>logging_<wbr>otlp</code></td>
<td>Metrics</td>
<td><code>Otlp<wbr>Json<wbr>Logging<wbr>Metric<wbr>Exporter</code></td>
<td><code>opentelemetry-<wbr>exporter-<wbr>logging-<wbr>otlp</code></td>
</tr>
<tr>
<td><code>logging_<wbr>otlp</code></td>
<td>Logging</td>
<td><code>Otlp<wbr>Json<wbr>Logging<wbr>Log<wbr>Record<wbr>Exporter</code></td>
<td><code>opentelemetry-<wbr>exporter-<wbr>logging-<wbr>otlp</code></td>
</tr>
</tbody>
</table>

### Assigning Exporters

In configuration, you link processors and readers with the exporters you want
each to use as follows:

- Exporter names must be unique within each signal.
- A tracing or logging processor uses all configured exporters for its signal
  when you omit its `exporters` list.
- A metric reader uses the sole metric exporter when you omit its `exporter`
  setting. When you configure multiple metric exporters, name them and set
  `exporter` on each configured reader.
- A configured processor or reader uses the default OTLP HTTP/protobuf exporter
  when its signal has no exporter configuration and it names no exporter.
- To export a signal using declarative configuration, configure a processor or
  reader for it. Entries under `exporters` define destinations for those
  components.

The following examples show increasingly-complicated scenarios using tracing as
the signal:

- Default exporter
- Minimal configuration with an explicit exporter
- Maximum flexibility

#### Default

Helidon builds the tracing SDK directly. You can omit `processors` when the
Helidon configuration should send no spans. Defining an exporter alone does
not create a processor.

To export spans with the default OTLP HTTP/protobuf exporter, configure a
processor and omit `exporters` from both the processor and the tracing signal.

```yaml
telemetry:
  service: "inventory"
  signals:
    tracing:
      processors:
        - type: batch
```

#### Minimal configuration

The batch processor uses the sole configured exporter.

```yaml
telemetry:
  service: "inventory"
  signals:
    tracing:
      exporters:
        - compression: gzip
      processors:
        - type: batch
```

#### Maximum flexibility

The user configures possibly multiple processors and possibly multiple named
exporters. Each processor’s configuration lists the names of the exporters it
should use; no names means all exporters.

The first processor (type `batch`) uses both exporters because it does not
specify any exporter names. The second processor uses only the `alternate-otlp`
exporter.

```yaml
telemetry:
  service: "inventory"
  signals:
    tracing:
      exporters:
        - type: console
          name: "console"
        - protocol: grpc
          endpoint: "http://collect.com:4317"
          name: "alternate-otlp"
      processors:
        - type: batch
          max-queue-size: 50
        - type: simple
          exporters: ["alternate-otlp"]
```

## Tracing Configuration

The settings under `signals.tracing` prepare an OpenTelemetry `TracerProvider`.
When your application uses the Helidon tracing API to obtain a `Tracer`, Helidon
uses the `TracerProvider` prepared from this config to create the tracer.

The next table describes the OpenTelemetry tracing settings.

### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.OpenTelemetryTracingConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem-7].
<!--/include-->


These defaults apply when Helidon configures tracing.

| Setting       | Default                                                                                               |
|---------------|-------------------------------------------------------------------------------------------------------|
| `exporters`   | OTLP HTTP/protobuf when the signal defines no exporters and the configured processor names none       |
| `processors`  | None. A configured [`batch` processor][batch-with-defau] uses the SDK defaults for omitted settings.  |
| `sampler`     | [`parentbased_always_on`][batch-with-defau] - see "Properties for sampler"                             |
| `span-limits` | See [tracing][batch-with-defau] "Properties for span limits"                                           |

### Span Sampler

OpenTelemetry offers different ways of sampling data—deciding which tracing
spans tp capture and send to the backend. The [OpenTelemetry
documentation][opentelemetry-do-2] describes sampling in more detail.

Helidon configuration supports the sampler implementations that reside in the
`opentelemetry-sdk` as listed in the table below. Other samplers are in other
components. If you need to use one of those:

- Add the relevant OpenTelemetry dependency to your project.
- Instantiate the span sample you need.
- Prepare the sampler and the OpenTelemetry-related builders programmatically
  and use your sampler to assign the sampler the `OpenTelemetryTracer.Builder`
  should use.

#### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.SamplerConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem-8].
<!--/include-->


### Span Limits

OpenTelemetry allows you to constrain certain aspects of the data it gathers in
tracing spans. By assigning the settings in the table below, you can apply the
span limits you want.

#### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.SpanLimitsConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem-9].
<!--/include-->


The [OpenTelemetry documentation][opentelemetry-do-2] describes the defaults;
see the "Properties for span limits" section there.

OpenTelemetry defaults for span limits:

| Setting                      | OpenTelemetry Default |
|------------------------------|-----------------------|
| `max-attribute-value-length` | no limit              |
| `max-attributes`             | 128                   |
| `max-attributes-per-event`   | 128                   |
| `max-attributes-per-link`    | 128                   |
| `max-events`                 | 128                   |
| `max-links`                  | 128                   |

## Metrics Configuration

The settings under `signals.metrics` prepare an OpenTelemetry `MeterProvider`.
If your code uses the OpenTelemetry API to obtain an OpenTelemetry meter, meter
provider, or meter builder, OpenTelemetry uses the `MeterProvider` prepared from
this configuration.

The sections below describe Helidon config settings that correspond very
directly to OpenTelemetry builders for the relevant OpenTelemetry type. Refer to
the relevant OpenTelemetry documentation or Javadoc to understand the effect
each setting has.

### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.OpenTelemetryMetricsConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem-10].
<!--/include-->

OpenTelemetry applies the defaults described in the next table.

| Setting     | OpenTelemetry default (and OpenTelemetry doc link)                                                                                         |
|-------------|--------------------------------------------------------------------------------------------------------------------------------------------|
| `exporters` | OTLP HTTP/protobuf when a configured reader needs an exporter                                          |
| `readers`   | None. A configured [`PeriodicMetricReader`][periodicmetricre] collects every minute by default. |

The following example illustrates some of the ways you can configure
OpenTelemetry metrics behavior. It is neither complete nor typical.

<!--@mdc ::code-callout{collapsed} -->
```yaml
telemetry:
  service: "test-telemetry"
  signals:
    metrics:                                          # <1>
      exporters:
        - name: exp-1                                 # <2>
          endpoint: "http://host:1234"
          default-histogram-aggregation:              # <3>
            type: base2-exponential-bucket-histogram
            max-buckets: 152
            max-scale: 19
        - name: exp-2                                 # <4>
          protocol: grpc
          temporality-preference: delta               # <5>
          default-histogram-aggregation:              # <6>
            type: explicit-bucket-histogram
            bucket-boundaries: [3,5,7]
      readers:                                        # <7>
        - exporter: exp-1
          interval: PT6S
        - exporter: exp-2
      views:
        - name: sum-view                              # <8>
          aggregation:
            type: sum
          description: "Sum view"
          instrument-selector:
            name: counter-selector
            type: counter
            meter-name: my-counter
```
1. Introduces the metrics configuration.
2. Introduces the first metric exporter (with name `exp-1`).
3. Prescribes to aggregate histograms for transmission using the OpenTelemetry
   `BASE2_EXPONENTIAL_BUCKET_HISTOGRAM` technique with the specified maximum
   number of buckets and maximum scale.
4. Introduces the second metric exporter (with name `exp-2`).
5. Indicates to transmit deltas since the last transmission.
6. Prescribes to aggregate histograms using a histogram with the given explicit
   bucket boundary values.
7. Declares a periodic reader for each exporter. The first collects data every
   six seconds. The second uses the default interval.
8. Declares a single view to influence the transmission of the `my-counter`
   counter data.
<!--@mdc :: -->

### Metric Exporters

The configuration for metrics exporters has several additional settings beyond
those described earlier for exporters in general.

#### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.MetricExporterConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem-11].
<!--/include-->

### Metric Aggregation

OpenTelemetry allows control over how each exporter aggregates histogram data
prior to transmission to a backend.

Set `record-min-max: false` to omit the minimum and maximum from histogram
points in a metric view or in an exporter's default histogram aggregation. For a
base-2 exponential histogram, configure `max-buckets`, `max-scale`, and
`record-min-max` independently. OpenTelemetry supplies the defaults for omitted
histogram options.

#### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.MetricDefaultHistogramAggregationConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem-12].
<!--/include-->

You can configure the explicit bucket boundaries for `EXPLICIT_BUCKET_HISTOGRAM`
aggregation.

<!--@include ../../config/io.helidon.telemetry.otelconfig.ExplicitBucketHistogramAggregationConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem-13].
<!--/include-->

You can configure the exponential histogram aggregation behavior.

<!--@include ../../config/io.helidon.telemetry.otelconfig.Base2ExponentialHistogramAggregationConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem-14].
<!--/include-->


### Metric Readers

An OpenTelemetry metric reader collects metric data in the server and then uses
the associated metric exporter to send that data to the endpoint configured.

#### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.MetricReaderConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem-15].
<!--/include-->

The periodic reader supports the following settings.

<!--@include ../../config/io.helidon.telemetry.otelconfig.PeriodicMetricReaderConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem-16].
<!--/include-->

### Metric Views

OpenTelemetry metric views allow you to influence how meters are aggregated for
reporting to backend systems.

#### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.ViewRegistrationConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem-17].
<!--/include-->

The instrument selector controls which meters this view reflects.

<!--@include ../../config/io.helidon.telemetry.otelconfig.InstrumentSelectorConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem-18].
<!--/include-->

## Logging Configuration

The settings under `signal.logging` prepare an OpenTelemetry `LoggerProvider`.

The sections below describe Helidon config settings that correspond directly to
OpenTelemetry builders for the relevant OpenTelemetry type. Refer to the
relevant OpenTelemetry documentation or Javadoc to understand the effect each
setting has.

### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.OpenTelemetryLoggingConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-telem-19].
<!--/include-->

OpenTelemetry uses the following defaults:

| Setting            | OpenTelemetry default     |
|--------------------|---------------------------|
| `exporters`        | OTLP HTTP/protobuf when a configured processor needs an exporter |
| `minimum-severity` | undefined severity number |
| `processors`       | none                      |
| `trace-based`      | `false`                   |

### Log Limits

For defaults, Helidon defers to the OpenTelemetry defaults, listed below.

#### Configuration options

<!--@include ../../config/io.helidon.telemetry.otelconfig.LogLimitsConfig.md#configuration-options delim=--- offset=3 collapseTables=10 -->
See [Configuration options][io-helidon-telem-20].
<!--/include-->


OpenTelemetry applies the following defaults:

| Setting                      | OpenTelemetry default                                                                                                                   |
|------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------|
| `max-attribute-value-length` | `Integer.MAX_VALUE`                                                                                                                     |
| `max-number-of-attributes`   | 128                                                                                                                                     |

The following example illustrates some of the ways you can configure
OpenTelemetry logger behavior. It is neither complete nor typical.

<!--@mdc ::code-callout -->
```yaml [application.yaml]
telemetry:
  service: test-tel-logging
  global: false
  signals:
    logging:                              # <1>
      minimum-severity: TRACE             # <2>
      log-limits:                         # <3>
        max-attribute-value-length: 20
        max-number-of-attributes: 14
      processors:                         # <4>
        - type: batch
          schedule-delay: PT10S
          max-queue-size: 15
          max-export-batch-size: 5
          timeout: PT30S
        - type: simple
      exporters:                          # <5>
        - name: exp-1
          endpoint: "http://host:1234"
```
1. Introduces the logger configuration.
2. Sets the minimum log level severity to of log messages to send to the backend
   system.
3. Configures limits related to attributes that accompany log messages.
4. Prescribes the logger processors.
5. Prescribes the logger exporters.
<!--@mdc :: -->

## Reference

- [Helidon Tracing](../tracing.md)

### Oracle APM Documentation

- [Configure OpenTelemetry and Other Tracers][oracle-apm]

### OpenTelemetry Documentation

- [Settings and defaults][opentelemetry-do]
- [OpenTelemetry Java SDK reference][opentelemetry-ja]
- [HTTP semantic conventions][opentelemetry-se]
- [Intro to OpenTelemetry Java][intro-to-opentel]

[preview-feature]: https://helidon.io/docs/core/v28/apidocs/io.helidon.common.features.api/io/helidon/common/features/api/Features.Preview.html
[opentelemetry-se]: https://github.com/open-telemetry/semantic-conventions/blob/v1.43.0/docs/http/http-spans.md#http-server
[publishing-helid]: ../metrics/metrics.md#publishing-metrics
[signals]: https://opentelemetry.io/docs/concepts/signals/
[helidon-opentele]: https://helidon.io/docs/core/v28/apidocs/io.helidon.telemetry.otelconfig/io/helidon/telemetry/otelconfig/package-summary.html
[opentelemetrycon]: https://helidon.io/docs/core/v28/apidocs/io.helidon.telemetry.otelconfig/io/helidon/telemetry/otelconfig/OpenTelemetryConfig.html
[builder]: https://helidon.io/docs/core/v28/apidocs/io.helidon.telemetry.otelconfig/io/helidon/telemetry/otelconfig/OpenTelemetryConfig.BuilderBase.html
[opentelemetry-sd]: https://opentelemetry.io/docs/languages/java/sdk/#sdk-components
[helidon-webclien]: ../webclient.md#configuring-telemetry
[this-section-bel]: #additional-dependencies
[this-opentelemet]: https://github.com/open-telemetry/opentelemetry-java/tree/v1.58.0/exporters
[this-opentelemet-2]: https://opentelemetry.io/docs/languages/java/configuration/#properties-general
[opentelemetry-do]: https://opentelemetry.io/docs/languages/java/configuration/#properties-exporters
[batch-with-defau]: https://opentelemetry.io/docs/languages/java/configuration/#properties-traces
[opentelemetry-do-2]: https://opentelemetry.io/docs/languages/java/sdk/#sampler
[periodicmetricre]: https://opentelemetry.io/docs/languages/java/configuration/#properties-metrics
[otlp]: https://opentelemetry.io/docs/languages/java/configuration/#properties-logs
[opentelemetry-ja]: https://opentelemetry.io/docs/languages/java/sdk
[intro-to-opentel]: https://opentelemetry.io/docs/languages/java/intro/
[oracle-apm]: https://docs.oracle.com/en-us/iaas/application-performance-monitoring/doc/configure-open-source-tracing-systems.html
[io-helidon-telem]: ../../config/io.helidon.telemetry.otelconfig.HelidonOpenTelemetry.md#configuration-options
[io-helidon-telem-2]: ../../config/io.helidon.telemetry.otelconfig.TypedAttributes.md#configuration-options
[io-helidon-telem-resource]: ../../config/io.helidon.telemetry.otelconfig.OpenTelemetryResourceConfig.md#configuration-options
[io-helidon-telem-3]: ../../config/io.helidon.telemetry.otelconfig.BatchProcessorConfig.md#configuration-options
[io-helidon-telem-4]: ../../config/io.helidon.telemetry.otelconfig.OtlpExporterConfig.md#configuration-options
[io-helidon-telem-5]: ../../config/io.helidon.telemetry.otelconfig.RetryPolicyConfig.md#configuration-options
[io-helidon-telem-7]: ../../config/io.helidon.telemetry.otelconfig.OpenTelemetryTracingConfig.md#configuration-options
[io-helidon-telem-8]: ../../config/io.helidon.telemetry.otelconfig.SamplerConfig.md#configuration-options
[io-helidon-telem-9]: ../../config/io.helidon.telemetry.otelconfig.SpanLimitsConfig.md#configuration-options
[io-helidon-telem-10]: ../../config/io.helidon.telemetry.otelconfig.OpenTelemetryMetricsConfig.md#configuration-options
[io-helidon-telem-11]: ../../config/io.helidon.telemetry.otelconfig.MetricExporterConfig.md#configuration-options
[io-helidon-telem-12]: ../../config/io.helidon.telemetry.otelconfig.MetricDefaultHistogramAggregationConfig.md#configuration-options
[io-helidon-telem-13]: ../../config/io.helidon.telemetry.otelconfig.ExplicitBucketHistogramAggregationConfig.md#configuration-options
[io-helidon-telem-14]: ../../config/io.helidon.telemetry.otelconfig.Base2ExponentialHistogramAggregationConfig.md#configuration-options
[io-helidon-telem-15]: ../../config/io.helidon.telemetry.otelconfig.MetricReaderConfig.md#configuration-options
[io-helidon-telem-16]: ../../config/io.helidon.telemetry.otelconfig.PeriodicMetricReaderConfig.md#configuration-options
[io-helidon-telem-17]: ../../config/io.helidon.telemetry.otelconfig.ViewRegistrationConfig.md#configuration-options
[io-helidon-telem-18]: ../../config/io.helidon.telemetry.otelconfig.InstrumentSelectorConfig.md#configuration-options
[io-helidon-telem-19]: ../../config/io.helidon.telemetry.otelconfig.OpenTelemetryLoggingConfig.md#configuration-options
[io-helidon-telem-20]: ../../config/io.helidon.telemetry.otelconfig.LogLimitsConfig.md#configuration-options
[helidon-otel-config-section]: #adding-opentelemetry-configuration-and-builder-support
[otel-provider-section]: #using-the-opentelemetry-implementation-of-the-helidon-tracing-api
