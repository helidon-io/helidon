<!--@frontmatter
description: "Helidon WebClient"
navigation:
  icon: i-lucide-globe
-->
# WebClient

## Overview

WebClient is an HTTP client for Helidon SE. It can be used to send requests and
retrieve corresponding responses in a programmatic way.

Helidon WebClient provides the following features:

- **Blocking approach** WebClient request methods execute synchronously.
  This does not guarantee that every callback runs on the calling thread:
  `HTTP/1.1` can use a helper virtual thread for streamed entity writers,
  and `HTTP/2` uses a virtual thread to manage the connection.

- **Builder-like setup and execution** Creates every client and request as a
  builder pattern. This improves readability and code maintenance.

- **Redirect chain** Follows the redirect chain and perform requests on the
  correct endpoint by itself.

- **Tracing and security propagation** Automatically propagates the configured
  tracing and security settings of the Helidon WebServer to the WebClient and
  uses them during request and response.

## Maven Coordinates

To enable WebClient, add the following dependency to your project’s `pom.xml`
(see [Managing Dependencies](../dependency-management.md)).

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.webclient</groupId>
  <artifactId>helidon-webclient</artifactId>
</dependency>
```

The `helidon-webclient` dependency has built-in support for `HTTP/1.1`.

If support for `HTTP/2` is a requirement, below dependency needs to be added:

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.webclient</groupId>
  <artifactId>helidon-webclient-http2</artifactId>
</dependency>
```

## Usage

### Instantiating the WebClient

You can create an instance of a WebClient by executing `WebClient.create()`
which will have default settings and without a base uri set.

To change the default settings and register additional services, you can use
simple builder that allows you to customize the client behavior.

Create a WebClient with simple builder:

```java
WebClient client = WebClient.builder()
    .baseUri("http://localhost")
    .build();
```

### Creating the Request

WebClient offers a set of request methods that are used to specify the type of
action to be performed on a given resource. Below are some examples of request
methods:

- `get()`
- `post()`
- `put()`
- `method(Method method)`

Check out [HttpClient][httpclient] API to learn more about request methods.
These methods will create a new instance of
[HttpClientRequest][httpclientreques] which can then be configured to add
optional settings that will customize the behavior of the request.

### Customizing the Request

Configuration can be set for every request type before it is sent.

Customizing a request:

<!--@mdc ::code-callout -->
```java
client.get()
        .uri("http://example.com") // <1>
        .path("/path") // <2>
        .queryParam("query", "parameter") // <3>
        .fragment("someFragment") // <4>
        .headers(headers -> headers.accept(MediaTypes.APPLICATION_JSON)); // <5>
```
1. Overrides `baseUri` from WebClient
2. Adds path to the uri
3. Adds query parameter to the request
4. Adds fragment to the request
5. Adds header to the request
<!--@mdc :: -->

For more information about these optional parameters, check out
[ClientRequestBase][clientrequestbas] API, which is a parent class of
[HttpClientRequest][httpclientreques].

[HttpClientRequest][httpclientreques] class also provides specific header
methods that help the user to set a particular header. Some examples of these
are:

- `contentType` (MediaType contentType)
- `accept` (MediaType... mediaTypes)

For more information about these methods, check out
[ClientRequest][clientrequest] API, which is a parent class of
[HttpClientRequest][httpclientreques].

### Forwarding an Existing Request Target

When forwarding a request whose HTTP signature covers its request-target,
pass the server request's prologue to `requestTarget(HttpPrologue)` and keep
URI encoding enabled (the default). Configure the upstream destination on
the client:

```java
WebClient upstream = WebClient.builder()
        .baseUri("https://upstream.example")
        .build();

void forwardGet(ServerRequest request, ServerResponse response) {
    try (var upstreamResponse = upstream.get()
            .requestTarget(request.prologue())
            .request()) {
        response.status(upstreamResponse.status())
                .send(upstreamResponse.as(String.class));
    }
}
```

For an incoming target `/objects/a%2fb?b=2&a=1&b=3&flag`, the upstream receives
that same path and query. The upstream scheme, host, and port remain those
configured on the client. `requestTarget` replaces the entire path and query,
including any base path, base query, or URI template; it does not append to
them. The request method, headers, body, and fragment are not copied. The
example shows target forwarding; forwarding headers and content requires the
application's own proxy policy.

WebClient preserves percent-escape spelling, matrix parameters, query order,
repeated names, flags, empty query tokens, and the distinction between `/path`
and `/path?`. Reading query parameters or copying a client URI does not change
that representation. Changing query parameters rebuilds the query; changing
the path leaves an unmodified query intact. Use the prologue rather than
`request.path()` or `request.requestedUri()`, which expose routing or
reconstructed URI information.

For an absolute-form HTTP or HTTPS request target, `requestTarget` copies only
the raw path and query and uses `/` if the path is empty. Asterisk-form and
authority-form targets are not supported. `skipUriEncoding(true)` selects
decoded serialization and does not provide raw request-target preservation.

### Sending the Request

Once the request setup is completed, the following methods can be used to send
it:

- `HttpClientResponse request()`
- `<E> ClientResponseTyped<E> request(Class<E> type)`
- `<E> E requestEntity(Class<E> type)`
- `HttpClientResponse submit(Object entity)`
- `<T> ClientResponseTyped<T> submit(Object entity, Class<T> requestedType)`
- `HttpClientResponse outputStream(OutputStreamHandler outputStreamConsumer)`
- `<T> ClientResponseTyped<T> outputStream(OutputStreamHandler
  outputStreamConsumer, Class<T> requestedType)`

Each of the methods will provide a way to allow response to be retrieved in a
particular response type. Refer to [ClientRequest API][clientrequest] for more
details about these methods.

Execute a simple GET request to endpoint and receive a String response:

```java
ClientResponseTyped<String> response = client.get()
    .path("/endpoint")
    .request(String.class);
String entityString = response.entity();
```

### Streaming Request Entities

For `HTTP/1.1`, `submit(...)` can stream an entity using `InstanceWriter.write(...)`
or an `EntityWriter` without instance-writer support. Entity writing can run on
a helper virtual thread with the current Helidon context so the writer can
prepare request headers before its first output. The call waits for the writer
to terminate, including when an early response cancels the upload. Writers must
release owned resources when output fails. Custom writers must not assume
caller-thread affinity or propagation of arbitrary thread-local state.

For `HTTP/1.1` `outputStream(...)`, configure request headers before calling
the method, not inside its handler. When negotiating `Expect: 100-continue`,
the client sends the headers before invoking the handler. An early final
response or a redirect that discards the entity can bypass the handler
entirely. A method-preserving redirect received after an upload can invoke
the handler again to replay the entity, so account for both bypass and replay
when the handler has side effects or consumes a one-shot source.

A handler that writes no bytes can still trigger the `HTTP/1.1`
`Expect: 100-continue` handshake when the content length is unknown. An explicit
content length of zero bypasses that handshake.

The `HTTP/1.1` client skips at most 32 informational responses while processing
one request. This count spans both the `Expect: 100-continue` handshake and the
final response read; the `100 Continue` response that completes the handshake
does not count as skipped. If a peer sends a 33rd skipped informational response,
the client closes the connection and fails the request with an
`IllegalStateException`. `101 Switching Protocols` is handled separately.

### Protocol Used

WebClient currently supports `HTTP/1.1` and `HTTP/2` protocols. Below are the
rules on which specific protocol will be used:

- Using plain socket triggers WebClient to process a request using `HTTP/1.1`.
- When using TLS, the client will use ALPN (protocol negotiation) to use
  appropriate HTTP version (either 1.1, or 2). `HTTP/2` has a higher weight, so
  it is chosen if supported by both sides.
- A specific protocol can be explicitly selected by calling
  `HttpClientRequest#protocolId(String)`.
  ```java
  String result = client.get()
      .protocolId("http/1.1")
      .requestEntity(String.class);
  ```
- If `HTTP/2` is used, an upgrade attempt will be performed. If it fails, the
  client falls-back to `HTTP/1.1`.
- The parameter `prior-knowledge` can be defined using `HTTP/2` protocol
  configuration. Please refer to [Setting Protocol
  configuration](#setting-protocol-configuration) on how to customize `HTTP/2`.
  In such a case, `prior-knowledge` will be used and fail if it is unable to
  switch to `HTTP/2`.

### Adding Media Support

WebClient supports the following built-in Helidon Media Support libraries:

1.  JSON Processing (JSON-P)
2.  JSON Binding (JSON-B)
3.  Jackson

They can be activated by adding their corresponding libraries into the
classpath. This can simply be done by adding their corresponding dependencies.

Add JSON-P support:

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.http.media</groupId>
  <artifactId>helidon-http-media-jsonp</artifactId>
</dependency>
```

Add JSON-B support:

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.http.media</groupId>
  <artifactId>helidon-http-media-jsonb</artifactId>
</dependency>
```

Add Jackson support:

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.http.media</groupId>
  <artifactId>helidon-http-media-jackson</artifactId>
</dependency>
```

Users can also create their own Custom Media Support library and make them work
by following either of the approaches:

- Create a Provider of the Custom Media Support and expose it via Service Loader
  followed by adding the Media Support library to the classpath.
- Explicitly register the Custom Media Support from WebClient.

<!--@mdc ::code-callout -->
```java
WebClient.builder()
        .mediaContext(it -> it
                .addMediaSupport(CustomMediaSupport.create())) // <1>
        .build();
```
1. Register CustomMedia support from the WebClient.
<!--@mdc :: -->

### DNS Resolving

WebClient provides three DNS resolver implementations out of the box:

- `Java DNS resolution` is the default.
- `First DNS resolution` uses the first IP address from a DNS lookup. To enable
  this option, add below dependency:

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.webclient.dns.resolver</groupId>
  <artifactId>helidon-webclient-dns-resolver-first</artifactId>
</dependency>
```

- `Round-Robin DNS resolution` cycles through IP addresses from a DNS lookup. To
  enable this option, add this dependency:

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.webclient.dns.resolver</groupId>
  <artifactId>helidon-webclient-dns-resolver-round-robin</artifactId>
</dependency>
```

## Configuration options

<!--@include ../config/io.helidon.webclient.api.WebClient.md#configuration-options delim=--- offset=1 collapseTables=10 -->
See [Configuration options][io-helidon-webcl].
<!--/include-->


## Protocol Configuration

Protocol specific configuration can be set using the `protocol-configs`
parameter. WebClient currently supports `HTTP/1.1.` and `HTTP/2`.

### HTTP1 Configuration options

<!--@include ../config/io.helidon.webclient.http1.Http1ClientProtocolConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-webcl-2].
<!--/include-->

### HTTP2 Configuration options

<!--@include ../config/io.helidon.webclient.http2.Http2ClientProtocolConfig.md#configuration-options delim=--- offset=2 collapseTables=10 -->
See [Configuration options][io-helidon-webcl-3].
<!--/include-->


### Example of a WebClient Runtime Configuration

```java
Config config = Config.create();
WebClient client = WebClient.builder()
    .baseUri("http://localhost")
    .config(config.get("client"))
    .build();
```

## Configuration Example

<!--@mdc ::code-callout{collapsed} -->
```yaml [application.yaml]
client:
  connect-timeout-millis: 2000
  read-timeout-millis: 2000
  follow-redirects: true # <1>
  max-redirects: 5
  cookie-manager: # <2>
    automatic-store-enabled: true
    default-cookies:
      flavor3: strawberry
      flavor4: raspberry
  default-headers: # <3>
    Accept: '"application/json", "text/plain"'
  services: # <4>
    metrics:
      - methods: ["PUT", "POST", "DELETE"]
        type: METER
        name-format: "client.meter.overall"
      - type: TIMER
        # meter per method
        name-format: "client.meter.%1$s"
      - methods: ["GET"]
        type: COUNTER
        errors: false
        name-format: "client.counter.%1$s.success"
        description: "Counter of successful GET requests"
      - methods: ["PUT", "POST", "DELETE"]
        type: COUNTER
        success: false
        name-format: "wc.counter.%1$s.error"
        description: "Counter of failed PUT, POST and DELETE requests"
    tracing:
  protocol-configs: # <5>
    http_1_1:
      max-headers-size: 20000
      validate-request-headers: true
    h2:
      prior-knowledge: true
  proxy: # <6>
    host: "hostName"
    port: 80
    no-proxy: ["localhost:8080", ".helidon.io", "192.168.1.1"]
  tls: # <7>
    trust:
      keystore:
        passphrase: "password"
        trust-store: true
        resource:
          resource-path: "client.p12"
```
1. Client functional settings
2. Cookie management
3. Default client headers
4. Client service configuration
5. Protocol configuration
6. Proxy configuration
7. TLS configuration
<!--@mdc :: -->

## Examples

### WebClient with Proxy

Proxy can be set directly from WebClient builder.

```java
WebClient.builder()
    .proxy(Proxy.builder()
      .type(Proxy.ProxyType.HTTP)
      .host(PROXY_HOST)
      .port(PROXY_PORT)
      .build())
    .build();
```

Alternative is to set proxy directly from the request via `HttpClientRequest`.

<!--@mdc ::code-callout -->
```java
Proxy proxy = Proxy.create(); // <1>
var response = client.get("/proxiedresource")
    .proxy(Proxy.create()) // <2>
    .request();
```
1. Proxy instance configured using system settings (environment variables and
system properties)
2. Configure the proxy per client request
<!--@mdc :: -->

Proxy can also be configured in WebClient through the `application.yaml`
configuration file.

```yaml [application.yaml]
client:
  proxy:
    host: "hostName"
    port: 80
    no-proxy: ["localhost:8080", ".helidon.io", "192.168.1.1"]
```

Then, in your application code, load the configuration from that file.

WebClient initialization using the `application.yaml` file located on the
classpath:

```java [application.yaml]
var config = Config.create();
WebClient.builder()
    .config(config.get("client"))
    .build();
```

- `application.yaml` is a default configuration source loaded when YAML support
  is on classpath, so we can just use `Config.create()`
- Passing the client configuration node

### WebClient TLS Setup

Configure TLS either programmatically or by the Helidon configuration framework.

#### Configuring TLS in your code

One way to configure TLS in WebClient is in your application code as shown
below.

```java
WebClient.builder()
    .tls(it -> it.trust(t -> t
        .keystore(k -> k.passphrase("password")
            .trustStore(true)
            .keystore(r -> r.resourcePath("client.p12")))))
    .build();
```

#### Configuring TLS in the config file

Another way to configure TLS in WebClient is through the `application.yaml`
configuration file.

WebClient TLS configuration in `application.yaml`:

```yaml [application.yaml]
client:
  tls:
    trust:
      keystore:
        passphrase: "password"
        trust-store: true
        resource:
          resource-path: "client.p12"
```

> [!NOTE]
> The `passphrase` value on the config file can be encrypted if stronger
> security is required. For more information on how secrets can be encrypted
> using a master password and store them in a configuration file, please see
> [Configuration Secrets][configuration-se].

In the application code, load the settings from the configuration file.

WebClient initialization using the `application.yaml` file located on the
classpath:

<!--@mdc ::code-callout -->
```java [application.yaml]
Config config = Config.create(); // <1>
WebClient.builder()
        .config(config.get("client")) // <2>
        .build();
```
1. `application.yaml` is a default configuration source loaded when YAML support
   is on classpath, so we can just use `Config.create()`
2. Passing the client configuration node
<!--@mdc :: -->

#### Requiring hybrid post-quantum key exchange

Hybrid key exchange requires a supporting TLS provider. With Oracle JDK,
use JDK 25.0.5 or a newer 25 update, or JDK 27 or later. Oracle JDK 21 supports configuring
classical named groups but does not support `X25519MLKEM768`.
See the [Oracle JDK 25.0.5 release notes](https://www.oracle.com/java/technologies/javase/25-0-5-relnotes.html).

With the JDK's SunJSSE provider, enable only TLS 1.3 and offer only
`X25519MLKEM768`. A full handshake fails if the server cannot use that group.
Omitting `named-groups` uses the provider defaults, while `named-groups: []` disables group negotiation.

```yaml [application.yaml]
client:
  base-uri: "https://localhost:8443"
  tls:
    # Uncomment if SunJSSE is installed but another TLS provider is the default.
    # provider: SunJSSE
    protocols: ["TLSv1.3"]
    cipher-suite: ["TLS_AES_256_GCM_SHA384"]
    named-groups: ["X25519MLKEM768"]
    trust:
      pem:
        certificates:
          resource:
            path: "ca.pem"
```

Put the issuing CA's certificate in `ca.pem`, or omit `trust` if the JDK already
trusts the server's certificate. The certificate must cover the hostname in `base-uri`.
See the [matching WebServer configuration](webserver/webserver.md#requiring-hybrid-post-quantum-key-exchange).

### Adding Service to WebClient

WebClient currently supports several built-in services, namely

- [`discovery`][discovery]
- `metrics`
- `tracing`
- `telemetry` (following OpenTelemetry semantic conventions)
  - `metrics`
  - `tracing`
- `security`.

#### Enabling the service

In order for a service to function, its dependencies need to be added in the
application’s `pom.xml`. Below are examples on how to enable the built-in
services:

- `discovery` (see [its documentation][discovery])

  <!--@mdc ::code-callout -->
  ```xml [pom.xml]
  <dependency>
    <groupId>io.helidon.webclient</groupId>
    <artifactId>helidon-webclient-discovery</artifactId>
    <scope>runtime</scope>
  </dependency>
  <dependency>
    <groupId>io.helidon.discovery.providers</groupId>
    <artifactId>helidon-discovery-providers-eureka</artifactId> <!-- (1) -->
    <scope>runtime</scope>
  </dependency>
  ```
  1. Backs the `discovery` service with a [Discovery provider based on Netflix’s
    Eureka](discovery.md#eureka)
  <!--@mdc :: -->

- `metrics`

  ```xml [pom.xml]
  <dependency>
    <groupId>io.helidon.webclient</groupId>
    <artifactId>helidon-webclient-metrics</artifactId>
  </dependency>
  ```

- `tracing`

  ```xml [pom.xml]
  <dependency>
    <groupId>io.helidon.webclient</groupId>
    <artifactId>helidon-webclient-tracing</artifactId>
  </dependency>
  ```

- `telemetry metrics` and `tracing`

  ```xml [pom.xml]
  <dependencdy>
    <groupId>io.helidon.webclient</groupId>
    <artifactId>helidon-webclient-telemetry</artifactId>
  </dependencdy>
  ```

- `security`

  ```xml [pom.xml]
  <dependency>
    <groupId>io.helidon.webclient</groupId>
    <artifactId>helidon-webclient-security</artifactId>
  </dependency>
  ```

### Adding a service in your code

Services can be added in WebClient as shown in the code below.

<!--@mdc ::code-callout -->
```java
WebClientService clientService = WebClientMetrics.counter()
        .methods(Method.GET)
        .nameFormat("example.metric.%1$s.%2$s")
        .build(); // <1>

WebClient.builder()
        .addService(clientService) // <2>
        .build();
```
1. Creates new metric which will count all GET requests and has format of
   `example.metric.GET.<host-name>`
2. Register the service in the client instance.
<!--@mdc :: -->

### Adding service in the config file

Adding service in WebClient can also be done through the `application.yaml`
configuration file.

WebClient Service configuration in `application.yaml`:

```yaml [application.yaml]
webclient:
  services:
    metrics:
      - type: METER
        name-format: "client.meter.overall"
      - type: TIMER
        # meter per method
        name-format: "client.meter.%1$s"
      - methods: ["PUT", "POST", "DELETE"]
        type: COUNTER
        success: false
        name-format: "wc.counter.%1$s.error"
        description: "Counter of failed PUT, POST and DELETE requests"
    tracing:
```

Then, in your application code, load the configuration from that file.

WebClient initialization using the `application.yaml` file located on the
classpath:

<!--@mdc ::code-callout -->
```java [application.yaml]
Config config = Config.create(); // <1>
WebClient.builder()
        .config(config.get("client")) // <2>
        .build();
```
1. `application.yaml` is a default configuration source loaded when YAML support
   is on classpath, so we can just use `Config.create()`
2. Passing the client configuration node
<!--@mdc :: -->

## Setting Protocol configuration

Individual protocols can be customized using the `protocol-config` parameter.

### Setting up protocol configuration in your code

Below is an example of customizing `HTTP/1.1` protocol in the application code.

```java
WebClient.builder()
    .addProtocolConfig(Http1ClientProtocolConfig.builder()
        .defaultKeepAlive(false)
        .validateRequestHeaders(true)
        .validateResponseHeaders(false)
        .build())
    .build();
```

### Setting up protocol configuration in the config file

Protocol configuration can also be set in the `application.yaml` configuration
file.

Setting up HTTP/1.1 and HTTP/2 protocol using `application.yaml` file:

```yaml [application.yaml]
webclient:
  protocol-configs:
    http_1_1:
      max-headers-size: 20000
      validate-request-headers: true
    h2:
      prior-knowledge: true
```

Then, in your application code, load the configuration from that file.

WebClient initialization using the `application.yaml` file located on the
classpath:

<!--@mdc ::code-callout -->
```java [application.yaml]
Config config = Config.create(); // <1>
WebClient.builder()
        .config(config.get("client")) // <2>
        .build();
```
1. `application.yaml` is a default configuration source loaded when YAML support
   is on classpath, so we can just use `Config.create()`
2. Passing the client configuration node.
<!--@mdc :: -->

## Configuring Telemetry

The telemetry webclient services provide metrics and tracing spans which follow
the OpenTelemetry semantic conventions for clients. These are separate from the
`services.metrics` and `services.tracing` services described elsewhere on this
page.

To enable the telemetry webclient services, take the following two steps:

- Add the appropriate dependency.
- Add configuration or code to activate the telemetry services.

To set up metrics and tracing, add the following single dependency to your
project:

Dependency for webclient telemetry metrics and tracing:

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.webclient</groupId>
  <artifactId>helidon-webclient-telemetry</artifactId>
  <scope>runtime</scope>
</dependency>
```

To transmit the metrics semantic conventions to a backend, add a dependency on
an OpenTelemetry exporter and in the `telemetry` configuration set up an
exporter under `signals.metrics`.

Dependency for exporting metrics semantic conventions data using OTLP:

```xml [pom.xml]
<dependency>
  <groupId>io.opentelemetry</groupId>
  <artifactId>opentelemetry-exporter-otlp</artifactId>
  <scope>runtime</scope>
</dependency>
```

Configuration for an OpenTelemetry exporter:

```yaml [application.yaml]
telemetry:
  service: my-app
  signals:
    metrics:
      exporters:
        type: otlp
```

To activate webclient telemetry collection using configuration, add the
`telemetry` config section under `client.services` and, below it, add `metrics`,
`tracing`, or both.

Enabling metrics and tracing telemetry using configuration:

```yaml [application.yaml]
client:
  services:
    telemetry:
      metrics:
      tracing:
```

The `metrics` and `tracing` subsections have no explicit settings.

Alternatively, trigger webclient telemetry collection by modifying your client
code to add one or more webclient telemetry services to the webclient builder.
This example shows adding only telemetry metrics.

Enabling telemetry using code:

```java
WebClient.builder()
    .addService(WebClientTelemetryMetrics.create())
    .build();
```

## Context Propagation

WebClient supports the capability to propagate values from
`io.helidon.common.context.Context` over HTTP headers.

To enable this feature (implemented as a WebClient service), add the following
dependency to your pom file:

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.webclient</groupId>
  <artifactId>helidon-webclient-context</artifactId>
</dependency>
```

Example configuration:

<!--@mdc ::code-callout -->
```yaml [application.yaml]
client:
  services:
    context:
      records:
        - header: "X-Helidon-Tid" # <1>
        - classifier: "io.helidon.webclient.context.propagation.cid" # <2>
          header: "X-Helidon-Cid"
          default-value: [ "first", "second" ]
          array: true
```
1. This looks up a `java.lang.String` context value classified `X-Helidon-Tid`
   and sends it as `X-Helidon_Tid` header
2. This looks up a `java.lang.String[]` context value classified with the
   classifier and sends it as a `X-Helidon-Cid` header, in case the value is not
   present, values "first" and "second" are sent instead
<!--@mdc :: -->

### Configuration options

<!--@include ../config/io.helidon.webclient.context.WebClientContextService.md#configuration-options delim=--- offset=1 collapseTables=10 -->
See [Configuration options][io-helidon-webcl-4].
<!--/include-->


See the [manifest](../config/manifest.md) for all available types.

## Reference

- [Helidon WebClient API][helidon-webclien]
- [Helidon WebClient HTTP/1.1 Support][helidon-webclien-2]
- [Helidon WebClient HTTP/2 Support][helidon-webclien-3]
- [Helidon WebClient DNS Resolver First Support][helidon-webclien-4]
- [Helidon WebClient DNS Resolver Round Robin Support][helidon-webclien-5]
- [Helidon WebClient Discovery Support][helidon-webclien-6]
- [Helidon WebClient Metrics Support][helidon-webclien-7]
- [Helidon WebClient Security Support][helidon-webclien-8]
- [Helidon WebClient Tracing Support][helidon-webclien-9]

[httpclient]: https://helidon.io/docs/v4/apidocs/io.helidon.webclient.api/io/helidon/webclient/api/HttpClient.html
[httpclientreques]: https://helidon.io/docs/v4/apidocs/io.helidon.webclient.api/io/helidon/webclient/api/HttpClientRequest.html
[clientrequestbas]: https://helidon.io/docs/v4/apidocs/io.helidon.webclient.api/io/helidon/webclient/api/ClientRequestBase.html
[clientrequest]: https://helidon.io/docs/v4/apidocs/io.helidon.webclient.api/io/helidon/webclient/api/ClientRequest.html
[configuration-se]: ../mp/security/config-secrets.md
[discovery]: discovery.md#web-client-discovery-integration
[helidon-webclien]: https://helidon.io/docs/v4/apidocs/io.helidon.webclient.api/module-summary.html
[helidon-webclien-2]: https://helidon.io/docs/v4/apidocs/io.helidon.webclient.http1/module-summary.html
[helidon-webclien-3]: https://helidon.io/docs/v4/apidocs/io.helidon.webclient.http2/module-summary.html
[helidon-webclien-4]: https://helidon.io/docs/v4/apidocs/io.helidon.webclient.dns.resolver.first/module-summary.html
[helidon-webclien-5]: https://helidon.io/docs/v4/apidocs/io.helidon.webclient.dns.resolver.roundrobin/module-summary.html
[helidon-webclien-6]: https://helidon.io/docs/v4/apidocs/io.helidon.webclient.discovery/module-summary.html
[helidon-webclien-7]: https://helidon.io/docs/v4/apidocs/io.helidon.webclient.metrics/module-summary.html
[helidon-webclien-8]: https://helidon.io/docs/v4/apidocs/io.helidon.webclient.security/module-summary.html
[helidon-webclien-9]: https://helidon.io/docs/v4/apidocs/io.helidon.webclient.tracing/module-summary.html
[io-helidon-webcl]: ../config/io.helidon.webclient.api.WebClient.md#configuration-options
[io-helidon-webcl-2]: ../config/io.helidon.webclient.http1.Http1ClientProtocolConfig.md#configuration-options
[io-helidon-webcl-3]: ../config/io.helidon.webclient.http2.Http2ClientProtocolConfig.md#configuration-options
[io-helidon-webcl-4]: ../config/io.helidon.webclient.context.WebClientContextService.md#configuration-options
