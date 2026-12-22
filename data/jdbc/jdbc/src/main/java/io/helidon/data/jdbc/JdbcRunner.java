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
package io.helidon.data.jdbc;

import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

import javax.sql.DataSource;

import io.helidon.data.DataException;

/**
 * Owns the complete lifecycle of a prepared JDBC operation.
 * <p>
 * Query and update handlers decide result semantics, while this runner keeps
 * connection leasing, preparation, binding, cleanup, and exception translation
 * identical for every terminal. A transaction lease may retain the physical
 * connection, but result sets and statements always close before the terminal
 * returns.
 * <p>
 * JDBC warnings are not inspected. JDBC cleanup failures remain sanitized
 * before attachment to the application-visible failure tree.
 */
final class JdbcRunner {

    // A singular terminal needs the second row as evidence of non-unique cardinality.
    private static final ExecutionOptions SINGULAR_QUERY = new ExecutionOptions(2, false);

    // Updates, list terminals, and generated-key operations must not impose a provider-selected JDBC row limit.
    private static final ExecutionOptions UNBOUNDED = new ExecutionOptions(0, false);

    // Batch execution contains only infrastructure work after application bindings have been captured.
    private static final ExecutionOptions BATCH = new ExecutionOptions(0, true);

    private final DataSource dataSource;
    private final JdbcConnectionLease.Provider leaseProvider;
    private final JdbcQueryHandler queryHandler;
    private final JdbcUpdateHandler updateHandler;

    /**
     * Creates a runner with a fixed datasource and lease policy.
     *
     * @param dataSource operation datasource
     * @param leaseProvider connection lease provider
     */
    JdbcRunner(DataSource dataSource, JdbcConnectionLease.Provider leaseProvider) {
        this.dataSource = dataSource;
        this.leaseProvider = leaseProvider;
        this.queryHandler = new JdbcQueryHandler();
        this.updateHandler = new JdbcUpdateHandler(queryHandler);
    }

    /**
     * Executes an ordinary update.
     *
     * @param operation immutable operation
     * @return update count as a {@code long} value
     */
    long execute(JdbcOperation operation) {
        return run(operation, UNBOUNDED, updateHandler::execute);
    }

    /**
     * Executes captured bindings with the existing connection ownership and cleanup rules.
     *
     * @param operation The operation supplies the SQL and preparation rules.
     * @param items Each item contains a complete binding snapshot.
     * @param batchSize The maximum number of parameter sets in one JDBC submission.
     * @return The result contains detached execution evidence.
     */
    JdbcClient.BatchResult executeBatch(JdbcOperation operation, List<JdbcOperation.Bind[]> items, int batchSize) {
        JdbcBatchResult.Accumulator evidence = new JdbcBatchResult.Accumulator(items.size());
        if (items.isEmpty()) {
            return evidence.result();
        }
        try {
            // Keep the captured counts available until cleanup finishes, then freeze the result once.
            return run(operation, BATCH, scope -> {
                for (int offset = 0; offset < items.size();) {
                    int size = Math.min(batchSize, items.size() - offset);
                    int end = offset + size;
                    for (int index = offset; index < end; index++) {
                        bind(scope.statement(), items.get(index));
                        JdbcExceptionTranslator.invokeVoid("adding a JDBC batch item", scope.statement()::addBatch);
                    }
                    long[] counts;
                    try {
                        counts = JdbcExceptionTranslator.invoke("executing a JDBC batch", scope.statement()::executeLargeBatch);
                    } catch (BatchUpdateException failure) {
                        long[] partialCounts;
                        // A broken count accessor must not replace the execution diagnostic.
                        try {
                            partialCounts = failure.getLargeUpdateCounts();
                        } catch (RuntimeException countFailure) {
                            throw (SQLException) JdbcExceptionTranslator.suppress(failure,
                                    "reading JDBC batch update counts", countFailure);
                        } catch (Error countFailure) {
                            throw (Error) JdbcExceptionTranslator.mergeInfrastructure(failure,
                                    "reading JDBC batch update counts", countFailure);
                        }
                        evidence.record(offset, size, partialCounts);
                        throw failure;
                    }
                    if (!evidence.record(offset, size, counts)) {
                        throw JdbcExceptionTranslator.safeException("The JDBC driver returned invalid batch update counts.");
                    }
                    offset = end;
                    if (offset < items.size()) {
                        JdbcExceptionTranslator.invokeVoid("clearing a JDBC batch", scope.statement()::clearBatch);
                    }
                }
                return evidence;
            }).result();
        } catch (RuntimeException failure) {
            throw new JdbcBatchException(evidence.result(), JdbcExceptionTranslator.sanitize("executing a JDBC batch", failure));
        }
    }

    /**
     * Executes an exactly-one query or generated-key terminal.
     *
     * @param operation immutable operation
     * @param mapper row mapper
     * @param <T> mapped type
     * @return mapped value
     */
    <T> T one(JdbcOperation operation, JdbcClient.RowMapper<T> mapper) {
        return switch (operation.preparationPlan().resultKind()) {
        case QUERY -> run(operation, SINGULAR_QUERY, scope -> queryHandler.one(scope, mapper));
        case GENERATED_KEYS -> run(operation, UNBOUNDED, scope -> updateHandler.one(scope, mapper));
        case UPDATE -> throw incompatibleTerminal(operation, "one");
        };
    }

    /**
     * Executes a zero-or-one query or generated-key terminal.
     *
     * @param operation immutable operation
     * @param mapper row mapper
     * @param <T> mapped type
     * @return optional mapped value
     */
    <T> Optional<T> optional(JdbcOperation operation, JdbcClient.RowMapper<T> mapper) {
        return switch (operation.preparationPlan().resultKind()) {
        case QUERY -> run(operation, SINGULAR_QUERY, scope -> queryHandler.optional(scope, mapper));
        case GENERATED_KEYS -> run(operation, UNBOUNDED, scope -> updateHandler.optional(scope, mapper));
        case UPDATE -> throw incompatibleTerminal(operation, "optional");
        };
    }

    /**
     * Executes a scalar operation whose optional result also represents SQL
     * {@code NULL}.
     *
     * @param operation immutable operation
     * @param scalarType mapped scalar type
     * @param <T> scalar type
     * @return empty for no row or one SQL {@code NULL}, otherwise the value
     */
    <T> Optional<T> optionalScalar(JdbcOperation operation, Class<T> scalarType) {
        return switch (operation.preparationPlan().resultKind()) {
        case QUERY -> run(operation, SINGULAR_QUERY, scope -> queryHandler.optionalScalar(scope, scalarType));
        case GENERATED_KEYS -> run(operation, UNBOUNDED, scope -> updateHandler.optionalScalar(scope, scalarType));
        default -> throw new IllegalStateException("Optional scalar mapping requires an operation that produces rows.");
        };
    }

    /**
     * Executes an all-rows query or generated-key terminal.
     *
     * @param operation immutable operation
     * @param mapper row mapper
     * @param <T> mapped type
     * @return materialized values
     */
    <T> List<T> list(JdbcOperation operation, JdbcClient.RowMapper<T> mapper) {
        return switch (operation.preparationPlan().resultKind()) {
        case QUERY -> run(operation, UNBOUNDED, scope -> queryHandler.list(scope, mapper));
        case GENERATED_KEYS -> run(operation, UNBOUNDED, scope -> updateHandler.list(scope, mapper));
        case UPDATE -> throw incompatibleTerminal(operation, "list");
        };
    }

    /**
     * Applies portable statement-level execution controls. A driver which
     * explicitly reports row limits as unsupported retains the cursor-based
     * cardinality check. All other failures remain operation failures.
     *
     * @param statement prepared statement
     * @param options terminal execution options
     * @throws SQLException when a supported JDBC option cannot be applied
     */
    private static void applyOptions(PreparedStatement statement,
                                     ExecutionOptions options) throws SQLException {
        if (options.maxRows() == 0) {
            return;
        }
        try {
            statement.setMaxRows(options.maxRows());
        } catch (SQLFeatureNotSupportedException _) {
            // The result cursor still reads at most two rows before reporting cardinality.
        } catch (RuntimeException runtimeException) {
            throw (RuntimeException) JdbcExceptionTranslator.sanitize("setting the maximum row count for a query",
                                                                       runtimeException);
        }
    }

    /**
     * Prepares an ordinary or generated-key statement.
     *
     * @param connection leased connection
     * @param operation operation metadata
     * @return prepared statement
     * @throws SQLException when preparation fails
     */
    private static PreparedStatement prepare(Connection connection,
                                             JdbcOperation operation) throws SQLException {
        JdbcPreparationPlan plan = operation.preparationPlan();
        if (plan.resultKind() != JdbcPreparationPlan.ResultKind.GENERATED_KEYS) {
            return JdbcExceptionTranslator.invoke("preparing a JDBC statement",
                                                  () -> connection.prepareStatement(operation.sql()));
        }
        List<String> columns = plan.generatedColumns();
        return columns.isEmpty()
                ? JdbcExceptionTranslator.invoke("preparing a generated-keys JDBC statement",
                                                 () -> connection.prepareStatement(operation.sql(),
                                                                                   Statement.RETURN_GENERATED_KEYS))
                : JdbcExceptionTranslator.invoke("preparing a generated-keys JDBC statement",
                                                 () -> connection.prepareStatement(operation.sql(),
                                                                                   columns.toArray(String[]::new)));
    }

    /**
     * Applies immutable bindings in ascending JDBC position order.
     *
     * @param statement prepared statement
     * @param binds ordered bindings
     * @throws SQLException when a JDBC setter fails
     */
    private static void bind(PreparedStatement statement, JdbcOperation.Bind[] binds) throws SQLException {
        for (int index = 0; index < binds.length; index++) {
            int position = index + 1;
            JdbcOperation.Bind bind = binds[index];
            if (bind.typed()) {
                JdbcExceptionTranslator.invokeVoid("binding a typed null JDBC parameter",
                                                   () -> statement.setNull(position,
                                                                           bind.type().getVendorTypeNumber()));
            } else {
                String bindingOperation = bind.value() instanceof byte[]
                        ? "binding a binary JDBC parameter"
                        : "binding a JDBC parameter";
                JdbcExceptionTranslator.invokeVoid(bindingOperation,
                                                   () -> JdbcScalarAccess.bind(statement,
                                                                              position,
                                                                              bind.value()));
            }
        }
    }

    /**
     * Rejects any result channel following the accepted primary result.
     *
     * @param scope execution scope
     * @throws SQLException when result advancement fails
     */
    private static void rejectFollowingResults(ExecutionScope scope) throws SQLException {
        // The provider never retains multiple open results, so the baseline method has the required close behavior
        // without relying on the optional result-retention controls of getMoreResults(int).
        boolean nextIsResultSet = JdbcExceptionTranslator.invoke("advancing to the next JDBC result",
                                                                scope.statement()::getMoreResults);
        if (scope.operation().preparationPlan().resultKind() == JdbcPreparationPlan.ResultKind.QUERY) {
            // The driver closed the exhausted result set during advancement.
            scope.clearCurrentResultSet();
        }
        if (drainFromCurrent(scope, nextIsResultSet)) {
            throw new DataException("The " + JdbcExceptionTranslator.operationDescription(scope.operation())
                                            + " returned unexpected additional results.");
        }
    }

    /**
     * Closes and advances through incompatible JDBC result channels.
     *
     * @param scope current execution scope
     * @param currentIsResultSet whether the current channel is a result set
     * @return whether any result channel was present
     * @throws SQLException when result closure or advancement fails
     */
    private static boolean drainFromCurrent(ExecutionScope scope,
                                            boolean currentIsResultSet) throws SQLException {
        PreparedStatement statement = scope.statement();
        boolean found = false;
        boolean resultSet = currentIsResultSet;
        while (true) {
            if (resultSet) {
                found = true;
                ResultSet current = JdbcExceptionTranslator.invoke("reading the current JDBC result set",
                                                                  statement::getResultSet);
                if (current != null) {
                    JdbcExceptionTranslator.invokeVoid("closing an unexpected JDBC result set", current::close);
                }
            } else {
                if (!scope.updateCountPresent()) {
                    return found;
                }
                found = true;
            }
            // Baseline advancement closes the current result before exposing the next result channel.
            resultSet = JdbcExceptionTranslator.invoke("advancing to the next JDBC result",
                                                       statement::getMoreResults);
        }
    }

    /**
     * Builds an error for a missing or incompatible primary result.
     *
     * @param operation operation metadata
     * @param resultPresent whether an incompatible channel was present
     * @return data exception
     */
    private static DataException unexpectedResult(JdbcOperation operation, boolean resultPresent) {
        String detail = resultPresent ? "an incompatible result" : "no expected result";
        return new DataException("The " + JdbcExceptionTranslator.operationDescription(operation)
                                         + " returned " + detail + ".");
    }

    /**
     * Closes resources in the supplied ownership order.
     *
     * @param operation operation metadata used to translate a grouped cleanup failure
     * @param resultSet result set to close first
     * @param statement statement to close second
     * @param lease connection lease to close last
     * @param previousFailure earlier operation or cleanup failure
     * @param fatalCleanup When true, a fatal cleanup error takes precedence over an earlier nonfatal failure.
     * @return first failure, or {@code null}
     */
    private static Throwable closeAll(JdbcOperation operation,
                                      ResultSet resultSet,
                                      PreparedStatement statement,
                                      JdbcConnectionLease lease,
                                      Throwable previousFailure,
                                      boolean fatalCleanup) {
        // SQL failures must enter the bounded sanitizer before cleanup is attached. Application and mapper failures
        // keep their original identity.
        if (previousFailure instanceof SQLException) {
            Throwable failure = close(resultSet, "closing a result set", previousFailure, fatalCleanup);
            failure = close(statement, "closing a statement", failure, fatalCleanup);
            return close(lease, "closing a connection lease", failure, fatalCleanup);
        }
        Throwable failure = close(resultSet, "closing a result set", null, fatalCleanup);
        failure = close(statement, "closing a statement", failure, fatalCleanup);
        failure = close(lease, "closing a connection lease", failure, fatalCleanup);
        if (previousFailure == null) {
            return failure;
        }
        if (fatalCleanup && failure instanceof Error && !(previousFailure instanceof Error)) {
            failure.addSuppressed(previousFailure);
            return failure;
        }
        if (failure != null) {
            previousFailure.addSuppressed(cleanupException(operation, failure));
        }
        return previousFailure;
    }

    /**
     * Closes one resource and combines failures using the terminal cleanup policy.
     *
     * @param resource The resource is closed when it is present.
     * @param operation The operation identifies the cleanup step.
     * @param previousFailure The earlier failure may be null.
     * @param fatalCleanup If true, a fatal cleanup error can replace an earlier nonfatal failure.
     * @return The result is the combined failure, or {@code null} when there is no failure.
     */
    private static Throwable close(AutoCloseable resource,
                                   String operation,
                                   Throwable previousFailure,
                                   boolean fatalCleanup) {
        if (resource == null) {
            return previousFailure;
        }
        try {
            resource.close();
        } catch (Throwable closeFailure) {
            if (fatalCleanup || previousFailure == null) {
                return JdbcExceptionTranslator.mergeInfrastructure(previousFailure, operation, closeFailure);
            }
            return JdbcExceptionTranslator.suppress(previousFailure, operation, closeFailure);
        }
        return previousFailure;
    }

    /**
     * Translates a grouped cleanup failure before attaching it to an
     * application failure.
     *
     * @param operation operation metadata
     * @param failure cleanup failure
     * @return unchecked cleanup failure
     */
    private static Throwable cleanupException(JdbcOperation operation, Throwable failure) {
        if (failure instanceof SQLException sqlException) {
            return JdbcExceptionTranslator.translate(operation, sqlException);
        }
        return JdbcExceptionTranslator.sanitize("resource cleanup", failure);
    }

    /**
     * Rethrows a captured failure without losing its category.
     *
     * @param operation operation metadata
     * @param failure captured failure
     */
    private static void rethrow(JdbcOperation operation, Throwable failure) {
        if (failure instanceof SQLException sqlException) {
            throw JdbcExceptionTranslator.translate(operation, sqlException);
        }
        if (failure instanceof RuntimeException runtimeException) {
            throw runtimeException;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new DataException("The JDBC operation failed.", failure);
    }

    /**
     * Creates a diagnostic when an internal terminal and plan disagree.
     *
     * @param operation operation metadata
     * @param terminal terminal name
     * @return state exception
     */
    private static IllegalStateException incompatibleTerminal(JdbcOperation operation, String terminal) {
        return new IllegalStateException("The " + JdbcExceptionTranslator.operationDescription(operation)
                                                 + " cannot use the '" + terminal + "' terminal operation.");
    }

    /**
     * Runs one terminal inside the provider-owned resource boundary.
     *
     * @param operation immutable operation
     * @param options execution options selected by the terminal
     * @param action result-specific handler action
     * @param <T> terminal result type
     * @return terminal result
     */
    private <T> T run(JdbcOperation operation,
                      ExecutionOptions options,
                      HandlerAction<T> action) {
        // Explicit cleanup preserves every failure in resource ownership order.
        JdbcConnectionLease lease = null;
        PreparedStatement statement = null;
        ExecutionScope scope = null;
        T result = null;
        Throwable failure = null;
        try {
            // The lease provider converts checked JDBC failures before they cross its contract boundary.
            try {
                lease = leaseProvider.acquire(dataSource);
            } catch (DataException leaseFailure) {
                if (leaseFailure.getCause() instanceof SQLException sqlException) {
                    // Restore the SQL category inside the runner so the public
                    // diagnostic retains the terminal context.
                    throw sqlException;
                }
                throw leaseFailure;
            }
            Connection connection = lease.connection();
            statement = prepare(connection, operation);
            applyOptions(statement, options);
            bind(statement, operation.binds());
            scope = new ExecutionScope(operation, statement);
            result = action.execute(scope);
        } catch (Throwable caught) {
            failure = caught;
        }

        ResultSet resultSet = scope == null ? null : scope.resultSet();
        failure = closeAll(operation, resultSet, statement, lease, failure, options.fatalCleanup());
        if (failure != null) {
            rethrow(operation, failure);
        }
        return result;
    }

    /**
     * Performs terminal work while the runner owns the JDBC resources.
     *
     * @param <T> The type represents the terminal result.
     */
    @FunctionalInterface
    private interface HandlerAction<T> {

        /**
         * Executes against a prepared and bound statement.
         *
         * @param scope The runner owns the execution scope.
         * @return The terminal result is returned.
         * @throws SQLException JDBC work fails.
         */
        T execute(ExecutionScope scope) throws SQLException;
    }
    /**
     * Runner-owned view of one prepared operation.
     */
    static final class ExecutionScope {

        private final JdbcOperation operation;
        private final PreparedStatement statement;

        // Registered here so the runner closes it on every exit path.
        private ResultSet resultSet;

        // The capability belongs to this statement because pooled wrappers may differ by statement instance.
        private boolean largeUpdateCountsUnsupported;

        /**
         * Creates an execution scope.
         *
         * @param operation immutable operation
         * @param statement prepared statement
         */
        private ExecutionScope(JdbcOperation operation,
                               PreparedStatement statement) {
            this.operation = operation;
            this.statement = statement;
        }

        /**
         * Returns operation metadata.
         *
         * @return operation
         */
        JdbcOperation operation() {
            return operation;
        }

        /**
         * Returns the prepared statement.
         *
         * @return statement
         */
        PreparedStatement statement() {
            return statement;
        }

        /**
         * Verifies the result kind expected by a handler.
         *
         * @param expected expected kind
         */
        void require(JdbcPreparationPlan.ResultKind expected) {
            JdbcPreparationPlan.ResultKind actual = operation.preparationPlan().resultKind();
            if (actual != expected) {
                throw new IllegalStateException("The JDBC handler expected result kind '" + expected
                                                        + "' but received '" + actual + "'.");
            }
        }

        /**
         * Registers the operation's result set for cleanup.
         *
         * @param resultSet current result set
         */
        void resultSet(ResultSet resultSet) {
            if (this.resultSet != null && this.resultSet != resultSet) {
                throw new IllegalStateException("A JDBC operation cannot own two live result sets.");
            }
            this.resultSet = resultSet;
        }

        /**
         * Returns the current result set.
         *
         * @return current result set, or {@code null}
         */
        ResultSet resultSet() {
            return resultSet;
        }

        /**
         * Reads the current update count, preferring the large update count accessor.
         *
         * @return update count
         * @throws SQLException when JDBC access fails
         */
        long largeUpdateCount() throws SQLException {
            return readUpdateCount("reading a JDBC large update count");
        }

        /**
         * Reports whether the current result is an update-count channel.
         *
         * @return whether an update-count channel is present
         * @throws SQLException when JDBC access fails
         */
        boolean updateCountPresent() throws SQLException {
            return readUpdateCount("checking for a JDBC large update count") != -1L;
        }

        /**
         * Drains an incompatible primary channel.
         *
         * @param currentIsResultSet whether the current channel is a result set
         * @return whether a channel was present
         * @throws SQLException when result advancement fails
         */
        boolean drainFromCurrent(boolean currentIsResultSet) throws SQLException {
            return JdbcRunner.drainFromCurrent(this, currentIsResultSet);
        }

        /**
         * Rejects a result channel after the accepted primary result.
         *
         * @throws SQLException when result advancement fails
         */
        void rejectFollowingResults() throws SQLException {
            JdbcRunner.rejectFollowingResults(this);
        }

        /**
         * Creates an incompatible-result diagnostic.
         *
         * @param resultPresent whether a channel was present
         * @return data exception
         */
        DataException unexpectedResult(boolean resultPresent) {
            return JdbcRunner.unexpectedResult(operation, resultPresent);
        }

        /**
         * Reads the current update count and remembers when this statement requires the legacy accessor.
         *
         * @param operation safe diagnostic description
         * @return update count
         * @throws SQLException when JDBC access fails
         */
        private long readUpdateCount(String operation) throws SQLException {
            if (largeUpdateCountsUnsupported) {
                return JdbcExceptionTranslator.invoke("reading a JDBC update count", statement::getUpdateCount);
            }
            try {
                return statement.getLargeUpdateCount();
            } catch (SQLFeatureNotSupportedException | UnsupportedOperationException _) {
                largeUpdateCountsUnsupported = true;
                // A driver without large update count support cannot accurately represent an update affecting more
                // than Integer.MAX_VALUE rows. The fallback can return only what getUpdateCount reports. This can lose
                // exactness for an enormous update, but failing now is worse because execute may already have committed
                // the write. A DataException here would not mean that the write was rejected and could cause a caller
                // to retry it. Drivers capable of reporting such counts should implement the large update count
                // accessor.
                return JdbcExceptionTranslator.invoke("reading a JDBC update count", statement::getUpdateCount);
            } catch (RuntimeException runtimeException) {
                throw (RuntimeException) JdbcExceptionTranslator.sanitize(operation, runtimeException);
            }
        }

        /**
         * Clears the result-set reference after JDBC closes the current query
         * result during advancement.
         */
        private void clearCurrentResultSet() {
            resultSet = null;
        }

    }

    /**
     * Execution and cleanup controls selected by a terminal before JDBC resources are acquired.
     * A zero maximum leaves the driver row limit unchanged.
     *
     * @param maxRows A positive value limits rows exposed by the statement. Zero leaves the row limit unchanged.
     * @param fatalCleanup When true, a fatal cleanup error takes precedence over an earlier nonfatal failure.
     */
    private record ExecutionOptions(int maxRows, boolean fatalCleanup) {

        ExecutionOptions {
            if (maxRows < 0) {
                throw new IllegalArgumentException("The maximum row count must not be negative.");
            }
        }
    }

}
