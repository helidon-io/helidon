/*
 * Copyright (c) 2020, 2026 Oracle and/or its affiliates.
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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.helidon.config.Config;

import graphql.GraphQL;
import graphql.analysis.MaxQueryComplexityInstrumentation;
import graphql.analysis.MaxQueryDepthInstrumentation;
import graphql.execution.SubscriptionExecutionStrategy;
import graphql.execution.instrumentation.ChainedInstrumentation;
import graphql.execution.instrumentation.Instrumentation;
import graphql.language.Document;
import graphql.parser.Parser;
import graphql.parser.ParserEnvironment;
import graphql.parser.ParserOptions;
import graphql.schema.GraphQLSchema;
import graphql.schema.idl.SchemaPrinter;

import static io.helidon.graphql.server.GraphQlConstants.DEFAULT_ERROR_MESSAGE;
import static io.helidon.graphql.server.GraphQlConstants.DEFAULT_MAX_QUERY_COMPLEXITY;
import static io.helidon.graphql.server.GraphQlConstants.DEFAULT_MAX_QUERY_DEPTH;

/**
 * Invocation handler that allows execution of GraphQL requests without a WebServer.
 */
public interface InvocationHandler {
    /**
     * Create a handler for GraphQL schema.
     *
     * @param schema schema to use
     * @return a new invocation handler
     */
    static InvocationHandler create(GraphQLSchema schema) {
        return builder().schema(schema).build();
    }

    /**
     * Fluent API builder to configure the invocation handler.
     * @return a new builder
     */
    static Builder builder() {
        return new Builder();
    }

    /**
     * Execute a GraphQL query.
     *
     * @param query query string
     * @return GraphQL result
     */
    default Map<String, Object> execute(String query) {
        return execute(query, null, Map.of());
    }

    /**
     * Execute a GraphQL query.
     *
     * @param query query string
     * @param operationName operation name
     * @param variables variables to use (optional)
     * @return GraphQL result
     */
    Map<String, Object> execute(String query, String operationName, Map<String, Object> variables);

    /**
     * Parse a complete GraphQL query document using the operation parser options.
     *
     * Custom handlers may override this method to reuse a parsed-document cache. Cached documents must correspond to the
     * complete query and the current operation parser options. HTTP GET operation selection is checked on every request,
     * including requests using a cached document.
     *
     * @param query query string
     * @return parsed document
     * @throws graphql.parser.InvalidSyntaxException if the document cannot be parsed within the operation parser limits
     */
    default Document parse(String query) {
        Objects.requireNonNull(query, "query");
        ParserEnvironment environment = ParserEnvironment.newParserEnvironment()
                .document(query)
                .parserOptions(ParserOptions.getDefaultOperationParserOptions())
                .build();
        return Parser.parse(environment);
    }

    /**
     * Execute a parsed GraphQL query without an operation name.
     *
     * The document must be the result of parsing the complete query. It still requires schema validation before execution.
     * The built-in handler reuses the document for validation and execution. For compatibility with existing custom handlers,
     * the default implementation delegates to {@link #execute(String, String, Map)}. Custom handlers can override this
     * method to avoid parsing the query again.
     *
     * @param query original query string
     * @param document parsed query document
     * @param variables variables to use, or an empty map
     * @return GraphQL result
     */
    default Map<String, Object> executeParsed(String query, Document document, Map<String, Object> variables) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(document, "document");
        Objects.requireNonNull(variables, "variables");
        return execute(query, null, variables);
    }

    /**
     * Execute a parsed GraphQL query with an operation name.
     *
     * The document must be the result of parsing the complete query. It still requires schema validation before execution.
     * The built-in handler reuses the document for validation and execution. For compatibility with existing custom handlers,
     * the default implementation delegates to {@link #execute(String, String, Map)}. Custom handlers can override this
     * method to avoid parsing the query again.
     *
     * @param query original query string
     * @param document parsed query document
     * @param operationName operation name; an empty string selects the sole operation
     * @param variables variables to use, or an empty map
     * @return GraphQL result
     */
    default Map<String, Object> executeParsed(String query,
                                              Document document,
                                              String operationName,
                                              Map<String, Object> variables) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(document, "document");
        Objects.requireNonNull(operationName, "operationName");
        Objects.requireNonNull(variables, "variables");
        return execute(query, operationName, variables);
    }

    /**
     * The schema of this GraphQL endpoint.
     *
     * @return schema as a string
     */
    String schemaString();

    /**
     * Configured default error message.
     *
     * @return default error message
     */
    String defaultErrorMessage();

    /**
     * Configured set of exceptions that are blacklisted.
     *
     * @return blacklisted exception class set
     */
    Set<String> blacklistedExceptions();

    /**
     * Configured set of exceptions that are whitelisted.
     *
     * @return whitelisted exception class set
     */
    Set<String> whitelistedExceptions();

    /**
     * Fluent API builder to configure the invocation handler.
     */
    class Builder implements io.helidon.common.Builder<Builder, InvocationHandler> {
        private final Set<String> blacklistedExceptions = new HashSet<>();
        private final Set<String> whitelistedExceptions = new HashSet<>();

        private String defaultErrorMessage = DEFAULT_ERROR_MESSAGE;
        private int maxQueryDepth = DEFAULT_MAX_QUERY_DEPTH;
        private int maxQueryComplexity = DEFAULT_MAX_QUERY_COMPLEXITY;
        private GraphQLSchema schema;
        private SchemaPrinter schemaPrinter;

        private Builder() {
        }

        @Override
        public InvocationHandler build() {
            if (schema == null) {
                throw new IllegalStateException("GraphQL schema must be configured");
            }

            GraphQL.Builder graphQlBuilder = GraphQL.newGraphQL(schema)
                    .subscriptionExecutionStrategy(new SubscriptionExecutionStrategy());
            configureInstrumentation(graphQlBuilder);
            GraphQL graphQl = graphQlBuilder.build();

            SchemaPrinter.Options options = SchemaPrinter.Options
                    .defaultOptions()
                    .includeDirectives(false)
                    .useAstDefinitions(false)
                    .includeScalarTypes(true);

            schemaPrinter = new SchemaPrinter(options);

            return new InvocationHandlerImpl(this, graphQl);
        }

        /**
         * Update builder from configuration.
         *
         * Configuration options:
         * <table class="config">
         * <caption>Optional configuration parameters</caption>
         * <tr>
         *     <th>key</th>
         *     <th>default value</th>
         *     <th>description</th>
         * </tr>
         * <tr>
         *     <td>default-error-message</td>
         *     <td>{@value io.helidon.graphql.server.GraphQlConstants#DEFAULT_ERROR_MESSAGE}</td>
         *     <td>Error message used for internal errors that are not whitelisted.</td>
         * </tr>
         * <tr>
         *     <td>max-query-depth</td>
         *     <td>{@value io.helidon.graphql.server.GraphQlConstants#DEFAULT_MAX_QUERY_DEPTH}</td>
         *     <td>Maximum GraphQL query depth. Must not be negative. Set to {@code 0} to disable the limit.</td>
         * </tr>
         * <tr>
         *     <td>max-query-complexity</td>
         *     <td>{@value io.helidon.graphql.server.GraphQlConstants#DEFAULT_MAX_QUERY_COMPLEXITY}</td>
         *     <td>Maximum GraphQL query complexity. Must not be negative. Set to {@code 0} to disable the limit.</td>
         * </tr>
         * <tr>
         *     <td>exception-white-list</td>
         *     <td>&nbsp;</td>
         *     <td>Array of exceptions classes. If an {@link java.lang.Error} or a {@link java.lang.RuntimeException}
         *     of this type is caught, its message will be propagated to the caller.</td>
         * </tr>
         * <tr>
         *     <td>exception-black-list</td>
         *     <td>&nbsp;</td>
         *     <td>Array of exception classes. If a checked {@link java.lang.Exception} is called, its message
         *     is propagated to the caller, unless it is in the blacklist.</td>
         * </tr>
         * </table>
         *
         * @param config configuration to use
         * @return updated builder instance
         */
        public Builder config(Config config) {
            config.get("default-error-message").asString().ifPresent(this::defaultErrorMessage);
            config.get("max-query-depth").asInt().ifPresent(this::maxQueryDepth);
            config.get("max-query-complexity").asInt().ifPresent(this::maxQueryComplexity);
            config.get("exception-white-list").asList(String.class)
                    .stream()
                    .flatMap(List::stream)
                    .forEach(this::addWhitelistedException);
            config.get("exception-black-list").asList(String.class)
                    .stream()
                    .flatMap(List::stream)
                    .forEach(this::addBlacklistedException);

            return this;
        }

        /**
         * Configure the GraphQL schema to be used.
         *
         * @param schema schema to handle by this support
         * @return updated builder instance
         */
        public Builder schema(GraphQLSchema schema) {
            this.schema = schema;
            return this;
        }

        /**
         * Default error message to return when an internal server error occurs.
         *
         * @param defaultErrorMessage default error message
         * @return updated builder instance
         */
        public Builder defaultErrorMessage(String defaultErrorMessage) {
            this.defaultErrorMessage = defaultErrorMessage;
            return this;
        }

        /**
         * Maximum allowed GraphQL query depth. Set to {@code 0} to disable the limit.
         *
         * @param maxQueryDepth maximum query depth
         * @return updated builder instance
         * @throws IllegalArgumentException if the depth is negative
         */
        public Builder maxQueryDepth(int maxQueryDepth) {
            if (maxQueryDepth < 0) {
                throw new IllegalArgumentException("Maximum query depth cannot be negative");
            }
            this.maxQueryDepth = maxQueryDepth;
            return this;
        }

        /**
         * Maximum allowed GraphQL query complexity. Set to {@code 0} to disable the limit.
         *
         * @param maxQueryComplexity maximum query complexity
         * @return updated builder instance
         * @throws IllegalArgumentException if the complexity is negative
         */
        public Builder maxQueryComplexity(int maxQueryComplexity) {
            if (maxQueryComplexity < 0) {
                throw new IllegalArgumentException("Maximum query complexity cannot be negative");
            }
            this.maxQueryComplexity = maxQueryComplexity;
            return this;
        }

        /**
         * Blacklisted error classes that will not return error message back to caller.
         *
         * @param classNames names of classes to deny for checked exceptions
         * @return updated builder instance
         */
        public Builder exceptionBlacklist(String[] classNames) {
            for (String className : classNames) {
                addBlacklistedException(className);
            }
            return this;
        }

        /**
         * Add an exception to the blacklist. If a blacklisted exception is thrown, {@link #defaultErrorMessage(String)}
         * is returned instead.
         *
         * @param exceptionClass exception to blacklist
         * @return updated builder instance
         */
        public Builder addBlacklistedException(String exceptionClass) {
            blacklistedExceptions.add(exceptionClass);
            return this;
        }

        /**
         * Whitelisted error classes that will return error message back to caller.
         *
         * @param classNames names of classes to allow for runtime exceptions and errors
         * @return updated builder instance
         */
        public Builder exceptionWhitelist(String[] classNames) {
            for (String className : classNames) {
                addWhitelistedException(className);
            }
            return this;
        }

        /**
         * Add an exception to the whitelist. If a whitelisted exception is thrown, its message is returned, otherwise
         * {@link #defaultErrorMessage(String)} is returned.
         *
         * @param exceptionClass exception to whitelist
         * @return updated builder instance
         */
        public Builder addWhitelistedException(String exceptionClass) {
            whitelistedExceptions.add(exceptionClass);
            return this;
        }

        GraphQLSchema schema() {
            return schema;
        }

        String defaultErrorMessage() {
            return defaultErrorMessage;
        }

        Set<String> denyExceptions() {
            return blacklistedExceptions;
        }

        Set<String> allowExceptions() {
            return whitelistedExceptions;
        }

        SchemaPrinter schemaPrinter() {
            return schemaPrinter;
        }

        private void configureInstrumentation(GraphQL.Builder graphQlBuilder) {
            List<Instrumentation> instrumentations = new ArrayList<>(2);
            if (maxQueryDepth > 0) {
                instrumentations.add(new MaxQueryDepthInstrumentation(maxQueryDepth));
            }
            if (maxQueryComplexity > 0) {
                instrumentations.add(new MaxQueryComplexityInstrumentation(maxQueryComplexity));
            }

            if (instrumentations.size() == 1) {
                graphQlBuilder.instrumentation(instrumentations.get(0));
            } else if (!instrumentations.isEmpty()) {
                graphQlBuilder.instrumentation(new ChainedInstrumentation(instrumentations));
            }
        }
    }
}
