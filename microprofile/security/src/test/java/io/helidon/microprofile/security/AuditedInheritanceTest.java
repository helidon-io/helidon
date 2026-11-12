/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.helidon.microprofile.security;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;

import io.helidon.config.Config;
import io.helidon.jersey.webserver.JaxRsService;
import io.helidon.security.AuditEvent;
import io.helidon.security.AuditEvent.AuditSeverity;
import io.helidon.security.Security;
import io.helidon.security.annotations.Audited;
import io.helidon.security.spi.AuditProvider;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.security.SecurityFeature;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.glassfish.jersey.client.ClientProperties;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.Execution;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.parallel.ExecutionMode.SAME_THREAD;

@ServerTest
@Execution(SAME_THREAD)
class AuditedInheritanceTest {
    private static final String APPLICATION_MESSAGE = "application %1$s %2$s %3$s";
    private static final String CLASS_MESSAGE = "class %1$s %2$s %3$s";
    private static final String METHOD_MESSAGE = "method %1$s %2$s %3$s";
    private static final String LOCATOR_MESSAGE = "locator %1$s %2$s %3$s";
    private static final Queue<AuditEvent> EVENTS = new ConcurrentLinkedQueue<>();

    private static final Security SECURITY = Security.builder()
            .addAuditProvider((AuditProvider) () -> event -> {
                if (event.params().stream().anyMatch(param -> "targetUri".equals(param.name()))) {
                    EVENTS.add(event);
                }
            })
            .build();

    private final Client client;
    private final WebTarget target;

    AuditedInheritanceTest(WebServer server) {
        client = ClientBuilder.newClient()
                .property(ClientProperties.CONNECT_TIMEOUT, 5000)
                .property(ClientProperties.READ_TIMEOUT, 5000);
        target = client.target("http://127.0.0.1:" + server.port());
    }

    @SetUpServer
    static void server(WebServerConfig.Builder builder) {
        builder.host("127.0.0.1")
                .addFeature(SecurityFeature.builder().security(SECURITY).build());
    }

    @SetUpRoute
    static void routing(HttpRouting.Builder routing) {
        routing.register("/resources", jersey(new Application()))
                .register("/application", jersey(new AuditedApplication()));
    }

    @AfterEach
    void closeClient() {
        client.close();
    }

    @Test
    void classAuditIsInherited() {
        assertAudited("/resources/class", "class", CLASS_MESSAGE, AuditSeverity.INFO, AuditSeverity.ERROR);
    }

    @Test
    void defaultClassAuditIsInherited() {
        assertAudited("/resources/default-class", Audited.DEFAULT_EVENT_TYPE, Audited.DEFAULT_MESSAGE_FORMAT,
                      Audited.DEFAULT_OK_SEVERITY, Audited.DEFAULT_ERROR_SEVERITY);
    }

    @Test
    void applicationAuditIsInherited() {
        assertAudited("/application/plain", "application", APPLICATION_MESSAGE, AuditSeverity.WARN, AuditSeverity.AUDIT_FAILURE);
    }

    @Test
    void classAuditOverridesApplication() {
        assertAudited("/application/class", "class", CLASS_MESSAGE, AuditSeverity.INFO, AuditSeverity.ERROR);
    }

    @Test
    void methodAuditWorksWithoutAnAuditedAncestor() {
        assertAudited("/resources/plain/method", "method", METHOD_MESSAGE, AuditSeverity.WARN, AuditSeverity.AUDIT_FAILURE);
    }

    @Test
    void methodAuditOverridesClassAndApplication() {
        assertAudited("/application/class/override", "method", METHOD_MESSAGE, AuditSeverity.WARN, AuditSeverity.AUDIT_FAILURE);
    }

    @Test
    void defaultMethodAuditOverridesClassAndApplication() {
        assertAudited("/application/class/defaults", Audited.DEFAULT_EVENT_TYPE, Audited.DEFAULT_MESSAGE_FORMAT,
                      Audited.DEFAULT_OK_SEVERITY, Audited.DEFAULT_ERROR_SEVERITY);
    }

    @Test
    void partialMethodAuditUsesItsOwnDefaults() {
        assertAudited("/application/class/partial", "partial", Audited.DEFAULT_MESSAGE_FORMAT,
                      Audited.DEFAULT_OK_SEVERITY, Audited.DEFAULT_ERROR_SEVERITY);
    }

    @Test
    void unauditedRequestsDoNotEmitRequestEvents() {
        assertAll(
                () -> assertThat(request("/resources/plain", 200), empty()),
                () -> assertThat(request("/resources/plain", 403), empty()));
    }

    @Test
    void subResourceInheritsClassAudit() {
        assertAudited("/resources/class/sub", "class", CLASS_MESSAGE, AuditSeverity.INFO, AuditSeverity.ERROR);
    }

    @Test
    void nestedSubResourceInheritsClassAudit() {
        assertAudited("/resources/class/sub/nested", "class", CLASS_MESSAGE, AuditSeverity.INFO, AuditSeverity.ERROR);
    }

    @Test
    void subResourceInheritsLocatorAudit() {
        assertAudited("/resources/class/locator/nested", "locator", LOCATOR_MESSAGE, AuditSeverity.INFO, AuditSeverity.WARN);
    }

    @Test
    void subResourceMethodOverridesAncestorAudit() {
        assertAudited("/application/class/locator/override", "method", METHOD_MESSAGE,
                      AuditSeverity.WARN, AuditSeverity.AUDIT_FAILURE);
    }

    @Test
    void subResourceInheritsApplicationAudit() {
        assertAudited("/application/plain/sub/nested", "application", APPLICATION_MESSAGE,
                      AuditSeverity.WARN, AuditSeverity.AUDIT_FAILURE);
    }

    private static JaxRsService jersey(Application application) {
        return JaxRsService.create(Config.empty(), ResourceConfig.forApplication(application)
                .register(PlainResource.class)
                .register(ClassAuditedResource.class)
                .register(DefaultAuditedResource.class)
                .register(JerseySecurityFeature.builder(SECURITY).authorizeAnnotatedOnly(true).build()));
    }

    private static List<Object> parameter(AuditEvent event, String name) {
        return event.params().stream()
                .filter(param -> name.equals(param.name()))
                .map(param -> param.value().orElse(null))
                .collect(Collectors.toList());
    }

    private static Response response(boolean denied) {
        return Response.status(denied ? 403 : 200).entity(denied ? "denied" : "ok").build();
    }

    private void assertAudited(String path, String type, String message, AuditSeverity ok, AuditSeverity error) {
        // The second request exercises the cached definition as well as the error severity.
        List<Executable> checks = new ArrayList<>();
        for (int status : new int[] {200, 403}) {
            List<AuditEvent> events = request(path, status);
            assertThat("Request audit events for " + path, events, hasSize(1));
            AuditEvent event = events.get(0);
            checks.add(() -> assertAll(
                    () -> assertThat(event.eventType(), is(type)),
                    () -> assertThat(event.messageFormat(), is(message)),
                    () -> assertThat(event.severity(), is(status == 200 ? ok : error)),
                    () -> assertThat(parameter(event, "method"), contains("GET")),
                    () -> assertThat(parameter(event, "path"), contains(path)),
                    () -> assertThat(parameter(event, "status"), contains(String.valueOf(status)))));
        }
        assertAll(path, checks);
    }

    private List<AuditEvent> request(String path, int status) {
        EVENTS.clear();
        try (Response response = target.path(path).queryParam("denied", status == 403).request().get()) {
            assertAll(
                    () -> assertThat(response.getStatus(), is(status)),
                    () -> assertThat(response.readEntity(String.class), is(status == 200 ? "ok" : "denied")));
        }
        // AuditProvider callbacks are synchronous and complete before the response is sent.
        return new ArrayList<>(EVENTS);
    }

    @Audited(value = "application", messageFormat = APPLICATION_MESSAGE,
             okSeverity = AuditSeverity.WARN, errorSeverity = AuditSeverity.AUDIT_FAILURE)
    public static class AuditedApplication extends Application {
    }

    @Path("plain")
    @Produces(MediaType.TEXT_PLAIN)
    public static class PlainResource {
        @GET
        public Response get(@QueryParam("denied") boolean denied) {
            return response(denied);
        }

        @GET
        @Path("method")
        @Audited(value = "method", messageFormat = METHOD_MESSAGE,
                 okSeverity = AuditSeverity.WARN, errorSeverity = AuditSeverity.AUDIT_FAILURE)
        public Response method(@QueryParam("denied") boolean denied) {
            return response(denied);
        }

        @Path("sub")
        public SubResource sub() {
            return new SubResource();
        }
    }

    @Path("class")
    @Produces(MediaType.TEXT_PLAIN)
    @Audited(value = "class", messageFormat = CLASS_MESSAGE, okSeverity = AuditSeverity.INFO, errorSeverity = AuditSeverity.ERROR)
    public static class ClassAuditedResource {
        @GET
        public Response get(@QueryParam("denied") boolean denied) {
            return response(denied);
        }

        @GET
        @Path("override")
        @Audited(value = "method", messageFormat = METHOD_MESSAGE,
                 okSeverity = AuditSeverity.WARN, errorSeverity = AuditSeverity.AUDIT_FAILURE)
        public Response override(@QueryParam("denied") boolean denied) {
            return response(denied);
        }

        @GET
        @Path("defaults")
        @Audited
        public Response defaults(@QueryParam("denied") boolean denied) {
            return response(denied);
        }

        @GET
        @Path("partial")
        @Audited("partial")
        public Response partial(@QueryParam("denied") boolean denied) {
            return response(denied);
        }

        @Path("sub")
        public SubResource sub() {
            return new SubResource();
        }

        @Path("locator")
        @Audited(value = "locator", messageFormat = LOCATOR_MESSAGE,
                 okSeverity = AuditSeverity.INFO, errorSeverity = AuditSeverity.WARN)
        public SubResource locator() {
            return new SubResource();
        }
    }

    @Path("default-class")
    @Produces(MediaType.TEXT_PLAIN)
    @Audited
    public static class DefaultAuditedResource {
        @GET
        public Response get(@QueryParam("denied") boolean denied) {
            return response(denied);
        }
    }

    @Produces(MediaType.TEXT_PLAIN)
    public static class SubResource {
        @GET
        public Response get(@QueryParam("denied") boolean denied) {
            return response(denied);
        }

        @GET
        @Path("override")
        @Audited(value = "method", messageFormat = METHOD_MESSAGE,
                 okSeverity = AuditSeverity.WARN, errorSeverity = AuditSeverity.AUDIT_FAILURE)
        public Response override(@QueryParam("denied") boolean denied) {
            return response(denied);
        }

        @Path("nested")
        public NestedResource nested() {
            return new NestedResource();
        }
    }

    @Produces(MediaType.TEXT_PLAIN)
    public static class NestedResource {
        @GET
        public Response get(@QueryParam("denied") boolean denied) {
            return response(denied);
        }
    }
}
