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

package io.helidon.graphql.server;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.http.Http;
import io.helidon.media.jsonb.JsonbSupport;
import io.helidon.webclient.WebClient;
import io.helidon.webclient.WebClientResponse;
import io.helidon.webserver.WebServer;

import graphql.language.Document;
import graphql.parser.ParserOptions;
import graphql.schema.GraphQLSchema;
import graphql.schema.idl.RuntimeWiring;
import graphql.schema.idl.SchemaGenerator;
import graphql.schema.idl.SchemaParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;

@Isolated("Changes GraphQL Java global parser options")
class GraphQlHttpMethodTest {
    private static final String MIXED_DOCUMENT = "query Read { count } mutation Change { increment }";

    private final AtomicInteger mutations = new AtomicInteger();
    private final AtomicInteger invocations = new AtomicInteger();

    private ExecutorService executor;
    private WebServer server;
    private WebClient client;

    @BeforeEach
    void startServer() {
        executor = Executors.newSingleThreadExecutor();
        InvocationHandler delegate = InvocationHandler.create(schema(mutations));
        InvocationHandler handler = new RecordingInvocationHandler(delegate, invocations);
        GraphQlSupport support = GraphQlSupport.builder()
                .permitAll(true)
                .executor(executor)
                .invocationHandler(handler)
                .build();
        GraphQlSupport directSupport = GraphQlSupport.builder()
                .permitAll(true)
                .executor(executor)
                .invocationHandler(delegate)
                .webContext("/direct-graphql")
                .build();
        GraphQlSupport cachingSupport = GraphQlSupport.builder()
                .permitAll(true)
                .executor(executor)
                .invocationHandler(new RecordingInvocationHandler(delegate, invocations, true))
                .webContext("/cached-graphql")
                .build();
        server = WebServer.builder()
                .host("127.0.0.1")
                .port(0)
                .routing(routing -> routing.register(support).register(directSupport).register(cachingSupport))
                .build();
        server.start().await(10, TimeUnit.SECONDS);
        client = WebClient.builder().addMediaSupport(JsonbSupport.create()).build();
    }

    @AfterEach
    void stopServer() throws InterruptedException {
        try {
            if (server != null) {
                server.shutdown().await(10, TimeUnit.SECONDS);
            }
        } finally {
            if (executor != null) {
                executor.shutdownNow();
                assertThat(executor.awaitTermination(10, TimeUnit.SECONDS), is(true));
            }
        }
    }

    @Test
    void getMutationIsRejectedBeforeInvocation() {
        assertRejected(get("mutation { increment }"), 405);
    }

    @Test
    void getNamedMutationIsRejectedBeforeInvocation() {
        assertRejected(get("mutation Change { increment }", "Change"), 405);
    }

    @Test
    void getMutationWithVariablesIsRejectedBeforeInvocation() {
        assertRejected(get("mutation Change($amount: Int!) { increment(amount: $amount) }",
                           "Change", "{\"amount\":3}"), 405);
    }

    @Test
    void getSelectedMutationInMixedDocumentIsRejected() {
        assertRejected(get(MIXED_DOCUMENT, "Change"), 405);
    }

    @Test
    void getQueryRemainsSupported() {
        assertThat(((Number) data(get("{ count }")).get("count")).intValue(), is(0));
        assertThat(invocations.get(), is(1));
        assertThat(mutations.get(), is(0));
    }

    @Test
    void getJsonNullVariablesUseEmptyMap() {
        Response direct = getAt("/direct-graphql", "{ count }", null, "null");
        assertThat(((Number) data(direct).get("count")).intValue(), is(0));

        Response custom = get("{ count }", null, "null");
        assertThat(((Number) data(custom).get("count")).intValue(), is(0));
        assertThat(invocations.get(), is(1));
        assertThat(mutations.get(), is(0));
    }

    @Test
    void getQueryIsParsedOnlyOnce() {
        AtomicInteger parsedCountFields = new AtomicInteger();
        ParserOptions previous = ParserOptions.getDefaultOperationParserOptions();
        try {
            ParserOptions.setDefaultOperationParserOptions(previous.transform(builder -> builder.parsingListener(token -> {
                if ("count".equals(token.getText())) {
                    parsedCountFields.incrementAndGet();
                }
            })));

            Response response = getAt("/direct-graphql", "{ count }", null, null);

            assertThat(((Number) data(response).get("count")).intValue(), is(0));
            assertThat(parsedCountFields.get(), is(1));
        } finally {
            ParserOptions.setDefaultOperationParserOptions(previous);
        }
    }

    @Test
    void getCachedDocumentIsReusedAndOperationIsCheckedOnEveryRequest() {
        AtomicInteger parsedCountFields = new AtomicInteger();
        ParserOptions previous = ParserOptions.getDefaultOperationParserOptions();
        try {
            ParserOptions.setDefaultOperationParserOptions(previous.transform(builder -> builder.parsingListener(token -> {
                if ("count".equals(token.getText())) {
                    parsedCountFields.incrementAndGet();
                }
            })));

            Response firstQuery = getAt("/cached-graphql", MIXED_DOCUMENT, "Read", null);
            assertThat(((Number) data(firstQuery).get("count")).intValue(), is(0));
            Response mutation = getAt("/cached-graphql", MIXED_DOCUMENT, "Change", null);
            assertThat(mutation.status(), is(405));
            assertThat(mutation.allow(), is("POST"));
            assertThat(mutation.entity().get("errors"), notNullValue());
            assertThat(mutation.entity().containsKey("data"), is(false));
            assertThat(invocations.get(), is(1));
            assertThat(mutations.get(), is(0));

            Response repeatedQuery = getAt("/cached-graphql", MIXED_DOCUMENT, "Read", null);
            assertThat(((Number) data(repeatedQuery).get("count")).intValue(), is(0));
            assertThat(invocations.get(), is(2));
            assertThat(parsedCountFields.get(), is(1));
        } finally {
            ParserOptions.setDefaultOperationParserOptions(previous);
        }
    }

    @Test
    void getParsedQueryPreservesOperationSelectionAndVariables() {
        String document = "mutation Change { increment } query Read($text: String!) { echo(text: $text) }";
        Response response = getAt("/direct-graphql", document, "Read", "{\"text\":\"hello\"}");

        assertThat(data(response).get("echo"), is("hello"));
        assertThat(mutations.get(), is(0));
    }

    @Test
    void getParsedQueryIsStillSchemaValidated() {
        Response response = getAt("/direct-graphql", "{ missingField }", null, null);

        assertThat(response.status(), is(200));
        assertThat(response.entity().get("errors"), notNullValue());
        assertThat(response.entity().get("data"), nullValue());
        assertThat(mutations.get(), is(0));
    }

    @Test
    void getSelectedQueryInMixedDocumentRemainsSupported() {
        assertThat(((Number) data(get(MIXED_DOCUMENT, "Read")).get("count")).intValue(), is(0));
        assertThat(((Number) data(get("mutation Change { increment } query Read { count }", "Read"))
                .get("count")).intValue(), is(0));
        assertThat(invocations.get(), is(2));
        assertThat(mutations.get(), is(0));
    }

    @Test
    void getQueryContainingMutationTextRemainsSupported() {
        Response response = get("# mutation Change { increment }\n"
                                        + "query Read { echo(text: \"mutation { increment }\") count }");

        assertThat(data(response).get("echo"), is("mutation { increment }"));
        assertThat(mutations.get(), is(0));
    }

    @Test
    void getQueryWithFragmentRemainsSupported() {
        Response response = get("query Read { ...Fields } fragment Fields on Query { count }", "Read");

        assertThat(((Number) data(response).get("count")).intValue(), is(0));
        assertThat(invocations.get(), is(1));
    }

    @Test
    void getEmptyOperationNameSelectsSingleQuery() {
        assertThat(((Number) data(get("query Read { count }", "")).get("count")).intValue(), is(0));
    }

    @Test
    void getEmptyOperationNameDoesNotAllowMutation() {
        assertRejected(get("mutation Change { increment }", ""), 405);
    }

    @Test
    void postMutationRemainsSupported() {
        Response response = post("mutation Change { increment }", null);

        assertThat(((Number) data(response).get("increment")).intValue(), is(1));
        assertThat(mutations.get(), is(1));
        assertThat(invocations.get(), is(1));
        assertThat(((Number) data(get("{ count }")).get("count")).intValue(), is(1));
    }

    @Test
    void postSelectedMutationInMixedDocumentRemainsSupported() {
        Response response = post(MIXED_DOCUMENT, "Change");

        assertThat(((Number) data(response).get("increment")).intValue(), is(1));
        assertThat(mutations.get(), is(1));
    }

    @Test
    void getAmbiguousOperationIsRejectedBeforeInvocation() {
        assertRejected(get(MIXED_DOCUMENT), 400);
    }

    @Test
    void getEmptyOperationNameDoesNotSelectFromMultipleOperations() {
        assertRejected(get(MIXED_DOCUMENT, ""), 400);
    }

    @Test
    void getUnknownOperationIsRejectedBeforeInvocation() {
        assertRejected(get(MIXED_DOCUMENT, "Missing"), 400);
    }

    @Test
    void getDuplicateOperationNamesAreRejectedBeforeInvocation() {
        assertRejected(get("mutation Same { increment } query Same { count }", "Same"), 400);
        assertRejected(get("query Same { count } mutation Same { increment }", "Same"), 400);
    }

    @Test
    void getInvalidDocumentIsRejectedBeforeInvocation() {
        assertRejected(get("mutation Change {"), 400);
    }

    @Test
    void getDocumentWithoutOperationIsRejectedBeforeInvocation() {
        assertRejected(get("fragment Fields on Query { count }"), 400);
    }

    @Test
    void getSchemaValidationErrorsKeepExistingHandling() {
        Response response = get("{ missingField }");

        assertThat(response.status(), is(200));
        assertThat(response.entity().get("errors"), notNullValue());
        assertThat(invocations.get(), is(1));
        assertThat(mutations.get(), is(0));
    }

    @Test
    void getQueryUsesOperationParserOptions() {
        ParserOptions previous = ParserOptions.getDefaultParserOptions();
        try {
            ParserOptions.setDefaultParserOptions(previous.transform(builder -> builder.maxCharacters(1)));

            assertThat(((Number) data(get("{ count }")).get("count")).intValue(), is(0));
            assertThat(invocations.get(), is(1));
        } finally {
            ParserOptions.setDefaultParserOptions(previous);
        }
    }

    @Test
    void getQueryHonorsOperationParserLimitsBeforeInvocation() {
        ParserOptions previous = ParserOptions.getDefaultOperationParserOptions();
        try {
            ParserOptions.setDefaultOperationParserOptions(previous.transform(builder -> builder.maxCharacters(1)));

            assertRejected(get("{ count }"), 400);
        } finally {
            ParserOptions.setDefaultOperationParserOptions(previous);
        }
    }

    private static GraphQLSchema schema(AtomicInteger mutations) {
        String definition = "type Query { count: Int! echo(text: String!): String! }\n"
                + "type Mutation { increment(amount: Int = 1): Int! }";
        RuntimeWiring wiring = RuntimeWiring.newRuntimeWiring()
                // Rules 0.1 and 1.5: Java 17 requires a name for the unused data-fetcher parameter.
                .type("Query", type -> type.dataFetcher("count", env -> mutations.get())
                        .dataFetcher("echo", env -> env.getArgument("text")))
                .type("Mutation", type -> type.dataFetcher("increment", env -> mutations.addAndGet(env.getArgument("amount"))))
                .build();
        return new SchemaGenerator().makeExecutableSchema(new SchemaParser().parse(definition), wiring);
    }

    @SuppressWarnings("unchecked")
    private static Response response(WebClientResponse response) {
        Map<String, Object> entity = response.content().as(LinkedHashMap.class).await(10, TimeUnit.SECONDS);
        return new Response(response.status().code(), response.headers().first(Http.Header.ALLOW).orElse(""), entity);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(Response response) {
        assertThat(response.status(), is(200));
        assertThat(response.entity().containsKey("errors"), is(false));
        Map<String, Object> data = (Map<String, Object>) response.entity().get("data");
        assertThat(data, notNullValue());
        return data;
    }

    private Response get(String document) {
        return get(document, null, null);
    }

    private Response get(String document, String operationName) {
        return get(document, operationName, null);
    }

    private Response get(String document, String operationName, String variables) {
        return getAt("/graphql", document, operationName, variables);
    }

    private Response getAt(String path, String document, String operationName, String variables) {
        var request = client.get().uri("http://127.0.0.1:" + server.port() + path).queryParam("query", document);
        if (operationName != null) {
            request.queryParam("operationName", operationName);
        }
        if (variables != null) {
            request.queryParam("variables", variables);
        }
        return response(request.request().await(10, TimeUnit.SECONDS));
    }

    private Response post(String document, String operationName) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", document);
        if (operationName != null) {
            body.put("operationName", operationName);
        }
        return response(client.post().uri(endpoint()).submit(body).await(10, TimeUnit.SECONDS));
    }

    private String endpoint() {
        return "http://127.0.0.1:" + server.port() + "/graphql";
    }

    private void assertRejected(Response response, int status) {
        assertThat(response.status(), is(status));
        assertThat(response.entity().get("errors"), notNullValue());
        assertThat(response.entity().containsKey("data"), is(false));
        if (status == 405) {
            assertThat(response.allow(), is("POST"));
        }
        assertThat(invocations.get(), is(0));
        assertThat(mutations.get(), is(0));
    }

    private record Response(int status, String allow, Map<String, Object> entity) {
    }

    private static final class RecordingInvocationHandler implements InvocationHandler {
        private final InvocationHandler delegate;
        private final AtomicInteger invocations;
        private final boolean reuseDocuments;
        private final Map<String, Document> documents = new HashMap<>();

        private ParserOptions parserOptions;

        private RecordingInvocationHandler(InvocationHandler delegate, AtomicInteger invocations) {
            this(delegate, invocations, false);
        }

        private RecordingInvocationHandler(InvocationHandler delegate, AtomicInteger invocations, boolean reuseDocuments) {
            this.delegate = delegate;
            this.invocations = invocations;
            this.reuseDocuments = reuseDocuments;
        }

        @Override
        public Map<String, Object> execute(String query, String operationName, Map<String, Object> variables) {
            invocations.incrementAndGet();
            return delegate.execute(query, operationName, variables);
        }

        @Override
        public Document parse(String query) {
            if (!reuseDocuments) {
                return InvocationHandler.super.parse(query);
            }
            ParserOptions current = ParserOptions.getDefaultOperationParserOptions();
            if (parserOptions != current) {
                documents.clear();
                parserOptions = current;
            }
            return documents.computeIfAbsent(query, delegate::parse);
        }

        @Override
        public Map<String, Object> executeParsed(String query, Document document, Map<String, Object> variables) {
            if (!reuseDocuments) {
                return InvocationHandler.super.executeParsed(query, document, variables);
            }
            invocations.incrementAndGet();
            return delegate.executeParsed(query, document, variables);
        }

        @Override
        public Map<String, Object> executeParsed(String query,
                                                 Document document,
                                                 String operationName,
                                                 Map<String, Object> variables) {
            if (!reuseDocuments) {
                return InvocationHandler.super.executeParsed(query, document, operationName, variables);
            }
            invocations.incrementAndGet();
            return delegate.executeParsed(query, document, operationName, variables);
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
