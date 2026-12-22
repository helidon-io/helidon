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

import java.sql.Connection;
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import io.helidon.data.DataException;
import io.helidon.data.NonUniqueResultException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdbcRunnerFailureTest {
    private DataSource dataSource;
    private Connection connection;
    private PreparedStatement statement;
    private JdbcClient client;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        statement = mock(PreparedStatement.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement("UPDATE TEST_VALUE SET VALUE = 1")).thenReturn(statement);
        when(connection.prepareStatement("INSERT INTO TEST_VALUE DEFAULT VALUES",
                                         Statement.RETURN_GENERATED_KEYS)).thenReturn(statement);
        client = JdbcTestClients.create(dataSource);
    }

    /**
     * Verifies that a driver-provided negative large-update result is rejected
     * for both ordinary updates and generated-key operations.
     */
    @Test
    void rejectsMissingUpdateCountForOrdinaryAndGeneratedKeyUpdates() throws Exception {
        when(statement.execute()).thenReturn(false);
        when(statement.getLargeUpdateCount()).thenReturn(-1L);

        DataException updateFailure = assertThrows(DataException.class,
                                                   () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());
        assertThat(updateFailure.getMessage(), containsString("no expected result"));
        verify(statement).close();
        verify(connection).close();

        setUp();
        when(statement.execute()).thenReturn(false);
        when(statement.getLargeUpdateCount()).thenReturn(-1L);
        DataException keyFailure = assertThrows(DataException.class,
                                                () -> client.create("INSERT INTO TEST_VALUE DEFAULT VALUES")
                                                        .generatedKeys()
                                                        .map(row -> row.get(1, Long.class))
                                                        .one());
        assertThat(keyFailure.getMessage(), containsString("no expected result"));
        verify(statement).close();
        verify(connection).close();
    }

    @Test
    void closesTheConnectionWhenPreparationFailsAndRetainsSqlDiagnostics() throws Exception {
        SQLException prepareFailure = new SQLException("prepare failed", "42000", 91);
        when(connection.prepareStatement("UPDATE TEST_VALUE SET VALUE = 1")).thenThrow(prepareFailure);

        DataException failure = assertThrows(DataException.class,
                                             () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());

        assertSafeSqlCause(failure.getCause(), prepareFailure);
        assertThat(failure.getMessage(), containsString("SQLSTATE '42000'"));
        assertThat(failure.getMessage(), containsString("vendor code 91"));
        verify(connection).close();
    }

    @Test
    void translatesConnectionAcquisitionFailureWithoutTouchingJdbcResources() throws Exception {
        SQLException acquisitionFailure = new SQLException("acquire failed", "08001", 90);
        when(dataSource.getConnection()).thenThrow(acquisitionFailure);

        DataException failure = assertThrows(DataException.class,
                                             () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());

        assertSafeSqlCause(failure.getCause(), acquisitionFailure);
        verify(connection, never()).clearWarnings();
        verify(statement, never()).execute();
    }

    /**
     * Verifies that every owned execution channel rejects a non-auto-commit
     * connection before preparing a statement and invalidates the connection.
     */
    @Test
    void rejectsOwnedConnectionsWithoutAutoCommitBeforeEveryExecutionChannel() throws Exception {
        when(connection.getAutoCommit()).thenReturn(false);

        assertOwnedAutoCommitFailure(() -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());
        verify(connection, never()).prepareStatement("UPDATE TEST_VALUE SET VALUE = 1");

        setUp();
        when(connection.getAutoCommit()).thenReturn(false);

        assertOwnedAutoCommitFailure(() -> client.create("SELECT VALUE FROM TEST_VALUE")
                .map(String.class)
                .list());
        verify(connection, never()).prepareStatement("SELECT VALUE FROM TEST_VALUE");

        setUp();
        when(connection.getAutoCommit()).thenReturn(false);

        assertOwnedAutoCommitFailure(() -> client.create("INSERT INTO TEST_VALUE DEFAULT VALUES")
                .generatedKeys()
                .map(row -> row.get(1, Long.class))
                .list());
        verify(connection, never()).prepareStatement("INSERT INTO TEST_VALUE DEFAULT VALUES",
                                                     Statement.RETURN_GENERATED_KEYS);
    }

    /**
     * Verifies that an owned connection whose auto-commit state cannot be inspected during acquisition or release is
     * invalidated rather than returned for possible pool reuse.
     */
    @Test
    void invalidatesTheOwnedConnectionWhenAutoCommitInspectionFails() throws Exception {
        SQLException inspectionFailure = new SQLException("auto-commit inspection failed", "08000", 96);
        when(connection.getAutoCommit()).thenThrow(inspectionFailure);

        DataException failure = assertThrows(DataException.class,
                                             () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());

        assertSafeSqlCause(failure.getCause(), inspectionFailure);
        InOrder cleanup = inOrder(connection);
        cleanup.verify(connection).abort(any());
        cleanup.verify(connection).close();
        verify(connection, never()).prepareStatement("UPDATE TEST_VALUE SET VALUE = 1");
        verify(statement, never()).execute();

        setUp();
        SQLException releaseInspectionFailure = new SQLException("release inspection failed", "08000", 97);
        when(connection.getAutoCommit()).thenReturn(true).thenThrow(releaseInspectionFailure);
        prepareSuccessfulUpdate();

        DataException releaseFailure = assertThrows(DataException.class,
                                                    () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());

        assertSafeSqlCause(releaseFailure.getCause(), releaseInspectionFailure);
        InOrder releaseCleanup = inOrder(statement, connection);
        releaseCleanup.verify(statement).close();
        releaseCleanup.verify(connection).getAutoCommit();
        releaseCleanup.verify(connection).abort(any());
        releaseCleanup.verify(connection).close();
    }

    /**
     * Verifies that a successful operation cannot return normally after changing its owned connection to manual-commit
     * mode. The provider rolls back its work, restores auto-commit, and safely closes the connection before reporting
     * the invariant violation.
     */
    @Test
    void rejectsTheOperationWhenExecutionDisablesAutoCommit() throws Exception {
        when(connection.getAutoCommit()).thenReturn(true, false);
        prepareSuccessfulUpdate();

        DataException failure = assertThrows(DataException.class,
                                             () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());

        assertThat(failure.getCause(), instanceOf(SQLException.class));
        assertThat(failure.getCause().getMessage(),
                   is("The JDBC operation must leave its connection with auto-commit enabled."));
        InOrder cleanup = inOrder(statement, connection);
        cleanup.verify(statement).close();
        cleanup.verify(connection).getAutoCommit();
        cleanup.verify(connection).rollback();
        cleanup.verify(connection).setAutoCommit(true);
        cleanup.verify(connection).close();
        verify(connection, never()).abort(any());
    }

    /**
     * Verifies that rollback or auto-commit restoration failure prevents an operation-owned connection from returning
     * to ordinary pool reuse. The invariant violation remains primary and recovery diagnostics remain sanitized.
     */
    @Test
    void invalidatesTheOwnedConnectionWhenAutoCommitRecoveryFails() throws Exception {
        SQLException rollbackFailure = new SQLException("private rollback failure", "08007", 98);
        when(connection.getAutoCommit()).thenReturn(true, false);
        doThrow(rollbackFailure).when(connection).rollback();
        prepareSuccessfulUpdate();

        DataException failure = assertThrows(DataException.class,
                                             () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());

        assertThat(failure.getCause().getMessage(),
                   is("The JDBC operation must leave its connection with auto-commit enabled."));
        assertThat(failure.getCause().getSuppressed().length, is(1));
        assertSafeSqlCause(failure.getCause().getSuppressed()[0], rollbackFailure);
        InOrder rollbackCleanup = inOrder(statement, connection);
        rollbackCleanup.verify(statement).close();
        rollbackCleanup.verify(connection).getAutoCommit();
        rollbackCleanup.verify(connection).rollback();
        rollbackCleanup.verify(connection).abort(any());
        rollbackCleanup.verify(connection).close();
        verify(connection, never()).setAutoCommit(true);

        setUp();
        SQLException restorationFailure = new SQLException("private restoration failure", "08006", 99);
        when(connection.getAutoCommit()).thenReturn(true, false);
        doThrow(restorationFailure).when(connection).setAutoCommit(true);
        prepareSuccessfulUpdate();

        failure = assertThrows(DataException.class,
                               () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());

        assertThat(failure.getCause().getMessage(),
                   is("The JDBC operation must leave its connection with auto-commit enabled."));
        assertThat(failure.getCause().getSuppressed().length, is(1));
        assertSafeSqlCause(failure.getCause().getSuppressed()[0], restorationFailure);
        InOrder restorationCleanup = inOrder(statement, connection);
        restorationCleanup.verify(statement).close();
        restorationCleanup.verify(connection).getAutoCommit();
        restorationCleanup.verify(connection).rollback();
        restorationCleanup.verify(connection).setAutoCommit(true);
        restorationCleanup.verify(connection).abort(any());
        restorationCleanup.verify(connection).close();
    }

    /**
     * Verifies that invalidation cleanup cannot replace the auto-commit
     * invariant failure when abort and fallback connection close both fail.
     */
    @Test
    void keepsTheAutoCommitInvariantFailurePrimaryWhenInvalidationFails() throws Exception {
        IllegalStateException abortFailure = driverRuntimeFailure("private abort failure");
        SQLException closeFailure = new SQLException("private connection close failure", "08006", 97);
        when(connection.getAutoCommit()).thenReturn(false);
        doThrow(abortFailure).when(connection).abort(any());
        doThrow(closeFailure).when(connection).close();

        DataException failure = assertThrows(DataException.class,
                                             () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());

        assertThat(failure.getCause(), instanceOf(SQLException.class));
        assertThat(failure.getCause().getMessage(),
                   is("Data sources used for JDBC operations must provide connections with auto-commit enabled."));
        assertThat(failure.getCause().getSuppressed().length, is(2));
        Throwable safeAbort = failure.getCause().getSuppressed()[0];
        assertThat(safeAbort.getMessage(),
                   is("The JDBC provider encountered an exception of type 'java.lang.IllegalStateException' "
                              + "while aborting a connection."));
        assertThat(safeAbort.getCause(), nullValue());
        assertSafeSqlCause(failure.getCause().getSuppressed()[1], closeFailure);
        InOrder cleanup = inOrder(connection);
        cleanup.verify(connection).abort(any());
        cleanup.verify(connection).close();
        verify(connection, never()).prepareStatement("UPDATE TEST_VALUE SET VALUE = 1");
        verify(statement, never()).execute();
    }

    /**
     * Verifies that an owned lease translates a checked close failure before
     * it crosses the lease contract and still completes invalidation once.
     */
    @Test
    void failedOwnedLeaseCloseInvalidatesOnlyOnceBeforeBecomingTerminal() throws Exception {
        SQLException closeFailure = new SQLException("connection close failed", "08006", 97);
        AtomicBoolean released = new AtomicBoolean();
        doAnswer(_ -> {
            if (!released.get()) {
                // Model a pool/driver close that fails before releasing its physical resource.
                throw closeFailure;
            }
            return null;
        }).when(connection).close();
        doAnswer(_ -> {
            released.set(true);
            return null;
        }).when(connection).abort(any());
        JdbcConnectionLease lease = JdbcConnectionLease.ownedProvider().acquire(dataSource);

        DataException failure = assertThrows(DataException.class, lease::close);

        assertThat(failure.getMessage(), containsString("The JDBC connection release failed."));
        assertThat(failure.getMessage(), not(containsString("connection close failed")));
        assertSafeSqlCause(failure.getCause(), closeFailure);
        assertThat(failure.getCause(), not(sameInstance(closeFailure)));
        InOrder cleanup = inOrder(connection);
        cleanup.verify(connection).close();
        cleanup.verify(connection).abort(any());
        cleanup.verify(connection).close();
        assertThat(released.get(), is(true));

        // Invalidation exhausts the cleanup path. A later close must not touch the unsafe connection again.
        lease.close();
        verify(connection, times(2)).close();
        verify(connection).abort(any());
        IllegalStateException closed = assertThrows(IllegalStateException.class, lease::connection);
        assertThat(closed.getMessage(), is("The connection lease is closed."));
    }

    @Test
    void sanitizesOwnedConnectionInvalidationFailuresWithoutReplacingTheFirstCloseFailure() throws Exception {
        SQLException closeFailure = new SQLException("private initial close failure", "08006", 97);
        IllegalStateException abortFailure = new IllegalStateException("private abort failure");
        SQLException fallbackFailure = new SQLException("private fallback close failure", "08007", 98);
        prepareSuccessfulUpdate();
        doThrow(closeFailure).doThrow(fallbackFailure).when(connection).close();
        doThrow(abortFailure).when(connection).abort(any());

        DataException failure = assertThrows(DataException.class,
                                             () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());

        assertThat(failure.getMessage(), containsString("The JDBC update failed."));
        assertThat(failure.getMessage(), not(containsString("private")));
        assertSafeSqlCause(failure.getCause(), closeFailure);
        assertThat(failure.getCause(), not(sameInstance(closeFailure)));
        assertThat(failure.getCause().getSuppressed().length, is(2));
        Throwable safeAbort = failure.getCause().getSuppressed()[0];
        assertThat(safeAbort.getMessage(),
                   is("The JDBC provider encountered an exception of type 'java.lang.IllegalStateException' "
                              + "while aborting a connection."));
        assertThat(safeAbort.getCause(), nullValue());
        assertSafeSqlCause(failure.getCause().getSuppressed()[1], fallbackFailure);
        InOrder cleanup = inOrder(statement, connection);
        cleanup.verify(statement).close();
        cleanup.verify(connection).close();
        cleanup.verify(connection).abort(any());
        cleanup.verify(connection).close();
    }

    /**
     * Verifies that a dedicated setter failure retains safe SQL metadata and
     * closes the operation-owned statement and connection.
     */
    @Test
    void closesStatementAndConnectionWhenBindingFails() throws Exception {
        SQLException bindFailure = new SQLException("bind failed", "22000", 92);
        when(connection.prepareStatement("UPDATE TEST_VALUE SET VALUE = ?")).thenReturn(statement);
        doThrow(bindFailure).when(statement).setString(1, "value");

        DataException failure = assertThrows(DataException.class,
                                             () -> client.create("UPDATE TEST_VALUE SET VALUE = ?")
                                                     .bind(1, "value")
                                                     .execute());

        assertSafeSqlCause(failure.getCause(), bindFailure);
        InOrder order = inOrder(statement, connection);
        order.verify(statement).close();
        order.verify(connection).close();
    }

    @Test
    void closesStatementAndConnectionWhenTypedNullBindingFails() throws Exception {
        SQLException bindFailure = new SQLException("null bind failed", "22000", 93);
        when(connection.prepareStatement("UPDATE TEST_VALUE SET VALUE = ?")).thenReturn(statement);
        doThrow(bindFailure).when(statement).setNull(1, JDBCType.VARCHAR.getVendorTypeNumber());

        DataException failure = assertThrows(DataException.class,
                                             () -> GeneratedJdbcData.bindNull(
                                                             client.create("UPDATE TEST_VALUE SET VALUE = ?"),
                                                             1,
                                                             JDBCType.VARCHAR)
                                                     .execute());

        assertSafeSqlCause(failure.getCause(), bindFailure);
        InOrder order = inOrder(statement, connection);
        order.verify(statement).close();
        order.verify(connection).close();
    }

    /**
     * Verifies that execution failures from update, query, and generated-key
     * channels retain their safe SQL diagnostics and close owned resources.
     */
    @Test
    void closesOwnedResourcesForEveryExecutionChannelFailure() throws Exception {
        SQLException executeFailure = new SQLException("execute failed", "42000", 94);
        when(statement.execute()).thenThrow(executeFailure);
        assertExecutionFailure(() -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute(),
                               executeFailure);

        setUp();
        when(connection.prepareStatement("SELECT VALUE FROM TEST_VALUE")).thenReturn(statement);
        when(statement.execute()).thenThrow(executeFailure);
        assertExecutionFailure(() -> client.create("SELECT VALUE FROM TEST_VALUE")
                .map(String.class)
                .list(), executeFailure);

        setUp();
        when(statement.execute()).thenThrow(executeFailure);
        assertExecutionFailure(() -> client.create("INSERT INTO TEST_VALUE DEFAULT VALUES")
                .generatedKeys()
                .map(row -> row.get(1, Long.class))
                .list(), executeFailure);
    }

    /**
     * Verifies that an unexpected result set from update SQL closes the result
     * set, statement, and connection through the normal failure path.
     */
    @Test
    void closesResourcesWhenUpdateReturnsAResultSet() throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(resultSet);
        when(statement.getMoreResults()).thenReturn(false);
        when(statement.getLargeUpdateCount()).thenReturn(-1L);

        DataException failure = assertThrows(DataException.class,
                                             () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());

        assertThat(failure.getMessage(), is("The JDBC update returned an incompatible result."));
        InOrder order = inOrder(resultSet, statement, connection);
        order.verify(resultSet).close();
        order.verify(statement).close();
        order.verify(connection).close();
    }

    @Test
    void closesResourcesAfterMetadataAndRowReadFailures() throws Exception {
        ResultSet metadataResultSet = mock(ResultSet.class);
        SQLException metadataFailure = new SQLException("metadata failed");
        when(connection.prepareStatement("SELECT VALUE FROM TEST_VALUE")).thenReturn(statement);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(metadataResultSet);
        when(metadataResultSet.getMetaData()).thenThrow(metadataFailure);

        assertExecutionFailure(() -> client.create("SELECT VALUE FROM TEST_VALUE")
                                       .map(String.class)
                                       .list(),
                               metadataFailure,
                               metadataResultSet);

        setUp();
        ResultSet rowResultSet = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        SQLException readFailure = new SQLException("read failed");
        when(connection.prepareStatement("SELECT VALUE FROM TEST_VALUE")).thenReturn(statement);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rowResultSet);
        when(rowResultSet.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(rowResultSet.next()).thenThrow(readFailure);

        assertExecutionFailure(() -> client.create("SELECT VALUE FROM TEST_VALUE")
                                       .map(String.class)
                                       .list(),
                               readFailure,
                               rowResultSet);
    }

    /**
     * Verifies that generated-key retrieval failures close resources after a
     * successful update execution.
     */
    @Test
    void closesResourcesWhenGeneratedKeyRetrievalFails() throws Exception {
        SQLException keyFailure = new SQLException("generated keys failed");
        when(statement.execute()).thenReturn(false);
        when(statement.getLargeUpdateCount()).thenReturn(1L);
        when(statement.getGeneratedKeys()).thenThrow(keyFailure);

        assertExecutionFailure(() -> client.create("INSERT INTO TEST_VALUE DEFAULT VALUES")
                .generatedKeys()
                .map(row -> row.get(1, Long.class))
                .one(), keyFailure);
    }

    @Test
    void preservesMapperFailureAndSuppressedCleanupFailuresInCloseOrder() throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(connection.prepareStatement("SELECT VALUE FROM TEST_VALUE")).thenReturn(statement);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(resultSet);
        when(resultSet.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("VALUE");
        when(resultSet.next()).thenReturn(true);
        SQLException resultClose = new SQLException("result close failed");
        SQLException statementClose = new SQLException("statement close failed");
        SQLException connectionClose = new SQLException("connection close failed");
        doThrow(resultClose).when(resultSet).close();
        doThrow(statementClose).when(statement).close();
        doThrow(connectionClose).doNothing().when(connection).close();
        IllegalStateException mapperFailure = new IllegalStateException("mapper failed");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                     () -> client.create("SELECT VALUE FROM TEST_VALUE")
                                                             .map(row -> {
                                                                 throw mapperFailure;
                                                             })
                                                             .one());

        assertThat(failure, sameInstance(mapperFailure));
        assertThat(failure.getSuppressed().length, is(1));
        assertThat(failure.getSuppressed()[0], instanceOf(DataException.class));
        Throwable cleanup = failure.getSuppressed()[0].getCause();
        assertSafeSqlCause(cleanup, resultClose);
        assertThat(cleanup.getSuppressed().length, is(2));
        assertSafeSqlCause(cleanup.getSuppressed()[0], statementClose);
        assertSafeSqlCause(cleanup.getSuppressed()[1], connectionClose);
        InOrder order = inOrder(resultSet, statement, connection);
        order.verify(resultSet).close();
        order.verify(statement).close();
        order.verify(connection).close();
    }

    /**
     * Verifies that unchecked statement and connection close failures are
     * rebuilt before they become application-visible, while a failed
     * connection close still triggers invalidation in ownership order.
     */
    @Test
    void sanitizesRuntimeFailuresFromStatementAndConnectionCleanup() throws Exception {
        prepareSuccessfulUpdate();
        IllegalStateException statementCloseFailure = driverRuntimeFailure("private statement close detail");
        doThrow(statementCloseFailure).when(statement).close();

        assertSanitizedRuntimeFailure(() -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute(),
                                      statementCloseFailure,
                                      "closing a statement");
        InOrder statementCleanup = inOrder(statement, connection);
        statementCleanup.verify(statement).close();
        statementCleanup.verify(connection).close();

        setUp();
        prepareSuccessfulUpdate();
        IllegalStateException connectionCloseFailure = driverRuntimeFailure("private connection close detail");
        doThrow(connectionCloseFailure).doNothing().when(connection).close();

        assertSanitizedRuntimeFailure(() -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute(),
                                      connectionCloseFailure,
                                      "closing a connection");
        InOrder connectionCleanup = inOrder(statement, connection);
        connectionCleanup.verify(statement).close();
        connectionCleanup.verify(connection).close();
        connectionCleanup.verify(connection).abort(any());
        connectionCleanup.verify(connection).close();
    }

    /**
     * Verifies that an application mapper failure retains its identity while
     * an unchecked result-set cleanup failure is attached only in sanitized
     * form.
     */
    @Test
    void preservesMapperFailureWhenRuntimeCleanupFails() throws Exception {
        ResultSet resultSet = prepareSuccessfulQuery();
        IllegalStateException closeFailure = driverRuntimeFailure("private mapper cleanup detail");
        doThrow(closeFailure).when(resultSet).close();
        IllegalStateException mapperFailure = new IllegalStateException("mapper failed");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                     () -> client.create("SELECT VALUE FROM TEST_VALUE")
                                                             .map(row -> {
                                                                 throw mapperFailure;
                                                             })
                                                             .one());

        assertThat(failure, sameInstance(mapperFailure));
        assertThat(failure.getSuppressed().length, is(1));
        Throwable cleanup = failure.getSuppressed()[0];
        assertThat(cleanup, not(sameInstance(closeFailure)));
        assertThat(cleanup.getMessage(),
                   is("The JDBC provider encountered an exception of type 'java.lang.IllegalStateException' while "
                              + "closing a result set."));
        assertThat(cleanup.getMessage(), not(containsString("private")));
        assertThat(cleanup.getCause(), nullValue());
        assertThat(cleanup.getSuppressed().length, is(0));
        InOrder order = inOrder(resultSet, statement, connection);
        order.verify(resultSet).close();
        order.verify(statement).close();
        order.verify(connection).close();
    }

    /**
     * Verifies that a SQL execution failure remains primary when statement or connection cleanup throws an {@code Error}.
     * Cleanup evidence is sanitized and retained as a suppressed exception.
     */
    @Test
    void preservesSqlFailureWhenCleanupThrowsError() throws Exception {
        // These execution channels share cleanup, so exercise the same failure pair through each entry point.
        for (String operation : List.of("update", "query", "keys")) {
            for (String location : List.of("statement", "lease")) {
                setUp();
                String scenario = operation + " with " + location + " cleanup";
                when(connection.prepareStatement("SELECT VALUE FROM TEST_VALUE")).thenReturn(statement);
                SQLException executionFailure = new SQLException("The execution failed with EXECUTION_CANARY details.",
                                                                "23000", 42);
                LinkageError closeFailure = new LinkageError("The cleanup failed with CLOSE_CANARY details.");
                closeFailure.initCause(new IllegalStateException("The cause contains CLOSE_CANARY details."));
                closeFailure.addSuppressed(new SQLException("The suppressed failure contains CLOSE_CANARY details."));
                when(statement.execute()).thenThrow(executionFailure);
                if (location.equals("statement")) {
                    doThrow(closeFailure).when(statement).close();
                } else {
                    doThrow(closeFailure).doNothing().when(connection).close();
                }

                DataException failure = assertThrows(DataException.class, () -> {
                    switch (operation) {
                    case "update" -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute();
                    case "query" -> client.create("SELECT VALUE FROM TEST_VALUE").map(String.class).one();
                    case "keys" -> client.create("INSERT INTO TEST_VALUE DEFAULT VALUES").generatedKeys().map(row -> {
                        Objects.requireNonNull(row, "The mapper row must not be null.");
                        return row.get(1, Long.class);
                    }).one();
                    default -> throw new IllegalArgumentException("The test operation is unknown.");
                    }
                }, scenario);

                Throwable cause = failure.getCause();
                assertSafeSqlCause(scenario, cause, executionFailure);
                assertThat(scenario, cause, not(sameInstance(executionFailure)));
                assertThat(scenario, cause.getCause(), nullValue());
                assertThat(scenario, cause.getSuppressed().length, is(1));
                Throwable cleanup = cause.getSuppressed()[0];
                assertThat(scenario, cleanup, not(sameInstance(closeFailure)));
                assertThat(scenario, cleanup.getMessage(), containsString("java.lang.LinkageError"));
                assertThat(scenario, cleanup.getMessage(), not(containsString("CLOSE_CANARY")));
                assertThat(scenario, cleanup.getCause(), nullValue());
                assertThat(scenario, cleanup.getSuppressed().length, is(0));
                assertThat(scenario, failure.getMessage(), not(containsString("EXECUTION_CANARY")));
                InOrder order = inOrder(statement, connection);
                order.verify(statement).execute();
                order.verify(statement).close();
                order.verify(connection).close();
                verify(connection, times(location.equals("lease") ? 2 : 1)).close();
                if (location.equals("lease")) {
                    verify(connection).abort(any());
                }
            }
        }
    }

    /**
     * Verifies that the first cleanup failure remains primary when later connection cleanup throws an {@code Error}.
     */
    @Test
    void preservesFirstCleanupFailureWhenLaterCleanupThrowsError() throws Exception {
        prepareSuccessfulUpdate();
        SQLException statementFailure = new SQLException("The statement close failed with CLOSE_CANARY details.",
                                                        "08000", 43);
        LinkageError leaseFailure = new LinkageError("The lease close failed with CLOSE_CANARY details.");
        doThrow(statementFailure).when(statement).close();
        doThrow(leaseFailure).doNothing().when(connection).close();

        DataException failure = assertThrows(DataException.class,
                () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());

        Throwable cause = failure.getCause();
        assertSafeSqlCause(cause, statementFailure);
        assertThat(cause, not(sameInstance(statementFailure)));
        assertThat(cause.getSuppressed().length, is(1));
        Throwable cleanup = cause.getSuppressed()[0];
        assertThat(cleanup, not(sameInstance(leaseFailure)));
        assertThat(cleanup.getMessage(), containsString("java.lang.LinkageError"));
        assertThat(cleanup.getMessage(), not(containsString("CLOSE_CANARY")));
        assertThat(cleanup.getCause(), nullValue());
        InOrder order = inOrder(statement, connection);
        order.verify(statement).close();
        order.verify(connection).close();
        order.verify(connection).abort(any());
        order.verify(connection).close();
    }

    @Test
    void preservesMapperFailureWhenCleanupThrowsError() throws Exception {
        for (boolean keys : List.of(false, true)) {
            for (String terminal : List.of("one", "optional", "list")) {
                for (String location : List.of("resultSet", "statement", "lease")) {
                    for (boolean dataFailure : List.of(false, true)) {
                        String scenario = "Verify the " + (keys ? "generated keys" : "query") + " " + terminal
                                + " terminal with " + location + " cleanup and a mapper throwing "
                                + (dataFailure ? "DataException" : "IllegalStateException") + ".";
                        setUp();
                        ResultSet resultSet = keys ? prepareSuccessfulGeneratedKeys() : prepareSuccessfulQuery();
                        LinkageError closeFailure = new LinkageError("The cleanup failed with SECRET details.");
                        closeFailure.initCause(new IllegalStateException("The cleanup cause contains SECRET details."));
                        closeFailure.addSuppressed(new SQLException("The suppressed failure contains SECRET details."));
                        switch (location) {
                        case "resultSet" -> doThrow(closeFailure).when(resultSet).close();
                        case "statement" -> doThrow(closeFailure).when(statement).close();
                        case "lease" -> doThrow(closeFailure).doNothing().when(connection).close();
                        default -> throw new IllegalArgumentException("The test cleanup location is unknown.");
                        }
                        RuntimeException expected = dataFailure
                                ? new DataException("The application mapper rejected the row.")
                                : new IllegalStateException("The application mapper rejected the row.");
                        JdbcClient.RowMapper<Object> mapper = row -> {
                            Objects.requireNonNull(row, "The mapper row must not be null.");
                            throw expected;
                        };
                        JdbcClient.Rows<Object> rows = keys
                                ? client.create("INSERT INTO TEST_VALUE DEFAULT VALUES").generatedKeys().map(mapper)
                                : client.create("SELECT VALUE FROM TEST_VALUE").map(mapper);
                        RuntimeException failure = assertThrows(expected.getClass(), () -> {
                            switch (terminal) {
                            case "one" -> rows.one();
                            case "optional" -> rows.optional();
                            case "list" -> rows.list();
                            default -> throw new IllegalArgumentException("The test terminal is unknown.");
                            }
                        }, scenario);

                        assertThat(scenario, failure, sameInstance(expected));
                        assertThat(scenario, failure.getSuppressed().length, is(1));
                        Throwable cleanup = failure.getSuppressed()[0];
                        assertThat(scenario, cleanup, not(sameInstance(closeFailure)));
                        assertThat(scenario, cleanup.getMessage(), containsString("java.lang.LinkageError"));
                        assertThat(scenario, cleanup.getMessage(), not(containsString("SECRET")));
                        assertThat(scenario, cleanup.getCause(), nullValue());
                        assertThat(scenario, cleanup.getSuppressed().length, is(0));
                        InOrder order = inOrder(resultSet, statement, connection);
                        order.verify(resultSet).close();
                        order.verify(statement).close();
                        order.verify(connection).close();
                        verify(connection, times(location.equals("lease") ? 2 : 1)).close();
                        if (location.equals("lease")) {
                            verify(connection).abort(any());
                        }
                    }
                }
            }
        }
    }

    @Test
    void reportsFatalCleanupAfterSuccessfulMapping() throws Exception {
        for (boolean keys : List.of(false, true)) {
            for (String location : keys ? List.of("resultSet", "statement", "lease") : List.of("statement", "lease")) {
                String scenario = "Verify the " + (keys ? "generated keys" : "query") + " terminal with " + location
                        + " cleanup.";
                setUp();
                ResultSet resultSet = keys ? prepareSuccessfulGeneratedKeys() : prepareSuccessfulQuery();
                OutOfMemoryError expected = new OutOfMemoryError("The controlled cleanup failure is fatal.");
                switch (location) {
                case "resultSet" -> doThrow(expected).when(resultSet).close();
                case "statement" -> doThrow(expected).when(statement).close();
                case "lease" -> doThrow(expected).doNothing().when(connection).close();
                default -> throw new IllegalArgumentException("The test cleanup location is unknown.");
                }
                JdbcClient.Rows<?> rows = keys
                        ? client.create("INSERT INTO TEST_VALUE DEFAULT VALUES").generatedKeys().map(row -> {
                            Objects.requireNonNull(row, "The mapper row must not be null.");
                            return row.get(1, Long.class);
                        })
                        : client.create("SELECT VALUE FROM TEST_VALUE").map(String.class);

                assertThat(scenario, assertThrows(OutOfMemoryError.class, rows::one, scenario), sameInstance(expected));
                // Query advancement owns result closure before the runner performs final cleanup.
                verify(resultSet, times(keys ? 1 : 0)).close();
                verify(statement).close();
                verify(connection, times(location.equals("lease") ? 2 : 1)).close();
            }
        }
    }

    @Test
    void reportsEveryOrdinaryUpdateCleanupFailure() throws Exception {
        SQLException statementClose = new SQLException("update statement close failed");
        prepareSuccessfulUpdate();
        doThrow(statementClose).when(statement).close();

        assertCleanupFailure(() -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute(), statementClose);
        verify(connection).close();

        setUp();
        SQLException connectionClose = new SQLException("update connection close failed");
        prepareSuccessfulUpdate();
        doThrow(connectionClose).doNothing().when(connection).close();

        assertCleanupFailure(() -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute(), connectionClose);
        verify(statement).close();
    }

    @Test
    void reportsEveryQueryCleanupFailure() throws Exception {
        SQLException statementClose = new SQLException("query statement close failed");
        ResultSet resultSet = prepareSuccessfulQuery();
        doThrow(statementClose).when(statement).close();

        assertCleanupFailure(() -> client.create("SELECT VALUE FROM TEST_VALUE").map(String.class).one(),
                             statementClose);
        verify(connection).close();

        setUp();
        SQLException connectionClose = new SQLException("query connection close failed");
        resultSet = prepareSuccessfulQuery();
        doThrow(connectionClose).doNothing().when(connection).close();

        assertCleanupFailure(() -> client.create("SELECT VALUE FROM TEST_VALUE").map(String.class).one(),
                             connectionClose);
        verify(statement).close();
    }

    @Test
    void reportsEveryGeneratedKeyCleanupFailure() throws Exception {
        ResultSet resultSet = prepareSuccessfulGeneratedKeys();
        SQLException resultClose = new SQLException("key result close failed");
        doThrow(resultClose).when(resultSet).close();

        assertCleanupFailure(this::generatedKey, resultClose);
        verify(statement).close();
        verify(connection).close();

        setUp();
        resultSet = prepareSuccessfulGeneratedKeys();
        SQLException statementClose = new SQLException("key statement close failed");
        doThrow(statementClose).when(statement).close();

        assertCleanupFailure(this::generatedKey, statementClose);
        verify(resultSet).close();
        verify(connection).close();

        setUp();
        resultSet = prepareSuccessfulGeneratedKeys();
        SQLException connectionClose = new SQLException("key connection close failed");
        doThrow(connectionClose).doNothing().when(connection).close();

        assertCleanupFailure(this::generatedKey, connectionClose);
        verify(resultSet).close();
        verify(statement).close();
    }

    /**
     * Verifies that a non-unique result remains primary when result-set,
     * statement, and connection cleanup all fail.
     */
    @Test
    void keepsCardinalityFailurePrimaryWhenEveryCleanupStepAlsoFails() throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(connection.prepareStatement("SELECT VALUE FROM TEST_VALUE")).thenReturn(statement);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(resultSet);
        when(resultSet.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(resultSet.next()).thenReturn(true, true);
        when(resultSet.getString(1)).thenReturn("first", "second");
        SQLException resultClose = new SQLException("result close failed");
        SQLException statementClose = new SQLException("statement close failed");
        SQLException connectionClose = new SQLException("connection close failed");
        doThrow(resultClose).when(resultSet).close();
        doThrow(statementClose).when(statement).close();
        doThrow(connectionClose).doNothing().when(connection).close();

        NonUniqueResultException failure =
                assertThrows(NonUniqueResultException.class,
                             () -> client.create("SELECT VALUE FROM TEST_VALUE").map(String.class).one());

        assertThat(failure.getSuppressed().length, is(1));
        Throwable cleanup = failure.getSuppressed()[0].getCause();
        assertSafeSqlCause(cleanup, resultClose);
        assertSafeSqlCause(cleanup.getSuppressed()[0], statementClose);
        assertSafeSqlCause(cleanup.getSuppressed()[1], connectionClose);
    }

    /**
     * Verifies that an application mapper failure remains unchanged without
     * accessing any JDBC warning channel.
     */
    @Test
    void doesNotInspectWarningsWhenMapperFails() throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(connection.prepareStatement("SELECT VALUE FROM TEST_VALUE")).thenReturn(statement);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(resultSet);
        when(resultSet.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("VALUE");
        when(resultSet.next()).thenReturn(true);
        IllegalStateException mapperFailure = new IllegalStateException("mapper failed");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                     () -> client.create("SELECT VALUE FROM TEST_VALUE")
                                                             .map(row -> {
                                                                 throw mapperFailure;
                                                             })
                                                             .one());

        assertThat(failure, sameInstance(mapperFailure));
        assertThat(failure.getSuppressed().length, is(0));
        verify(resultSet, never()).getWarnings();
        verify(resultSet, never()).clearWarnings();
        verify(statement, never()).getWarnings();
        verify(statement, never()).clearWarnings();
        verify(connection, never()).getWarnings();
        verify(connection, never()).clearWarnings();
    }

    /**
     * Verifies successful query mapping advances rows in order without
     * accessing any JDBC warning channel.
     */
    @Test
    void doesNotAccessWarningsWhileMappingQueryRows() throws Exception {
        ResultSet resultSet = prepareSuccessfulQuery();

        String value = client.create("SELECT VALUE FROM TEST_VALUE").map(String.class).one();

        assertThat(value, is("value"));
        InOrder order = inOrder(resultSet);
        order.verify(resultSet).next();
        order.verify(resultSet).getString(1);
        order.verify(resultSet).next();
        verify(resultSet, never()).getWarnings();
        verify(resultSet, never()).clearWarnings();
        verify(statement, never()).getWarnings();
        verify(statement, never()).clearWarnings();
        verify(connection, never()).getWarnings();
        verify(connection, never()).clearWarnings();
        verify(statement).close();
        verify(connection).close();
    }

    /**
     * Verifies successful generated-key mapping completes without accessing
     * any JDBC warning channel.
     */
    @Test
    void doesNotAccessWarningsWhileMappingGeneratedKeys() throws Exception {
        ResultSet resultSet = prepareSuccessfulGeneratedKeys();

        long key = generatedKey();

        assertThat(key, is(1L));
        verify(resultSet, never()).getWarnings();
        verify(resultSet, never()).clearWarnings();
        verify(statement, never()).getWarnings();
        verify(statement, never()).clearWarnings();
        verify(connection, never()).getWarnings();
        verify(connection, never()).clearWarnings();
        verify(statement).close();
        verify(connection).close();
    }

    /**
     * Verifies that result traversal still rejects every channel following an
     * accepted large-update count.
     */
    @Test
    void advancesAndDrainsResultsWithTheBaselineJdbcMethod() throws Exception {
        when(statement.execute()).thenReturn(false);
        when(statement.getLargeUpdateCount()).thenReturn(1L, 2L, -1L);
        when(statement.getMoreResults()).thenReturn(false, false);

        DataException failure = assertThrows(DataException.class,
                                             () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());

        assertThat(failure.getMessage(), is("The JDBC update returned unexpected additional results."));
        verify(statement, times(2)).getMoreResults();
        verify(statement, never()).getMoreResults(anyInt());
    }

    @Test
    void sanitizesRuntimeFailureWhileAdvancingToTheNextResult() throws Exception {
        prepareSuccessfulUpdate();
        IllegalStateException advancementFailure = driverRuntimeFailure("private result advancement detail");
        when(statement.getMoreResults()).thenThrow(advancementFailure);

        assertSanitizedRuntimeFailure(() -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute(),
                                      advancementFailure,
                                      "advancing to the next JDBC result");
        verify(statement, never()).getMoreResults(anyInt());
    }

    @Test
    void sanitizesSqlFailureWhileAdvancingToTheNextResult() throws Exception {
        prepareSuccessfulUpdate();
        SQLException advancementFailure = new SQLException("private result advancement detail", "HY000", 117);
        when(statement.getMoreResults()).thenThrow(advancementFailure);

        DataException failure = assertThrows(DataException.class,
                                             () -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute());

        assertThat(failure.getMessage(), containsString("The JDBC update failed."));
        assertThat(failure.getMessage(), containsString("outside the recognized portable SQLSTATE catalog"));
        assertThat(failure.getMessage(), containsString("SQLSTATE 'HY000'"));
        assertThat(failure.getMessage(), not(containsString("SQLSTATE class")));
        assertThat(failure.getMessage(), containsString("vendor code 117"));
        assertThat(failure.getMessage(), not(containsString("private")));
        assertSafeSqlCause(failure.getCause(), advancementFailure);
        verify(statement, never()).getMoreResults(anyInt());
    }

    /**
     * Verifies that a successful non-row operation does not access connection
     * or statement warnings.
     */
    @Test
    void doesNotAccessGeneralWarningsAfterSuccessfulUpdate() throws Exception {
        prepareSuccessfulUpdate();

        long count = client.create("UPDATE TEST_VALUE SET VALUE = 1").execute();

        assertThat(count, is(1L));
        verify(statement, never()).getWarnings();
        verify(statement, never()).clearWarnings();
        verify(connection, never()).getWarnings();
        verify(connection, never()).clearWarnings();
        verify(statement).close();
        verify(connection).close();
    }

    /**
     * Verifies that unchecked auto-commit inspection failures are sanitized
     * and that the acquired connection is invalidated before reporting them.
     */
    @Test
    void sanitizesRuntimeFailuresFromConnectionAcquisitionAndInspection() throws Exception {
        IllegalStateException acquisitionFailure = driverRuntimeFailure("private acquisition URL");
        when(dataSource.getConnection()).thenThrow(acquisitionFailure);

        assertSanitizedRuntimeFailure(() -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute(),
                                      acquisitionFailure,
                                      "acquiring a connection");

        setUp();
        IllegalStateException inspectionFailure = driverRuntimeFailure("private connection properties");
        when(connection.getAutoCommit()).thenThrow(inspectionFailure);

        assertSanitizedRuntimeFailure(() -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute(),
                                      inspectionFailure,
                                      "inspecting automatic commit mode");
        InOrder cleanup = inOrder(connection);
        cleanup.verify(connection).abort(any());
        cleanup.verify(connection).close();
    }

    /**
     * Verifies that unchecked preparation and dedicated setter failures are
     * sanitized while every acquired resource is closed.
     */
    @Test
    void sanitizesRuntimeFailuresFromPreparationAndBinding() throws Exception {
        IllegalStateException preparationFailure = driverRuntimeFailure("private prepared SQL");
        when(connection.prepareStatement("UPDATE TEST_VALUE SET VALUE = 1")).thenThrow(preparationFailure);

        assertSanitizedRuntimeFailure(() -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute(),
                                      preparationFailure,
                                      "preparing a JDBC statement");
        verify(connection).close();

        setUp();
        IllegalStateException bindFailure = driverRuntimeFailure("private bound value");
        when(connection.prepareStatement("UPDATE TEST_VALUE SET VALUE = ?")).thenReturn(statement);
        doThrow(bindFailure).when(statement).setString(1, "private-value");

        assertSanitizedRuntimeFailure(() -> client.create("UPDATE TEST_VALUE SET VALUE = ?")
                                              .bind(1, "private-value")
                                              .execute(),
                                      bindFailure,
                                      "binding a JDBC parameter");
        verify(statement).close();
        verify(connection).close();
    }

    /**
     * Verifies that runtime failures from update execution and query
     * traversal are sanitized at their JDBC ownership boundaries.
     */
    @Test
    void sanitizesRuntimeFailuresFromExecutionAndResultTraversal() throws Exception {
        IllegalStateException executionFailure = driverRuntimeFailure("private execution detail");
        when(statement.execute()).thenThrow(executionFailure);

        assertSanitizedRuntimeFailure(() -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute(),
                                      executionFailure,
                                      "executing a JDBC update");

        setUp();
        ResultSet resultSet = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        IllegalStateException traversalFailure = driverRuntimeFailure("private row detail");
        when(connection.prepareStatement("SELECT VALUE FROM TEST_VALUE")).thenReturn(statement);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(resultSet);
        when(resultSet.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(resultSet.next()).thenThrow(traversalFailure);

        assertSanitizedRuntimeFailure(() -> client.create("SELECT VALUE FROM TEST_VALUE")
                                              .map(String.class)
                                              .list(),
                                      traversalFailure,
                                      "advancing a JDBC result set");
        verify(resultSet).close();
        verify(statement).close();
        verify(connection).close();
    }

    @Test
    void sanitizesRuntimeFailuresFromResultMetadata() throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        IllegalStateException metadataFailure = driverRuntimeFailure("private metadata detail");
        when(connection.prepareStatement("SELECT VALUE FROM TEST_VALUE")).thenReturn(statement);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(resultSet);
        when(resultSet.getMetaData()).thenThrow(metadataFailure);

        assertSanitizedRuntimeFailure(() -> client.create("SELECT VALUE FROM TEST_VALUE")
                                              .map(String.class)
                                              .list(),
                                      metadataFailure,
                                      "reading JDBC result metadata");

        setUp();
        resultSet = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        IllegalStateException labelFailure = driverRuntimeFailure("private column label");
        when(connection.prepareStatement("SELECT VALUE FROM TEST_VALUE")).thenReturn(statement);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(resultSet);
        when(resultSet.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(resultSet.next()).thenReturn(true);
        when(metadata.getColumnLabel(1)).thenThrow(labelFailure);

        assertSanitizedRuntimeFailure(() -> client.create("SELECT VALUE FROM TEST_VALUE")
                                              .map(row -> row.get("VALUE", String.class))
                                              .one(),
                                      labelFailure,
                                      "reading a JDBC result column label");
    }

    /**
     * Verifies that runtime failures from result-presence checks and generated
     * key retrieval are sanitized without exposing driver details.
     */
    @Test
    void sanitizesRuntimeFailuresFromUpdateCountsAndGeneratedKeys() throws Exception {
        IllegalStateException countFailure = driverRuntimeFailure("private update count");
        when(statement.execute()).thenReturn(false);
        when(statement.getMoreResults()).thenReturn(false);
        when(statement.getLargeUpdateCount()).thenReturn(1L).thenThrow(countFailure);

        assertSanitizedRuntimeFailure(() -> client.create("UPDATE TEST_VALUE SET VALUE = 1").execute(),
                                      countFailure,
                                      "checking for a JDBC large update count");

        setUp();
        IllegalStateException keysFailure = driverRuntimeFailure("private generated key detail");
        when(statement.execute()).thenReturn(false);
        when(statement.getLargeUpdateCount()).thenReturn(1L);
        when(statement.getGeneratedKeys()).thenThrow(keysFailure);

        assertSanitizedRuntimeFailure(this::generatedKey,
                                      keysFailure,
                                      "reading JDBC generated keys");
    }

    @Test
    void limitsEverySingularQueryTerminalToTwoRows() throws Exception {
        prepareSuccessfulQuery();

        assertThat(client.create("SELECT VALUE FROM TEST_VALUE").map(String.class).one(), is("value"));
        verify(statement).setMaxRows(2);

        setUp();
        prepareSuccessfulQuery();

        assertThat(client.create("SELECT VALUE FROM TEST_VALUE").map(_ -> "value").optional(),
                   is(Optional.of("value")));
        verify(statement).setMaxRows(2);

        setUp();
        prepareSuccessfulQuery();

        assertThat(client.create("SELECT VALUE FROM TEST_VALUE").map(String.class).optional(),
                   is(Optional.of("value")));
        verify(statement).setMaxRows(2);
    }

    @Test
    void leavesListAndGeneratedKeyTerminalsUnbounded() throws Exception {
        prepareSuccessfulQuery();

        assertThat(client.create("SELECT VALUE FROM TEST_VALUE").map(String.class).list(),
                   is(List.of("value")));
        verify(statement, never()).setMaxRows(2);

        setUp();
        prepareSuccessfulGeneratedKeys();

        assertThat(generatedKey(), is(1L));
        verify(statement, never()).setMaxRows(2);
    }

    @Test
    void retainsCursorCardinalityCheckWhenMaximumRowsAreUnsupported() throws Exception {
        prepareSuccessfulQuery();
        doThrow(new SQLFeatureNotSupportedException("unsupported")).when(statement).setMaxRows(2);

        assertThat(client.create("SELECT VALUE FROM TEST_VALUE").map(String.class).one(), is("value"));

        verify(statement).setMaxRows(2);
        verify(statement).execute();
    }

    @Test
    void sanitizesUnexpectedMaximumRowsFailure() throws Exception {
        prepareSuccessfulQuery();
        doThrow(new IllegalStateException("secret maximum rows failure")).when(statement).setMaxRows(2);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                     () -> client.create("SELECT VALUE FROM TEST_VALUE")
                                                             .map(String.class)
                                                             .one());

        assertThat(failure.getMessage(),
                   is("The JDBC provider encountered an exception of type 'java.lang.IllegalStateException' while "
                              + "setting the maximum row count for a query."));
        assertThat(failure.getCause(), nullValue());
        verify(statement, never()).execute();
        verify(statement).close();
        verify(connection).close();
    }

    /**
     * Verifies that an unchecked dedicated String getter failure is sanitized
     * and followed by result-set, statement, and connection cleanup.
     */
    @Test
    void sanitizesRuntimeFailureWhileReadingAStringResultValue() throws Exception {
        ResultSet resultSet = prepareSuccessfulQuery();
        IllegalStateException driverFailure = new IllegalStateException("secret result value",
                                                                         new IllegalArgumentException("secret cause"));
        driverFailure.addSuppressed(new IllegalArgumentException("secret suppressed"));
        when(resultSet.getString(1)).thenThrow(driverFailure);

        DataException failure = assertThrows(DataException.class,
                                             () -> client.create("SELECT VALUE FROM TEST_VALUE")
                                                     .map(String.class)
                                                     .one());

        assertSanitizedResultValueFailure(failure);
        assertThat(failure, not(sameInstance(driverFailure)));
        InOrder order = inOrder(resultSet, statement, connection);
        order.verify(resultSet).close();
        order.verify(statement).close();
        order.verify(connection).close();
    }

    /**
     * Verifies that failures from both steps of nullable byte extraction retain
     * safe JDBC metadata and close every operation-owned resource.
     */
    @Test
    void closesResourcesAfterByteValueAndNullInspectionFailures() throws Exception {
        ResultSet resultSet = prepareSuccessfulQuery();
        SQLException valueFailure = new SQLException("private byte value", "22023", 91);
        when(resultSet.getByte(1)).thenThrow(valueFailure);

        assertExecutionFailure(() -> client.create("SELECT VALUE FROM TEST_VALUE")
                                       .map(Byte.class)
                                       .one(),
                               valueFailure,
                               resultSet);

        setUp();
        resultSet = prepareSuccessfulQuery();
        SQLException nullFailure = new SQLException("private byte null state", "HY000", 92);
        when(resultSet.getByte(1)).thenReturn((byte) 2);
        when(resultSet.wasNull()).thenThrow(nullFailure);

        assertExecutionFailure(() -> client.create("SELECT VALUE FROM TEST_VALUE")
                                       .map(Byte.class)
                                       .one(),
                               nullFailure,
                               resultSet);
    }

    @Test
    void sanitizesRuntimeFailureWhileReadingABinaryResultValue() throws Exception {
        ResultSet resultSet = prepareSuccessfulQuery();
        UnsupportedOperationException driverFailure =
                new UnsupportedOperationException("secret binary result value");
        when(resultSet.getBytes(1)).thenThrow(driverFailure);

        DataException failure = assertThrows(DataException.class,
                                             () -> client.create("SELECT VALUE FROM TEST_VALUE")
                                                     .map(byte[].class)
                                                     .one());

        assertSanitizedResultValueFailure(failure);
        assertThat(failure, not(sameInstance(driverFailure)));
        InOrder order = inOrder(resultSet, statement, connection);
        order.verify(resultSet).close();
        order.verify(statement).close();
        order.verify(connection).close();
    }

    @Test
    void sanitizesConfiguredInfrastructureFailuresAndReleasesResources() throws Exception {
        when(connection.prepareStatement("update T set A = ? /* SQL_CANARY */")).thenReturn(statement);
        when(statement.execute()).thenThrow(new SQLException("DRIVER_CANARY SQL_CANARY VALUE_CANARY", "42000", 17));
        var factory = GeneratedJdbcData.prepareNamed(client,
                "update T set A = :value /* SQL_CANARY */", List.of("value"));
        DataException failure = assertThrows(DataException.class,
                () -> factory.get().bind("value", "VALUE_CANARY").execute());
        for (Throwable current = failure; current != null; current = current.getCause()) {
            assertThat(current.toString(), not(containsString("CANARY")));
            for (Throwable suppressed : current.getSuppressed()) {
                assertThat(suppressed.toString(), not(containsString("CANARY")));
            }
        }
        verify(statement).close();
        verify(connection).close();
    }

    private static void assertCleanupFailure(ThrowingInvocation invocation, SQLException expected) {
        DataException failure = assertThrows(DataException.class, invocation::run);

        assertSafeSqlCause(failure.getCause(), expected);
    }

    private static void assertSafeSqlCause(Throwable actual, SQLException expected) {
        assertSafeSqlCause("Verify the SQL diagnostic.", actual, expected);
    }

    private static void assertSafeSqlCause(String scenario, Throwable actual, SQLException expected) {
        assertThat(scenario, actual, instanceOf(SQLException.class));
        SQLException safe = (SQLException) actual;
        assertThat(scenario, safe.getMessage(), is("The JDBC driver reported a failure."));
        assertThat(scenario, safe.getSQLState(), is(expected.getSQLState()));
        assertThat(scenario, safe.getErrorCode(), is(expected.getErrorCode()));
    }

    private static void assertSanitizedResultValueFailure(DataException failure) {
        assertThat(failure.getMessage(), is("The JDBC provider could not read a result value."));
        assertThat(failure.getCause(), nullValue());
        assertThat(failure.getSuppressed().length, is(0));
    }

    private static IllegalStateException driverRuntimeFailure(String secret) {
        IllegalStateException failure = new IllegalStateException(secret, new IllegalArgumentException("private cause"));
        failure.addSuppressed(new IllegalArgumentException("private suppressed"));
        return failure;
    }

    private static void assertSanitizedRuntimeFailure(ThrowingInvocation invocation,
                                                      RuntimeException original,
                                                      String operation) {
        IllegalStateException failure = assertThrows(IllegalStateException.class, invocation::run);

        assertThat(failure, not(sameInstance(original)));
        assertThat(failure.getMessage(),
                   is("The JDBC provider encountered an exception of type '" + original.getClass().getName()
                              + "' while " + operation + "."));
        assertThat(failure.getMessage(), not(containsString("private")));
        assertThat(failure.getCause(), nullValue());
        assertThat(failure.getSuppressed().length, is(0));
    }

    private void prepareSuccessfulUpdate() throws Exception {
        when(statement.execute()).thenReturn(false);
        when(statement.getLargeUpdateCount()).thenReturn(1L, -1L);
        when(statement.getMoreResults()).thenReturn(false);
    }

    private ResultSet prepareSuccessfulQuery() throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(connection.prepareStatement("SELECT VALUE FROM TEST_VALUE")).thenReturn(statement);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(resultSet);
        when(resultSet.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString(1)).thenReturn("value");
        when(statement.getLargeUpdateCount()).thenReturn(-1L);
        when(statement.getMoreResults()).thenReturn(false);
        return resultSet;
    }

    private ResultSet prepareSuccessfulGeneratedKeys() throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(statement.execute()).thenReturn(false);
        when(statement.getLargeUpdateCount()).thenReturn(1L, -1L);
        when(statement.getGeneratedKeys()).thenReturn(resultSet);
        when(resultSet.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getLong(1)).thenReturn(1L);
        when(statement.getMoreResults()).thenReturn(false);
        return resultSet;
    }

    private long generatedKey() {
        return client.create("INSERT INTO TEST_VALUE DEFAULT VALUES")
                .generatedKeys()
                .map(row -> row.get(1, Long.class))
                .one();
    }

    private void assertOwnedAutoCommitFailure(ThrowingInvocation invocation) throws SQLException {
        DataException failure = assertThrows(DataException.class, invocation::run);

        assertThat(failure.getCause(), instanceOf(SQLException.class));
        assertThat(failure.getCause().getMessage(),
                   is("Data sources used for JDBC operations must provide connections with auto-commit enabled."));
        InOrder cleanup = inOrder(connection);
        cleanup.verify(connection).getAutoCommit();
        cleanup.verify(connection).abort(any());
        cleanup.verify(connection).close();
        verify(connection, never()).clearWarnings();
        verify(statement, never()).execute();
    }

    private void assertExecutionFailure(ThrowingInvocation invocation,
                                        SQLException expected) throws SQLException {
        DataException failure = assertThrows(DataException.class, invocation::run);

        assertSafeSqlCause(failure.getCause(), expected);
        InOrder order = inOrder(statement, connection);
        order.verify(statement).close();
        order.verify(connection).close();
    }

    private void assertExecutionFailure(ThrowingInvocation invocation,
                                        SQLException expected,
                                        ResultSet resultSet) throws SQLException {
        DataException failure = assertThrows(DataException.class, invocation::run);

        assertSafeSqlCause(failure.getCause(), expected);
        InOrder order = inOrder(resultSet, statement, connection);
        order.verify(resultSet).close();
        order.verify(statement).close();
        order.verify(connection).close();
    }

    @FunctionalInterface
    private interface ThrowingInvocation {
        void run();
    }
}
