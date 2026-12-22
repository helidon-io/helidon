<!--@frontmatter
description: "Helidon Health Support"
navigation:
  icon: i-lucide-heart
-->
# Health Checks

## Overview

It’s a good practice to monitor your microservice’s health to ensure that it is
available and performs correctly. Applications implement health checks to expose
health status that is collected at regular intervals by external tooling, such
as orchestrators like Kubernetes. The orchestrator may then take action, such as
restarting your application if the health check fails.

A typical health check combines the statuses of all the dependencies that affect
availability and the ability to perform correctly:

- Network Latency
- Storage
- Database
- Other Services (used by your application)

## Maven Coordinates

To enable Health Checks, add the following dependency to your project’s
`pom.xml` (see [Managing Dependencies](../dependency-management.md)).

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.webserver.observe</groupId>
  <artifactId>helidon-webserver-observe-health</artifactId>
</dependency>
```

Optional dependency to use built-in health checks:

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.health</groupId>
  <artifactId>helidon-health-checks</artifactId>
</dependency>
```

## API

### Enabling Health Support (and Built-in Health Checks) in Your Application

The health subsystem is part of the observability support. As a result, your
application includes health support by default provided your project meets
several conditions:

- Your project depends on the `helidon-webserver-observe-health` component as
  described above.
- (Optional) Your project depends on the `helidon-health-checks` component (if
  you want the built-in health checks).
- Your code allows the webserver’s automatic feature discovery (enabled by
  default).
- Your code allows the observe feature’s automatic observer discovery (also
  enabled by default).

If you disable either type of automatic discovery you can add the observe
feature to the webserver explicitly, and you can add the health observer to the
observe feature explicitly, customizing the behavior of each programmatically if
you wish. You can also use configuration to tailor some of the behavior of the
health component (such as changing the URI path from `/observe/health` to
something else).

### Health Response Details

When details are enabled, responses include check names, statuses, and data
returned by health checks. Unexpected check exceptions are logged on the server;
their class names and messages are omitted from the response. Database health
checks also omit backend exception details.

Data explicitly returned by custom health checks is included without filtering.
Keep credentials and sensitive backend information out of that data, and restrict
access to health endpoints when application health data is confidential.

### Writing Custom Health Checks

In many cases, the ability of your application to do its job depends on
conditions known only to your application: for example, whether certain external
resources such as databases are available. You can create custom health checks
which reflect those conditions and add them to the overall health assessment of
your application.

A health check is a Java functional interface that returns a new
`HealthCheckResponse` instance each time Helidon queries the health check. Each
health check also has a fixed name and a fixed health check type (start-up,
liveness, or readiness).

Your code registers a custom health check by invoking a method on
Helidon-provided types in one of the following ways:

- Pass the name and type of the health check and a `Supplier` of a
  `HealthCheckResponse` such as a method reference or a lambda expression.
- Pass an instance of a class which implements the `HealthCheck` interface.

Within an application different techniques might make sense for different custom
health checks, depending on the complexity of the logic for computing the status
for each check. The various styles are functionally equivalent; for a given
custom health check choose the style which enhances the readability and clarity
of your code. The examples below, in no particular order, implement the same
custom health check functionality in different ways to illustrate.

#### Option 1: Using a `HealthCheckResponse` supplier method

If you gather the logic for computing the health check response into a method,
then you can use a method reference to register the health check.

Declaring a health check response supplier method:

```java
static HealthCheckResponse slowStartLivenessResponse() {
    long now = System.currentTimeMillis();
    return HealthCheckResponse.builder()
        .detail("time", now)
        .status(now - serverStartTime >= 8000)
        .build();
}
```

Registering a health check using a method reference:

<!--@mdc ::code-callout -->
```java
ObserveFeature observe = ObserveFeature.builder()
    .config(config.get("server.features.observe")) // <1>
    .addObserver(HealthObserver.builder() // <2>
         .useSystemServices(true) // <3>
         .addCheck(Main::slowStartLivenessResponse, // <4>
                   HealthCheckType.LIVENESS, // <5>
                   "live-after-8-seconds") // <6>
         .build())
    .build();
```
1. Apply configuration to auto-discovered observers (e.g., health, metrics).
2. Augment the web server by adding the `ObserveFeature` containing the
   `HealthObserver`. This replaces the auto-discovered health observer.
3. Include the Helidon-supplied health checks.
4. Add the custom health check, passing a reference to the method which returns
   the health check responses.
5. Set the type of the custom health check.
6. Set the name of the custom health check.
<!--@mdc :: -->

#### Option 2: Using an in-line lambda expression

If the logic for computing the health check response is fairly simple, express
it as an in-line lambda when you register the health check.

Registering a health check using an in-line lambda expression:

<!--@mdc ::code-callout -->
```java
ObserveFeature observe = ObserveFeature.builder()
    .config(config.get("server.features.observe"))
    .addObserver(HealthObserver.builder() // <1>
        .useSystemServices(true) // Include Helidon-provided health checks.
        .addCheck(() -> HealthCheckResponse.builder() // <2>
            .status(System.currentTimeMillis() - serverStartTime >= 8000) // <3>
            .detail("time", System.currentTimeMillis()) // <4>
            .build(), // <5>
        HealthCheckType.READINESS, // <6>
        "live-after-8-seconds") // <7>
        .build())
    .build();
```
1. Augment the web server by adding the `ObserveFeature` containing the
   `HealthObserver`.
2. Add the custom health check passing a lambda expression supplying the health
   check response.
3. In the lambda, set the health check response status.
4. Still in the lambda, set a detail associated with the health check response.
5. Still in the lambda, build the health check response.
6. Set the type of the custom health check.
7. Set the name of the custom health check.
<!--@mdc :: -->

Note that the logic in the lambda expression runs every time Helidon probes the
added health check, so the values passed to `status` and `detail` are recomputed
every time.

#### Option 3: Using a `HealthCheck` Instance

If a custom health check requires a lot of information to compute its health
check response, it might be clearest to implement it as a class that implements
the `HealthCheck` interface. Your code instantiates the class with all the
information, including references to other data, it might need to compute the
response each time Helidon probes it.

This example *is not* complicated in that way, but it’s useful to illustrate
this technique of writing a custom health check.

Declaring a concrete `HealthCheck` implementation:

<!--@mdc ::code-callout -->
```java
/**
 * A custom readiness health check that reports UP 8 seconds after server start-up.
 */
class SlowStartHealthCheck implements HealthCheck { // <1>

    @Override
    public HealthCheckType type() {
        return HealthCheckType.READINESS; // <2>
    }

    @Override
    public HealthCheckResponse call() {
        long now = System.currentTimeMillis();
        return HealthCheckResponse.builder()
                .detail("time", now) // <3>
                .status(now - serverStartTime >= 8000) // <4>
                .build();
    }
}
```
1. Implement the `io.helidon.health.HealthCheck` interface. The default health
   check name is the simple class name of the implementing class. Your code can
   override the `name()` method to return a different name. (Not shown in this
   example)
2. The default health check type is `LIVENESS` so this implementation overrides
   `type()` to declare a `READINESS` check.
3. Sets a detail value `time` associated with the response to the current time.
4. Reports `DOWN` until at least eight seconds have passed since the server
   start-up, then reports `UP` thereafter.
<!--@mdc :: -->

<!--@mdc ::code-callout -->
```java
ObserveFeature observe = ObserveFeature.builder()
    .config(config.get("server.features.observe"))
    .addObserver(HealthObserver.builder() // <1>
        .addCheck(new SlowStartHealthCheck()) // <2>
        .build())
    .build();
```
1. Augment the web server by adding the `ObserveFeature` containing the
   `HealthObserver`.
2. Instantiate the custom health check class and add the instance to the
   `HealthObserver`.
<!--@mdc :: -->

#### Adding Observability (including the Custom Health Checks) to Helidon

The code examples above prepare the `observe` feature instance using the
built-in and custom health checks. To activate the health subsystem and other
auto-discovered observability subsystems, add that `observe` instance as a
feature to the webserver and start the server.

Register the observe feature with the server and start it:

<!--@mdc ::code-callout -->
```java
WebServer server = WebServer.builder()
    .featuresDiscoverServices(false)
    .addFeature(observe) // <1>
    .routing(Main::routing)
    .build()
    .start();
```
1. Add the previously-prepared health observer to the server as a feature
<!--@mdc :: -->

#### Triggering and Interpreting Health Check Output

Health support in Helidon is part of the observability feature. `HealthObserver`
is a Helidon-provided observability implementation that contains a collection of
registered `HealthCheck` instances and, when queried, invokes the registered
health checks and returns a response with a status code representing the overall
status of the application.

| Status | Description                                                                  |
|--------|------------------------------------------------------------------------------|
| `200`  | The application is healthy (with health check details in the response).      |
| `204`  | The application is healthy (with *no* health check details in the response). |
| `503`  | The application is not healthy.                                              |
| `500`  | An error occurred while reporting the health.                                |

Health status codes

You control, either using configuration or adding code to your application,
whether the HTTP responses to `GET` requests contain detailed information about
each health check. With details enabled, HTTP `GET` responses include JSON
content showing the detailed results of all the health checks which the server
executed after receiving the request. With details disabled, HTTP `GET`
responses have no payload. HTTP `HEAD` requests always return only the status
with no payload.

By default, `HealthObserver` exposes health checks at `/observe/health`.
With the `helidon-health-checks` dependency, the observer also includes the
built-in checks when the service registry discovers their provider through
Java’s `ServiceLoader`.

Below are parts of health responses which include the custom health check added
in the earlier example code. This first response shows the health output within
the first eight seconds after start-up. Recall that the custom health check will
report `DOWN` during that time, so the overall health is `DOWN` and the HTTP
response status is `503 Service Unavailable`.

Response within 8 seconds: HTTP status 503 (not healthy):

```json
{
  "status": "DOWN",
  "checks": [
    {
      "name": "live-after-8-seconds",
      "status": "DOWN",
      "data": {
        "time": 1701984253071
      }
    }
  ]
}
```

The next response shows the health output once the server has been running for
at least eight seconds. The custom health check now reports `UP` so the overall
health status is also `UP` now and the HTTP status is `200`.

Response after 8 seconds: HTTP status 200:

```json
{
  "status": "UP",
  "checks": [
    {
      "name": "live-after-8-seconds",
      "status": "UP",
      "data": {
        "time": 1701984258292
      }
    }
  ]
}
```

> [!TIP]
> Balance collecting a lot of information with the need to avoid overloading the
> application and overwhelming users.

The following table provides a summary of the Health Check API classes.

| Class                                                | Description                                                                               |
|------------------------------------------------------|-------------------------------------------------------------------------------------------|
| `io.helidon.health.HealthCheck`                      | Java functional interface representing the logic of a single health check                 |
| `io.helidon.health.HealthCheckResponse`              | Result of a health check invocation that contains a status                                |
| `io.helidon.webserver.observe.health.HealthObserver` | WebServer service that exposes `/observe/health` and invokes the registered health checks |

Health check API classes

### Built-In Health Checks

You can use Helidon-provided health checks to report various common health check
statuses:

<table>
<thead>
<tr>
<th>Built-in health check</th>
<th>Health check name</th>
<th>Javadoc</th>
<th>Configuration key</th>
<th>Default config value</th>
</tr>
</thead>
<tbody>
<tr>
<td>deadlock detection</td>
<td><code>deadlock</code></td>
<td><a href="https://helidon.io/docs/core/v28/apidocs/io.helidon.health.checks/io/helidon/health/checks/DeadlockHealthCheck.html"><code>DeadlockHealthCheck</code></a></td>
<td>n/a</td>
<td>n/a</td>
</tr>
<tr>
<td rowspan="2">available disk space</td>
<td rowspan="2"><code>diskSpace</code></td>
<td rowspan="2"><a href="https://helidon.io/docs/core/v28/apidocs/io.helidon.health.checks/io/helidon/health/checks/DiskSpaceHealthCheck.html"><code>DiskSpaceHealthCheck</code></a></td>
<td><code>helidon.health.diskSpace.thresholdPercent</code></td>
<td><code>99.999</code></td>
</tr>
<tr>
<td><code>helidon.health.diskSpace.path</code></td>
<td><code>/</code></td>
</tr>
<tr>
<td>available heap memory</td>
<td><code>heapMemory</code></td>
<td><a href="https://helidon.io/docs/core/v28/apidocs/io.helidon.health.checks/io/helidon/health/checks/HeapMemoryHealthCheck.html"><code>HeapMemoryHealthCheck</code></a></td>
<td><code>helidon.health.heapMemory.thresholdPercent</code></td>
<td><code>98</code></td>
</tr>
</tbody>
</table>

When you build a `HealthObserver` directly, it uses the application service
registry. To register the built-in checks automatically, add the
`helidon-health-checks` dependency and keep Java `ServiceLoader` discovery
enabled in that registry. Discovery is enabled by default.

To select individual checks, call `useSystemServices(false)` and add the
checks you want explicitly.

<!--@mdc ::code-callout -->
```java
WebServer server = WebServer.builder()
    .config(config.get("server"))
    .addFeature(ObserveFeature.create(HealthObserver.builder()
        .useSystemServices(false) // <1>
        .addCheck(HealthChecks.deadlockCheck()) // <2>
        .addCheck(hc) // <3>
        .details(true)
        .build()))
    .routing(Main::routing)
    .build()
    .start();
```
1. Disables discovery of health check providers and individual checks for this observer.
2. Adds the specific built-in check(s) you want.
3. Adds a custom check (in a previously-prepared variable `hc`).
<!--@mdc :: -->

You can control the thresholds for built-in health checks in either of two ways:

- Create the health checks individually using their builders instead of using
  the `HealthChecks` convenience class. See the [table](#built-in-health-checks)
  above.
- Using configuration as explained in [Configuration](#configuration).

### Kubernetes Probes

- [Liveness Probe](#liveness-probe)
- [Readiness Probe](#readiness-probe)
- [Startup Probe](#startup-probe)

Probes is the term used by Kubernetes to describe health checks for containers
([Kubernetes documentation][kubernetes-docum]).

There are three types of probes:

- *liveness*: Indicates whether the container is running
- *readiness*: Indicates whether the container is ready to service requests
- *startup*: Indicates whether the application in the container has started

You can implement probes using the following mechanisms:

1.  Running a command inside a container
2.  Sending an `HTTP` request to a container
3.  Opening a `TCP` socket to a container

A microservice exposed to HTTP traffic will typically implement both the
liveness probe and the readiness probe using HTTP requests. If the microservice
takes a significant time to initialize itself, you can also define a startup
probe, in which case Kubernetes does not check liveness or readiness probes
until the startup probe returns success.

You can configure several parameters for probes. The following are the most
relevant parameters:

| Parameter             | Description                                                                                          |
|-----------------------|------------------------------------------------------------------------------------------------------|
| `initialDelaySeconds` | Number of seconds after the container has started before liveness or readiness probes are initiated. |
| `periodSeconds`       | Probe interval. Default to 10 seconds. Minimum value is 1.                                           |
| `timeoutSeconds`      | Number of seconds after which the probe times out. Defaults to 1 second. Minimum value is 1          |
| `failureThreshold`    | Number of consecutive failures after which the probe should stop. Default: 3. Minimum: 1.            |

#### Liveness Probe

The liveness probe is used to verify the container has become unresponsive. For
example, it can be used to detect deadlocks or analyze heap usage. When
Kubernetes gives up on a liveness probe, the corresponding pod is restarted.

> [!NOTE]
> The liveness probe can result in repeated restarts in certain cases. For
> example, if the probe is implemented to check all the dependencies strictly,
> then it can fail repeatedly for temporary issues. Repeated restarts can also
> occur if `timeoutSeconds` or `periodSeconds` is too low.

We recommend the following:

- Avoid checking dependencies in a liveness probe.
- Set `timeoutSeconds` to avoid excessive probe failures.
- Acknowledge startup times with `initialDelaySeconds`.

#### Readiness Probe

The readiness probe is used to avoid routing requests to the pod until it is
ready to accept traffic. When Kubernetes gives up on a readiness probe, the pod
is not restarted, traffic is not routed to the pod anymore.

> [!NOTE]
> In certain cases, the readiness probe can cause all the pods to be removed
> from service routing. For example, if the probe is implemented to check all
> the dependencies strictly, then it can fail repeatedly for temporary issues.
> This issue can also occur if `timeoutSeconds` or `periodSeconds` is too low.

We recommend the following:

- Be conservative when checking shared dependencies.
- Be aggressive when checking local dependencies.
- Set `failureThreshold` according to `periodSeconds` in order to accommodate
  temporary errors.

#### Startup Probe

The startup probe prevents Kubernetes from prematurely checking the other probes
if the application takes a long time to start. Otherwise, Kubernetes might
misinterpret a failed liveness or readiness probe and shut down the container
when, in fact, the application is still coming up.

### Troubleshooting Probes

Failed probes are recorded as events associated with their corresponding pods.
The event message contains only the status code.

Get the events of a single pod:

<!--@mdc ::code-callout -->
```shell [Terminal]
POD_NAME=$(kubectl get pod -l app=acme -o jsonpath='{.items[0].metadata.name}') # <1>
kubectl get event --field-selector involvedObject.name=${POD_NAME} # <2>
```
1. Get the effective pod name by filtering pods with the label `app=acme`.
2. Filter the events for the pod.
<!--@mdc :: -->

> [!TIP]
> Create log messages in your health check implementation when setting a `DOWN`
> status. This will allow you to correlate the cause of a failed probe.

## Configuration

When `ObserveFeature.builder()` discovers the health observer, put the
[built-in check keys](#built-in-health-checks) under `observers.health`
relative to the node you pass to the builder. For example, with
`.config(config.get("server.features.observe"))`, the full heap memory threshold key is
`server.features.observe.observers.health.helidon.health.heapMemory.thresholdPercent`.

For a registry-managed health observer, set the same threshold at the root of
the owning registry’s configuration using `helidon.health.heapMemory.thresholdPercent`.

When you call `HealthObserver.builder().config(config)`, providers discovered
through Java’s `ServiceLoader`, including the built-in provider, read settings
from the exact node you pass. Set the built-in check keys relative to that node.
If you omit `config`, these providers use the application registry’s root
configuration.

Providers registered only in the application registry use its root configuration
even when you pass a node to the observer builder. If the registry has no
`Config` service, they use the root of the supplied configuration, or an empty
configuration if you supplied none.

Further, you can suppress one or more health checks by setting the configuration
item `server.features.observe.observers.health.exclude` to a comma-separated
list of the health check names you want to exclude. The same table lists the
name names for the built-in health checks.

### Checks with the same path

If several checks return the same `HealthCheck.path()`, the individual check
endpoint uses the first matching check. The aggregate endpoint still runs all
the checks.

A directly built `HealthObserver` orders Java `ServiceLoader` providers by
runtime weight, highest first. Providers with equal weights follow the service
registry’s order, which can differ from Java’s discovery order. If two such
providers supply checks for the same path, give the preferred provider a
higher weight using `Weighted.weight()` or `@Weight`.

## Examples

### JSON Response Example

Accessing the Helidon-provided `/observe/health` endpoint reports the health of
your application as shown below:

<!--@mdc ::code-collapse -->

```json [Response]
{
    "status": "UP",
    "checks": [
        {
            "name": "deadlock",
            "status": "UP"
        },
        {
            "name": "diskSpace",
            "status": "UP",
            "data": {
                "free": "211.00 GB",
                "freeBytes": 226563444736,
                "percentFree": "45.31%",
                "total": "465.72 GB",
                "totalBytes": 500068036608
            }
        },
        {
            "name": "heapMemory",
            "status": "UP",
            "data": {
                "free": "215.15 MB",
                "freeBytes": 225600496,
                "max": "3.56 GB",
                "maxBytes": 3817865216,
                "percentFree": "99.17%",
                "total": "245.50 MB",
                "totalBytes": 257425408
            }
        }
    ]
}
```
<!--@mdc :: -->

### Kubernetes Example

This example shows the usage of the Helidon health API in an application that
implements health endpoints for the liveness and readiness probes. Note that the
application code dissociates the health endpoints from the default routes, so
that the health endpoints are not exposed by the service. An example YAML
specification is also provided for the Kubernetes service and deployment.

Application code:

<!--@mdc ::code-callout{collapsed} -->
```java
ObserveFeature observeFeature = ObserveFeature.builder()
    .addObserver(HealthObserver.builder()
        .useSystemServices(false)
        .endpoint("/health/live") // <1>
        .addChecks(HealthChecks.healthChecks()) // <2>
        .build())
    .addObserver(HealthObserver.builder()
        .useSystemServices(false)
        .endpoint("/health/ready") // <3>
        .addCheck(() -> HealthCheckResponse.builder() // <4>
            .status(true)
            .build(),
        HealthCheckType.READINESS,
        "database")
        .build())
    .sockets(List.of("observe")) // <5>
    .build();
WebServer server = WebServer.builder()
    .putSocket("@default", socket -> socket
        .port(8080) // <6>
        .routing(r -> r
            .any((req, res) -> res.send("It works!")))) // <7>
    .addFeature(observeFeature)
    .putSocket("observe", socket -> socket
        .port(8081)) // <8>
    .build()
    .start();
```
1. The health service for the `liveness` probe is exposed at `/health/live`.
2. Using the built-in health checks for the `liveness` probe.
3. The health service for the `readiness` probe is exposed at `/health/ready`.
4. Using a custom health check for a pseudo database that is always `UP`.
5. Route the `observe` feature exclusively on the `observe` socket.
6. The default socket uses port 8080 for the default routes.
7. The default route: returns It works! for any request.
8. The `observe` socket uses port 8081 for the "/observe" routes.
<!--@mdc :: -->

<!--@mdc ::code-callout{collapsed} -->
```yaml [app.yaml]
kind: Service
apiVersion: v1
metadata:
  name: acme # <1>
  labels:
    app: acme
spec:
  type: NodePort
  selector:
    app: acme
  ports:
  - port: 8080
    targetPort: 8080
    name: http
---
kind: Deployment
apiVersion: apps/v1
metadata:
  name: acme # <2>
spec:
  replicas: 1
  selector:
    matchLabels:
      app: acme
  template:
    metadata:
      name: acme
      labels:
        name: acme
    spec:
      containers:
      - name: acme
        image: acme
        imagePullPolicy: IfNotPresent
        ports:
        - containerPort: 8080
        livenessProbe:
          httpGet:
            path: /observe/health/live # <3>
            port: 8081
          initialDelaySeconds: 3 # <4>
          periodSeconds: 10
          timeoutSeconds: 3
          failureThreshold: 3
        readinessProbe:
          httpGet:
            path: /observe/health/ready # <5>
            port: 8081
          initialDelaySeconds: 10 # <6>
          periodSeconds: 30
          timeoutSeconds: 10
---
```
1. A service of type `NodePort` that serves the default routes on port `8080`.
2. A deployment with one replica of a pod.
3. The HTTP endpoint for the liveness probe.
4. The liveness probe configuration.
5. The HTTP endpoint for the readiness probe.
6. The readiness probe configuration.
<!--@mdc :: -->

## Additional Information

- [Health Checks API Javadocs][health-checks-se].

[kubernetes-docum]: https://kubernetes.io/docs/tasks/configure-pod-container/configure-liveness-readiness-probes
[health-checks-se]: https://helidon.io/docs/core/v28/apidocs/io.helidon.health.checks/module-summary.html
