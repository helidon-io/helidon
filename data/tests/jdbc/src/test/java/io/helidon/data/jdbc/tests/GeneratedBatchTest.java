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
package io.helidon.data.jdbc.tests;

import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import javax.sql.DataSource;

import io.helidon.config.Config;
import io.helidon.config.ConfigException;
import io.helidon.config.ConfigSources;
import io.helidon.data.DataException;
import io.helidon.data.jdbc.JdbcBatchException;
import io.helidon.data.jdbc.JdbcClient;
import io.helidon.data.jdbc.tests.BatchCollisionRepository.Configured;
import io.helidon.data.jdbc.tests.BatchCollisionRepository.Literal;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GeneratedBatchTest {
    @Test
    void externalProviderCreatesDetachedSanitizedFailure() {
        JdbcClient.BatchResult supplied = mock(JdbcClient.BatchResult.class);
        JdbcClient.BatchResult.Entry first = mock(JdbcClient.BatchResult.Entry.class);
        JdbcClient.BatchResult.Entry second = mock(JdbcClient.BatchResult.Entry.class);
        when(first.itemIndex()).thenReturn(0);
        when(first.status()).thenReturn(JdbcClient.BatchResult.Status.EXACT_COUNT);
        when(first.updateCount()).thenReturn(OptionalLong.of(2_147_483_648L));
        when(second.itemIndex()).thenReturn(1);
        when(second.status()).thenReturn(JdbcClient.BatchResult.Status.EXACT_COUNT);
        when(second.updateCount()).thenReturn(OptionalLong.of(0));
        List<JdbcClient.BatchResult.Entry> entries = new ArrayList<>(List.of(first, second));
        when(supplied.entries()).thenReturn(entries);
        SQLException original = new SQLException("DRIVER_CANARY", "23000", 71);
        SQLException related = new SQLException("RELATED_CANARY", "08006", 72);
        original.setNextException(related);
        related.initCause(original);
        original.addSuppressed(new IllegalStateException("CLEANUP_CANARY"));
        JdbcBatchException failure = JdbcBatchException.create(supplied, original);
        when(first.updateCount()).thenReturn(OptionalLong.of(99));
        entries.clear();
        assertThat(failure.result().entries().stream().map(JdbcClient.BatchResult.Entry::updateCount).toList(),
                   is(List.of(OptionalLong.of(2_147_483_648L), OptionalLong.of(0))));
        assertThat(failure.result().totalUpdateCount(), is(OptionalLong.of(2_147_483_648L)));
        assertThrows(UnsupportedOperationException.class, () -> failure.result().entries().clear());
        assertThat(failure.getCause(), not(sameInstance(original)));
        assertThat(((SQLException) failure.getCause()).getSQLState(), is("23000"));
        assertThat(((SQLException) failure.getCause()).getErrorCode(), is(71));
        assertConfidential("An external provider failure", failure);
        Exception reusable = (Exception) failure.getCause();
        reusable.addSuppressed(new SQLException("LATE_CANARY", "08006", 73));
        JdbcBatchException recopied = JdbcBatchException.create(failure.result(), reusable);
        assertThat(recopied.getCause(), not(sameInstance(reusable)));
        assertConfidential("Previously sanitized diagnostics with later mutations", recopied);
        assertThat(recopied.getCause().getSuppressed(), is(new Throwable[0]));
        JdbcBatchException wrapped = JdbcBatchException.create(failure.result(), new DataException("WRAPPER_CANARY", reusable));
        assertConfidential("An external wrapper around provider diagnostics", wrapped);
    }

    @Test
    void externalProviderFactoryValidatesBeforeReadingEvidence() {
        JdbcClient.BatchResult supplied = mock(JdbcClient.BatchResult.class);
        assertThrows(NullPointerException.class, () -> JdbcBatchException.create(null, null));
        assertThrows(NullPointerException.class, () -> JdbcBatchException.create(supplied, null));
        assertThrows(NullPointerException.class, () -> JdbcBatchException.create(null, new SQLException()));
        verifyNoInteractions(supplied);
        for (String scenario : List.of("null entries", "null entry", "index", "null status", "null count",
                                       "missing count", "negative count", "unexpected count")) {
            JdbcClient.BatchResult.Entry entry = mock(JdbcClient.BatchResult.Entry.class);
            when(entry.itemIndex()).thenReturn(0);
            when(entry.status()).thenReturn(JdbcClient.BatchResult.Status.EXACT_COUNT);
            when(entry.updateCount()).thenReturn(OptionalLong.of(1));
            when(supplied.entries()).thenReturn(List.of(entry));
            switch (scenario) {
                case "null entries" -> when(supplied.entries()).thenReturn(null);
                case "null entry" -> when(supplied.entries()).thenReturn(Collections.singletonList(null));
                case "index" -> when(entry.itemIndex()).thenReturn(1);
                case "null status" -> when(entry.status()).thenReturn(null);
                case "null count" -> when(entry.updateCount()).thenReturn(null);
                case "missing count" -> when(entry.updateCount()).thenReturn(OptionalLong.empty());
                case "negative count" -> when(entry.updateCount()).thenReturn(OptionalLong.of(-1));
                case "unexpected count" -> when(entry.status()).thenReturn(JdbcClient.BatchResult.Status.SUCCESS_NO_INFO);
                default -> throw new AssertionError("The factory validation case must be known.");
            }
            assertThrows(IllegalArgumentException.class, () -> JdbcBatchException.create(supplied, new SQLException()), scenario);
        }
    }

    @Test
    void externalProviderFactoryDerivesTotalsFromEntries() {
        for (JdbcClient.BatchResult.Status status : JdbcClient.BatchResult.Status.values()) {
            String scenario = "External evidence with " + status + ".";
            JdbcClient.BatchResult supplied = mock(JdbcClient.BatchResult.class);
            List<JdbcClient.BatchResult.Entry> entries = new ArrayList<>();
            for (int index = 0; index < 2; index++) {
                JdbcClient.BatchResult.Entry entry = mock(JdbcClient.BatchResult.Entry.class);
                when(entry.itemIndex()).thenReturn(index);
                when(entry.status()).thenReturn(status);
                when(entry.updateCount()).thenReturn(status == JdbcClient.BatchResult.Status.EXACT_COUNT
                        ? OptionalLong.of(Long.MAX_VALUE) : OptionalLong.empty());
                entries.add(entry);
            }
            when(supplied.entries()).thenReturn(entries);
            JdbcClient.BatchResult copy = JdbcBatchException.create(supplied, new SQLException()).result();
            assertThat(scenario, copy.entries().stream().map(JdbcClient.BatchResult.Entry::status).toList(),
                       is(List.of(status, status)));
            assertThat(scenario, copy.totalUpdateCount(), is(OptionalLong.empty()));
            when(supplied.entries()).thenReturn(List.of());
            assertThat(scenario + " Empty evidence has total zero.",
                       JdbcBatchException.create(supplied, new SQLException()).result().totalUpdateCount(),
                       is(OptionalLong.of(0)));
        }
    }

    @Test
    void generatedSourcesRejectSharedNonemptyCursors() throws SQLException {
        for (boolean configured : List.of(false, true)) {
            for (int length : List.of(1, 3, 4)) {
                String scenario = "Shared cursor with configured=" + configured + " and length=" + length + ".";
                DataSource source = mock(DataSource.class);
                JdbcClient client = JdbcClient.builder().dataSource(source).build();
                AtomicInteger consumed = new AtomicInteger();
                Iterator<String> cursor = new Iterator<>() {
                    private int remaining = length;

                    @Override
                    public boolean hasNext() {
                        return remaining > 0;
                    }

                    @Override
                    public String next() {
                        if (!hasNext()) {
                            throw new NoSuchElementException();
                        }
                        remaining--;
                        consumed.incrementAndGet();
                        return "value";
                    }
                };
                Iterable<String> alias = () -> cursor;
                List<String> independentValues = new ArrayList<>(length);
                for (int index = 0; index < length; index++) {
                    independentValues.add("independent" + index);
                }
                Iterator<String> independent = independentValues.iterator();
                if (configured) {
                    Configured repository = new BatchCollisionRepository_Configured__Jdbc(client, Config.empty());
                    assertThrows(IllegalArgumentException.class, () -> repository.cursors(cursor, alias), scenario);
                    assertThrows(IllegalArgumentException.class, () -> repository.iterables(() -> cursor, alias),
                                 scenario + " Two iterable wrappers.");
                    assertThrows(IllegalArgumentException.class, () -> repository.threeCursors(() -> independent, cursor, alias),
                                 scenario + " Only the second and third cursors are shared.");
                } else {
                    Literal repository = new BatchCollisionRepository_Literal__Jdbc(client);
                    assertThrows(IllegalArgumentException.class, () -> repository.cursors(cursor, alias), scenario);
                    assertThrows(IllegalArgumentException.class, () -> repository.iterables(() -> cursor, alias),
                                 scenario + " Two iterable wrappers.");
                    assertThrows(IllegalArgumentException.class, () -> repository.threeCursors(() -> independent, cursor, alias),
                                 scenario + " Only the second and third cursors are shared.");
                }
                assertThat(scenario + " Elements must remain unconsumed.", consumed.get(), is(0));
                assertThat(scenario + " The independent cursor must remain available.", independent.hasNext(), is(true));
                assertThat(scenario + " The independent cursor must retain its first item.",
                           independent.next(), is("independent0"));
                verifyNoInteractions(source);
            }
            DataSource source = mock(DataSource.class);
            JdbcClient client = JdbcClient.builder().dataSource(source).build();
            Iterator<String> empty = Collections.emptyIterator();
            JdbcClient.BatchResult result = configured
                    ? new BatchCollisionRepository_Configured__Jdbc(client, Config.empty()).cursors(empty, () -> empty)
                    : new BatchCollisionRepository_Literal__Jdbc(client).cursors(empty, () -> empty);
            assertThat("Shared exhausted cursors with configured=" + configured + ".", result.totalUpdateCount(),
                       is(OptionalLong.of(0)));
            JdbcClient.BatchResult threeEmpty = configured
                    ? new BatchCollisionRepository_Configured__Jdbc(client, Config.empty())
                            .threeCursors(() -> empty, empty, () -> empty)
                    : new BatchCollisionRepository_Literal__Jdbc(client).threeCursors(() -> empty, empty, () -> empty);
            assertThat("Three shared exhausted cursors with configured=" + configured + ".", threeEmpty.totalUpdateCount(),
                       is(OptionalLong.of(0)));
            verifyNoInteractions(source);
            Connection connection = mock(Connection.class);
            PreparedStatement statement = mock(PreparedStatement.class);
            when(source.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(true);
            when(connection.prepareStatement(anyString())).thenReturn(statement);
            when(statement.executeLargeBatch()).thenReturn(new long[] {1, 1});
            List<String> values = List.of("one", "two");
            JdbcClient.BatchResult independent = configured
                    ? new BatchCollisionRepository_Configured__Jdbc(client, Config.empty()).iterables(values, values)
                    : new BatchCollisionRepository_Literal__Jdbc(client).iterables(values, values);
            assertThat("Independent cursors from one collection with configured=" + configured + ".",
                       independent.totalUpdateCount(), is(OptionalLong.of(2)));
            JdbcClient.BatchResult threeIndependent = configured
                    ? new BatchCollisionRepository_Configured__Jdbc(client, Config.empty())
                            .threeCursors(values, values.iterator(), values)
                    : new BatchCollisionRepository_Literal__Jdbc(client).threeCursors(values, values.iterator(), values);
            assertThat("Three independent cursors with configured=" + configured + ".", threeIndependent.totalUpdateCount(),
                       is(OptionalLong.of(2)));
            verify(statement, times(2)).setString(1, "one");
            verify(statement, times(2)).setString(2, "one");
            verify(statement, times(2)).setString(1, "two");
            verify(statement, times(2)).setString(2, "two");
            verify(statement).setString(3, "one");
            verify(statement).setString(3, "two");
            verify(statement, times(2)).close();
            verify(connection, times(2)).close();
        }
    }

    @Test
    void wideSourcesRejectSharedNonemptyCursors() {
        for (boolean configured : List.of(false, true)) {
            for (int length : List.of(1, 2, 3, 4)) {
                for (List<Integer> pair : List.of(List.of(2, 3), List.of(0, 1), List.of(0, 3))) {
                    String scenario = "Four sources with configured=" + configured + ", length=" + length + ", aliases=" + pair;
                    DataSource source = mock(DataSource.class, scenario);
                    JdbcClient client = JdbcClient.builder().dataSource(source).build();
                    List<IdentityCursor<String>> cursors = new ArrayList<>();
                    List<Iterable<String>> inputs = new ArrayList<>();
                    for (int index = 0; index < 4; index++) {
                        IdentityCursor<String> cursor = new IdentityCursor<>(Collections.nCopies(length, "value"));
                        cursors.add(cursor);
                        inputs.add(() -> cursor);
                    }
                    inputs.set(pair.getLast(), inputs.get(pair.getFirst()));
                    IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                            () -> fourSources(configured, client, inputs), scenario);
                    assertThat(scenario, failure.getMessage(),
                               is("Nonempty batch sources must use independent iterators."));
                    for (int index = 0; index < cursors.size(); index++) {
                        assertThat(scenario + " Source " + index + " must remain unconsumed.",
                                   cursors.get(index).advances, is(0));
                        assertThat(scenario + " Source " + index + " remains caller owned.", cursors.get(index).closes, is(0));
                    }
                    verifyNoInteractions(source);
                }
            }
        }
    }

    @Test
    void wideSourcesAcceptSharedExhaustedCursors() {
        for (boolean configured : List.of(false, true)) {
            String scenario = "Four exhausted cursors with configured=" + configured + ".";
            DataSource source = mock(DataSource.class, scenario);
            JdbcClient client = JdbcClient.builder().dataSource(source).build();
            IdentityCursor<String> empty = new IdentityCursor<>(List.of());
            Iterable<String> alias = () -> empty;
            JdbcClient.BatchResult result = fourSources(configured, client, List.of(alias, alias, alias, alias));
            assertThat(scenario, result.entries(), is(List.of()));
            assertThat(scenario, result.totalUpdateCount(), is(OptionalLong.of(0)));
            IdentityCursor<String> nonempty = new IdentityCursor<>(List.of("value"));
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> fourSources(configured, client, List.of(alias, () -> nonempty, alias, alias)),
                    scenario + " Unequal lengths must still fail.");
            assertThat(scenario, failure.getMessage(), is("Batch sources must have equal lengths."));
            assertThat(scenario + " The nonempty source remains unconsumed.", nonempty.advances, is(0));
            assertThat(scenario + " The empty source remains unconsumed.", empty.advances, is(0));
            assertThat(scenario + " The empty source remains caller owned.", empty.closes, is(0));
            assertThat(scenario + " The nonempty source remains caller owned.", nonempty.closes, is(0));
            verifyNoInteractions(source);
        }
    }

    @Test
    void wideSourcesOpenBeforeProbingDuplicates() {
        for (boolean configured : List.of(false, true)) {
            for (String phase : List.of("opening", "null cursor", "duplicate probe")) {
                String scenario = "Four sources with configured=" + configured + " and failure during " + phase + ".";
                DataSource source = mock(DataSource.class, scenario);
                JdbcClient client = JdbcClient.builder().dataSource(source).build();
                IdentityCursor<String> cursor = new IdentityCursor<>(List.of("value"));
                IllegalStateException opening = new IllegalStateException("The final source failed to open.");
                IllegalStateException probing = new IllegalStateException("The duplicate probe failed.");
                cursor.probeFailure = probing;
                Iterable<String> alias = () -> cursor;
                Iterable<String> last = switch (phase) {
                    case "opening" -> () -> {
                        throw opening;
                    };
                    case "null cursor" -> () -> null;
                    default -> List.of("independent");
                };
                if (phase.equals("null cursor")) {
                    NullPointerException failure = assertThrows(NullPointerException.class,
                            () -> fourSources(configured, client, List.of(alias, alias, alias, last)), scenario);
                    assertThat(scenario, failure.getMessage(), is("The batch iterator must not be null."));
                } else {
                    IllegalStateException failure = assertThrows(IllegalStateException.class,
                            () -> fourSources(configured, client, List.of(alias, alias, alias, last)), scenario);
                    assertThat(scenario, failure, sameInstance(phase.equals("opening") ? opening : probing));
                }
                assertThat(scenario + " Duplicate probing follows all source openings.",
                           cursor.probes, is(phase.equals("duplicate probe") ? 1 : 0));
                assertThat(scenario + " No items are consumed.", cursor.advances, is(0));
                assertThat(scenario + " Sources remain caller owned.", cursor.closes, is(0));
                verifyNoInteractions(source);
            }
        }
    }

    @Test
    void wideSourcesPreserveIndependentCursorsAndBindings() throws SQLException {
        for (boolean configured : List.of(false, true)) {
            String scenario = "Four independent sources with configured=" + configured + ".";
            DataSource source = mock(DataSource.class);
            Connection connection = mock(Connection.class);
            PreparedStatement statement = mock(PreparedStatement.class, scenario);
            List<String> values = List.of("one", "two");
            List<IdentityCursor<String>> cursors = new ArrayList<>();
            List<Iterable<String>> inputs = new ArrayList<>();
            for (int index = 0; index < 4; index++) {
                IdentityCursor<String> cursor = new IdentityCursor<>(values);
                cursors.add(cursor);
                inputs.add(() -> cursor);
            }
            when(source.getConnection()).thenAnswer(_ -> {
                for (int index = 0; index < cursors.size(); index++) {
                    assertThat(scenario + " Source " + index + " is captured before acquisition.",
                               cursors.get(index).advances, is(2));
                }
                return connection;
            });
            when(connection.getAutoCommit()).thenReturn(true);
            when(connection.prepareStatement(anyString())).thenReturn(statement);
            when(statement.executeLargeBatch()).thenReturn(new long[] {1, 1});
            JdbcClient client = JdbcClient.builder().dataSource(source).build();
            assertThat(scenario, fourSources(configured, client, inputs).totalUpdateCount(), is(OptionalLong.of(2)));
            assertThat(scenario + " A collection may supply independent cursors.",
                       fourSources(configured, client, List.of(values, values, values, values)).totalUpdateCount(),
                       is(OptionalLong.of(2)));
            for (int position = 1; position <= 4; position++) {
                verify(statement, times(2).description(scenario)).setString(position, "one");
                verify(statement, times(2).description(scenario)).setString(position, "two");
            }
            for (int index = 0; index < cursors.size(); index++) {
                assertThat(scenario + " Source " + index + " remains caller owned.", cursors.get(index).closes, is(0));
            }
            JdbcClient.BatchResult mixed = configured
                    ? new BatchCollisionRepository_Configured__Jdbc(client, Config.empty()).mixedCursors(
                            new int[] {7, 8}, Arrays.asList("name", null), Arrays.asList(11L, null).iterator(),
                            new String[] {"first", "second"})
                    : new BatchCollisionRepository_Literal__Jdbc(client).mixedCursors(
                            new int[] {7, 8}, Arrays.asList("name", null), Arrays.asList(11L, null).iterator(),
                            new String[] {"first", "second"});
            assertThat(scenario + " Mixed element types remain aligned.", mixed.totalUpdateCount(), is(OptionalLong.of(2)));
            InOrder order = inOrder(statement);
            order.verify(statement).setInt(1, 7);
            order.verify(statement).setString(2, "name");
            order.verify(statement).setLong(3, 11L);
            order.verify(statement).setString(4, "first");
            order.verify(statement).addBatch();
            order.verify(statement).setInt(1, 8);
            order.verify(statement).setNull(2, Types.VARCHAR);
            order.verify(statement).setNull(3, Types.BIGINT);
            order.verify(statement).setString(4, "second");
            order.verify(statement).addBatch();
            order.verify(statement).executeLargeBatch();
            order.verify(statement).close();
            verify(statement, times(3).description(scenario)).close();
            verify(connection, times(3).description(scenario)).close();
            verify(connection, never().description(scenario)).commit();
            verify(connection, never().description(scenario)).rollback();
            verify(connection, never().description(scenario)).setAutoCommit(any(boolean.class));
        }
    }

    @Test
    void adapterTypeNamesPreserveOriginalBindingsAndInheritedAliases() throws SQLException {
        for (String variant : List.of("literal-original", "configured-original", "literal-alias", "configured-alias")) {
            boolean configured = variant.startsWith("configured");
            boolean original = variant.endsWith("original");
            DataSource source = mock(DataSource.class);
            Connection connection = mock(Connection.class);
            PreparedStatement statement = mock(PreparedStatement.class);
            when(source.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(true);
            when(connection.prepareStatement(anyString())).thenReturn(statement);
            when(statement.executeLargeBatch()).thenReturn(new long[] {1, 1});
            JdbcClient client = JdbcClient.builder().dataSource(source).build();
            List<String> values = Arrays.asList("payload", null);
            JdbcClient.BatchResult result;
            if (configured) {
                Configured repository = new BatchCollisionRepository_Configured__Jdbc(client, Config.empty());
                result = original ? repository.originalAdapterNames(values, null)
                        : repository.adapterTypes(values, new int[] {7, 8}, null, "bridge", "prefix");
            } else {
                Literal repository = new BatchCollisionRepository_Literal__Jdbc(client);
                result = original ? repository.originalAdapterNames(values, null)
                        : repository.adapterTypes(values, new int[] {7, 8}, null, "bridge", "prefix");
            }

            assertThat("The " + variant + " batch must report both items.", result.totalUpdateCount().orElseThrow(), is(2L));
            verify(connection).prepareStatement(original
                    ? "INSERT INTO T VALUES (?, ?)" : "INSERT INTO T VALUES (?, ?, ?, ?, ?, ?)");
            InOrder order = inOrder(statement);
            order.verify(statement).setString(1, "payload");
            if (original) {
                order.verify(statement).setNull(2, Types.VARCHAR);
            } else {
                order.verify(statement).setInt(2, 7);
                order.verify(statement).setNull(3, Types.VARCHAR);
                order.verify(statement).setString(4, "bridge");
                order.verify(statement).setString(5, "prefix");
                order.verify(statement).setString(6, "payload");
            }
            order.verify(statement).addBatch();
            order.verify(statement).setNull(1, Types.VARCHAR);
            if (original) {
                order.verify(statement).setNull(2, Types.VARCHAR);
            } else {
                order.verify(statement).setInt(2, 8);
                order.verify(statement).setNull(3, Types.VARCHAR);
                order.verify(statement).setString(4, "bridge");
                order.verify(statement).setString(5, "prefix");
                order.verify(statement).setNull(6, Types.VARCHAR);
            }
            order.verify(statement).addBatch();
            order.verify(statement).executeLargeBatch();
            order.verify(statement).close();
            verify(connection).close();
            verify(connection, never()).commit();
            verify(connection, never()).rollback();
        }
    }

    /**
     * Recreating a repository adopts replacement SQL while existing definitions keep their original SQL.
     */
    @Test
    void configuredDefinitionsResolveOnceAndKeepTheirSqlAcrossReplacement() throws SQLException {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeLargeBatch()).thenReturn(new long[] {1});
        JdbcClient client = JdbcClient.builder().dataSource(source).build();
        Config config = mock(Config.class);
        AtomicReference<String> sql = new AtomicReference<>("INSERT INTO T VALUES (:name, :email)");
        when(config.get(anyString())).thenAnswer(call -> Config.just(ConfigSources.create(Map.of("app.batch", sql.get())))
                .get((String) call.getArgument(0)));
        Configured original = new BatchCollisionRepository_Configured__Jdbc(client, config);
        original.scalar(List.of("first"), null);
        sql.set("INSERT INTO T VALUES (:email, :name, :name)");
        Configured replacement = new BatchCollisionRepository_Configured__Jdbc(client, config);
        replacement.scalar(List.of("new"), null);
        original.scalar(List.of("old"), null);
        verify(config, times(2)).get("app.batch");
        verify(connection, times(2)).prepareStatement("INSERT INTO T VALUES (?, ?)");
        verify(connection).prepareStatement("INSERT INTO T VALUES (?, ?, ?)");
        verify(statement).setString(1, "first");
        verify(statement).setString(1, "old");
        verify(statement).setNull(1, JDBCType.VARCHAR.getVendorTypeNumber());
        verify(statement).setString(2, "new");
        verify(statement).setString(3, "new");
        verify(statement, times(3)).executeLargeBatch();
        verify(connection, times(3)).close();
    }

    /**
     * Invalid definitions fail before even empty sources reach the batch terminal.
     */
    @Test
    void configuredActivationRejectsInvalidLayoutsAndSanitizesConfigurationFailures() {
        DataSource source = mock(DataSource.class);
        JdbcClient client = JdbcClient.builder().dataSource(source).build();
        Iterable<String> forbidden = () -> {
            throw new AssertionError("Invalid definitions must not traverse sources.");
        };
        for (Map<String, String> values : List.of(
                Map.of("app.batch", "INSERT INTO T VALUES (:name, ?)"),
                Map.of("app.batch", "INSERT INTO T VALUES (?)"),
                Map.of("app.batch", "INSERT INTO T VALUES (?, ?, ?)"),
                Map.of("app.batch", "INSERT INTO T VALUES (:missing, :email)"),
                Map.of("app.batch", "INSERT INTO T VALUES (:name, :email, :extra)"),
                Map.of("app.duplicates", "UPDATE T SET NAME = :name WHERE ID = :id AND NAME = :name"),
                Map.of("app.alias", "UPDATE T SET NAME = ? WHERE ID = ?"),
                Map.of("app.batch", " "))) {
            String scenario = "Verify the configured batch with values " + values + ".";
            Config config = Config.just(ConfigSources.create(values));
            assertThrows(IllegalArgumentException.class,
                    () -> new BatchCollisionRepository_Configured__Jdbc(client, config).scalar(forbidden, null),
                    scenario + " The source must not be traversed.");
            assertThrows(IllegalArgumentException.class,
                    () -> new BatchCollisionRepository_Configured__Jdbc(client, config).scalar(List.of(), null),
                    scenario + " The source is empty.");
        }
        Config object = Config.just(ConfigSources.create(Map.of("app.batch.child", "SQL_CANARY")));
        assertThrows(DataException.class, () -> new BatchCollisionRepository_Configured__Jdbc(client, object));
        Config list = mock(Config.class);
        Config node = mock(Config.class);
        when(list.get(anyString())).thenReturn(node);
        when(node.exists()).thenReturn(true);
        when(node.type()).thenReturn(Config.Type.LIST);
        assertThrows(DataException.class, () -> new BatchCollisionRepository_Configured__Jdbc(client, list));
        Config broken = mock(Config.class);
        when(broken.get(anyString())).thenThrow(new ConfigException("SQL_CANARY"));
        DataException failure = assertThrows(DataException.class,
                                             () -> new BatchCollisionRepository_Configured__Jdbc(client, broken));
        assertConfidential("The configured SQL lookup failure", failure);
        assertThat(failure.getCause(), is((Throwable) null));
        assertThat(failure.getSuppressed().length, is(0));
        verifyNoInteractions(source);
    }

    @Test
    void configuredCapturePreservesOrderedDuplicateSlotsAndTypedNulls() throws SQLException {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        Configured repository = new BatchCollisionRepository_Configured__Jdbc(
                JdbcClient.builder().dataSource(source).build(), Config.empty());
        assertThat(repository.arrays(new String[0], null, new long[0]).totalUpdateCount().orElseThrow(), is(0L));
        assertThrows(IllegalArgumentException.class, () -> repository.arrays(new String[] {"prefix", "late"}, null, 1));
        NullPointerException missingRecord = assertThrows(NullPointerException.class,
                () -> repository.records(Arrays.asList((Configured.Change) null).iterator()));
        assertThat(missingRecord.getMessage(), is("The batch record element must not be null."));
        assertThrows(IllegalStateException.class,
                () -> repository.records(List.of(new Configured.Change("fail", 1L)).iterator()));
        verifyNoInteractions(source);
        when(statement.executeLargeBatch()).thenReturn(new long[] {1});
        repository.duplicates(List.of(new Configured.Replacement("replacement")),
                List.of(new Configured.Expected(7, "expected")).iterator());
        verify(statement).setString(1, "replacement");
        verify(statement).setLong(2, 7);
        verify(statement).setString(3, "expected");
        Configured.Change.ACCESSES.set(0);
        repository.records(List.of(new Configured.Change(null, null)).iterator());
        assertThat(Configured.Change.ACCESSES.get(), is(1));
        verify(statement).setNull(1, JDBCType.VARCHAR.getVendorTypeNumber());
        verify(statement).setNull(2, JDBCType.BIGINT.getVendorTypeNumber());
        verify(statement, times(2)).executeLargeBatch();
    }

    @Test
    void literalAndConfiguredCaptureShareBinarySnapshotsWithinEachItem() throws SQLException {
        for (String variant : List.of("literal", "literal-sized", "configured", "configured-sized")) {
            boolean configured = variant.startsWith("configured");
            boolean sized = variant.endsWith("sized");
            DataSource source = mock(DataSource.class);
            Connection connection = mock(Connection.class);
            PreparedStatement statement = mock(PreparedStatement.class);
            byte[] value = new byte[65536];
            List<byte[]> captured = new ArrayList<>();
            when(source.getConnection()).thenAnswer(_ -> {
                assertThat(variant + " must finish source mutation before acquisition.", value[0], is((byte) 9));
                return connection;
            });
            when(connection.getAutoCommit()).thenReturn(true);
            when(connection.prepareStatement(anyString())).thenReturn(statement);
            when(statement.executeLargeBatch()).thenReturn(sized ? new long[] {1} : new long[] {1, 1, 1});
            doAnswer(invocation -> {
                captured.add(invocation.getArgument(1));
                return null;
            }).when(statement).setBytes(anyInt(), any(byte[].class));
            Iterator<byte[]> values = new Iterator<>() {
                private int position;

                @Override
                public boolean hasNext() {
                    if (position == 3) {
                        value[0] = 9;
                        return false;
                    }
                    return true;
                }

                @Override
                public byte[] next() {
                    if (!hasNext()) {
                        throw new NoSuchElementException();
                    }
                    if (++position == 3) {
                        return null;
                    }
                    value[0] = (byte) position;
                    return value;
                }
            };
            JdbcClient client = JdbcClient.builder().dataSource(source).build();
            JdbcClient.BatchResult result;
            if (configured) {
                Configured repository = new BatchCollisionRepository_Configured__Jdbc(client, Config.empty());
                result = sized ? repository.binarySized(values) : repository.binary(values);
            } else {
                Literal repository = new BatchCollisionRepository_Literal__Jdbc(client);
                result = sized ? repository.binarySized(values) : repository.binary(values);
            }

            assertThat(variant, result.entries().stream().map(JdbcClient.BatchResult.Entry::itemIndex).toList(),
                       is(List.of(0, 1, 2)));
            assertThat(variant + " must bind four binary values.", captured.size(), is(4));
            assertThat(variant + " must retain the first row contents.", captured.get(0)[0], is((byte) 1));
            assertThat(variant + " must retain the second row contents.", captured.get(2)[0], is((byte) 2));
            assertThat(variant + " must detach the first row snapshot.", captured.get(0), not(sameInstance(value)));
            assertThat(variant + " must detach the second row snapshot.", captured.get(2), not(sameInstance(value)));
            assertThat(variant + " must share the first row repeated snapshot.", captured.get(1), sameInstance(captured.get(0)));
            assertThat(variant + " must share the second row repeated snapshot.", captured.get(3), sameInstance(captured.get(2)));
            assertThat(variant + " must preserve distinct changed snapshots.", captured.get(2),
                       not(sameInstance(captured.get(0))));
            verify(statement).setNull(1, Types.VARBINARY);
            verify(statement).setNull(2, Types.VARBINARY);
            verify(statement, times(sized ? 3 : 1)).executeLargeBatch();
            verify(statement, times(sized ? 2 : 0)).clearBatch();
            verify(source).getConnection();
            verify(statement).close();
            verify(connection).close();
        }
    }

    /**
     * A later source element may mutate an earlier payload only after that payload has been captured.
     */
    @Test
    void configuredCaptureSnapshotsRepeatedBinaryValuesBeforeAcquisition() throws SQLException {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        byte[] first = {1};
        when(source.getConnection()).thenAnswer(_ -> {
            assertThat(first[0], is((byte) 9));
            return connection;
        });
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeLargeBatch()).thenReturn(new long[] {1, 1});
        Configured repository = new BatchCollisionRepository_Configured__Jdbc(
                JdbcClient.builder().dataSource(source).build(), Config.empty());
        repository.binary(new Iterator<>() {
            private int position;

            @Override
            public boolean hasNext() {
                return position < 2;
            }

            @Override
            public byte[] next() {
                if (position++ == 0) {
                    return first;
                }
                first[0] = 9;
                return new byte[] {2};
            }
        });
        verify(statement).setBytes(1, new byte[] {1});
        verify(statement).setBytes(2, new byte[] {1});
        verify(statement).setBytes(1, new byte[] {2});
        verify(statement).setBytes(2, new byte[] {2});
        verify(statement).executeLargeBatch();
    }

    @Test
    void scalarBinaryConstantsRetainPerRowSnapshots() throws SQLException {
        for (String variant : List.of("literal", "literal-sized", "configured", "configured-sized")) {
            String scenario = "The " + variant + " batch ";
            boolean configured = variant.startsWith("configured");
            boolean sized = variant.endsWith("sized");
            byte[] payload = new byte[64];
            Arrays.fill(payload, (byte) 7);
            byte[] afterCapture = new byte[64];
            Arrays.fill(afterCapture, (byte) 3);
            int[] versions = {1, 9, 1};
            AtomicInteger produced = new AtomicInteger();
            List<byte[]> captured = new ArrayList<>();
            DataSource source = mock(DataSource.class);
            Connection connection = mock(Connection.class);
            PreparedStatement statement = mock(PreparedStatement.class);
            when(source.getConnection()).thenAnswer(_ -> {
                assertThat(scenario + "must capture every identifier before acquisition.", produced.get(), is(3));
                assertThat(scenario + "must finish source mutation before acquisition.", payload, is(afterCapture));
                return connection;
            });
            when(connection.getAutoCommit()).thenReturn(true);
            when(connection.prepareStatement(anyString())).thenReturn(statement);
            when(statement.executeLargeBatch()).thenReturn(sized ? new long[] {1} : new long[] {1, 1, 1});
            doAnswer(invocation -> {
                captured.add(invocation.getArgument(1));
                return null;
            }).when(statement).setBytes(anyInt(), any(byte[].class));
            Iterator<Integer> ids = new Iterator<>() {
                @Override
                public boolean hasNext() {
                    if (produced.get() == versions.length) {
                        Arrays.fill(payload, (byte) 3);
                        return false;
                    }
                    return true;
                }

                @Override
                public Integer next() {
                    if (!hasNext()) {
                        throw new NoSuchElementException();
                    }
                    int row = produced.getAndIncrement();
                    payload[0] = (byte) versions[row];
                    return row;
                }
            };
            JdbcClient client = JdbcClient.builder().dataSource(source).build();
            JdbcClient.BatchResult result;
            if (configured) {
                Configured repository = new BatchCollisionRepository_Configured__Jdbc(client, Config.empty());
                result = sized ? repository.binaryConstantSized(ids, payload) : repository.binaryConstant(ids, payload);
            } else {
                Literal repository = new BatchCollisionRepository_Literal__Jdbc(client);
                result = sized ? repository.binaryConstantSized(ids, payload) : repository.binaryConstant(ids, payload);
            }
            assertThat(scenario + "must retain all three exact counts.", result.totalUpdateCount().orElseThrow(), is(3L));
            assertThat(scenario + "must bind both binary positions in every row.", captured.size(), is(6));
            for (int row = 0; row < versions.length; row++) {
                byte[] expected = new byte[64];
                Arrays.fill(expected, (byte) 7);
                expected[0] = (byte) versions[row];
                String phase = scenario + "row " + row;
                assertThat(phase + " must retain the contents observed during capture.", captured.get(row * 2), is(expected));
                assertThat(phase + " must share its repeated marker snapshot.", captured.get(row * 2 + 1),
                           sameInstance(captured.get(row * 2)));
            }
            verify(statement, times(sized ? 3 : 1).description(scenario + "must execute the expected submissions."))
                    .executeLargeBatch();
            verify(statement, times(sized ? 2 : 0).description(scenario + "must clear only between submissions.")).clearBatch();
            verify(statement, times(1).description(scenario + "must release its statement.")).close();
            verify(connection, times(1).description(scenario + "must release its connection.")).close();
        }
    }

    @Test
    void configuredBatchesRetainPartialAndCleanupEvidenceWithoutDriverDetails() throws SQLException {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        Configured repository = new BatchCollisionRepository_Configured__Jdbc(
                JdbcClient.builder().dataSource(source).build(), Config.empty());
        when(statement.executeLargeBatch()).thenReturn(new long[] {0, Statement.SUCCESS_NO_INFO});
        JdbcClient.BatchResult success = repository.scalar(List.of("first", "second"), null);
        assertThat(success.entries().stream().map(JdbcClient.BatchResult.Entry::status).toList(),
                   is(List.of(JdbcClient.BatchResult.Status.EXACT_COUNT, JdbcClient.BatchResult.Status.SUCCESS_NO_INFO)));
        assertThat(success.entries().getFirst().updateCount().orElseThrow(), is(0L));
        assertThat(success.totalUpdateCount(), is(OptionalLong.empty()));
        assertThrows(UnsupportedOperationException.class, () -> success.entries().clear());
        doThrow(new BatchUpdateException("DRIVER_CANARY", "23000", 17, new int[] {1})).when(statement).executeLargeBatch();
        JdbcBatchException partial = assertThrows(JdbcBatchException.class,
                () -> repository.scalar(List.of("first", "second"), null));
        assertThat(partial.result().entries().stream().map(JdbcClient.BatchResult.Entry::status).toList(),
                   is(List.of(JdbcClient.BatchResult.Status.EXACT_COUNT, JdbcClient.BatchResult.Status.NOT_REPORTED)));
        assertConfidential("The partial execution failure", partial);
        for (long[] counts : new long[][] {null, {}, {1}, {1, 1, 1}, {1, -8}, {1, Statement.EXECUTE_FAILED}}) {
            String scenario = "The JDBC count array " + Arrays.toString(counts);
            doReturn(counts).when(statement).executeLargeBatch();
            JdbcBatchException malformed = assertThrows(JdbcBatchException.class,
                    () -> repository.scalar(List.of("first", "second"), null),
                    scenario + " must be rejected as malformed.");
            assertThat(scenario + " must retain both outcomes.", malformed.result().entries().size(), is(2));
            assertConfidential(scenario, malformed);
        }
        doReturn(new long[] {1, 1}).when(statement).executeLargeBatch();
        doThrow(new SQLException("CLEANUP_CANARY")).when(statement).close();
        JdbcBatchException cleanup = assertThrows(JdbcBatchException.class,
                () -> repository.scalar(List.of("first", "second"), null));
        assertThat(cleanup.result().totalUpdateCount().orElseThrow(), is(2L));
        assertConfidential("The statement cleanup failure", cleanup);
        verify(statement, times(9)).executeLargeBatch();
        verify(connection, times(9)).close();
    }
    /**
     * Empty and misaligned inputs acquire no connection under any selection form.
     * Successful and malformed JDBC outcomes share the same cleanup and completion ownership.
     */
    @Test
    void inferredAndExplicitBatchesUseTheSameTerminalAndOutcomeRules() throws SQLException {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement("INSERT INTO T VALUES (?, ?)")).thenReturn(statement);
        Literal repository = new BatchCollisionRepository_Literal__Jdbc(
                JdbcClient.builder().dataSource(source).build());
        List<Map.Entry<String, BiFunction<int[], byte[], JdbcClient.BatchResult>>> executions = List.of(
                Map.entry("array", repository::array),
                Map.entry("inferredArray", repository::inferredArray),
                Map.entry("explicitArray", repository::explicitArray));
        for (var execution : executions) {
            String scenario = "The " + execution.getKey() + " batch";
            var execute = execution.getValue();
            assertThat(scenario + " must report zero for empty input.",
                       execute.apply(new int[0], new byte[0]).totalUpdateCount().orElseThrow(), is(0L));
            assertThrows(IllegalArgumentException.class, () -> execute.apply(new int[] {1}, new byte[0]),
                         scenario + " must reject unequal input lengths.");
            when(statement.executeLargeBatch()).thenReturn(new long[] {0, Statement.SUCCESS_NO_INFO});
            JdbcClient.BatchResult result = execute.apply(new int[] {1, 2}, new byte[] {3, 4});
            assertThat(scenario + " must retain successful statuses.",
                       result.entries().stream().map(JdbcClient.BatchResult.Entry::status).toList(),
                       is(List.of(JdbcClient.BatchResult.Status.EXACT_COUNT, JdbcClient.BatchResult.Status.SUCCESS_NO_INFO)));
            assertThat(scenario + " must omit an inexact total.", result.totalUpdateCount(), is(OptionalLong.empty()));
            when(statement.executeLargeBatch()).thenReturn(new long[] {1});
            JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                    () -> execute.apply(new int[] {1, 2}, new byte[] {3, 4}),
                    scenario + " must reject malformed driver counts.");
            assertThat(scenario + " must mark the missing count as unreported.",
                       failure.result().entries().getLast().status(), is(JdbcClient.BatchResult.Status.NOT_REPORTED));
        }
        verify(source, times(6)).getConnection();
        verify(statement, times(12)).addBatch();
        verify(statement, times(6)).executeLargeBatch();
        verify(statement, times(6)).close();
        verify(connection, times(6)).close();
        verify(connection, never()).commit();
        verify(connection, never()).rollback();
    }

    /**
     * The generated callback validates both references before reading an item or assigning a binding.
     */
    @Test
    void generatedBinderValidatesBothArgumentsBeforeReadingOrBinding() {
        JdbcClient client = mock(JdbcClient.class);
        JdbcClient.Statement statement = mock(JdbcClient.Statement.class);
        JdbcClient.BatchBindings bindings = mock(JdbcClient.BatchBindings.class);
        JdbcClient.BatchResult result = mock(JdbcClient.BatchResult.class);
        when(client.create(anyString())).thenReturn(statement);
        when(statement.executeBatch(any(), any())).thenAnswer(call -> {
            JdbcClient.BatchBinder<Object[]> binder = call.getArgument(1);
            NullPointerException bothMissing = assertThrows(NullPointerException.class,
                    () -> binder.bind(null, null));
            assertThat(bothMissing.getMessage(), is("The batch bindings must not be null."));
            NullPointerException bindingsMissing = assertThrows(NullPointerException.class,
                    () -> binder.bind(null, new Object[0]));
            assertThat(bindingsMissing.getMessage(), is("The batch bindings must not be null."));
            NullPointerException itemMissing = assertThrows(NullPointerException.class,
                    () -> binder.bind(bindings, null));
            assertThat(itemMissing.getMessage(), is("The batch item must not be null."));
            verifyNoInteractions(bindings);
            return result;
        });
        Literal repository = new BatchCollisionRepository_Literal__Jdbc(client);
        assertThat(repository.array(new int[0], new byte[0]), sameInstance(result));
    }

    /**
     * Generated variable names preserve application bindings.
     * Repeated markers do not repeat record accessor calls.
     */
    @Test
    void executesCapturedNamesRepeatedAndNullableValues() {
        JdbcClient client = mock(JdbcClient.class);
        JdbcClient.Statement statement = mock(JdbcClient.Statement.class);
        JdbcClient.BatchBindings bindings = mock(JdbcClient.BatchBindings.class);
        JdbcClient.BatchResult result = mock(JdbcClient.BatchResult.class);
        when(client.create(anyString())).thenReturn(statement);
        when(statement.executeBatch(any(), any())).thenAnswer(call -> {
            Iterable<Object[]> source = call.getArgument(0);
            JdbcClient.BatchBinder<Object[]> binder = call.getArgument(1);
            int count = 0;
            for (Object[] row : source) {
                binder.bind(bindings, row);
                count++;
            }
            assertThat(count, is(2));
            return result;
        });
        Literal repository = new BatchCollisionRepository_Literal__Jdbc(client);
        Literal.Item.ACCESSES.set(0);
        assertThat(repository.insert(Arrays.asList("value", null), "constant",
                List.of(new Literal.Item("first", 1),
                        new Literal.Item("second", null)).iterator()), is(result));
        verify(client).create("INSERT INTO T VALUES (?, ?, ?, ?, ?, ?)");
        verify(bindings).bind(1, "value");
        verify(bindings).bind(3, "value");
        verify(bindings).bindNull(1, JDBCType.VARCHAR);
        verify(bindings).bindNull(3, JDBCType.VARCHAR);
        verify(bindings).bind(4, "first");
        verify(bindings).bind(6, "first");
        assertThat(Literal.Item.ACCESSES.get(), is(2));
        verify(bindings).bindNull(5, JDBCType.INTEGER);
    }

    @Test
    void checksSourceNullBeforeStaging() {
        JdbcClient client = mock(JdbcClient.class);
        Literal repository = new BatchCollisionRepository_Literal__Jdbc(client);
        assertThrows(NullPointerException.class, () -> repository.array(null, (byte[]) null));
        assertThrows(NullPointerException.class, () -> repository.insert(List.of(), "constant", null));
        verifyNoInteractions(client);
    }
    @Test
    void alignmentAndEmptyCapturePerformNoJdbcWork() {
        DataSource source = mock(DataSource.class);
        JdbcClient client = JdbcClient.builder().dataSource(source).build();
        Literal repository = new BatchCollisionRepository_Literal__Jdbc(client);
        assertThat(repository.array(new int[0], new byte[0]).entries().size(), is(0));
        assertThrows(IllegalArgumentException.class, () -> repository.array(new int[] {1}, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> repository.array(new int[] {1, 2}, (byte) 3));
        verifyNoInteractions(source);
    }

    /**
     * Primitive array elements use scalar setters and release resources without completing a transaction.
     */
    @Test
    void executesAlignedPrimitiveArraysThroughRealCapture() throws Exception {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeLargeBatch()).thenReturn(new long[] {1, 1});
        JdbcClient client = JdbcClient.builder().dataSource(source).build();
        Literal repository = new BatchCollisionRepository_Literal__Jdbc(client);
        assertThat(repository.array(new int[] {1, 2}, (byte) 3, (byte) 4).entries().size(), is(2));
        verify(statement).setInt(1, 1);
        verify(statement).setInt(1, 2);
        verify(statement).setByte(2, (byte) 3);
        verify(statement).setByte(2, (byte) 4);
        verify(statement, never()).setNull(anyInt(), anyInt());
        verify(statement).executeLargeBatch();
        verify(statement).close();
        verify(connection).close();
        verify(connection, never()).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void recordAccessorAndNullRecordFailuresPrecedeAcquisition() {
        DataSource source = mock(DataSource.class);
        JdbcClient client = JdbcClient.builder().dataSource(source).build();
        Literal repository = new BatchCollisionRepository_Literal__Jdbc(client);
        assertThrows(IllegalStateException.class, () -> repository.insert(List.of("value"), "constant",
                List.of(new Literal.Item("fail", 1)).iterator()));
        assertThrows(NullPointerException.class, () -> repository.insert(List.of("value"), "constant",
                Arrays.asList((Literal.Item) null).iterator()));
        verifyNoInteractions(source);
    }

    /**
     * Iterator creation and traversal failures precede JDBC acquisition, and application failures retain their identity.
     */
    @Test
    void iteratorFailuresPrecedeAcquisition() {
        DataSource source = mock(DataSource.class);
        JdbcClient client = JdbcClient.builder().dataSource(source).build();
        Literal repository = new BatchCollisionRepository_Literal__Jdbc(client);
        IllegalStateException failure = new IllegalStateException("The application iterator failed.");
        Iterator<Literal.Item> iterator = new Iterator<>() {
            @Override
            public boolean hasNext() {
                return true;
            }

            @Override
            public Literal.Item next() {
                throw failure;
            }
        };
        assertThat(assertThrows(IllegalStateException.class,
                () -> repository.insert(List.of("value"), "constant", iterator)), sameInstance(failure));
        Iterable<String> missingIterator = () -> null;
        NullPointerException literal = assertThrows(NullPointerException.class,
                () -> repository.originalAdapterNames(missingIterator, null));
        assertThat(literal.getMessage(), is("The batch iterator must not be null."));
        Configured configured = new BatchCollisionRepository_Configured__Jdbc(client, Config.empty());
        NullPointerException prepared = assertThrows(NullPointerException.class,
                () -> configured.scalar(missingIterator, null));
        assertThat(prepared.getMessage(), is("The batch iterator must not be null."));
        assertThrows(NullPointerException.class, () -> configured.aliases(null, new long[0]));
        verifyNoInteractions(source);
    }

    @Test
    void executesInheritedAliasesWithCompleteCaptureAndTypedNulls() throws SQLException {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        AtomicInteger captured = new AtomicInteger();
        when(source.getConnection()).thenAnswer(_ -> {
            assertThat(captured.get(), is(2));
            return connection;
        });
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement("UPDATE T SET NAME = ?, LABEL = ?, EMAIL = ? WHERE ID = ?"))
                .thenReturn(statement);
        when(statement.executeLargeBatch()).thenReturn(new long[] {1, 0});
        Literal repository = new BatchCollisionRepository_Literal__Jdbc(
                JdbcClient.builder().dataSource(source).build());
        String input = "alias ' OR '1'='1";
        Iterator<String> values = Arrays.asList(input, null).stream().peek(_ -> captured.incrementAndGet()).iterator();

        JdbcClient.BatchResult result = repository.aliases(new long[] {11, 12}, values, null);

        assertThat(result.entries().stream().map(JdbcClient.BatchResult.Entry::itemIndex).toList(), is(List.of(0, 1)));
        assertThat(result.totalUpdateCount().orElseThrow(), is(1L));
        InOrder order = inOrder(statement, connection);
        order.verify(statement).setString(1, input);
        order.verify(statement).setString(2, input);
        order.verify(statement).setNull(3, Types.VARCHAR);
        order.verify(statement).setLong(4, 11L);
        order.verify(statement).addBatch();
        order.verify(statement).setNull(1, Types.VARCHAR);
        order.verify(statement).setNull(2, Types.VARCHAR);
        order.verify(statement).setNull(3, Types.VARCHAR);
        order.verify(statement).setLong(4, 12L);
        order.verify(statement).addBatch();
        order.verify(statement).executeLargeBatch();
        order.verify(statement).close();
        order.verify(connection).close();
        verify(connection, never()).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void aliasedSourcesPreserveEmptyNullAndUnequalLengthBoundaries() {
        DataSource source = mock(DataSource.class);
        Literal repository = new BatchCollisionRepository_Literal__Jdbc(
                JdbcClient.builder().dataSource(source).build());
        assertThat(repository.aliases(new long[0], List.<String>of().iterator(), null).totalUpdateCount().orElseThrow(), is(0L));
        assertThrows(NullPointerException.class, () -> repository.aliases(null, List.<String>of().iterator(), null));
        assertThrows(NullPointerException.class, () -> repository.aliases(new long[0], null, null));
        assertThrows(IllegalArgumentException.class,
                () -> repository.aliases(new long[] {1, 2}, List.of("first").iterator(), "constant"));
        assertThrows(IllegalArgumentException.class,
                () -> repository.aliases(new long[0], List.of("first").iterator(), "constant"));
        IllegalStateException failure = new IllegalStateException("The aliased source failed.");
        Iterator<String> iterator = new Iterator<>() {
            @Override
            public boolean hasNext() {
                return true;
            }

            @Override
            public String next() {
                throw failure;
            }
        };
        assertThat(assertThrows(IllegalStateException.class,
                () -> repository.aliases(new long[] {1}, iterator, "constant")), sameInstance(failure));
        verifyNoInteractions(source);
    }

    @Test
    void combinesAliasedConstantsWithUnchangedRecordComponents() throws SQLException {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement("UPDATE T SET NAME = ?, EMAIL = ? WHERE ID = ? OR ID = ?"))
                .thenReturn(statement);
        when(statement.executeLargeBatch()).thenReturn(new long[] {1});
        Literal repository = new BatchCollisionRepository_Literal__Jdbc(
                JdbcClient.builder().dataSource(source).build());

        assertThat(repository.aliasedRecords(null, List.of(new Literal.ItemChange("record", 42)))
                           .totalUpdateCount().orElseThrow(), is(1L));
        verify(statement).setString(1, "record");
        verify(statement).setNull(2, Types.VARCHAR);
        verify(statement).setLong(3, 42L);
        verify(statement).setLong(4, 42L);
        verify(statement).executeLargeBatch();
        verify(statement).close();
        verify(connection).close();
    }

    @Test
    void preservesAliasedPartialFailureEvidenceAndReleasesResources() throws SQLException {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeLargeBatch()).thenThrow(new BatchUpdateException(
                "The driver supplied private details.", "23000", 17, new int[] {1, Statement.EXECUTE_FAILED}));
        Literal repository = new BatchCollisionRepository_Literal__Jdbc(
                JdbcClient.builder().dataSource(source).build());

        JdbcBatchException failure = assertThrows(JdbcBatchException.class, () -> repository.aliases(
                new long[] {1, 2, 3}, List.of("first", "second", "third").iterator(), "constant"));

        assertThat(failure.getMessage(), is("The JDBC batch failed."));
        assertThat(failure.result().entries().stream().map(JdbcClient.BatchResult.Entry::status).toList(),
                   is(List.of(JdbcClient.BatchResult.Status.EXACT_COUNT, JdbcClient.BatchResult.Status.EXECUTE_FAILED,
                              JdbcClient.BatchResult.Status.NOT_REPORTED)));
        assertThat(failure.result().totalUpdateCount(), is(OptionalLong.empty()));
        verify(statement, times(3)).addBatch();
        verify(statement).executeLargeBatch();
        verify(statement).close();
        verify(connection).close();
        verify(connection, never()).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void retainsAliasedSuccessfulEvidenceWhenCleanupFails() throws SQLException {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeLargeBatch()).thenReturn(new long[] {1});
        doThrow(new SQLException("The driver supplied private cleanup details.")).when(statement).close();
        Literal repository = new BatchCollisionRepository_Literal__Jdbc(
                JdbcClient.builder().dataSource(source).build());

        JdbcBatchException failure = assertThrows(JdbcBatchException.class, () -> repository.aliases(
                new long[] {1}, List.of("first").iterator(), null));

        assertThat(failure.result().totalUpdateCount().orElseThrow(), is(1L));
        assertThat(failure.result().entries().getFirst().status(), is(JdbcClient.BatchResult.Status.EXACT_COUNT));
        verify(statement).executeLargeBatch();
        verify(statement).close();
        verify(connection).close();
    }

    @Test
    void sizedGeneratedAdaptersCaptureOnceBeforeExecutingLiteralAndConfiguredSubmissions() throws SQLException {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        AtomicInteger captured = new AtomicInteger();
        when(source.getConnection()).thenAnswer(_ -> {
            assertThat(captured.get(), is(5));
            return connection;
        });
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeLargeBatch()).thenReturn(new long[] {1, 1}, new long[] {1, 1}, new long[] {1});
        JdbcClient client = JdbcClient.builder().dataSource(source).build();
        Literal literal = new BatchCollisionRepository_Literal__Jdbc(client);
        JdbcClient.BatchResult result = literal.sized(
                () -> List.of("one", "two", "three", "four", "five").stream()
                        .peek(_ -> captured.incrementAndGet()).iterator(),
                null, new long[] {1, 2, 3, 4, 5}, 5, 4, 3, 2, 1);
        assertThat(result.totalUpdateCount().orElseThrow(), is(5L));
        verify(statement, times(3)).executeLargeBatch();
        verify(statement, times(2)).clearBatch();
        verify(statement, times(5)).setNull(2, JDBCType.VARCHAR.getVendorTypeNumber());
        verify(statement).setString(1, "five");
        verify(statement).setLong(3, 5);
        verify(statement).setInt(4, 1);
        Config config = mock(Config.class);
        when(config.get(anyString())).thenAnswer(call -> Config.just(ConfigSources.create(Map.of(
                "app.sized", "INSERT INTO T VALUES (:email, :name, :name)"))).get((String) call.getArgument(0)));
        Configured configured = new BatchCollisionRepository_Configured__Jdbc(client, config);
        when(statement.executeLargeBatch()).thenReturn(new long[] {1, 1}, new long[] {1, 1}, new long[] {1});
        captured.set(0);
        Iterable<String> names = () -> List.of("one", "two", "three", "four", "five").stream()
                .peek(_ -> captured.incrementAndGet()).iterator();
        assertThat(configured.sized(names, null).totalUpdateCount().orElseThrow(), is(5L));
        verify(config).get("app.sized");
        verify(statement, times(6)).executeLargeBatch();
        verify(statement, times(4)).clearBatch();
        verify(statement).setString(3, "five");
        verify(source, times(2)).getConnection();
        verify(connection, times(2)).close();
        verify(connection, never()).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void sizedGeneratedSourcesAndAccessorsFailBeforeAnySubmission() throws SQLException {
        DataSource source = mock(DataSource.class);
        JdbcClient client = JdbcClient.builder().dataSource(source).build();
        Configured repository = new BatchCollisionRepository_Configured__Jdbc(client, Config.empty());
        Configured.Change.ACCESSES.set(0);
        List<Configured.Change> brokenRecords = List.of(
                new Configured.Change("one", 1L), new Configured.Change("two", 2L),
                new Configured.Change("three", 3L), new Configured.Change("four", 4L),
                new Configured.Change("fail", 5L));
        assertThat(assertThrows(IllegalStateException.class,
                                () -> repository.sizedRecords(brokenRecords.iterator())).getMessage(),
                   is("The configured record accessor failed."));
        assertThat(Configured.Change.ACCESSES.get(), is(5));
        IllegalStateException application = new IllegalStateException("The fifth source item failed.");
        Iterable<String> brokenSource = () -> new Iterator<>() {
            private int position;

            @Override
            public boolean hasNext() {
                return position < 5;
            }

            @Override
            public String next() {
                if (++position == 5) {
                    throw application;
                }
                return "value";
            }
        };
        assertThat(assertThrows(IllegalStateException.class, () -> repository.sized(brokenSource, null)),
                   sameInstance(application));
        verifyNoInteractions(source);
        Configured.Change.ACCESSES.set(0);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(source.getConnection()).thenAnswer(_ -> {
            assertThat(Configured.Change.ACCESSES.get(), is(5));
            return connection;
        });
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeLargeBatch()).thenReturn(new long[] {1, 1}, new long[] {1, 1}, new long[] {1});
        assertThat(repository.sizedRecords(List.of(new Configured.Change(null, null),
                new Configured.Change("two", 2L), new Configured.Change("three", 3L),
                new Configured.Change("four", 4L), new Configured.Change("five", 5L)).iterator())
                           .totalUpdateCount().orElseThrow(), is(5L));
        assertThat(Configured.Change.ACCESSES.get(), is(5));
        verify(statement).setNull(1, JDBCType.VARCHAR.getVendorTypeNumber());
        verify(statement).setNull(2, JDBCType.BIGINT.getVendorTypeNumber());
        verify(statement, times(3)).executeLargeBatch();
        verify(statement, times(2)).clearBatch();
    }

    private static JdbcClient.BatchResult fourSources(boolean configured, JdbcClient client, List<Iterable<String>> sources) {
        return configured
                ? new BatchCollisionRepository_Configured__Jdbc(client, Config.empty())
                        .fourCursors(sources.get(0), sources.get(1), sources.get(2), sources.get(3))
                : new BatchCollisionRepository_Literal__Jdbc(client)
                        .fourCursors(sources.get(0), sources.get(1), sources.get(2), sources.get(3));
    }

    private static void assertConfidential(String scenario, Throwable failure) {
        assertThat(scenario + " must omit confidential driver details.", failure.toString(), not(containsString("CANARY")));
        if (failure.getCause() != null) {
            assertConfidential(scenario, failure.getCause());
        }
        for (Throwable suppressed : failure.getSuppressed()) {
            assertConfidential(scenario, suppressed);
        }
    }

    private static final class IdentityCursor<T> implements Iterator<T>, AutoCloseable {
        private final Iterator<T> delegate;
        private int advances;
        private int probes;
        private int closes;
        private RuntimeException probeFailure;

        private IdentityCursor(List<T> values) {
            delegate = values.iterator();
        }

        @Override
        public boolean hasNext() {
            probes++;
            if (probeFailure != null) {
                throw probeFailure;
            }
            return delegate.hasNext();
        }

        @Override
        public T next() {
            advances++;
            return delegate.next();
        }

        @Override
        public void close() {
            closes++;
        }

        @Override
        public boolean equals(Object other) {
            throw new AssertionError("Cursor equality must not be called, including self comparison: " + (other == this) + ".");
        }

        @Override
        public int hashCode() {
            throw new AssertionError("Cursor hashing must not be called.");
        }
    }

}
