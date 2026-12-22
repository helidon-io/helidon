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
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import javax.sql.DataSource;

import io.helidon.transaction.Tx;
import io.helidon.transaction.TxException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.hasItem;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class JdbcBatchTest {
    private DataSource source;
    private Connection connection;
    private PreparedStatement prepared;
    private JdbcClient client;

    @BeforeEach
    void setup() throws Exception {
        source = mock(DataSource.class);
        connection = mock(Connection.class);
        prepared = mock(PreparedStatement.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(prepared);
        client = JdbcTestClients.create(source);
    }

    @Test
    void largeCountsRemainExactAfterCleanup() throws Exception {
        for (boolean reusable : List.of(false, true)) {
            for (boolean cleanupFailure : List.of(false, true)) {
                String scenario = "Large counts with reusable=" + reusable + " and cleanupFailure=" + cleanupFailure + ".";
                setup();
                long[] counts = {0, (long) Integer.MAX_VALUE + 1, 4_294_967_293L, 4_294_967_294L};
                when(prepared.executeLargeBatch()).thenReturn(counts);
                if (cleanupFailure) {
                    doAnswer(_ -> {
                        Arrays.fill(counts, Statement.EXECUTE_FAILED);
                        throw new SQLException("SECRET");
                    }).when(prepared).close();
                }
                Supplier<JdbcClient.BatchResult> execute = () -> stage(reusable, "INSERT INTO T VALUES (?)")
                        .executeBatch(List.of(1, 2, 3, 4), (bindings, value) -> bindings.bind(1, value));
                JdbcClient.BatchResult result = cleanupFailure
                        ? assertThrows(JdbcBatchException.class, execute::get, scenario).result() : execute.get();
                assertThat(scenario, result.entries().stream().map(JdbcClient.BatchResult.Entry::updateCount).toList(),
                           is(List.of(OptionalLong.of(0), OptionalLong.of(2_147_483_648L),
                                      OptionalLong.of(4_294_967_293L), OptionalLong.of(4_294_967_294L))));
                assertThat(scenario, result.totalUpdateCount(), is(OptionalLong.of(10_737_418_235L)));
                verify(prepared).executeLargeBatch();
                verify(prepared, never()).executeBatch();
                verify(connection).close();
                verify(connection, never()).commit();
                verify(connection, never()).rollback();
            }
        }
    }

    @Test
    void partialLargeCountsPreserveCompletedSubmissions() throws Exception {
        for (boolean reusable : List.of(false, true)) {
            String scenario = "Partial long counts with reusable=" + reusable + ".";
            setup();
            when(prepared.executeLargeBatch()).thenReturn(new long[] {2_147_483_648L, 0, 1})
                    .thenThrow(new BatchUpdateException("SECRET", "23000", 42,
                            new long[] {4_294_967_293L, 4_294_967_294L, Statement.EXECUTE_FAILED}, null));
            JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                    () -> stage(reusable, "INSERT INTO T VALUES (?)").executeBatch(List.of(1, 2, 3, 4, 5, 6, 7), 3,
                            (bindings, value) -> bindings.bind(1, value)), scenario);
            assertThat(scenario, failure.result().entries().stream().map(JdbcClient.BatchResult.Entry::updateCount).toList(),
                       is(List.of(OptionalLong.of(2_147_483_648L), OptionalLong.of(0), OptionalLong.of(1),
                                  OptionalLong.of(4_294_967_293L), OptionalLong.of(4_294_967_294L),
                                  OptionalLong.empty(), OptionalLong.empty())));
            assertThat(scenario, failure.result().entries().get(5).status(), is(JdbcClient.BatchResult.Status.EXECUTE_FAILED));
            assertThat(scenario, failure.result().entries().get(6).status(), is(JdbcClient.BatchResult.Status.NOT_REPORTED));
            assertThat(scenario, failure.result().totalUpdateCount(), is(OptionalLong.empty()));
            assertSanitized(scenario, failure);
            verify(prepared, times(2)).executeLargeBatch();
            verify(prepared).clearBatch();
            verify(prepared, never()).executeBatch();
            verify(prepared).close();
            verify(connection).close();
        }
    }

    @Test
    void longTotalOverflowReturnsNoPartialSum() throws Exception {
        when(prepared.executeLargeBatch()).thenReturn(new long[] {Long.MAX_VALUE, 1});
        JdbcClient.BatchResult result = client.create("INSERT INTO T VALUES (?)")
                .executeBatch(List.of(1, 2), (bindings, value) -> bindings.bind(1, value));
        assertThat(result.entries().getFirst().updateCount(), is(OptionalLong.of(Long.MAX_VALUE)));
        assertThat(result.entries().getLast().updateCount(), is(OptionalLong.of(1)));
        assertThat(result.totalUpdateCount(), is(OptionalLong.empty()));
    }

    @Test
    void unsupportedLargeExecutionDoesNotRetry() throws Exception {
        when(prepared.executeLargeBatch()).thenThrow(new UnsupportedOperationException("SECRET"));
        JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                () -> client.create("INSERT INTO T VALUES (?)")
                        .executeBatch(List.of(1), (bindings, value) -> bindings.bind(1, value)));
        assertThat(failure.result().entries().getFirst().status(), is(JdbcClient.BatchResult.Status.NOT_REPORTED));
        assertSanitized("Unsupported long-count execution.", failure);
        verify(prepared).executeLargeBatch();
        verify(prepared, never()).executeBatch();
        verify(prepared).close();
        verify(connection).close();
    }

    @Test
    void ownedInvalidationKeepsCloseFailurePrimary() throws Exception {
        when(prepared.executeLargeBatch()).thenReturn(new long[] {1});
        doThrow(new SQLException("SECRET", "08006", 71)).doNothing().when(connection).close();
        doThrow(new AssertionError("CLEANUP_SECRET")).when(connection).abort(any());
        JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                () -> client.create("INSERT INTO T VALUES (?)")
                        .executeBatch(List.of(1), (bindings, value) -> bindings.bind(1, value)));
        assertThat(failure.result().totalUpdateCount(), is(OptionalLong.of(1)));
        assertSanitized("Owned invalidation after SQL close failure and fatal abort.", failure);
        Throwable primary = failure.getCause();
        while (primary.getCause() != null) {
            primary = primary.getCause();
        }
        assertThat(primary, instanceOf(SQLException.class));
        assertThat(((SQLException) primary).getSQLState(), is("08006"));
        assertThat(((SQLException) primary).getErrorCode(), is(71));
        var order = inOrder(prepared, connection);
        order.verify(prepared).close();
        order.verify(connection).close();
        order.verify(connection).abort(any());
        order.verify(connection).close();
        verify(connection, never()).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void changedBinaryBindingsKeepEachRowStable() throws Exception {
        byte[] value = {0};
        List<byte[]> captured = new ArrayList<>();
        AtomicInteger callbacks = new AtomicInteger();
        doAnswer(invocation -> {
            captured.add(invocation.getArgument(1));
            return null;
        }).when(prepared).setBytes(anyInt(), any(byte[].class));
        when(source.getConnection()).thenAnswer(_ -> {
            assertThat(callbacks.get(), is(3));
            assertThat(value[0], is((byte) 9));
            return connection;
        });
        when(prepared.executeLargeBatch()).thenReturn(new long[] {1, 1, 1});

        client.create("INSERT INTO T VALUES (?, ?, ?, ?)").executeBatch(List.of(1, 2, 2), (bindings, item) -> {
            value[0] = item.byteValue();
            bindings.bind(1, value).bind(2, item).bind(3, value).bind(4, value);
            callbacks.incrementAndGet();
            value[0] = 9;
        });

        assertThat(captured.size(), is(9));
        for (int row = 0; row < 3; row++) {
            String scenario = "Verify the binary snapshot for row " + row + ".";
            byte[] snapshot = captured.get(row * 3);
            assertThat(scenario, snapshot, is(new byte[] {(byte) (row == 0 ? 1 : 2)}));
            assertThat(scenario, snapshot, not(sameInstance(value)));
            assertThat(scenario, captured.get(row * 3 + 1), sameInstance(snapshot));
            assertThat(scenario, captured.get(row * 3 + 2), sameInstance(snapshot));
            if (row > 0) {
                assertThat(scenario, snapshot, not(sameInstance(captured.get((row - 1) * 3))));
            }
        }
        verify(source).getConnection();
        verify(prepared).close();
        verify(connection).close();
    }

    @Test
    void unchangedBinarySnapshotsAreSharedOnlyWithinCapture() throws Exception {
        for (boolean reusable : List.of(false, true)) {
            setup();
            String scenario = reusable ? "The reusable definition" : "The literal statement";
            byte[] constant = new byte[65536];
            byte[] changing = {0};
            Arrays.fill(constant, (byte) 7);
            List<byte[]> stableSnapshots = new ArrayList<>();
            List<byte[]> changedSnapshots = new ArrayList<>();
            doAnswer(invocation -> {
                int position = invocation.getArgument(0);
                if (position == 2) {
                    stableSnapshots.add(invocation.getArgument(1));
                } else {
                    assertThat(scenario + " must bind the changing column in position three.", position, is(3));
                    changedSnapshots.add(invocation.getArgument(1));
                }
                return null;
            }).when(prepared).setBytes(anyInt(), any(byte[].class));
            when(prepared.executeLargeBatch()).thenReturn(new long[] {1, 1, 1});
            Supplier<JdbcClient.Statement> definition = reusable
                    ? client.prepare("INSERT INTO T VALUES (:id, :constant, :changing)")
                    : () -> client.create("INSERT INTO T VALUES (?, ?, ?)");

            for (int batch = 0; batch < 2; batch++) {
                JdbcClient.BatchResult result = definition.get().executeBatch(List.of(1, 9, 1), (bindings, version) -> {
                    changing[0] = version.byteValue();
                    bindings.bind(1, version).bind(2, constant).bind(3, changing);
                });
                assertThat(scenario + ", batch=" + batch + " must retain the exact total.",
                           result.totalUpdateCount().orElseThrow(), is(3L));
            }
            Arrays.fill(constant, (byte) 3);
            changing[0] = 3;
            assertThat(scenario + " must retain every stable binding.", stableSnapshots.size(), is(6));
            assertThat(scenario + " must retain every changing binding.", changedSnapshots.size(), is(6));
            byte[] expected = new byte[constant.length];
            Arrays.fill(expected, (byte) 7);
            for (int row = 0; row < 6; row++) {
                String phase = scenario + ", row=" + row;
                assertThat(phase + " must preserve the original constant.", stableSnapshots.get(row), is(expected));
                assertThat(phase + " must detach the application buffer.", stableSnapshots.get(row), not(sameInstance(constant)));
                assertThat(phase + " must reuse only its own capture snapshot.",
                           stableSnapshots.get(row), sameInstance(stableSnapshots.get(row / 3 * 3)));
                assertThat(phase + " must preserve changing and restored contents.",
                           changedSnapshots.get(row), is(new byte[] {(byte) (row % 3 == 1 ? 9 : 1)}));
                assertThat(phase + " must detach changing contents.", changedSnapshots.get(row), not(sameInstance(changing)));
            }
            assertThat(scenario + " must start the next capture independently.",
                       stableSnapshots.get(3), not(sameInstance(stableSnapshots.getFirst())));
            verify(source, times(2).description(scenario)).getConnection();
            verify(prepared, times(2).description(scenario)).close();
            verify(connection, times(2).description(scenario)).close();
        }
    }

    /**
     * JDBC retains binary references across submissions while the application mutates and restores its source.
     */
    @Test
    void binarySnapshotsRemainStableThroughRetainedSubmissions() throws Exception {
        for (int length : new int[] {0, 1, 64, 65536}) {
            for (String variant : List.of("literal", "literal-sized", "prepared", "prepared-sized")) {
                setup();
                String scenario = variant + ", bytes=" + length;
                boolean sized = variant.endsWith("sized");
                boolean named = variant.startsWith("prepared");
                byte[] value = new byte[length];
                int[] versions = {1, 9, 1, 1};
                AtomicInteger callbacks = new AtomicInteger();
                List<byte[]> retained = new ArrayList<>();
                List<JdbcClient.BatchBindings> views = new ArrayList<>();
                long[] counts = sized ? new long[] {1, 1} : new long[] {1, 1, 1, 1};
                when(source.getConnection()).thenAnswer(_ -> {
                    assertThat(scenario + " must capture all rows before acquisition.", callbacks.get(), is(4));
                    for (int row = 0; row < views.size(); row++) {
                        JdbcClient.BatchBindings view = views.get(row);
                        assertThrows(IllegalStateException.class, () -> view.bind(2, value),
                                     scenario + ", view=" + row + " must expire before acquisition.");
                    }
                    return connection;
                });
                doAnswer(invocation -> {
                    retained.add(invocation.getArgument(1));
                    return null;
                }).when(prepared).setBytes(anyInt(), any(byte[].class));
                when(prepared.executeLargeBatch()).thenAnswer(_ -> {
                    for (int bind = 0; bind < retained.size(); bind++) {
                        byte[] expected = new byte[length];
                        Arrays.fill(expected, (byte) 7);
                        if (length > 0) {
                            expected[0] = (byte) versions[bind / 2];
                        }
                        assertThat(scenario + ", retained bind=" + bind, retained.get(bind), is(expected));
                    }
                    return counts;
                });
                JdbcClient.Statement stage = named
                        ? client.prepare("INSERT INTO T VALUES (:id, :bytes, :bytes, :empty)").get()
                        : client.create("INSERT INTO T VALUES (?, ?, ?, ?)");
                JdbcClient.BatchBinder<Integer> binder = (bindings, row) -> {
                    Arrays.fill(value, (byte) 7);
                    if (length > 0) {
                        value[0] = (byte) versions[row];
                    }
                    views.add(bindings);
                    if (named) {
                        bindings.bind("id", row).bind("bytes", value).bindNull("empty", JDBCType.INTEGER);
                    } else {
                        bindings.bind(1, row).bind(2, value).bind(3, value).bindNull(4, JDBCType.INTEGER);
                    }
                    callbacks.incrementAndGet();
                    Arrays.fill(value, (byte) 3);
                    assertThat(scenario + " must finish capture before any JDBC binding.", retained.size(), is(0));
                };
                JdbcClient.BatchResult result = sized
                        ? stage.executeBatch(List.of(0, 1, 2, 3), 2, binder)
                        : stage.executeBatch(List.of(0, 1, 2, 3), binder);
                assertThat(scenario + " must preserve the exact total.", result.totalUpdateCount().orElseThrow(), is(4L));
                assertThat(scenario + " must retain both binary positions for every row.", retained.size(), is(8));
                for (int row = 0; row < versions.length; row++) {
                    assertThat(scenario + ", row=" + row + " must remain isolated from application input.",
                               retained.get(row * 2), not(sameInstance(value)));
                    assertThat(scenario + ", row=" + row + " must share its repeated physical markers.",
                               retained.get(row * 2 + 1), sameInstance(retained.get(row * 2)));
                }
                verify(prepared, times(sized ? 2 : 1).description(scenario)).executeLargeBatch();
                verify(prepared, times(sized ? 1 : 0).description(scenario)).clearBatch();
                verify(prepared, times(1).description(scenario)).close();
                verify(connection, times(1).description(scenario)).close();
                verify(connection, never().description(scenario)).commit();
                verify(connection, never().description(scenario)).rollback();
            }
        }
    }

    /**
     * Array identity alone cannot justify sharing because an earlier bind must retain its original contents.
     */
    @Test
    void binarySnapshotReuseObservesMutationsAndDistinctSources() throws Exception {
        byte[] first = {1};
        byte[] second = {1};
        List<byte[]> captured = new ArrayList<>();
        doAnswer(invocation -> {
            captured.add(invocation.getArgument(1));
            return null;
        }).when(prepared).setBytes(anyInt(), any(byte[].class));
        when(prepared.executeLargeBatch()).thenReturn(new long[] {1});

        client.create("INSERT INTO T VALUES (?, ?, ?, ?, ?)").executeBatch(List.of(1), (bindings, _) -> {
            bindings.bind(1, first).bind(2, second);
            first[0] = 9;
            bindings.bind(3, first).bind(4, second).bind(5, first);
        });

        assertThat(captured.get(0), is(new byte[] {1}));
        assertThat(captured.get(1), is(new byte[] {1}));
        assertThat(captured.get(0), not(sameInstance(captured.get(1))));
        assertThat(captured.get(2), is(new byte[] {9}));
        assertThat(captured.get(2), not(sameInstance(captured.get(0))));
        assertThat(captured.get(3), sameInstance(captured.get(1)));
        assertThat(captured.get(4), sameInstance(captured.get(2)));
    }

    @Test
    void restoredBinaryValuesAndEmptyArraysRetainTypedNullsAcrossSubmissions() throws Exception {
        for (boolean reusable : List.of(false, true)) {
            String scenario = "Verify the " + (reusable ? "reusable" : "fresh") + " statement.";
            setup();
            byte[] value = {0};
            byte[] empty = new byte[0];
            List<byte[]> captured = new ArrayList<>();
            doAnswer(invocation -> {
                captured.add(invocation.getArgument(1));
                return null;
            }).when(prepared).setBytes(anyInt(), any(byte[].class));
            when(prepared.executeLargeBatch()).thenReturn(new long[] {1});
            stage(reusable, "INSERT INTO T VALUES (?, ?, ?, ?, ?, ?)")
                    .executeBatch(List.of(1, 2), 1, (bindings, item) -> {
                        value[0] = item.byteValue();
                        bindings.bind(1, value);
                        value[0] = 9;
                        bindings.bind(2, value);
                        value[0] = item.byteValue();
                        bindings.bind(3, value).bindNull(4, JDBCType.VARBINARY)
                                .bind(5, empty).bind(6, empty);
                    });
            assertThat(scenario, captured.size(), is(10));
            for (int row = 0; row < 2; row++) {
                String rowScenario = scenario + " Verify row " + row + ".";
                int offset = row * 5;
                assertThat(rowScenario, captured.get(offset), is(new byte[] {(byte) (row + 1)}));
                assertThat(rowScenario, captured.get(offset + 1), is(new byte[] {9}));
                assertThat(rowScenario, captured.get(offset + 2), is(new byte[] {(byte) (row + 1)}));
                assertThat(rowScenario, captured.get(offset + 3), is(new byte[0]));
                assertThat(rowScenario, captured.get(offset + 3), not(sameInstance(empty)));
                assertThat(rowScenario, captured.get(offset + 4), sameInstance(captured.get(offset + 3)));
            }
            assertThat(scenario, captured.get(0), not(sameInstance(captured.get(5))));
            verify(prepared, times(2)).setNull(4, Types.VARBINARY);
            verify(prepared, times(2)).executeLargeBatch();
            verify(prepared).clearBatch();
            verify(prepared).close();
            verify(connection).close();
        }
    }

    @Test
    void failedBinaryCaptureExpiresItsViewBeforeAcquisition() throws Exception {
        for (boolean reusable : List.of(false, true)) {
            setup();
            String scenario = reusable ? "The reusable statement" : "The fresh statement";
            JdbcClient.BatchBindings[] escaped = new JdbcClient.BatchBindings[1];
            byte[] value = new byte[65536];
            AtomicInteger callbacks = new AtomicInteger();
            IllegalStateException expected = new IllegalStateException("The application rejected binary capture.");
            JdbcClient.Statement statement = stage(reusable, "INSERT INTO T VALUES (?, ?)");
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> statement.executeBatch(List.of(1, 2, 3),
                    1, (bindings, item) -> {
                        escaped[0] = bindings;
                        bindings.bind(1, value).bind(2, value);
                        callbacks.incrementAndGet();
                        if (item == 3) {
                            throw expected;
                        }
                    }), scenario + " must propagate the binary capture failure.");
            assertThat(scenario + " must capture earlier rows before the failing callback.", callbacks.get(), is(3));
            assertThat(scenario + " must preserve the binary capture exception.", failure, sameInstance(expected));
            assertThrows(IllegalStateException.class, () -> escaped[0].bind(1, new byte[] {2}),
                         scenario + " must expire the failed binary capture view.");
            assertThrows(IllegalStateException.class, () -> statement.executeBatch(List.of(), 1, (_, _) -> { }),
                         scenario + " must consume the terminal after binary capture fails.");
            verifyNoInteractions(source, connection, prepared);
        }
    }

    @Test
    void namedAndIndexedBinaryBindingsShareTheSameItemSnapshot() throws Exception {
        byte[] value = {1, 2};
        List<byte[]> captured = new ArrayList<>();
        doAnswer(invocation -> {
            captured.add(invocation.getArgument(1));
            return null;
        }).when(prepared).setBytes(anyInt(), any(byte[].class));
        when(prepared.executeLargeBatch()).thenReturn(new long[] {1});

        client.prepare("INSERT INTO T VALUES (:payload, :scalar, :payload, :other)").get()
                .executeBatch(List.of(1), (bindings, item) -> {
                    bindings.bind("payload", value).bind(2, item).bind(4, value);
                    value[0] = 9;
                });

        assertThat(captured.size(), is(3));
        assertThat(captured.get(0), is(new byte[] {1, 2}));
        assertThat(captured.get(0), not(sameInstance(value)));
        assertThat(captured.get(1), sameInstance(captured.get(0)));
        assertThat(captured.get(2), sameInstance(captured.get(0)));
    }

    @Test
    void emptyInputConsumesTerminalWithoutAcquisition() {
        JdbcClient.Statement stage = client.create("INSERT INTO T VALUES (?)");
        JdbcClient.BatchResult result = stage.executeBatch(List.of(), (_, _) -> { });
        assertThat(result.entries().size(), is(0));
        assertThat(result.totalUpdateCount(), is(OptionalLong.of(0)));
        assertThrows(IllegalStateException.class, () -> stage.executeBatch(List.of(1), (b, v) -> b.bind(1, v)));
        assertThrows(NullPointerException.class, () -> stage.executeBatch(null, null));
        verifyNoInteractions(source);
    }

    @Test
    void reusableDefinitionsConsumeEmptyBatchWithoutAcquisition() {
        List<Map.Entry<String, JdbcClient.Statement>> definitions = List.of(
                Map.entry("The positional definition", client.prepare("INSERT INTO T VALUES (?)").get()),
                Map.entry("The named definition", client.prepare("INSERT INTO T VALUES (:value)").get()),
                Map.entry("The positional definition with ordered names",
                          client.prepare("INSERT INTO T VALUES (?)", List.of("value")).get()),
                Map.entry("The named definition with ordered names",
                          client.prepare("INSERT INTO T VALUES (:value)", List.of("value")).get()),
                Map.entry("The marker free definition", client.prepare("DELETE FROM T").get()));
        for (Map.Entry<String, JdbcClient.Statement> definition : definitions) {
            String scenario = definition.getKey();
            JdbcClient.Statement stage = definition.getValue();
            JdbcClient.BatchBinder<Integer> binder = (_, _) -> {
                throw new AssertionError(scenario + " must not invoke the binder for an empty batch.");
            };
            assertThrows(NullPointerException.class, () -> stage.executeBatch(null, null),
                         scenario + " must reject a null source and binder.");
            assertThrows(NullPointerException.class, () -> stage.executeBatch(List.of(), null),
                         scenario + " must reject a null binder for an empty batch.");
            assertThat(scenario + " must report an exact zero total for an empty batch.",
                       stage.executeBatch(List.of(), binder).totalUpdateCount(), is(OptionalLong.of(0)));
            assertThrows(IllegalStateException.class, () -> stage.executeBatch(List.of(), binder),
                         scenario + " must consume the batch terminal after an empty batch.");
            assertThrows(IllegalStateException.class, () -> stage.map(String.class),
                         scenario + " must prevent mapping after an empty batch.");
        }
        verifyNoInteractions(source, connection, prepared);
    }

    @Test
    void preparedBatchesUseNamedAndPhysicalPositionsWithFreshStages() throws Exception {
        when(prepared.executeLargeBatch()).thenReturn(new long[] {1});
        List<Supplier<JdbcClient.Statement>> definitions = List.of(
                client.prepare("INSERT INTO T VALUES (?, ?)", List.of("name", "id")),
                client.prepare("INSERT INTO T VALUES (:name, :id)"));
        for (Supplier<JdbcClient.Statement> definition : definitions) {
            definition.get().executeBatch(List.of(7), (b, v) -> b.bind("name", "value").bind(2, v));
            definition.get().executeBatch(List.of(7), (b, v) -> b.bindNull("name", JDBCType.VARCHAR).bind("id", v));
        }
        verify(prepared, times(2)).setString(1, "value");
        verify(prepared, times(2)).setNull(1, JDBCType.VARCHAR.getVendorTypeNumber());
        verify(prepared, times(4)).setInt(2, 7);
        verify(prepared, times(4)).executeLargeBatch();
        verify(connection, times(4)).close();
    }

    @Test
    void namedCaptureValidatesAllDestinationsBeforeMutation() throws Exception {
        when(prepared.executeLargeBatch()).thenReturn(new long[] {1});
        client.prepare("INSERT INTO T VALUES (:value, :value, :other)").get()
                .executeBatch(List.of(1), (b, v) -> {
                    b.bind(2, v);
                    assertThrows(IllegalArgumentException.class, () -> b.bind("value", 9));
                    assertThrows(IllegalArgumentException.class, () -> b.bindNull("value", JDBCType.INTEGER));
                    b.bind(1, 2);
                    assertThrows(IllegalArgumentException.class, () -> b.bind("missing", v));
                    assertThrows(IllegalArgumentException.class, () -> b.bind("other", new Object()));
                    assertThrows(IllegalArgumentException.class, () -> b.bindNull("other", JDBCType.STRUCT));
                    b.bindNull("other", JDBCType.INTEGER);
                    assertThrows(IllegalArgumentException.class, () -> b.bind(3, v));
                    verifyNoInteractions(source);
                });
        verify(prepared).setInt(1, 2);
        verify(prepared).setInt(2, 1);
        verify(prepared).setNull(3, JDBCType.INTEGER.getVendorTypeNumber());
    }

    @Test
    void namedCaptureSnapshotsRepeatedMutableValuesAndTypedNulls() throws Exception {
        byte[] bytes = {1, 2};
        var timestamp = Timestamp.valueOf("2026-11-13 12:00:00.123456789");
        var expected = Timestamp.valueOf("2026-11-13 12:00:00.123456789");
        when(prepared.executeLargeBatch()).thenReturn(new long[] {1});
        client.prepare("INSERT INTO T VALUES (:bytes, :time, :bytes, :time, :empty, :empty)").get()
                .executeBatch(List.of(1), (b, _) -> {
                    b.bind("bytes", bytes).bind("time", timestamp).bindNull("empty", JDBCType.VARCHAR);
                    bytes[0] = 9;
                    timestamp.setNanos(0);
                    verifyNoInteractions(source);
                });
        verify(prepared).setBytes(1, new byte[] {1, 2});
        verify(prepared).setBytes(3, new byte[] {1, 2});
        verify(prepared).setTimestamp(2, expected);
        verify(prepared).setTimestamp(4, expected);
        verify(prepared).setNull(5, JDBCType.VARCHAR.getVendorTypeNumber());
        verify(prepared).setNull(6, JDBCType.VARCHAR.getVendorTypeNumber());
    }

    @Test
    void namedBindingsRequireDefinitionAndRespectLifetimeAndNullPrecedence() {
        AtomicReference<JdbcClient.BatchBindings> retained = new AtomicReference<>();
        IllegalStateException failure = new IllegalStateException("Application capture failed.");
        JdbcClient.Statement stage = client.prepare("INSERT INTO T VALUES (:value)").get();
        assertThat(assertThrows(IllegalStateException.class, () -> stage.executeBatch(List.of(1), (b, _) -> {
            retained.set(b);
            assertThrows(NullPointerException.class, () -> b.bind((String) null, null));
            assertThrows(NullPointerException.class, () -> b.bindNull((String) null, null));
            b.bind("value", 1);
            throw failure;
        })), sameInstance(failure));
        assertThrows(IllegalStateException.class, () -> retained.get().bind("value", 2));
        assertThrows(IllegalStateException.class, () -> retained.get().bindNull("value", JDBCType.INTEGER));
        assertThrows(NullPointerException.class, () -> retained.get().bind("value", null));
        assertThrows(NullPointerException.class, () -> retained.get().bindNull("value", null));
        assertThrows(IllegalStateException.class, stage::execute);
        assertThrows(IllegalStateException.class, () -> client.create("INSERT INTO T VALUES (?)")
                .executeBatch(List.of(1), (b, v) -> b.bind("value", v)));
        assertThrows(IllegalStateException.class, () -> client.create("INSERT INTO T VALUES (?)")
                .executeBatch(List.of(1), (b, _) -> b.bindNull("value", JDBCType.INTEGER)));
        assertThrows(IllegalArgumentException.class, () -> client.prepare("INSERT INTO T VALUES (?)").get()
                .executeBatch(List.of(1), (b, v) -> b.bind("value", v)));
        verifyNoInteractions(source);
    }

    /**
     * Concurrent callbacks overlap before acquisition while each stage retains its own captured values.
     */
    @Test
    void preparedDefinitionSharesOnlyImmutableMetadataAcrossConcurrentCaptures() throws Exception {
        List<String> names = new ArrayList<>(List.of("value"));
        Supplier<JdbcClient.Statement> definition = client.prepare("INSERT INTO T VALUES (?)", names);
        names.clear();
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        ConcurrentLinkedQueue<String> values = new ConcurrentLinkedQueue<>();
        List<Connection> connections = new ArrayList<>();
        List<PreparedStatement> statements = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Connection borrowed = mock(Connection.class);
            PreparedStatement statement = mock(PreparedStatement.class);
            when(borrowed.getAutoCommit()).thenReturn(true);
            when(borrowed.prepareStatement("INSERT INTO T VALUES (?)")).thenReturn(statement);
            when(statement.executeLargeBatch()).thenReturn(new long[] {1});
            doAnswer(call -> {
                values.add(call.getArgument(1));
                return null;
            })
                    .when(statement).setString(eq(1), anyString());
            connections.add(borrowed);
            statements.add(statement);
        }
        when(source.getConnection()).thenReturn(connections.getFirst(), connections.getLast());
        List<Thread> workers = new ArrayList<>();
        try {
            for (String value : List.of("first", "second")) {
                String scenario = "Verify capture of " + value + ".";
                workers.add(Thread.ofVirtual().start(() -> {
                    try {
                        assertThat(scenario, definition.get().executeBatch(List.of(value), (bindings, item) -> {
                            bindings.bind("value", item);
                            entered.countDown();
                            try {
                                assertThat(scenario + " The test must release both callbacks.",
                                           release.await(5, TimeUnit.SECONDS), is(true));
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(interrupted);
                            }
                        }).totalUpdateCount(), is(OptionalLong.of(1)));
                    } catch (Throwable observed) {
                        failure.compareAndSet(null, observed);
                    }
                }));
            }
            assertThat("Both callbacks must enter capture.", entered.await(5, TimeUnit.SECONDS), is(true));
            verifyNoInteractions(source);
            release.countDown();
            for (Thread worker : workers) {
                assertThat("Worker " + worker.threadId() + " must finish its batch.",
                           worker.join(Duration.ofSeconds(5)), is(true));
            }
            if (failure.get() != null) {
                throw new AssertionError("Concurrent batch execution failed.", failure.get());
            }
            assertThat(values.stream().sorted().toList(), is(List.of("first", "second")));
            for (PreparedStatement statement : statements) {
                verify(statement).addBatch();
                verify(statement).executeLargeBatch();
                verify(statement).close();
            }
            for (Connection borrowed : connections) {
                verify(borrowed).close();
            }
        } finally {
            release.countDown();
            for (Thread worker : workers) {
                worker.interrupt();
                assertThat("Each worker must terminate.", worker.join(Duration.ofSeconds(5)), is(true));
            }
        }
    }

    @Test
    void preparedMarkerFreeBatchRetainsImperativeSemantics() throws Exception {
        when(prepared.executeLargeBatch()).thenReturn(new long[] {1, 1});
        JdbcClient.BatchResult result = client.prepare("DELETE FROM T").get().executeBatch(List.of(1, 2), (_, _) -> { });
        assertThat(result.totalUpdateCount(), is(OptionalLong.of(2)));
        verify(prepared, times(2)).addBatch();
        verify(prepared).executeLargeBatch();
        verify(prepared).close();
    }

    @Test
    void captureFailurePreservesIdentityAndExpiresView() {
        AtomicReference<JdbcClient.BatchBindings> retained = new AtomicReference<>();
        IllegalStateException application = new IllegalStateException("application");
        JdbcClient.Statement stage = client.create("INSERT INTO T VALUES (?)");
        assertThat(assertThrows(IllegalStateException.class, () -> stage.executeBatch(List.of(1), (b, _) -> {
            retained.set(b);
            throw application;
        })), sameInstance(application));
        assertThrows(IllegalStateException.class, () -> retained.get().bind(1, 1));
        assertThrows(NullPointerException.class, () -> retained.get().bind(0, null));
        assertThrows(IllegalStateException.class, stage::execute);
        verifyNoInteractions(source);
    }

    @Test
    void rejectsIncompleteDuplicateAndPreboundBindings() {
        assertThrows(IllegalStateException.class, () -> client.create("INSERT INTO T VALUES (?)")
                .executeBatch(List.of(1), (_, _) -> { }));
        assertThrows(IllegalArgumentException.class, () -> client.create("INSERT INTO T VALUES (?)")
                .executeBatch(List.of(1), (b, v) -> {
                    b.bind(1, v);
                    b.bind(1, v);
                }));
        assertThrows(IllegalArgumentException.class, () -> client.create("INSERT INTO T VALUES (?)").bind(1, 2)
                .executeBatch(List.of(1), (b, v) -> b.bind(1, v)));
        assertThrows(NullPointerException.class, () -> client.create("INSERT INTO T VALUES (?)")
                .executeBatch(Arrays.asList((Integer) null), (b, v) -> b.bind(1, v)));
        verifyNoInteractions(source);
    }

    @Test
    void missingCoverageConsumesTerminalAndExpiresBindingsBeforeAcquisition() {
        JdbcClient.Statement stage = client.create("INSERT INTO T VALUES (?, ?)");
        AtomicReference<JdbcClient.BatchBindings> retained = new AtomicReference<>();
        assertThrows(IllegalStateException.class, () -> stage.executeBatch(List.of(1), (bindings, value) -> {
            retained.set(bindings);
            bindings.bind(1, value);
        }));
        assertThrows(IllegalStateException.class, () -> retained.get().bind(2, 2));
        assertThrows(IllegalStateException.class, stage::execute);
        verifyNoInteractions(source, connection, prepared);
    }

    @Test
    void preboundRejectionPrecedesTraversalAndPreservesTerminal() {
        JdbcClient.Statement stage = client.create("INSERT INTO T VALUES (?, ?)").bind(1, 1);
        Iterable<Integer> items = () -> {
            throw new AssertionError("Prebound rejection must precede input traversal.");
        };
        JdbcClient.BatchBinder<Integer> binder = (_, _) -> {
            throw new AssertionError("Prebound rejection must precede the binding callback.");
        };
        assertThat(assertThrows(NullPointerException.class, () -> stage.executeBatch(null, binder)).getMessage(),
                   is("The batch source must not be null."));
        assertThat(assertThrows(NullPointerException.class, () -> stage.executeBatch(items, null)).getMessage(),
                   is("The batch binder must not be null."));
        assertThrows(IllegalArgumentException.class, () -> stage.executeBatch(items, binder));
        assertThrows(IllegalArgumentException.class, () -> stage.executeBatch(List.of(), binder));
        verifyNoInteractions(source, connection, prepared);
        stage.bind(2, 2);
    }

    @Test
    void iteratorFailureConsumesTerminalBeforeAcquisition() {
        IllegalStateException failure = new IllegalStateException("source");
        Iterable<Integer> items = () -> {
            throw failure;
        };
        JdbcClient.Statement stage = client.create("INSERT INTO T VALUES (?)");
        assertThat(assertThrows(IllegalStateException.class,
                () -> stage.executeBatch(items, (b, v) -> b.bind(1, v))), sameInstance(failure));
        assertThrows(IllegalStateException.class, stage::execute);
        verifyNoInteractions(source);
    }

    /**
     * Mutable input is copied during capture before acquisition and cannot change stored batch bindings.
     */
    @Test
    void capturesBinaryValuesBeforeAcquisitionAndUsesOneExecution() throws Exception {
        byte[] bytes = {1, 2};
        when(source.getConnection()).thenAnswer(_ -> {
            assertThat(bytes[0], is((byte) 9));
            return connection;
        });
        doAnswer(call -> {
            assertThat((byte[]) call.getArgument(1), is(new byte[] {1, 2}));
            return null;
        }).when(prepared).setBytes(eq(1), any(byte[].class));
        when(prepared.executeLargeBatch()).thenReturn(new long[] {0, Statement.SUCCESS_NO_INFO});
        JdbcClient.BatchResult result = client.create("INSERT INTO T VALUES (?)").executeBatch(List.of(1, 2), (b, _) -> {
            bytes[0] = 1;
            b.bind(1, bytes);
            bytes[0] = 9;
            verifyNoInteractions(source);
        });
        assertThat(result.entries().getFirst().updateCount(), is(OptionalLong.of(0)));
        assertThat(result.entries().get(1).status(), is(JdbcClient.BatchResult.Status.SUCCESS_NO_INFO));
        assertThat(result.totalUpdateCount(), is(OptionalLong.empty()));
        assertThrows(UnsupportedOperationException.class, () -> result.entries().clear());
        verify(prepared, times(2)).addBatch();
        verify(prepared).executeLargeBatch();
        verify(prepared, never()).executeBatch();
        verify(prepared).close();
        verify(connection).close();
        verify(connection, never()).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void bindsTypedNullAndRejectsUnsupportedTypeBeforeAcquisition() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> client.create("INSERT INTO T VALUES (?)")
                .executeBatch(List.of(1), (b, _) -> b.bindNull(1, JDBCType.STRUCT)));
        verifyNoInteractions(source);
        when(prepared.executeLargeBatch()).thenReturn(new long[] {1});
        client.create("INSERT INTO T VALUES (?)").executeBatch(List.of(1), (b, _) -> b.bindNull(1, JDBCType.VARCHAR));
        verify(prepared).setNull(1, JDBCType.VARCHAR.getVendorTypeNumber());
    }

    /**
     * Partial execution evidence survives cleanup while all surfaced infrastructure diagnostics remain sanitized.
     */
    @Test
    void retainsPartialEvidenceAndSanitizesDriverAndCleanupFailures() throws Exception {
        for (boolean reusable : new boolean[] {false, true}) {
            String scenario = "Verify the " + (reusable ? "reusable" : "fresh") + " statement.";
            setup();
            when(prepared.executeLargeBatch()).thenThrow(new BatchUpdateException("SECRET", "23000", 42,
                    new long[] {1, Statement.EXECUTE_FAILED}, null));
            doThrow(new SQLException("CLEANUP_SECRET")).when(prepared).close();
            JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                    () -> stage(reusable, "INSERT INTO T VALUES (?)")
                            .executeBatch(List.of(1, 2, 3), (b, v) -> b.bind(1, v)), scenario);
            assertThat(scenario, failure.result().entries().stream().map(JdbcClient.BatchResult.Entry::status).toList(),
                    is(List.of(JdbcClient.BatchResult.Status.EXACT_COUNT, JdbcClient.BatchResult.Status.EXECUTE_FAILED,
                               JdbcClient.BatchResult.Status.NOT_REPORTED)));
            assertSanitized(scenario, failure);
            assertThat(scenario, failure.getCause().toString(), containsString("23000"));
            verify(prepared).executeLargeBatch();
            verify(connection).close();
        }
    }

    @Test
    void failedCountReadsPreserveDiagnosticsAndPrecedence() throws Exception {
        for (boolean fatalRead : List.of(false, true)) {
            for (boolean reusable : List.of(false, true)) {
                for (boolean sized : List.of(false, true)) {
                    for (String cleanup : List.of("none", "sql-statement", "sql-lease", "fatal-statement", "fatal-lease")) {
                        String scenario = "Count access failure with fatalRead=" + fatalRead + ", reusable=" + reusable
                                + ", sized=" + sized + " and cleanup=" + cleanup + ".";
                        setup();
                        AssertionError accessorFatal = new AssertionError("The controlled count access failure is fatal.");
                        BatchUpdateException driverFailure = spy(new BatchUpdateException("EXECUTION_SECRET", "23000", 42,
                                new long[] {1}, null));
                        doThrow(fatalRead ? accessorFatal : new IllegalStateException("ACCESSOR_SECRET"))
                                .when(driverFailure).getLargeUpdateCounts();
                        if (sized) {
                            when(prepared.executeLargeBatch()).thenReturn(new long[] {2_147_483_648L}).thenThrow(driverFailure);
                        } else {
                            when(prepared.executeLargeBatch()).thenThrow(driverFailure);
                        }
                        AssertionError cleanupFatal = new AssertionError("The controlled cleanup failure is fatal.");
                        if (cleanup.equals("sql-statement")) {
                            doThrow(new SQLException("CLEANUP_SECRET", "08006", 71)).when(prepared).close();
                        } else if (cleanup.equals("sql-lease")) {
                            doThrow(new SQLException("CLEANUP_SECRET", "08006", 71)).doNothing().when(connection).close();
                        } else if (cleanup.equals("fatal-statement")) {
                            doThrow(cleanupFatal).when(prepared).close();
                        } else if (cleanup.equals("fatal-lease")) {
                            doThrow(cleanupFatal).doNothing().when(connection).close();
                        }
                        Supplier<JdbcClient.BatchResult> execute = () -> {
                            JdbcClient.Statement statement = stage(reusable, "INSERT INTO T VALUES (?)");
                            return sized
                                    ? statement.executeBatch(List.of(1, 2, 3, 4), 1, (bindings, value) -> bindings.bind(1, value))
                                    : statement.executeBatch(List.of(1, 2, 3, 4), (bindings, value) -> bindings.bind(1, value));
                        };
                        Throwable failure;
                        if (fatalRead || cleanup.startsWith("fatal")) {
                            failure = assertThrows(AssertionError.class, execute::get, scenario);
                            assertThat(scenario + " The first fatal error must remain primary.", failure,
                                       sameInstance(fatalRead ? accessorFatal : cleanupFatal));
                        } else {
                            JdbcBatchException batchFailure = assertThrows(JdbcBatchException.class, execute::get, scenario);
                            failure = batchFailure;
                            assertThat(scenario + " Every item must retain its outcome.",
                                       batchFailure.result().entries().stream()
                                               .map(JdbcClient.BatchResult.Entry::status).toList(),
                                       is(sized
                                               ? List.of(JdbcClient.BatchResult.Status.EXACT_COUNT,
                                                         JdbcClient.BatchResult.Status.NOT_REPORTED,
                                                         JdbcClient.BatchResult.Status.NOT_REPORTED,
                                                         JdbcClient.BatchResult.Status.NOT_REPORTED)
                                               : Collections.nCopies(4, JdbcClient.BatchResult.Status.NOT_REPORTED)));
                            if (sized) {
                                assertThat(scenario + " The completed submission must retain its large count.",
                                           batchFailure.result().entries().getFirst().updateCount(),
                                           is(OptionalLong.of(2_147_483_648L)));
                            }
                            assertThat(scenario + " Unavailable counts must prevent an exact total.",
                                       batchFailure.result().totalUpdateCount(), is(OptionalLong.empty()));
                        }
                        SQLException diagnostic = assertSqlDiagnostic(scenario, failure, "23000", 42);
                        assertThat(scenario + " The execution diagnostic must retain its precedence.",
                                   failure instanceof JdbcBatchException batchFailure
                                           ? batchFailure.getCause().getCause() : failure.getSuppressed()[0],
                                   sameInstance(diagnostic));
                        if (cleanup.startsWith("sql")) {
                            assertSqlDiagnostic(scenario + " The cleanup diagnostic must survive.", failure, "08006", 71);
                        }
                        if (fatalRead) {
                            assertThat(scenario + " Fatal count access must retain execution and cleanup evidence.",
                                       failure.getSuppressed().length, is(cleanup.equals("none") ? 1 : 2));
                        }
                        if (!fatalRead) {
                            List<String> related = Arrays.stream(diagnostic.getSuppressed()).map(Throwable::getMessage).toList();
                            assertThat(scenario + " The accessor failure type must remain available.", related,
                                       hasItem(containsString(IllegalStateException.class.getName())));
                            assertThat(scenario + " The secondary diagnostic must identify count extraction.", related,
                                       hasItem(containsString("reading JDBC batch update counts")));
                        }
                        assertSanitized(scenario, failure);
                        verify(driverFailure, times(1).description(scenario)).getLargeUpdateCounts();
                        verify(driverFailure, never().description(scenario)).getUpdateCounts();
                        verify(source, times(1).description(scenario)).getConnection();
                        verify(prepared, times(sized ? 2 : 1).description(scenario)).executeLargeBatch();
                        verify(prepared, never().description(scenario)).executeBatch();
                        verify(prepared, times(sized ? 2 : 4).description(scenario)).addBatch();
                        verify(prepared, times(sized ? 1 : 0).description(scenario)).clearBatch();
                        try {
                            var order = inOrder(prepared, connection);
                            order.verify(prepared).close();
                            order.verify(connection).close();
                            if (cleanup.endsWith("lease")) {
                                order.verify(connection).abort(any());
                                order.verify(connection).close();
                            } else {
                                verify(connection, never()).abort(any());
                            }
                        } catch (AssertionError verificationFailure) {
                            throw new AssertionError(scenario, verificationFailure);
                        }
                        verify(connection, never().description(scenario)).commit();
                        verify(connection, never().description(scenario)).rollback();
                    }
                }
            }
        }
    }

    @Test
    void malformedNormalResultsRetainOnlyAttributableEvidence() throws Exception {
        for (boolean reusable : new boolean[] {false, true}) {
            setup();
            for (long[] counts : new long[][] {null, {}, {1}, {1, 2, 3}, {1, -9}, {1, Long.MIN_VALUE},
                                                    {1, -4_294_967_298L}, {1, Statement.EXECUTE_FAILED}}) {
                String scenario = "Verify the " + (reusable ? "reusable" : "fresh")
                        + " statement with driver counts " + Arrays.toString(counts) + ".";
                when(prepared.executeLargeBatch()).thenReturn(counts);
                JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                        () -> stage(reusable, "INSERT INTO T VALUES (?)").executeBatch(List.of(1, 2), (b, v) -> b.bind(1, v)),
                        scenario);
                assertThat(scenario, failure.result().entries().size(), is(2));
                if (counts != null && counts.length > 0) {
                    assertThat(scenario, failure.result().entries().getFirst().updateCount(), is(OptionalLong.of(1)));
                }
                if (counts != null && counts.length > 1 && counts[1] < Statement.EXECUTE_FAILED) {
                    assertThat(scenario, failure.result().entries().get(1).status(),
                               is(JdbcClient.BatchResult.Status.NOT_REPORTED));
                }
            }
            verify(prepared, times(8)).executeLargeBatch();
        }
    }

    /**
     * Cleanup overwrites the driver count buffer and fails without changing the captured outcomes.
     */
    @Test
    void successfulEvidenceSurvivesCleanupFailure() throws Exception {
        for (boolean reusable : new boolean[] {false, true}) {
            String scenario = reusable ? "The batch uses a prepared definition." : "The batch uses literal SQL.";
            setup();
            long[] counts = {1, 2};
            when(prepared.executeLargeBatch()).thenReturn(counts);
            doAnswer(_ -> {
                Arrays.fill(counts, Statement.EXECUTE_FAILED);
                throw new SQLException("The cleanup failed with CLEANUP_SECRET details.");
            }).when(prepared).close();
            JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                    () -> stage(reusable, "INSERT INTO T VALUES (?)").executeBatch(List.of(1, 2), (b, v) -> b.bind(1, v)),
                    scenario);
            assertThat(scenario, failure.result().totalUpdateCount(), is(OptionalLong.of(3)));
            assertThat(scenario, failure.result().entries().stream().map(JdbcClient.BatchResult.Entry::updateCount).toList(),
                       is(List.of(OptionalLong.of(1), OptionalLong.of(2))));
            assertThrows(UnsupportedOperationException.class, () -> failure.result().entries().clear(), scenario);
            assertSanitized(scenario, failure);
            verify(connection).close();
            verify(connection, never()).commit();
            verify(connection, never()).rollback();
        }
    }

    @Test
    void setupFailureReportsEveryCapturedItemWithoutRetry() throws Exception {
        for (boolean reusable : new boolean[] {false, true}) {
            String scenario = "Verify the " + (reusable ? "reusable" : "fresh") + " statement.";
            setup();
            when(source.getConnection()).thenThrow(new SQLException("SECRET"));
            JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                    () -> stage(reusable, "INSERT INTO T VALUES (?)").executeBatch(List.of(1, 2), (b, v) -> b.bind(1, v)),
                    scenario);
            assertThat(scenario, failure.result().entries().stream().map(JdbcClient.BatchResult.Entry::status).toList(),
                    is(List.of(JdbcClient.BatchResult.Status.NOT_REPORTED, JdbcClient.BatchResult.Status.NOT_REPORTED)));
            verify(source).getConnection();
        }
    }
    /**
     * The transaction owner controls commit and connection release after a caught batch failure.
     */
    @Test
    void caughtDirectFailureLeavesTransactionCompletionWithItsOwner() throws Exception {
        for (boolean countReadFails : List.of(false, true)) {
            String scenario = "Caught batch failure with countReadFails=" + countReadFails + ".";
            setup();
            AtomicBoolean autoCommit = new AtomicBoolean(true);
            when(connection.getAutoCommit()).thenAnswer(_ -> autoCommit.get());
            doAnswer(call -> {
                autoCommit.set(call.getArgument(0));
                return null;
            }).when(connection).setAutoCommit(anyBoolean());
            JdbcTransactionConnectionManager manager = new JdbcTransactionConnectionManager();
            JdbcTxSupport tx = new JdbcTxSupport(manager, List.of(manager));
            JdbcRunner runner = new JdbcRunner(source, manager::acquire);
            BatchUpdateException driverFailure = spy(new BatchUpdateException("EXECUTION_SECRET", "23000", 42,
                    new long[] {1}, null));
            if (countReadFails) {
                doThrow(new IllegalStateException("ACCESSOR_SECRET")).when(driverFailure).getLargeUpdateCounts();
            }
            when(prepared.executeLargeBatch()).thenReturn(new long[] {1}).thenThrow(driverFailure).thenReturn(new long[] {1});
            tx.transaction(Tx.Type.REQUIRED, () -> {
                assertThat(scenario + " Work before the failure must execute.",
                           new JdbcStatement(runner, "INSERT INTO T VALUES (?)", 1)
                                   .executeBatch(List.of(0), (b, v) -> b.bind(1, v)).totalUpdateCount(),
                           is(OptionalLong.of(1)));
                JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                        () -> new JdbcStatement(runner, "INSERT INTO T VALUES (?)", 1)
                                .executeBatch(List.of(1, 2), (b, v) -> b.bind(1, v)), scenario);
                assertThat(scenario + " The failure must retain both outcomes.",
                           failure.result().entries().stream().map(JdbcClient.BatchResult.Entry::status).toList(),
                           is(List.of(countReadFails ? JdbcClient.BatchResult.Status.NOT_REPORTED
                                                   : JdbcClient.BatchResult.Status.EXACT_COUNT,
                                      JdbcClient.BatchResult.Status.NOT_REPORTED)));
                assertSqlDiagnostic(scenario, failure, "23000", 42);
                assertSanitized(scenario, failure);
                assertThat(scenario + " Work after the caught failure must execute.",
                           new JdbcStatement(runner, "INSERT INTO T VALUES (?)", 1)
                                   .executeBatch(List.of(3), (b, v) -> b.bind(1, v)).totalUpdateCount(),
                           is(OptionalLong.of(1)));
                verify(connection, never().description(scenario)).close();
                verify(connection, never().description(scenario)).commit();
                return null;
            });
            verify(driverFailure, times(1).description(scenario)).getLargeUpdateCounts();
            verify(prepared, times(3).description(scenario)).close();
            verify(connection, times(1).description(scenario)).commit();
            verify(connection, never().description(scenario)).rollback();
            verify(connection, times(1).description(scenario)).close();
        }
    }

    /**
     * A failure escaping a joined transaction marks the outer transaction for rollback.
     * Transaction wrapping retains the batch outcomes.
     */
    @Test
    void escapingJoinedFailureRollsBackAndRetainsBatchEvidence() throws Exception {
        AtomicBoolean autoCommit = new AtomicBoolean(true);
        when(connection.getAutoCommit()).thenAnswer(_ -> autoCommit.get());
        doAnswer(call -> {
            autoCommit.set(call.getArgument(0));
            return null;
        })
                .when(connection).setAutoCommit(anyBoolean());
        JdbcTransactionConnectionManager manager = new JdbcTransactionConnectionManager();
        JdbcTxSupport tx = new JdbcTxSupport(manager, List.of(manager));
        JdbcRunner runner = new JdbcRunner(source, manager::acquire);
        when(prepared.executeLargeBatch()).thenThrow(new BatchUpdateException("SECRET", null, 0, new long[] {1}, null));
        assertThrows(TxException.class, () -> tx.transaction(Tx.Type.REQUIRED, () -> {
            TxException failure = assertThrows(TxException.class, () -> tx.transaction(Tx.Type.REQUIRED,
                    () -> new JdbcStatement(runner, "INSERT INTO T VALUES (?)", 1)
                            .executeBatch(List.of(1, 2), (b, v) -> b.bind(1, v))));
            Throwable cause = failure;
            while (!(cause instanceof JdbcBatchException) && cause.getCause() != null) {
                cause = cause.getCause();
            }
            assertThat(((JdbcBatchException) cause).result().entries().size(), is(2));
            return null;
        }));
        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(connection).close();
    }

    @Test
    void capturesApplicationPartitionWithoutHiddenChunking() throws Exception {
        int size = 2048;
        long[] counts = new long[size];
        Arrays.fill(counts, 1);
        when(prepared.executeLargeBatch()).thenReturn(counts);
        JdbcClient.BatchResult result = client.create("INSERT INTO T VALUES (?)")
                .executeBatch(IntStream.range(0, size).boxed().toList(), (b, v) -> b.bind(1, v));
        assertThat(result.entries().size(), is(size));
        assertThat(result.totalUpdateCount(), is(OptionalLong.of(size)));
        verify(prepared, times(size)).addBatch();
        verify(prepared).executeLargeBatch();
    }

    /**
     * The callback view rejects another thread without changing the binding state on the invocation thread.
     */
    @Test
    void bindingsRejectAnotherThreadBeforeMutation() throws Exception {
        for (boolean reusable : new boolean[] {false, true}) {
            String scenario = "Verify the " + (reusable ? "reusable" : "fresh") + " statement.";
            setup();
            when(prepared.executeLargeBatch()).thenReturn(new long[] {1});
            AtomicReference<Throwable> observed = new AtomicReference<>();
            JdbcClient.Statement stage = reusable ? client.prepare("INSERT INTO T VALUES (:value)").get()
                    : client.create("INSERT INTO T VALUES (?)");
            stage.executeBatch(List.of(1), (b, v) -> {
                Thread worker = Thread.ofVirtual().start(() -> {
                    try {
                        assertThrows(IllegalStateException.class, () -> b.bind(1, v), scenario);
                        assertThrows(IllegalStateException.class, () -> b.bind("value", v), scenario);
                        assertThrows(IllegalStateException.class, () -> b.bindNull("value", JDBCType.INTEGER), scenario);
                        assertThrows(NullPointerException.class, () -> b.bind("value", null), scenario);
                        assertThrows(NullPointerException.class, () -> b.bindNull("value", null), scenario);
                    } catch (Throwable failure) {
                        observed.set(failure);
                    }
                });
                try {
                    assertThat(scenario, worker.join(Duration.ofSeconds(5)), is(true));
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                } finally {
                    worker.interrupt();
                }
                if (observed.get() != null) {
                    throw new AssertionError("The binding checks on another thread failed.", observed.get());
                }
                assertThrows(NullPointerException.class, () -> b.bindNull(0, null), scenario);
                b.bind(1, v);
            });
            verify(prepared).setInt(1, 1);
        }
    }

    @Test
    void setterAndAddFailuresExposeNoExecutionEvidence() throws Exception {
        for (boolean reusable : new boolean[] {false, true}) {
            String scenario = "Verify the " + (reusable ? "reusable" : "fresh") + " statement.";
            setup();
            doThrow(new SQLException("SETTER_SECRET")).when(prepared).setInt(1, 1);
            JdbcBatchException setter = assertThrows(JdbcBatchException.class,
                    () -> stage(reusable, "INSERT INTO T VALUES (?)").executeBatch(List.of(1), (b, v) -> b.bind(1, v)), scenario);
            assertThat(scenario, setter.result().entries().getFirst().status(), is(JdbcClient.BatchResult.Status.NOT_REPORTED));
            verify(prepared, never()).executeLargeBatch();
            assertSanitized(scenario, setter);
            setup();
            doThrow(new SQLException("ADD_SECRET")).when(prepared).addBatch();
            JdbcBatchException add = assertThrows(JdbcBatchException.class,
                    () -> stage(reusable, "INSERT INTO T VALUES (?)").executeBatch(List.of(1), (b, v) -> b.bind(1, v)), scenario);
            assertThat(scenario, add.result().entries().getFirst().status(), is(JdbcClient.BatchResult.Status.NOT_REPORTED));
            verify(prepared, never()).executeLargeBatch();
            assertSanitized(scenario, add);
        }
    }

    /**
     * A fatal cleanup error remains primary while later cleanup still releases the connection lease.
     */
    @Test
    void fatalCleanupTakesPrecedenceAndStillReleasesTheLease() throws Exception {
        for (boolean reusable : new boolean[] {false, true}) {
            String scenario = "Verify the " + (reusable ? "reusable" : "fresh") + " statement.";
            setup();
            AssertionError fatal = new AssertionError("Fatal cleanup failure.");
            when(prepared.executeLargeBatch()).thenThrow(new BatchUpdateException("SECRET", null, 0, new long[] {1}, null));
            doThrow(fatal).when(prepared).close();
            assertThat(scenario, assertThrows(AssertionError.class, () -> stage(reusable, "INSERT INTO T VALUES (?)")
                    .executeBatch(List.of(1, 2), (b, v) -> b.bind(1, v)), scenario), sameInstance(fatal));
            assertThat(scenario, fatal.getSuppressed().length, is(1));
            assertSanitized(scenario, fatal.getSuppressed()[0]);
            verify(connection).close();
        }
    }

    @Test
    void widensIntegerCountsBeforeComputingTheTotal() throws Exception {
        for (boolean reusable : new boolean[] {false, true}) {
            String scenario = "Verify the " + (reusable ? "reusable" : "fresh") + " statement.";
            setup();
            when(prepared.executeLargeBatch()).thenReturn(new long[] {Integer.MAX_VALUE, Integer.MAX_VALUE});
            JdbcClient.BatchResult result = stage(reusable, "INSERT INTO T VALUES (?)")
                    .executeBatch(List.of(1, 2), (b, v) -> b.bind(1, v));
            assertThat(scenario, result.totalUpdateCount(), is(OptionalLong.of(2L * Integer.MAX_VALUE)));
        }
    }

    @Test
    void ordinaryExecutionFailureReportsNoCountsAndDoesNotRetry() throws Exception {
        for (boolean reusable : new boolean[] {false, true}) {
            String scenario = "Verify the " + (reusable ? "reusable" : "fresh") + " statement.";
            setup();
            when(prepared.executeLargeBatch()).thenThrow(new SQLException("EXECUTE_SECRET"));
            JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                    () -> stage(reusable, "INSERT INTO T VALUES (?)").executeBatch(List.of(1, 2), (b, v) -> b.bind(1, v)),
                    scenario);
            assertThat(scenario, failure.result().entries().stream().map(JdbcClient.BatchResult.Entry::status).toList(),
                    is(List.of(JdbcClient.BatchResult.Status.NOT_REPORTED, JdbcClient.BatchResult.Status.NOT_REPORTED)));
            assertSanitized(scenario, failure);
            verify(prepared).executeLargeBatch();
            verify(connection).close();
        }
    }

    @Test
    void sizedBoundariesReuseOneStatementAndClearOnlyBetweenSubmissions() throws Exception {
        for (boolean reusable : List.of(false, true)) {
            for (int batchSize : new int[] {1, 3, Integer.MAX_VALUE}) {
                for (int count : new int[] {0, 1, 2, 3, 4, 6, 7}) {
                    String scenario = "Verify the " + (reusable ? "reusable" : "fresh") + " statement with "
                            + count + " items and a submission size of " + batchSize + ".";
                    setup();
                    AtomicInteger queued = new AtomicInteger();
                    doAnswer(_ -> {
                        queued.incrementAndGet();
                        return null;
                    }).when(prepared).addBatch();
                    when(prepared.executeLargeBatch()).thenAnswer(_ -> {
                        long[] counts = new long[queued.getAndSet(0)];
                        Arrays.fill(counts, 1);
                        return counts;
                    });
                    JdbcClient.Statement stage = stage(reusable, "INSERT INTO T VALUES (?)");
                    AtomicInteger captured = new AtomicInteger();
                    JdbcClient.BatchResult result = stage.executeBatch(IntStream.range(0, count).boxed().toList(), batchSize,
                            (bindings, value) -> {
                                assertThat(scenario, captured.getAndIncrement(), is(value));
                                bindings.bind(1, value);
                                verifyNoInteractions(source);
                            });
                    assertThat(scenario, result.entries().size(), is(count));
                    assertThat(scenario, result.totalUpdateCount(), is(OptionalLong.of(count)));
                    assertThat(scenario, result.entries().stream().map(JdbcClient.BatchResult.Entry::itemIndex).toList(),
                               is(IntStream.range(0, count).boxed().toList()));
                    int submissions = count == 0 ? 0 : 1 + (count - 1) / batchSize;
                    verify(source, times(count == 0 ? 0 : 1)).getConnection();
                    verify(connection, times(count == 0 ? 0 : 1)).prepareStatement(anyString());
                    verify(prepared, times(count)).addBatch();
                    verify(prepared, times(submissions)).executeLargeBatch();
                    verify(prepared, times(Math.max(0, submissions - 1))).clearBatch();
                    verify(prepared, never()).clearParameters();
                    verify(prepared, never()).executeBatch();
                    assertThrows(IllegalStateException.class, () -> stage.executeBatch(List.of(), 1, (_, _) -> { }), scenario);
                }
            }
        }
    }

    @Test
    void sizedValidationPreservesNullPrecedenceAndAnUnconsumedStage() throws Exception {
        Iterable<Integer> forbidden = () -> {
            throw new AssertionError("Validation must precede traversal.");
        };
        JdbcClient.BatchBinder<Integer> binder = (b, v) -> b.bind(1, v);
        for (boolean reusable : List.of(false, true)) {
            String scenario = "Verify the " + (reusable ? "reusable" : "fresh") + " statement.";
            JdbcClient.Statement stage = stage(reusable, "INSERT INTO T VALUES (?)");
            for (int size : new int[] {0, -1, Integer.MIN_VALUE}) {
                String sizeScenario = scenario + " Verify rejection of submission size " + size + ".";
                assertThrows(NullPointerException.class, () -> stage.executeBatch(null, size, null),
                             sizeScenario + " Reject a null source and binder first.");
                assertThrows(NullPointerException.class, () -> stage.executeBatch(null, size, binder),
                             sizeScenario + " Reject a null source first.");
                assertThrows(NullPointerException.class, () -> stage.executeBatch(forbidden, size, null),
                             sizeScenario + " Reject a null binder first.");
                assertThat(sizeScenario, assertThrows(IllegalArgumentException.class,
                        () -> stage.executeBatch(forbidden, size, binder), sizeScenario).getMessage(),
                        is("The batch size must be greater than zero."));
            }
            stage.bind(1, 1);
            assertThrows(IllegalArgumentException.class, () -> stage.executeBatch(forbidden, 1, binder), scenario);
            when(prepared.getLargeUpdateCount()).thenReturn(1L, -1L);
            assertThat(scenario, stage.execute(), is(1L));
            assertThrows(NullPointerException.class, () -> stage.executeBatch(null, 0, binder), scenario);
            assertThrows(IllegalArgumentException.class, () -> stage.executeBatch(forbidden, 0, binder), scenario);
            assertThrows(IllegalStateException.class, () -> stage.executeBatch(forbidden, 1, binder), scenario);
        }
    }

    @Test
    void sizedCaptureFailuresBeyondBoundariesPerformNoJdbcWork() {
        for (boolean reusable : List.of(false, true)) {
            String scenario = "Verify the " + (reusable ? "reusable" : "fresh") + " statement.";
            IllegalStateException application = new IllegalStateException("The application rejected a later item.");
            AtomicReference<JdbcClient.BatchBindings> retained = new AtomicReference<>();
            JdbcClient.Statement stage = stage(reusable, "INSERT INTO T VALUES (?)");
            assertThat(scenario, assertThrows(IllegalStateException.class, () -> stage.executeBatch(List.of(1, 2, 3, 4, 5), 2,
                    (bindings, value) -> {
                        retained.set(bindings);
                        bindings.bind(1, value);
                        if (value == 5) {
                            throw application;
                        }
                    }), scenario), sameInstance(application));
            assertThrows(IllegalStateException.class, () -> retained.get().bind(1, 1), scenario);
            assertThrows(IllegalStateException.class, () -> stage.executeBatch(List.of(), 2, (_, _) -> { }), scenario);
            assertThrows(IllegalStateException.class, () -> stage(reusable, "INSERT INTO T VALUES (?)")
                    .executeBatch(List.of(1, 2, 3, 4, 5), 2, (b, v) -> {
                        if (v < 5) {
                            b.bind(1, v);
                        }
                    }), scenario);
        }
        verifyNoInteractions(source);
    }

    @Test
    void sizedFailureKeepsGlobalPrefixAndDoesNotSubmitTheSuffix() throws Exception {
        for (boolean reusable : List.of(false, true)) {
            String scenario = "Verify the " + (reusable ? "reusable" : "fresh") + " statement.";
            setup();
            when(prepared.executeLargeBatch()).thenReturn(new long[] {1, 1, 1})
                    .thenThrow(new BatchUpdateException("SECRET", "23000", 42, new long[] {1, Statement.EXECUTE_FAILED}, null));
            JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                    () -> stage(reusable, "INSERT INTO T VALUES (?)").executeBatch(IntStream.range(0, 8).boxed().toList(),
                            3, (b, v) -> b.bind(1, v)), scenario);
            assertThat(scenario,
                       failure.result().entries().stream().map(JdbcClient.BatchResult.Entry::status).toList(), is(List.of(
                    JdbcClient.BatchResult.Status.EXACT_COUNT, JdbcClient.BatchResult.Status.EXACT_COUNT,
                    JdbcClient.BatchResult.Status.EXACT_COUNT, JdbcClient.BatchResult.Status.EXACT_COUNT,
                    JdbcClient.BatchResult.Status.EXECUTE_FAILED, JdbcClient.BatchResult.Status.NOT_REPORTED,
                    JdbcClient.BatchResult.Status.NOT_REPORTED, JdbcClient.BatchResult.Status.NOT_REPORTED)));
            assertThat(scenario, failure.result().totalUpdateCount(), is(OptionalLong.empty()));
            assertSanitized(scenario, failure);
            assertThat(scenario, failure.getCause().toString(), containsString("23000"));
            assertThat(scenario, failure.getCause().toString(), containsString("42"));
            verify(prepared, times(6)).addBatch();
            verify(prepared, times(2)).executeLargeBatch();
            verify(prepared).clearBatch();
            verify(prepared).close();
            verify(connection).close();
        }
    }

    @Test
    void sizedMalformedEvidenceCannotDescribeTheNextSubmission() throws Exception {
        for (boolean exceptional : List.of(false, true)) {
            for (long[] counts : new long[][] {null, {}, {2}, {2, 3, 4}, {-9, 1}, {Statement.EXECUTE_FAILED, 1}}) {
                String scenario = "Verify driver counts " + Arrays.toString(counts)
                        + " after " + (exceptional ? "exceptional" : "normal") + " execution.";
                setup();
                if (exceptional) {
                    when(prepared.executeLargeBatch()).thenReturn(new long[] {1, 1})
                            .thenThrow(new BatchUpdateException("SECRET", "23000", 42, counts, null));
                } else {
                    when(prepared.executeLargeBatch()).thenReturn(new long[] {1, 1}).thenReturn(counts);
                }
                JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                        () -> client.create("INSERT INTO T VALUES (?)")
                                .executeBatch(List.of(1, 2, 3, 4, 5), 2, (b, v) -> b.bind(1, v)), scenario);
                assertThat(scenario, failure.result().entries().get(0).updateCount(), is(OptionalLong.of(1)));
                assertThat(scenario, failure.result().entries().get(1).updateCount(), is(OptionalLong.of(1)));
                assertThat(scenario, failure.result().entries().get(4).status(), is(JdbcClient.BatchResult.Status.NOT_REPORTED));
                assertThat(scenario, failure.result().entries().get(4).itemIndex(), is(4));
                assertSanitized(scenario, failure);
                verify(prepared, times(2)).executeLargeBatch();
                verify(prepared).clearBatch();
            }
        }
    }

    @Test
    void sizedClearAndLaterSetupFailuresRetainOnlyExecutedEvidence() throws Exception {
        for (String operation : List.of("clear", "bind", "add", "execute")) {
            String scenario = "Verify failure during " + operation + ".";
            setup();
            when(prepared.executeLargeBatch()).thenReturn(new long[] {1, 1});
            if (operation.equals("clear")) {
                doThrow(new SQLException("SECRET")).when(prepared).clearBatch();
            } else if (operation.equals("bind")) {
                doThrow(new SQLException("SECRET")).when(prepared).setInt(1, 3);
            } else if (operation.equals("add")) {
                AtomicInteger additions = new AtomicInteger();
                doAnswer(_ -> {
                    if (additions.incrementAndGet() == 3) {
                        throw new SQLException("SECRET");
                    }
                    return null;
                }).when(prepared).addBatch();
            } else {
                when(prepared.executeLargeBatch()).thenReturn(new long[] {1, 1}).thenThrow(new SQLException("SECRET"));
            }
            JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                    () -> client.create("INSERT INTO T VALUES (?)")
                            .executeBatch(List.of(1, 2, 3, 4, 5), 2, (b, v) -> b.bind(1, v)), scenario);
            assertThat(scenario,
                       failure.result().entries().stream().map(JdbcClient.BatchResult.Entry::status).toList(), is(List.of(
                    JdbcClient.BatchResult.Status.EXACT_COUNT, JdbcClient.BatchResult.Status.EXACT_COUNT,
                    JdbcClient.BatchResult.Status.NOT_REPORTED, JdbcClient.BatchResult.Status.NOT_REPORTED,
                    JdbcClient.BatchResult.Status.NOT_REPORTED)));
            assertSanitized(scenario, failure);
            verify(prepared).close();
            verify(connection).close();
        }
    }

    /**
     * Successful and failing cleanup can overwrite driver buffers after all submission evidence is captured.
     */
    @Test
    void sizedSuccessCountsAndCleanupFailureRetainAllGlobalEvidence() throws Exception {
        for (boolean cleanupFailure : List.of(false, true)) {
            String scenario = cleanupFailure ? "Cleanup fails after both submissions."
                    : "Cleanup succeeds after both submissions.";
            setup();
            long[] first = {Integer.MAX_VALUE, Integer.MAX_VALUE};
            long[] last = {0};
            when(prepared.executeLargeBatch()).thenReturn(first).thenReturn(last);
            doAnswer(_ -> {
                Arrays.fill(first, Statement.EXECUTE_FAILED);
                Arrays.fill(last, Statement.EXECUTE_FAILED);
                if (cleanupFailure) {
                    throw new SQLException("The cleanup failed with SECRET details.");
                }
                return null;
            }).when(prepared).close();
            Supplier<JdbcClient.BatchResult> execution = () -> client.create("INSERT INTO T VALUES (?)")
                    .executeBatch(List.of(1, 2, 3), 2, (b, v) -> b.bind(1, v));
            JdbcClient.BatchResult result = cleanupFailure
                    ? assertThrows(JdbcBatchException.class, execution::get, scenario).result() : execution.get();
            assertThat(scenario, result.totalUpdateCount(), is(OptionalLong.of(2L * Integer.MAX_VALUE)));
            assertThat(scenario, result.entries().getLast().updateCount(), is(OptionalLong.of(0)));
            assertThrows(UnsupportedOperationException.class, () -> result.entries().clear(), scenario);
            var order = inOrder(prepared, connection);
            order.verify(prepared).executeLargeBatch();
            order.verify(prepared).clearBatch();
            order.verify(prepared).executeLargeBatch();
            order.verify(prepared).close();
            order.verify(connection).close();
            verify(connection, never()).commit();
            verify(connection, never()).rollback();
        }
        setup();
        when(prepared.executeLargeBatch()).thenReturn(new long[] {0, Statement.SUCCESS_NO_INFO}).thenReturn(new long[] {1});
        JdbcClient.BatchResult result = client.create("INSERT INTO T VALUES (?)")
                .executeBatch(List.of(1, 2, 3), 2, (b, v) -> b.bind(1, v));
        assertThat(result.entries().get(0).updateCount(), is(OptionalLong.of(0)));
        assertThat(result.entries().get(1).status(), is(JdbcClient.BatchResult.Status.SUCCESS_NO_INFO));
        assertThat(result.totalUpdateCount(), is(OptionalLong.empty()));
    }

    /**
     * Driver buffers can be reused before the next submission and overwritten again during cleanup.
     */
    @Test
    void reusedCountArraysProduceStableImmutableResults() throws Exception {
        for (boolean cleanupFailure : List.of(false, true)) {
            setup();
            String scenario = "Reused driver counts with cleanupFailure=" + cleanupFailure + ".";
            long[] counts = new long[2];
            AtomicInteger submissions = new AtomicInteger();
            when(prepared.executeLargeBatch()).thenAnswer(_ -> {
                boolean first = submissions.getAndIncrement() == 0;
                counts[0] = first ? 1 : 0;
                counts[1] = first ? 2 : Integer.MAX_VALUE;
                return counts;
            });
            doAnswer(_ -> {
                Arrays.fill(counts, Statement.EXECUTE_FAILED);
                if (cleanupFailure) {
                    throw new SQLException("The cleanup failed with SECRET details.");
                }
                return null;
            }).when(prepared).close();
            Supplier<JdbcClient.BatchResult> execute = () -> client.create("INSERT INTO T VALUES (?)")
                    .executeBatch(List.of(1, 2, 3, 4), 2, (bindings, value) -> bindings.bind(1, value));
            JdbcClient.BatchResult result = cleanupFailure
                    ? assertThrows(JdbcBatchException.class, execute::get, scenario).result() : execute.get();
            List<Long> expected = List.of(1L, 2L, 0L, (long) Integer.MAX_VALUE);
            assertThat(scenario, result.entries().stream().map(entry -> entry.updateCount().orElseThrow()).toList(),
                       is(expected));
            assertThat(scenario, result.totalUpdateCount(), is(OptionalLong.of(3L + Integer.MAX_VALUE)));
            var entry = result.entries().getFirst();
            assertThrows(UnsupportedOperationException.class, () -> result.entries().set(0, entry), scenario);
            assertThrows(UnsupportedOperationException.class, () -> result.entries().add(entry), scenario);
            assertThrows(UnsupportedOperationException.class, () -> result.entries().remove(0), scenario);
            var iterator = result.entries().iterator();
            iterator.next();
            assertThrows(UnsupportedOperationException.class, iterator::remove, scenario);

            var readers = Executors.newFixedThreadPool(2, Thread.ofVirtual().factory());
            var first = readers.submit(() -> result.entries().stream()
                    .map(value -> value.updateCount().orElseThrow()).toList());
            var second = readers.submit(() -> result.entries().stream()
                    .map(value -> value.updateCount().orElseThrow()).toList());
            try {
                assertThat(scenario, first.get(5, TimeUnit.SECONDS), is(expected));
                assertThat(scenario, second.get(5, TimeUnit.SECONDS), is(expected));
            } finally {
                first.cancel(true);
                second.cancel(true);
                readers.shutdownNow();
                assertThat(scenario + " Detached result readers must terminate.",
                           readers.awaitTermination(5, TimeUnit.SECONDS), is(true));
            }
            verify(prepared).close();
            verify(connection).close();
            verify(connection, never()).commit();
            verify(connection, never()).rollback();
        }
    }

    /**
     * First access from competing readers safely publishes immutable entries after successful or failing cleanup.
     */
    @Test
    void concurrentFirstEntryReadsRetainDetachedCounts() throws Exception {
        for (boolean cleanupFailure : List.of(false, true)) {
            setup();
            String scenario = "Concurrent first reads with cleanupFailure=" + cleanupFailure + ".";
            when(prepared.executeLargeBatch()).thenReturn(new long[] {0, Integer.MAX_VALUE});
            if (cleanupFailure) {
                doThrow(new SQLException("The cleanup failed with SECRET details.")).when(prepared).close();
            }
            Supplier<JdbcClient.BatchResult> execute = () -> client.create("INSERT INTO T VALUES (?)")
                    .executeBatch(List.of(1, 2), (bindings, value) -> bindings.bind(1, value));
            JdbcClient.BatchResult result = cleanupFailure
                    ? assertThrows(JdbcBatchException.class, execute::get, scenario).result() : execute.get();
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            var readers = Executors.newFixedThreadPool(2, Thread.ofVirtual().factory());
            List<Future<List<Long>>> futures = new ArrayList<>();
            Throwable primary = null;
            try {
                for (int index = 0; index < 2; index++) {
                    futures.add(readers.submit(() -> {
                        ready.countDown();
                        assertThat(scenario + " Readers must be released.", start.await(5, TimeUnit.SECONDS), is(true));
                        return result.entries().stream().map(entry -> entry.updateCount().orElseThrow()).toList();
                    }));
                }
                assertThat(scenario + " Both readers must be ready.", ready.await(5, TimeUnit.SECONDS), is(true));
                start.countDown();
                for (var future : futures) {
                    assertThat(scenario + " Verify reader " + futures.indexOf(future) + ".",
                               future.get(5, TimeUnit.SECONDS), is(List.of(0L, (long) Integer.MAX_VALUE)));
                }
                assertThrows(UnsupportedOperationException.class, () -> result.entries().clear(), scenario);
                assertThat(scenario, result.totalUpdateCount(), is(OptionalLong.of(Integer.MAX_VALUE)));
            } catch (Exception | Error failure) {
                primary = failure;
                throw failure;
            } finally {
                start.countDown();
                futures.forEach(future -> future.cancel(true));
                readers.shutdownNow();
                try {
                    assertThat(scenario + " Readers must terminate.", readers.awaitTermination(5, TimeUnit.SECONDS), is(true));
                } catch (InterruptedException | AssertionError cleanup) {
                    if (cleanup instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    if (primary == null) {
                        throw cleanup;
                    }
                    primary.addSuppressed(cleanup);
                }
            }
            verify(prepared).close();
            verify(connection).close();
            verify(connection, never()).commit();
            verify(connection, never()).rollback();
        }
    }

    /**
     * Freezing transfers the captured buffer once and prevents later writes to a detached result.
     */
    @Test
    void freezingIsIdempotentAndRejectsFurtherRecording() {
        JdbcBatchResult.Accumulator accumulator = new JdbcBatchResult.Accumulator(3);
        long[] counts = {0, Integer.MAX_VALUE};
        assertThat(accumulator.record(0, 2, counts), is(true));
        Arrays.fill(counts, Statement.EXECUTE_FAILED);
        JdbcClient.BatchResult result = accumulator.result();
        assertThat(accumulator.result(), sameInstance(result));
        assertThrows(IllegalStateException.class, () -> accumulator.record(2, 1, new long[] {1}));
        assertThat(result.entries().stream().map(JdbcClient.BatchResult.Entry::status).toList(),
                   is(List.of(JdbcClient.BatchResult.Status.EXACT_COUNT, JdbcClient.BatchResult.Status.EXACT_COUNT,
                              JdbcClient.BatchResult.Status.NOT_REPORTED)));
        assertThat(result.entries().getFirst().updateCount(), is(OptionalLong.of(0)));
        assertThat(result.entries().get(1).updateCount(), is(OptionalLong.of(Integer.MAX_VALUE)));
        assertThat(result.totalUpdateCount(), is(OptionalLong.empty()));
        assertThrows(UnsupportedOperationException.class, () -> result.entries().clear());
        verifyNoInteractions(source);
    }

    /**
     * Independent cursors preserve ordering, exhaustion, and immutability for complete and partial results.
     */
    @Test
    void detachedEntryIteratorsPreserveListSemantics() throws Exception {
        for (boolean partial : List.of(false, true)) {
            setup();
            String scenario = "Detached iteration with partial=" + partial + ".";
            if (partial) {
                when(prepared.executeLargeBatch()).thenThrow(new BatchUpdateException("SECRET", "23000", 42,
                        new long[] {0, Statement.EXECUTE_FAILED}, null));
            } else {
                when(prepared.executeLargeBatch()).thenReturn(new long[] {0, Statement.SUCCESS_NO_INFO, 2});
            }
            Supplier<JdbcClient.BatchResult> execute = () -> client.create("INSERT INTO T VALUES (?)")
                    .executeBatch(List.of(1, 2, 3), (bindings, value) -> bindings.bind(1, value));
            JdbcClient.BatchResult result = partial
                    ? assertThrows(JdbcBatchException.class, execute::get, scenario).result() : execute.get();
            var first = result.entries().iterator();
            var second = result.entries().iterator();
            assertThat(scenario, first.hasNext(), is(true));
            assertThat(scenario, first.next(), is(result.entries().getFirst()));
            assertThat(scenario, second.next(), is(result.entries().getFirst()));
            assertThrows(UnsupportedOperationException.class, first::remove, scenario);
            List<JdbcClient.BatchResult.Entry> remaining = new ArrayList<>();
            first.forEachRemaining(remaining::add);
            assertThat(scenario, remaining, is(result.entries().subList(1, 3)));
            assertThat(scenario, first.hasNext(), is(false));
            assertThrows(NoSuchElementException.class, first::next, scenario);
            assertThat(scenario, second.next(), is(result.entries().get(1)));
            assertThat(scenario, second.next(), is(result.entries().getLast()));
            assertThat(scenario, second.hasNext(), is(false));
            assertThrows(NoSuchElementException.class, second::next, scenario);
            verify(prepared).close();
            verify(connection).close();
            verify(connection, never()).commit();
            verify(connection, never()).rollback();
        }
        setup();
        var empty = client.create("INSERT INTO T VALUES (?)")
                .executeBatch(List.of(), (bindings, value) -> bindings.bind(1, value)).entries().iterator();
        assertThat(empty.hasNext(), is(false));
        assertThrows(NoSuchElementException.class, empty::next);
        assertThrows(UnsupportedOperationException.class, empty::remove);
        verifyNoInteractions(source);
    }

    /**
     * Invalid excess driver counts do not remove an exact total from the attributable outcomes.
     */
    @Test
    void excessFinalCountsRetainExactAttributableTotals() throws Exception {
        for (boolean exceptional : List.of(false, true)) {
            setup();
            String scenario = "Excess final counts with exceptional=" + exceptional + ".";
            var execution = when(prepared.executeLargeBatch()).thenReturn(new long[] {0, Integer.MAX_VALUE});
            if (exceptional) {
                execution.thenThrow(new BatchUpdateException("SECRET", "23000", 42, new long[] {2, 3, 999}, null));
            } else {
                execution.thenReturn(new long[] {2, 3, 999});
            }
            JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                    () -> client.create("INSERT INTO T VALUES (?)").executeBatch(List.of(1, 2, 3, 4), 2,
                            (bindings, value) -> bindings.bind(1, value)), scenario);
            assertThat(scenario, failure.result().entries().stream().map(entry -> entry.updateCount().orElseThrow()).toList(),
                       is(List.of(0L, (long) Integer.MAX_VALUE, 2L, 3L)));
            assertThat(scenario, failure.result().totalUpdateCount(), is(OptionalLong.of(5L + Integer.MAX_VALUE)));
            assertSanitized(scenario, failure);
            verify(prepared, times(2)).executeLargeBatch();
            verify(prepared).close();
            verify(connection).close();
            verify(connection, never()).commit();
            verify(connection, never()).rollback();
        }
    }

    @Test
    void sizedCaptureSnapshotsRepeatedMutableValuesAndExpiresEveryCallback() throws Exception {
        byte[] bytes = {1};
        Timestamp timestamp = Timestamp.valueOf("2026-11-16 12:00:00.123456789");
        List<Timestamp> expected = new ArrayList<>();
        AtomicReference<JdbcClient.BatchBindings> retained = new AtomicReference<>();
        when(prepared.executeLargeBatch()).thenReturn(new long[] {1, 1}, new long[] {1});
        client.prepare("INSERT INTO T VALUES (:bytes, :bytes, :time, :empty)").get()
                .executeBatch(List.of(1, 2, 3), 2, (bindings, _) -> {
                    if (retained.get() != null) {
                        assertThrows(IllegalStateException.class, () -> retained.get().bind("bytes", bytes));
                    }
                    retained.set(bindings);
                    Timestamp snapshot = new Timestamp(timestamp.getTime());
                    snapshot.setNanos(timestamp.getNanos());
                    expected.add(snapshot);
                    bindings.bind("bytes", bytes).bind("time", timestamp).bindNull("empty", JDBCType.VARCHAR);
                    bytes[0]++;
                    timestamp.setNanos(timestamp.getNanos() + 1);
                    verifyNoInteractions(source);
                });
        for (byte value : new byte[] {1, 2, 3}) {
            verify(prepared).setBytes(1, new byte[] {value});
            verify(prepared).setBytes(2, new byte[] {value});
        }
        for (Timestamp value : expected) {
            verify(prepared).setTimestamp(3, value);
        }
        verify(prepared, times(3)).setNull(4, JDBCType.VARCHAR.getVendorTypeNumber());
        assertThrows(IllegalStateException.class, () -> retained.get().bindNull("empty", JDBCType.VARCHAR));
    }

    @Test
    void sizedFatalCleanupPreservesPrecedenceAndAttemptsEveryRelease() throws Exception {
        for (String location : List.of("clear", "statement", "lease")) {
            String scenario = "Verify fatal cleanup during " + location + ".";
            setup();
            OutOfMemoryError fatal = new OutOfMemoryError("The controlled cleanup failure is fatal.");
            when(prepared.executeLargeBatch()).thenReturn(new long[] {1, 1})
                    .thenThrow(new BatchUpdateException("SECRET", null, 0, new long[] {1}, null));
            if (location.equals("clear")) {
                doThrow(fatal).when(prepared).clearBatch();
            } else if (location.equals("statement")) {
                doThrow(fatal).when(prepared).close();
            } else {
                doThrow(fatal).when(connection).close();
            }
            assertThat(scenario, assertThrows(OutOfMemoryError.class,
                    () -> client.create("INSERT INTO T VALUES (?)")
                            .executeBatch(List.of(1, 2, 3, 4, 5), 2, (b, v) -> b.bind(1, v)), scenario), sameInstance(fatal));
            verify(prepared, times(location.equals("clear") ? 1 : 2)).executeLargeBatch();
            verify(prepared).close();
            verify(connection, times(location.equals("lease") ? 2 : 1)).close();
            if (location.equals("lease")) {
                verify(connection).abort(any());
            }
        }
    }

    @Test
    void fatalCleanupOverridesBatchRuntimeFailure() throws Exception {
        for (boolean reusable : List.of(false, true)) {
            for (boolean sized : List.of(false, true)) {
                for (String location : List.of("statement", "lease")) {
                    String scenario = "Verify the " + (reusable ? "reusable" : "fresh") + " statement with "
                            + (sized ? "sized" : "unsized") + " execution and fatal cleanup during " + location + ".";
                    setup();
                    OutOfMemoryError fatal = new OutOfMemoryError("The controlled cleanup failure is fatal.");
                    when(prepared.executeLargeBatch())
                            .thenThrow(new IllegalStateException("The driver failed with SECRET details."));
                    if (location.equals("statement")) {
                        doThrow(fatal).when(prepared).close();
                    } else {
                        doThrow(fatal).doNothing().when(connection).close();
                    }
                    JdbcClient.Statement statement = stage(reusable, "INSERT INTO T VALUES (?)");

                    assertThat(scenario, assertThrows(OutOfMemoryError.class, () -> {
                        if (sized) {
                            statement.executeBatch(List.of(1, 2), 1, (bindings, value) -> bindings.bind(1, value));
                        } else {
                            statement.executeBatch(List.of(1, 2), (bindings, value) -> bindings.bind(1, value));
                        }
                    }, scenario), sameInstance(fatal));
                    assertThat(scenario, fatal.getSuppressed().length, is(1));
                    assertSanitized(scenario, fatal);
                    verify(prepared).executeLargeBatch();
                    verify(prepared).close();
                    verify(connection, times(location.equals("lease") ? 2 : 1)).close();
                    if (location.equals("lease")) {
                        verify(connection).abort(any());
                    }
                }
            }
        }
    }

    @Test
    void sharedPreparedDefinitionKeepsConcurrentSubmissionSizesIndependent() throws Exception {
        Supplier<JdbcClient.Statement> definition = client.prepare("INSERT INTO T VALUES (:value)");
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<PreparedStatement> statements = new ArrayList<>();
        List<Connection> connections = new ArrayList<>();
        List<List<List<Integer>>> submissions = new ArrayList<>();
        for (int index = 0; index < 2; index++) {
            Connection borrowed = mock(Connection.class);
            PreparedStatement statement = mock(PreparedStatement.class);
            when(borrowed.getAutoCommit()).thenReturn(true);
            when(borrowed.prepareStatement(anyString())).thenReturn(statement);
            AtomicInteger value = new AtomicInteger();
            List<Integer> queued = new ArrayList<>();
            List<List<Integer>> submitted = new ArrayList<>();
            submissions.add(submitted);
            doAnswer(call -> {
                value.set(call.getArgument(1));
                return null;
            }).when(statement).setInt(eq(1), anyInt());
            doAnswer(_ -> {
                queued.add(value.get());
                return null;
            }).when(statement).addBatch();
            when(statement.executeLargeBatch()).thenAnswer(_ -> {
                submitted.add(List.copyOf(queued));
                long[] counts = new long[queued.size()];
                queued.clear();
                Arrays.fill(counts, 1);
                return counts;
            });
            statements.add(statement);
            connections.add(borrowed);
        }
        when(source.getConnection()).thenReturn(connections.getFirst(), connections.getLast());
        List<Thread> workers = new ArrayList<>();
        try {
            for (int size : new int[] {1, 2}) {
                String scenario = "Verify concurrent capture with a submission size of " + size + ".";
                int firstValue = size * 100 + 1;
                workers.add(Thread.ofVirtual().start(() -> {
                    try {
                        JdbcClient.BatchResult result = definition.get().executeBatch(
                                List.of(firstValue, firstValue + 1, firstValue + 2), size,
                                (bindings, value) -> {
                                    if (value == firstValue) {
                                        entered.countDown();
                                        try {
                                            assertThat(scenario + " Both captures must be released.",
                                                       release.await(10, TimeUnit.SECONDS), is(true));
                                        } catch (InterruptedException interrupted) {
                                            Thread.currentThread().interrupt();
                                            throw new AssertionError(interrupted);
                                        }
                                    }
                                    bindings.bind("value", value);
                                });
                        assertThat(scenario, result.totalUpdateCount(), is(OptionalLong.of(3)));
                    } catch (Throwable problem) {
                        failure.compareAndSet(null, problem);
                        entered.countDown();
                        release.countDown();
                    }
                }));
            }
            assertThat("Both workers must enter capture or report failure.", entered.await(10, TimeUnit.SECONDS), is(true));
            if (failure.get() != null) {
                throw new AssertionError(failure.get());
            }
            verifyNoInteractions(source);
            release.countDown();
            for (Thread worker : workers) {
                worker.join(Duration.ofSeconds(10));
                assertThat("Worker " + worker.threadId() + " must finish.", worker.isAlive(), is(false));
            }
            assertThat(failure.get(), is((Throwable) null));
            verify(statements.getFirst(), times(3)).addBatch();
            verify(statements.getLast(), times(3)).addBatch();
            Map<Integer, List<List<Integer>>> byWorker = new HashMap<>();
            for (int index = 0; index < submissions.size(); index++) {
                List<List<Integer>> submitted = submissions.get(index);
                assertThat("Connection " + index + " must receive a worker batch.", submitted, not(is(List.of())));
                byWorker.put(submitted.getFirst().getFirst(), submitted);
            }
            assertThat("The size-one worker must submit its own values one at a time.", byWorker.get(101),
                       is(List.of(List.of(101), List.of(102), List.of(103))));
            assertThat("The size-two worker must submit its own values in groups of two and one.", byWorker.get(201),
                       is(List.of(List.of(201, 202), List.of(203))));
            for (int index = 0; index < statements.size(); index++) {
                verify(statements.get(index), times(submissions.get(index).size() - 1)).clearBatch();
                verify(statements.get(index)).close();
                verify(connections.get(index)).close();
            }
        } finally {
            release.countDown();
            for (Thread worker : workers) {
                worker.interrupt();
                worker.join(Duration.ofSeconds(10));
                assertThat("Worker " + worker.threadId() + " must terminate during cleanup.", worker.isAlive(), is(false));
            }
        }
    }

    @Test
    void sizedAcquisitionPreparationAndLeaseFailuresKeepCaptureAndOutcomes() throws Exception {
        for (String operation : List.of("acquire", "prepare", "lease")) {
            String scenario = "Verify failure during " + operation + ".";
            setup();
            AtomicInteger captured = new AtomicInteger();
            when(source.getConnection()).thenAnswer(_ -> {
                assertThat(scenario, captured.get(), is(3));
                if (operation.equals("acquire")) {
                    throw new SQLException("SECRET");
                }
                return connection;
            });
            if (operation.equals("prepare")) {
                when(connection.prepareStatement(anyString())).thenThrow(new SQLException("SECRET"));
            }
            if (operation.equals("lease")) {
                when(prepared.executeLargeBatch()).thenReturn(new long[] {1, 1}, new long[] {1});
                doThrow(new SQLException("SECRET")).when(connection).close();
            }
            JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                    () -> client.create("INSERT INTO T VALUES (?)").executeBatch(List.of(1, 2, 3), 2,
                            (bindings, value) -> {
                                captured.incrementAndGet();
                                bindings.bind(1, value);
                            }), scenario);
            assertThat(scenario, failure.result().entries().size(), is(3));
            for (JdbcClient.BatchResult.Entry entry : failure.result().entries()) {
                assertThat(scenario + " Verify item " + entry.itemIndex() + ".", entry.status(), is(operation.equals("lease")
                        ? JdbcClient.BatchResult.Status.EXACT_COUNT : JdbcClient.BatchResult.Status.NOT_REPORTED));
            }
            assertSanitized(scenario, failure);
            verify(source).getConnection();
            if (operation.equals("lease")) {
                assertThat(scenario, failure.result().totalUpdateCount(), is(OptionalLong.of(3)));
                verify(connection).abort(any());
                verify(connection, times(2)).close();
            } else {
                verify(prepared, never()).executeLargeBatch();
            }
        }
    }

    private static SQLException assertSqlDiagnostic(String scenario, Throwable failure, String state, int vendorCode) {
        List<Throwable> pending = new ArrayList<>(List.of(failure));
        List<SQLException> sqlFailures = new ArrayList<>();
        for (int index = 0; index < pending.size(); index++) {
            Throwable diagnostic = pending.get(index);
            if (diagnostic instanceof SQLException sqlException) {
                sqlFailures.add(sqlException);
            }
            if (diagnostic.getCause() != null) {
                pending.add(diagnostic.getCause());
            }
            pending.addAll(Arrays.asList(diagnostic.getSuppressed()));
        }
        assertThat(scenario + " The required SQLSTATE and vendor code must survive.",
                   sqlFailures.stream().map(sql -> sql.getSQLState() + ":" + sql.getErrorCode()).toList(),
                   hasItem(state + ":" + vendorCode));
        return sqlFailures.stream().filter(sql -> state.equals(sql.getSQLState()) && sql.getErrorCode() == vendorCode)
                .findFirst().orElseThrow();
    }

    private static void assertSanitized(String scenario, Throwable failure) {
        assertThat(scenario + " Driver diagnostics must be sanitized.", failure.toString(), not(containsString("SECRET")));
        if (failure.getCause() != null) {
            assertSanitized(scenario + " Verify the cause.", failure.getCause());
        }
        for (Throwable suppressed : failure.getSuppressed()) {
            assertSanitized(scenario + " Verify a suppressed failure.", suppressed);
        }
    }

    private JdbcClient.Statement stage(boolean reusable, String sql) {
        return reusable ? client.prepare(sql).get() : client.create(sql);
    }

}
