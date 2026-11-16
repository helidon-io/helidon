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

package io.helidon.webserver.graphql;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import io.helidon.graphql.server.InvocationHandler;
import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webclient.http1.Http1ClientResponse;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;

import graphql.schema.idl.RuntimeWiring;
import graphql.schema.idl.SchemaGenerator;
import graphql.schema.idl.SchemaParser;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.junit.jupiter.api.Assertions.assertAll;

@ServerTest
@Execution(ExecutionMode.SAME_THREAD)
class GraphQlHttpMethodTest {
    private static final String QUERY = "query Read { hello }";
    private static final String MUTATION = "mutation Change { increment }";
    private static final AtomicInteger INVOCATIONS = new AtomicInteger();
    private static final AtomicInteger MUTATIONS = new AtomicInteger();

    private final Http1Client client;

    GraphQlHttpMethodTest(Http1Client client) {
        this.client = client;
    }

    @SetUpRoute
    static void routing(HttpRouting.Builder builder) {
        var registry = new SchemaParser().parse("""
                type Query { hello: String, echo(message: String): String }
                type Mutation { increment: Int }
                """);
        // Java 21 requires names for the unused data-fetcher parameters.
        var wiring = RuntimeWiring.newRuntimeWiring()
                .type("Query", type -> type
                        .dataFetcher("hello", environment -> "world")
                        .dataFetcher("echo", environment -> environment.getArgument("message")))
                .type("Mutation", type -> type.dataFetcher("increment", environment -> MUTATIONS.incrementAndGet()))
                .build();
        var schema = new SchemaGenerator().makeExecutableSchema(registry, wiring);
        builder.register(GraphQlService.builder()
                                 .invocationHandler(new RecordingHandler(InvocationHandler.create(schema)))
                                 .permitAll(true)
                                 .build());
    }

    @BeforeEach
    void resetCounts() {
        INVOCATIONS.set(0);
        MUTATIONS.set(0);
    }

    @ParameterizedTest
    @MethodSource("getMutations")
    void getRejectsMutationBeforeInvocation(String query, String operationName, String variables) {
        var request = client.get("/graphql").queryParam("query", query);
        if (operationName != null) {
            request.queryParam("operationName", operationName);
        }
        if (variables != null) {
            request.queryParam("variables", variables);
        }
        try (Http1ClientResponse response = request.request()) {
            assertAll(() -> assertThat(response.status(), is(Status.METHOD_NOT_ALLOWED_405)),
                      () -> assertThat(response.headers().first(HeaderNames.ALLOW).orElse(""), is("POST")),
                      () -> assertThat("Invocation handler calls", INVOCATIONS.get(), is(0)),
                      () -> assertThat("Mutation executions", MUTATIONS.get(), is(0)));
        }
    }

    @ParameterizedTest
    @MethodSource("getQueries")
    void getExecutesSelectedQuery(String query, String operationName, String field, String expected) {
        var request = client.get("/graphql").queryParam("query", query);
        if (operationName != null) {
            request.queryParam("operationName", operationName);
        }
        try (Http1ClientResponse response = request.request()) {
            assertThat(response.status(), is(Status.OK_200));
            JsonObject result = response.as(JsonObject.class);
            assertAll(() -> assertThat("GraphQL errors: " + result, result.get("errors"), nullValue()),
                      () -> assertThat(result.getJsonObject("data").getString(field), is(expected)),
                      () -> assertThat("Invocation handler calls", INVOCATIONS.get(), is(1)),
                      () -> assertThat("Mutation executions", MUTATIONS.get(), is(0)));
        }
    }

    @ParameterizedTest
    @MethodSource("invalidOperations")
    void getPreservesGraphQlErrors(String query, String operationName) {
        var request = client.get("/graphql").queryParam("query", query);
        if (operationName != null) {
            request.queryParam("operationName", operationName);
        }
        try (Http1ClientResponse response = request.request()) {
            assertThat(response.status(), is(Status.OK_200));
            JsonObject result = response.as(JsonObject.class);
            assertAll(() -> assertThat("GraphQL errors: " + result,
                                       result.getJsonArray("errors").size(), greaterThan(0)),
                      () -> assertThat("Invocation handler calls", INVOCATIONS.get(), is(1)),
                      () -> assertThat("Mutation executions", MUTATIONS.get(), is(0)));
        }
    }

    @ParameterizedTest
    @MethodSource("postMutations")
    void postExecutesMutation(String query, String operationName) {
        var body = Json.createObjectBuilder().add("query", query);
        if (operationName != null) {
            body.add("operationName", operationName);
        }
        try (Http1ClientResponse response = client.post("/graphql").submit(body.build().toString())) {
            assertThat(response.status(), is(Status.OK_200));
            JsonObject result = response.as(JsonObject.class);
            assertAll(() -> assertThat("GraphQL errors: " + result, result.get("errors"), nullValue()),
                      () -> assertThat(result.getJsonObject("data").getInt("increment"), is(1)),
                      () -> assertThat("Invocation handler calls", INVOCATIONS.get(), is(1)),
                      () -> assertThat("Mutation executions", MUTATIONS.get(), is(1)));
        }
    }

    @Test
    void getPassesQueryVariablesToHandler() {
        try (Http1ClientResponse response = client.get("/graphql")
                .queryParam("query", "query Echo($message: String) { echo(message: $message) }")
                .queryParam("variables", "{\"message\":\"mutation\"}")
                .request()) {
            assertThat(response.status(), is(Status.OK_200));
            JsonObject result = response.as(JsonObject.class);
            assertAll(() -> assertThat("GraphQL errors: " + result, result.get("errors"), nullValue()),
                      () -> assertThat(result.getJsonObject("data").getString("echo"), is("mutation")),
                      () -> assertThat("Invocation handler calls", INVOCATIONS.get(), is(1)),
                      () -> assertThat("Mutation executions", MUTATIONS.get(), is(0)));
        }
    }

    private static Stream<Arguments> getMutations() {
        return Stream.of(Arguments.of("mutation { increment }", null, null),
                         Arguments.of(MUTATION, "Change", null),
                         Arguments.of(MUTATION, "", null),
                         Arguments.of(QUERY + " " + MUTATION, "Change", null),
                         Arguments.of(MUTATION + " " + QUERY, "Change", null),
                         Arguments.of(MUTATION, null, "not JSON"),
                         Arguments.of("mutation { __typename }", null, null));
    }

    private static Stream<Arguments> getQueries() {
        return Stream.of(Arguments.of("{ hello }", null, "hello", "world"),
                         Arguments.of(QUERY, "Read", "hello", "world"),
                         Arguments.of(QUERY, "", "hello", "world"),
                         Arguments.of(QUERY + " " + MUTATION, "Read", "hello", "world"),
                         Arguments.of(MUTATION + " " + QUERY, "Read", "hello", "world"),
                         Arguments.of("query mutationText { echo(message: \"mutation { increment }\") }",
                                      "mutationText", "echo", "mutation { increment }"),
                         Arguments.of("query Read { ...mutationFields } fragment mutationFields on Query { hello }",
                                      "Read", "hello", "world"),
                         Arguments.of("# mutation { increment }\n{ hello }", null, "hello", "world"));
    }

    private static Stream<Arguments> invalidOperations() {
        return Stream.of(Arguments.of("mutation {", null),
                         Arguments.of(MUTATION, "Missing"),
                         Arguments.of(QUERY, "Missing"),
                         Arguments.of(QUERY + " " + MUTATION, null),
                         Arguments.of(MUTATION + " " + QUERY, ""));
    }

    private static Stream<Arguments> postMutations() {
        return Stream.of(Arguments.of("mutation { increment }", null),
                         Arguments.of(MUTATION, "Change"),
                         Arguments.of(QUERY + " " + MUTATION, "Change"));
    }

    private static final class RecordingHandler implements InvocationHandler {
        private final InvocationHandler delegate;

        private RecordingHandler(InvocationHandler delegate) {
            this.delegate = delegate;
        }

        @Override
        public Map<String, Object> execute(String query, String operationName, Map<String, Object> variables) {
            INVOCATIONS.incrementAndGet();
            return delegate.execute(query, operationName, variables);
        }

        @Override
        public String schemaString() {
            return delegate.schemaString();
        }

        @Override
        public String defaultErrorMessage() {
            return delegate.defaultErrorMessage();
        }

        @Override
        public Set<String> blacklistedExceptions() {
            return delegate.blacklistedExceptions();
        }

        @Override
        public Set<String> whitelistedExceptions() {
            return delegate.whitelistedExceptions();
        }
    }
}
