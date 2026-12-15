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

import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.Spliterator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.BaseStream;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import javax.sql.DataSource;

import io.helidon.data.DataException;
import io.helidon.transaction.Tx;
import io.helidon.transaction.TxException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.hasItem;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdbcStreamingTest {
    private Connection connection;
    private PreparedStatement statement;
    private ResultSet result;
    private JdbcClient client;
    private JdbcTransactionConnectionManager manager;
    private JdbcTxSupport transactions;

    @BeforeEach
    void prepareQuery() throws Exception {
        DataSource source = mock(DataSource.class);
        connection = mock(Connection.class);
        statement = mock(PreparedStatement.class);
        result = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(result);
        when(statement.getLargeUpdateCount()).thenReturn(-1L);
        when(result.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("VALUE");
        when(result.next()).thenReturn(true, true, true, false);
        when(result.getString(1)).thenReturn("value");
        manager = new JdbcTransactionConnectionManager();
        transactions = new JdbcTxSupport(manager, List.of(manager));
        var config = JdbcClientConfig.builder().dataSource("test").buildPrototype();
        client = new JdbcClientImpl(config, source, manager, JdbcClientConfigSupport.cachePolicy(config));
    }

    /**
     * Calculations return detached values after stream handlers and JDBC cleanup finish.
     */
    @Test
    void returnsCalculationResultsAfterCleanup() throws Exception {
        for (int kind = 0; kind < 4; kind++) {
            prepareQuery();
            int selected = kind;
            String description = "Calculation kind " + selected;
            AtomicInteger closed = new AtomicInteger();
            Object value = client.create("SELECT VALUE").map(String.class).handle(stream -> {
                stream.onClose(closed::incrementAndGet);
                return switch (selected) {
                case 0 -> stream.count();
                case 1 -> stream.mapToInt(String::length).sum();
                case 2 -> stream.toList();
                case 3 -> stream.findFirst();
                default -> throw new AssertionError();
                };
            });
            Object expected = switch (selected) {
            case 0 -> 3L;
            case 1 -> 15;
            case 2 -> List.of("value", "value", "value");
            case 3 -> Optional.of("value");
            default -> throw new AssertionError();
            };
            assertThat(description, value, is(expected));
            assertThat(description, closed.get(), is(1));
            verify(statement).close();
            verify(connection).close();
        }
    }

    /**
     * Observed exhaustion releases JDBC ownership without invoking Java close handlers.
     */
    @Test
    void releasesResourcesBeforeCalculationCompletionOnExhaustion() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        long count = client.create("SELECT VALUE").map(String.class).handle(stream -> {
            stream.onClose(closed::incrementAndGet);
            long value = stream.count();
            try {
                verify(statement).close();
                verify(connection).close();
            } catch (SQLException failure) {
                throw new AssertionError(failure);
            }
            assertThat(closed.get(), is(0));
            return value;
        });
        assertThat(count, is(3L));
        assertThat(closed.get(), is(1));
        verify(statement, times(1)).close();
        verify(connection, times(1)).close();
    }

    /**
     * Explicit closure releases resources even while the calculation continues.
     */
    @Test
    void closesExplicitlyWithoutRequiringTraversal() throws Exception {
        String value = client.create("SELECT VALUE").map(String.class).handle(stream -> {
            stream.close();
            try {
                verify(statement).close();
                verify(connection).close();
                verify(result, never()).next();
            } catch (SQLException failure) {
                throw new AssertionError(failure);
            }
            assertThrows(IllegalStateException.class, stream::count);
            return "done";
        });
        assertThat(value, is("done"));
        verify(statement, times(1)).close();
    }

    /**
     * A fallback result cannot conceal a processing failure or allow the transaction to commit.
     */
    @Test
    void retainsCalculationFailureAfterFallbackAndMarksRollback() throws Exception {
        when(connection.getAutoCommit()).thenReturn(true, false);
        IllegalArgumentException mapping = new IllegalArgumentException("The row cannot be mapped.");
        assertThrows(TxException.class, () -> transactions.transaction(Tx.Type.REQUIRED, () -> {
            assertThat(assertThrows(IllegalArgumentException.class,
                    () -> client.create("SELECT VALUE").map(_ -> {
                        throw mapping;
                    }).handle(stream -> {
                        assertThat(assertThrows(IllegalArgumentException.class, stream::count), sameInstance(mapping));
                        assertThrows(IllegalStateException.class, stream::iterator);
                        return 42;
                    })), sameInstance(mapping));
            return null;
        }));
        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(statement).close();
    }

    /**
     * Null calculation results fail even when the transaction callback catches the terminal failure.
     */
    @Test
    void rejectsNullCalculationResultsAndMarksRollback() throws Exception {
        when(connection.getAutoCommit()).thenReturn(true, false);
        assertThrows(TxException.class, () -> transactions.transaction(Tx.Type.REQUIRED, () -> {
            assertThrows(DataException.class,
                    () -> client.create("SELECT VALUE").map(String.class).handle(_ -> null));
            return null;
        }));
        verify(result).close();
        verify(statement).close();
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    /**
     * Cleanup failures prevent a calculated value from being returned successfully.
     */
    @Test
    void rejectsCalculatedValueWhenCleanupFails() throws Exception {
        doThrow(new SQLException("Secret statement close failure.", "42000")).when(statement).close();
        DataException failure = assertThrows(DataException.class,
                () -> client.create("SELECT VALUE").map(String.class).handle(_ -> "value"));
        assertThat(failure.getMessage(), not(containsString("Secret")));
        verify(connection).close();
    }

    /**
     * Returning a live reference cannot extend its JDBC lifetime.
     */
    @Test
    void rejectsJdbcAccessThroughCalculationResults() {
        Stream<String> escaped = client.create("SELECT VALUE").map(String.class).handle(stream -> stream);
        assertThrows(IllegalStateException.class, escaped::count);
        Iterator<String> iterator = client.create("SELECT VALUE").map(String.class).handle(Stream::iterator);
        assertThrows(IllegalStateException.class, iterator::hasNext);
        Supplier<Long> supplier = client.create("SELECT VALUE").map(String.class).handle(stream -> stream::count);
        assertThrows(IllegalStateException.class, supplier::get);
    }

    /**
     * Calculation controls are validated before consumed state and unsupported stages.
     */
    @Test
    void validatesCalculationBeforeStateAndGeneratedKeys() throws Exception {
        JdbcClient.Rows<String> rows = client.create("SELECT VALUE").map(String.class);
        assertThrows(NullPointerException.class, () -> rows.handle(null));
        assertThat(rows.handle(Stream::count), is(3L));
        assertThrows(NullPointerException.class, () -> rows.handle(null));
        assertThrows(IllegalStateException.class, () -> rows.handle(Stream::count));
        JdbcClient.Rows<String> keys = client.create("INSERT VALUE").generatedKeys().map(row -> row.get(1, String.class));
        assertThrows(NullPointerException.class, () -> keys.handle(null));
        assertThrows(UnsupportedOperationException.class, () -> keys.handle(Stream::count));
        verify(statement, times(1)).execute();
    }

    /**
     * Java resource closure must not make fatal close failures form a suppression cycle with the body failure.
     */
    @Test
    void preservesFatalCloseFailureWithoutResourceSuppressionCycles() {
        IllegalArgumentException processing = new IllegalArgumentException("Processing failed.");
        AssertionError closing = new AssertionError("Closing failed fatally.");
        assertThat(assertThrows(AssertionError.class, () -> client.create("SELECT VALUE").map(String.class).handle(stream -> {
            try (stream) {
                stream.onClose(() -> {
                    throw closing;
                });
                return stream.map(_ -> {
                    throw processing;
                }).count();
            }
        })), sameInstance(closing));
        assertThat(List.of(processing.getSuppressed()), is(List.of(closing)));
        assertThat(closing.getSuppressed().length, is(0));
    }

    /**
     * Wrapping a retained failure must not create a cycle through the later application exception.
     */
    @Test
    void avoidsCyclesWhenCallbackWrapsRetainedFailure() {
        IllegalArgumentException processing = new IllegalArgumentException("Processing failed.");
        assertThat(assertThrows(IllegalArgumentException.class, () -> client.create("SELECT VALUE").map(String.class)
                .handle(stream -> {
                    assertThrows(IllegalArgumentException.class, () -> stream.map(_ -> {
                        throw processing;
                    }).count());
                    throw new IllegalStateException("The callback failed.", processing);
                })), sameInstance(processing));
        assertThat(processing.getSuppressed().length, is(0));
    }

    /**
     * Calculations retain caught label and name metadata failures and reject further access before JDBC.
     */
    @Test
    void retainsCaughtCalculationMetadataFailuresAndRollsBack() throws Exception {
        for (boolean physicalName : new boolean[] {false, true}) {
            prepareQuery();
            String description = "Physical column name " + physicalName;
            when(connection.getAutoCommit()).thenReturn(true, false);
            ResultSetMetaData metadata = result.getMetaData();
            IllegalArgumentException original = new IllegalArgumentException("Secret metadata failure.");
            if (physicalName) {
                when(metadata.getColumnLabel(1)).thenReturn("");
                when(metadata.getColumnName(1)).thenThrow(original);
            } else {
                when(metadata.getColumnLabel(1)).thenThrow(original);
            }
            AtomicReference<IllegalStateException> observed = new AtomicReference<>();
            assertThrows(TxException.class, () -> transactions.transaction(Tx.Type.REQUIRED, () -> {
                IllegalStateException failure = assertThrows(IllegalStateException.class, () -> client.create("SELECT VALUE")
                        .map(row -> {
                            observed.set(assertThrows(IllegalStateException.class,
                                    () -> row.get("VALUE", String.class), description));
                            assertThrows(IllegalStateException.class, () -> row.get(1, String.class), description);
                            return "fallback";
                        }).handle(stream -> {
                            Iterator<String> iterator = stream.iterator();
                            assertThrows(IllegalStateException.class, iterator::next, description);
                            assertThrows(IllegalStateException.class, iterator::hasNext, description);
                            return 42;
                        }), description);
                assertThat(description, failure, sameInstance(observed.get()));
                assertThat(description, failure.getMessage(), not(containsString("Secret")));
                return null;
            }), description);
            verify(result, times(1)).next();
            verify(result, never()).getString(1);
            verify(statement).close();
            verify(connection).rollback();
            verify(connection, never()).commit();
        }
    }

    /**
     * Valid empty calculation results allow the surrounding transaction to commit.
     */
    @Test
    void commitsEmptyCalculationResults() throws Exception {
        when(connection.getAutoCommit()).thenReturn(true, false);
        when(result.next()).thenReturn(false);
        transactions.transaction(Tx.Type.REQUIRED, () -> {
            assertThat(client.create("SELECT VALUE").map(String.class).handle(Stream::findFirst), is(Optional.empty()));
            return null;
        });
        verify(connection).commit();
        verify(connection, never()).rollback();
    }

    /**
     * Setup and cleanup reporting the same fatal error preserve its identity without self suppression.
     */
    @Test
    void preservesRepeatedFatalSetupAndCleanupFailures() throws Exception {
        AssertionError fatal = new AssertionError("Setup and cleanup failed fatally.");
        when(result.getMetaData()).thenThrow(fatal);
        doThrow(fatal).when(statement).close();
        assertThat(assertThrows(AssertionError.class, () -> client.create("SELECT VALUE").map(String.class)
                .handle(_ -> "unreachable")), sameInstance(fatal));
        assertThat(fatal.getSuppressed().length, is(1));
        Throwable diagnostic = fatal.getSuppressed()[0];
        assertThat(diagnostic, not(sameInstance(fatal)));
        assertThat(diagnostic.getCause(), nullValue());
        assertThat(diagnostic.getSuppressed().length, is(0));
        verify(result).close();
        verify(connection).close();
    }

    /**
     * A cleanup error that refers to the setup error must not create a suppression cycle.
     */
    @Test
    void preservesFatalSetupWhenCleanupAlreadyReferencesIt() throws Exception {
        AssertionError setup = new AssertionError("Setup failed fatally.");
        AssertionError closing = new AssertionError("Cleanup failed fatally.", setup);
        when(result.getMetaData()).thenThrow(setup);
        doThrow(closing).when(statement).close();
        assertThat(assertThrows(AssertionError.class, () -> client.create("SELECT VALUE").map(String.class)
                .handle(_ -> "unreachable")), sameInstance(setup));
        assertThat(setup.getSuppressed().length, is(1));
        Throwable diagnostic = setup.getSuppressed()[0];
        assertThat(diagnostic, not(sameInstance(closing)));
        assertThat(diagnostic.getCause(), nullValue());
        assertThat(diagnostic.getSuppressed().length, is(0));
        verify(connection).close();
    }

    /**
     * Successive cleanup errors retain the first fatal error without creating a cycle.
     */
    @Test
    void preservesLinkedCleanupErrors() throws Exception {
        for (boolean calculation : new boolean[] {false, true}) {
            for (boolean transactional : new boolean[] {false, true}) {
                for (String link : List.of("cause", "suppressed", "identity", "unrelated")) {
                    prepareQuery();
                    String description = "calculation=" + calculation + ", transaction=" + transactional + ", link=" + link;
                    AssertionError first = new AssertionError("The result set could not close.");
                    AssertionError second = switch (link) {
                    case "cause" -> new AssertionError("Secret statement closure failure.", first);
                    case "suppressed" -> {
                        AssertionError failure = new AssertionError("Secret statement closure failure.");
                        failure.addSuppressed(first);
                        yield failure;
                    }
                    case "identity" -> first;
                    case "unrelated" -> new AssertionError("Secret statement closure failure.");
                    default -> throw new AssertionError(link);
                    };
                    doThrow(first).when(result).close();
                    doThrow(second).when(statement).close();
                    Runnable operation = () -> {
                        var rows = client.create("SELECT VALUE").map(String.class);
                        if (calculation) {
                            rows.handle(_ -> {
                                throw new IllegalArgumentException("Processing failed.");
                            });
                        } else {
                            rows.process(_ -> {
                                throw new IllegalArgumentException("Processing failed.");
                            });
                        }
                    };
                    if (transactional) {
                        when(connection.getAutoCommit()).thenReturn(true, false);
                        assertThrows(TxException.class, () -> transactions.transaction(Tx.Type.REQUIRED, () -> {
                            assertThat(description, assertThrows(AssertionError.class, operation::run, description),
                                       sameInstance(first));
                            return null;
                        }), description);
                        verify(connection).rollback();
                        verify(connection, never()).commit();
                    } else {
                        assertThat(description, assertThrows(AssertionError.class, operation::run, description),
                                   sameInstance(first));
                    }
                    assertAcyclic(first, Collections.newSetFromMap(new IdentityHashMap<>()), description);
                    assertThat(description, first.getSuppressed().length, is(link.equals("identity") ? 1 : 2));
                    StringWriter rendered = new StringWriter();
                    first.printStackTrace(new PrintWriter(rendered));
                    assertThat(description, rendered.toString(), not(containsString("Secret statement closure failure.")));
                    verify(result).close();
                    verify(statement).close();
                    verify(connection).close();
                }
            }
        }
    }

    @Test
    void sanitizesCleanupAfterFatalMappingFailure() throws Exception {
        AssertionError mapping = new AssertionError("Mapping failed.");
        AssertionError cleanup = new AssertionError("Secret result close.", new IllegalStateException("Secret driver cause."));
        doThrow(cleanup).when(result).close();
        when(connection.getAutoCommit()).thenReturn(true, false);

        assertThrows(TxException.class, () -> transactions.transaction(Tx.Type.REQUIRED, () -> {
            assertThat(assertThrows(AssertionError.class, () -> client.create("SELECT VALUE").<String>map(_ -> {
                throw mapping;
            }).handle(stream -> {
                assertThat(assertThrows(AssertionError.class, stream::count), sameInstance(mapping));
                return -1L;
            })), sameInstance(mapping));
            return null;
        }));

        assertThat(mapping.getSuppressed().length, is(1));
        Throwable diagnostic = mapping.getSuppressed()[0];
        assertThat(diagnostic, not(sameInstance(cleanup)));
        assertThat(diagnostic.getMessage(), not(containsString("Secret")));
        assertThat(diagnostic.getCause(), nullValue());
        assertThat(diagnostic.getSuppressed().length, is(0));
        verify(result).close();
        verify(statement).close();
        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(connection).close();
    }

    @Test
    void rejectsNestedCursorAdvancement() throws Exception {
        List<String> sourceValues = List.of("first", "second", "third");
        for (boolean useIterator : new boolean[] {false, true}) {
            prepareQuery();
            String description = useIterator ? "Nested iterator access." : "Nested spliterator access.";
            AtomicReference<Runnable> advance = new AtomicReference<>();
            AtomicInteger cursor = new AtomicInteger(-1);
            when(result.next()).thenAnswer(_ -> cursor.incrementAndGet() < sourceValues.size());
            when(result.getString(1)).thenAnswer(_ -> sourceValues.get(cursor.get()));

            List<String> values = client.create("SELECT VALUE").map(row -> {
                String before = row.get(1, String.class);
                if (cursor.get() == 0) {
                    assertThrows(IllegalStateException.class, advance.get()::run, description);
                    assertThat(description, cursor.get(), is(0));
                }
                return before + "/" + row.get(1, String.class);
            }).handle(stream -> {
                List<String> rows = new ArrayList<>();
                if (useIterator) {
                    var iterator = stream.iterator();
                    advance.set(iterator::hasNext);
                    iterator.forEachRemaining(rows::add);
                } else {
                    var spliterator = stream.spliterator();
                    advance.set(() -> spliterator.tryAdvance(_ -> { }));
                    spliterator.forEachRemaining(rows::add);
                }
                return rows;
            });

            assertThat(description, values, is(List.of("first/first", "second/second", "third/third")));
            verify(result, times(4).description(description)).next();
            verify(statement, times(1).description(description)).getMoreResults();
            verify(statement, times(1).description(description)).close();
            verify(connection, times(1).description(description)).close();
        }
    }

    /**
     * Streaming cleanup retains fatal precedence when binding fails before the execution scope exists.
     */
    @Test
    void preservesFatalCleanupDuringBinding() throws Exception {
        for (boolean calculation : new boolean[] {false, true}) {
            prepareQuery();
            String description = "Calculation " + calculation;
            SQLException binding = new SQLException("PRIVATE_BINDING_DETAIL", "42000", 17);
            AssertionError closing = new AssertionError("Statement closure failed.");
            doThrow(binding).when(statement).setString(1, "value");
            doThrow(closing).when(statement).close();
            Runnable operation = () -> {
                var rows = client.create("SELECT ?").bind(1, "value").map(String.class);
                if (calculation) {
                    rows.handle(_ -> {
                        throw new AssertionError("The calculation must not run.");
                    });
                } else {
                    rows.process(_ -> {
                        throw new AssertionError("The action must not run.");
                    });
                }
            };
            assertThat(description, assertThrows(AssertionError.class, operation::run, description), sameInstance(closing));
            assertThat(description, closing.getSuppressed().length, is(1));
            assertThat(description, closing.getSuppressed()[0].toString(), not(containsString("PRIVATE_BINDING_DETAIL")));
            assertAcyclic(closing, Collections.newSetFromMap(new IdentityHashMap<>()), description);
            verify(statement, never()).execute();
            verify(statement).close();
            verify(connection).close();
        }
    }

    /**
     * The callback sees an executed query while mapping remains demand driven.
     */
    @Test
    void executesBeforeCallbackAndMapsOnlyDemandedRows() throws Exception {
        AtomicInteger mapped = new AtomicInteger();
        JdbcClient.Rows<String> rows = client.create("SELECT VALUE").map(row -> {
            mapped.incrementAndGet();
            return row.get(1, String.class);
        });
        rows.process(stream -> {
            try {
                verify(statement).execute();
                verify(result, never()).next();
            } catch (SQLException failure) {
                throw new AssertionError(failure);
            }
            assertThat(stream.isParallel(), is(false));
            assertThat(stream.limit(1).toList(), is(List.of("value")));
        });
        assertThat(mapped.get(), is(1));
        verify(statement).close();
        verify(connection).close();
        assertThrows(IllegalStateException.class, rows::list);
    }

    /**
     * Every consumption mode closes resources, including a callback that never reads.
     */
    @Test
    void closesFullEmptyAndExplicitlyClosedTraversals() throws Exception {
        for (int mode = 0; mode < 3; mode++) {
            prepareQuery();
            int selected = mode;
            String description = "Traversal mode " + selected;
            client.create("SELECT VALUE").map(String.class).process(stream -> {
                switch (selected) {
                case 0 -> assertThat(description, stream.toList().size(), is(3));
                case 1 -> { }
                case 2 -> stream.close();
                default -> throw new AssertionError();
                }
            });
            verify(statement).close();
            verify(connection).close();
            verify(statement).getMoreResults();
        }
    }

    /**
     * Escaped sources cannot read JDBC after the callback or from another thread.
     */
    @Test
    void confinesStreamsIteratorsAndSpliterators() throws Exception {
        AtomicReference<Iterator<String>> retained = new AtomicReference<>();
        client.create("SELECT VALUE").map(String.class).process(stream -> retained.set(stream.iterator()));
        assertThrows(IllegalStateException.class, () -> retained.get().hasNext());
        prepareQuery();
        client.create("SELECT VALUE").map(String.class).process(stream -> {
            Spliterator<String> source = stream.spliterator();
            assertThat(source.trySplit(), nullValue());
            CompletableFuture<Void> offThread = CompletableFuture.runAsync(() -> {
                assertThrows(IllegalStateException.class, () -> source.tryAdvance(_ -> { }));
                assertThrows(IllegalStateException.class, stream::close);
            });
            try {
                offThread.get(5, TimeUnit.SECONDS);
            } catch (Exception failure) {
                throw new AssertionError(failure);
            } finally {
                offThread.cancel(true);
            }
            assertThat(source.tryAdvance(_ -> { }), is(true));
        });
    }

    /**
     * Retained streams and spliterators cannot extend JDBC access beyond the callback.
     */
    @Test
    void expiresRetainedStreamsAndSpliterators() throws Exception {
        AtomicReference<Stream<String>> stream = new AtomicReference<>();
        client.create("SELECT VALUE").map(String.class).process(stream::set);
        assertThrows(IllegalStateException.class, () -> stream.get().findFirst());
        prepareQuery();
        AtomicReference<Spliterator<String>> source = new AtomicReference<>();
        client.create("SELECT VALUE").map(String.class).process(current -> source.set(current.spliterator()));
        assertThrows(IllegalStateException.class, () -> source.get().tryAdvance(_ -> { }));
    }

    /**
     * A nonnull wrapper can carry SQL NULL while an entirely caught application failure remains unobservable.
     */
    @Test
    void permitsNullableWrappersAndCaughtApplicationExceptions() throws Exception {
        when(result.getString(1)).thenReturn(null);
        client.create("SELECT VALUE").map(row -> row.optional(1, String.class)).process(stream -> {
            try {
                throw new IllegalArgumentException("The application handled this failure.");
            } catch (IllegalArgumentException _) {
                assertThat(stream.toList(), is(List.of(Optional.empty(), Optional.empty(), Optional.empty())));
            }
        });
    }

    /**
     * A mapper failure remains primary even when caught and followed by another exception.
     */
    @Test
    void retainsCaughtMappingFailures() {
        IllegalArgumentException first = new IllegalArgumentException("Mapping failed.");
        IllegalStateException later = new IllegalStateException("The callback failed later.");
        JdbcClient.Rows<String> rows = client.create("SELECT VALUE").map(_ -> {
            throw first;
        });
        assertThat(assertThrows(IllegalArgumentException.class, () -> rows.process(stream -> {
            assertThat(assertThrows(IllegalArgumentException.class, stream::count), sameInstance(first));
            assertThrows(IllegalStateException.class, stream::findFirst);
            throw later;
        })), sameInstance(first));
        assertThat(List.of(first.getSuppressed()), is(List.of(later)));
    }

    /**
     * A mapper cannot hide JDBC conversion failures or required SQL NULL failures.
     */
    @Test
    void retainsFailuresCaughtInsideMapper() throws Exception {
        when(result.getString(1)).thenThrow(new SQLException("Secret driver message.", "22000"));
        assertThrows(DataException.class, () -> client.create("SELECT VALUE").map(row -> {
            assertThrows(DataException.class, () -> row.get(1, String.class));
            assertThrows(IllegalStateException.class, () -> row.get(1, String.class));
            return "fallback";
        }).process(Stream::count));
    }

    /**
     * Caught label and name metadata failures remain terminal failures and prevent transaction commits.
     */
    @Test
    void retainsCaughtMetadataFailures() throws Exception {
        for (boolean transactional : new boolean[] {false, true}) {
            for (boolean physicalName : new boolean[] {false, true}) {
                for (boolean optional : new boolean[] {false, true}) {
                    for (boolean fatal : new boolean[] {false, true}) {
                        prepareQuery();
                        String description = "Transaction " + transactional + ", physical name " + physicalName
                                + ", optional " + optional + ", fatal " + fatal;
                        ResultSetMetaData metadata = result.getMetaData();
                        Throwable original = fatal ? new AssertionError("Metadata failed fatally.")
                                : new IllegalArgumentException("Secret metadata failure.");
                        Class<? extends Throwable> expected = fatal ? AssertionError.class : IllegalStateException.class;
                        if (physicalName) {
                            when(metadata.getColumnLabel(1)).thenReturn("");
                            when(metadata.getColumnName(1)).thenThrow(original);
                        } else {
                            when(metadata.getColumnLabel(1)).thenThrow(original);
                        }
                        AtomicReference<Throwable> observed = new AtomicReference<>();
                        Runnable operation = () -> client.create("SELECT VALUE").map(row -> {
                            observed.set(assertThrows(expected, () -> {
                                if (optional) {
                                    row.optional("VALUE", String.class);
                                } else {
                                    row.get("VALUE", String.class);
                                }
                            }, description));
                            return "fallback";
                        }).process(Stream::findFirst);
                        if (transactional) {
                            when(connection.getAutoCommit()).thenReturn(true, false);
                            assertThrows(TxException.class, () -> transactions.transaction(Tx.Type.REQUIRED, () -> {
                                assertThat(description, assertThrows(expected, operation::run, description),
                                        sameInstance(observed.get()));
                                return null;
                            }), description);
                            verify(connection).rollback();
                            verify(connection, never()).commit();
                        } else {
                            assertThat(description, assertThrows(expected, operation::run, description),
                                    sameInstance(observed.get()));
                        }
                        if (fatal) {
                            assertThat(description, observed.get(), sameInstance(original));
                        } else {
                            String action = physicalName ? "name" : "label";
                            assertThat(description, observed.get().getMessage(),
                                    is("The JDBC provider encountered an exception of type '"
                                    + IllegalArgumentException.class.getName()
                                    + "' while reading a JDBC result column " + action + "."));
                            assertThat(description, observed.get().getCause(), nullValue());
                            StringWriter rendered = new StringWriter();
                            observed.get().printStackTrace(new PrintWriter(rendered));
                            assertThat(description, rendered.toString(), not(containsString(original.getMessage())));
                        }
                        verify(result, times(1)).next();
                        verify(result, never()).getString(1);
                        verify(result).close();
                        verify(statement).close();
                        verify(connection).close();
                    }
                }
            }
        }
    }

    /**
     * A metadata failure rejects subsequent row reads and traversal before JDBC access.
     */
    @Test
    void rejectsAccessAfterCaughtMetadataFailure() throws Exception {
        for (boolean physicalName : new boolean[] {false, true}) {
            prepareQuery();
            String description = "Physical column name " + physicalName;
            ResultSetMetaData metadata = result.getMetaData();
            if (physicalName) {
                when(metadata.getColumnLabel(1)).thenReturn("");
                when(metadata.getColumnName(1)).thenThrow(new IllegalArgumentException("Secret name failure."));
            } else {
                when(metadata.getColumnLabel(1)).thenThrow(new IllegalArgumentException("Secret label failure."));
            }
            AtomicReference<IllegalStateException> observed = new AtomicReference<>();
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> client.create("SELECT VALUE")
                    .map(row -> {
                        observed.set(assertThrows(IllegalStateException.class,
                                () -> row.get("VALUE", String.class), description));
                        assertThrows(NullPointerException.class, () -> row.get("VALUE", null), description);
                        assertThrows(IllegalStateException.class, () -> row.get(1, String.class), description);
                        assertThrows(IllegalStateException.class, () -> row.optional("VALUE", String.class), description);
                        return "fallback";
                    }).process(stream -> {
                        Iterator<String> iterator = stream.iterator();
                        assertThrows(IllegalStateException.class, iterator::next, description);
                        assertThrows(IllegalStateException.class, iterator::hasNext, description);
                        assertThrows(IllegalStateException.class, iterator::next, description);
                    }), description);
            assertThat(description, failure, sameInstance(observed.get()));
            verify(metadata, times(1)).getColumnLabel(1);
            verify(metadata, physicalName ? times(1) : never()).getColumnName(1);
            verify(result, times(1)).next();
            verify(result, never()).getString(1);
            verify(result).close();
            verify(statement).close();
            verify(connection).close();
        }
    }

    /**
     * JDK close order and suppression survive explicit close caught by the application.
     */
    @Test
    void retainsCaughtCloseFailuresAcrossPrimitivePipelines() {
        List<Integer> order = new ArrayList<>();
        IllegalStateException first = new IllegalStateException("The first close failed.");
        IllegalArgumentException second = new IllegalArgumentException("The second close failed.");
        assertThat(assertThrows(IllegalStateException.class,
                () -> client.create("SELECT VALUE").map(String.class).process(stream -> {
                    var pipeline = stream.mapToInt(String::length).onClose(() -> {
                        order.add(1);
                        throw first;
                    }).onClose(() -> {
                        order.add(2);
                        throw second;
                    });
                    assertThrows(IllegalStateException.class, pipeline::close);
                })), sameInstance(first));
        assertThat(order, is(List.of(1, 2)));
        assertThat(List.of(first.getSuppressed()), is(List.of(second)));
    }

    /**
     * Validation does not acquire JDBC resources or consume a query terminal.
     */
    @Test
    void validatesNullAndRejectsGeneratedKeysBeforeExecution() throws Exception {
        JdbcClient.Rows<String> rows = client.create("SELECT VALUE").map(String.class);
        assertThrows(NullPointerException.class, () -> rows.process(null));
        rows.process(_ -> { });
        assertThrows(UnsupportedOperationException.class, () -> client.create("INSERT VALUE")
                .generatedKeys().map(row -> row.get(1, String.class)).process(_ -> { }));
        verify(statement, times(1)).execute();
    }

    /**
     * Reservations survive exhaustion and closure without poisoning rejected nested validation.
     */
    @Test
    void reservesTransactionUntilTerminalCleanup() throws Exception {
        when(connection.getAutoCommit()).thenReturn(true, false);
        transactions.transaction(Tx.Type.REQUIRED, () -> {
            client.create("SELECT VALUE").map(String.class).process(stream -> {
                assertThat(stream.count(), is(3L));
                stream.close();
                assertThrows(IllegalStateException.class, () -> client.create("SELECT VALUE").map(String.class).list());
                assertThrows(IllegalStateException.class, () -> transactions.transaction(Tx.Type.NEW, () -> null));
                assertThrows(IllegalStateException.class, () -> transactions.transaction(Tx.Type.UNSUPPORTED, () -> null));
            });
            client.create("SELECT VALUE").map(String.class).list();
            return null;
        });
        verify(connection).commit();
        verify(connection, never()).rollback();
    }

    /**
     * Catching the terminal failure cannot permit the surrounding transaction to commit.
     */
    @Test
    void caughtFailureMarksRollbackWithoutLifecycleFailure() throws Exception {
        when(connection.getAutoCommit()).thenReturn(true, false);
        assertThrows(TxException.class, () -> transactions.transaction(Tx.Type.REQUIRED, () -> {
            assertThrows(DataException.class, () -> client.create("SELECT VALUE").map(_ -> null)
                    .process(stream -> assertThrows(DataException.class, stream::count)));
            client.create("SELECT VALUE").map(String.class).list();
            return null;
        }));
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    /**
     * A fatal cleanup error takes precedence while remaining resources still close.
     */
    @Test
    void preservesFatalCleanupPrecedence() throws Exception {
        AssertionError fatal = new AssertionError("Closing failed fatally.");
        doThrow(fatal).when(statement).close();
        IllegalStateException application = new IllegalStateException("Processing failed.");
        assertThat(assertThrows(AssertionError.class, () -> client.create("SELECT VALUE").map(String.class)
                .process(_ -> {
                    throw application;
                })), sameInstance(fatal));
        verify(connection).close();
    }
    /**
     * Setup failures skip the callback and still close every acquired resource.
     */
    @Test
    void closesAfterSetupFailureAndRejectsWrongChannels() throws Exception {
        when(statement.execute()).thenThrow(new SQLException("Secret execution failure.", "42000"));
        assertThrows(DataException.class, () -> client.create("SELECT VALUE").map(String.class)
                .process(_ -> {
                    throw new AssertionError("The callback must not run.");
                }));
        verify(statement).close();
        verify(connection).close();
        prepareQuery();
        when(statement.execute()).thenReturn(false);
        assertThrows(DataException.class, () -> client.create("SELECT VALUE").map(String.class)
                .process(_ -> {
                    throw new AssertionError("The callback must not run.");
                }));
        verify(statement).close();
    }

    /**
     * Early closure still rejects additional result channels without mapping discarded rows.
     */
    @Test
    void validatesFollowingChannelsWithoutTraversal() throws Exception {
        when(statement.getMoreResults()).thenReturn(true, false);
        assertThrows(DataException.class, () -> client.create("SELECT VALUE").map(_ -> {
            throw new AssertionError("Discarded rows must not be mapped.");
        }).process(_ -> { }));
        verify(result, never()).next();
        verify(statement).close();
        verify(connection).close();
    }

    /**
     * A cleanup failure cannot replace an earlier application failure or prevent later cleanup.
     */
    @Test
    void preservesApplicationIdentityAndSanitizesCleanup() throws Exception {
        IllegalStateException application = new IllegalStateException("The callback failed.");
        doThrow(new SQLException("Secret result close.", "42000")).when(result).close();
        doThrow(new SQLException("Secret statement close.", "42000")).when(statement).close();
        assertThat(assertThrows(IllegalStateException.class, () -> client.create("SELECT VALUE").map(String.class)
                .process(_ -> {
                    throw application;
                })), sameInstance(application));
        verify(connection).close();
        assertThat(application.getSuppressed().length, is(1));
    }

    /**
     * Invalid row arguments remain recoverable, while required SQL NULL permanently fails processing.
     */
    @Test
    void separatesValidationFromRequiredNullFailures() throws Exception {
        client.create("SELECT VALUE").map(row -> {
            assertThrows(IllegalArgumentException.class, () -> row.get(0, String.class));
            assertThrows(NullPointerException.class, () -> row.get(1, null));
            return row.get(1, String.class);
        }).process(stream -> assertThat(stream.count(), is(3L)));
        prepareQuery();
        when(result.getString(1)).thenReturn(null);
        assertThrows(DataException.class, () -> client.create("SELECT VALUE").map(row -> {
            assertThrows(DataException.class, () -> row.get(1, String.class));
            return "fallback";
        }).process(Stream::count));
    }

    /**
     * Failures from buffered stream processing are retained even when traversal itself completed.
     */
    @Test
    void retainsBufferedPipelineFailures() {
        IllegalArgumentException comparison = new IllegalArgumentException("Comparison failed.");
        assertThat(assertThrows(IllegalArgumentException.class, () -> client.create("SELECT VALUE").map(String.class)
                .process(stream -> assertThrows(IllegalArgumentException.class,
                        () -> stream.sorted((_, _) -> {
                            throw comparison;
                        }).toList()))), sameInstance(comparison));
    }

    /**
     * Fatal close handlers take precedence without forming cyclic suppression graphs.
     */
    @Test
    void preservesFatalCloseHandlerPrecedence() {
        IllegalStateException ordinary = new IllegalStateException("Closing failed.");
        AssertionError fatal = new AssertionError("Closing failed fatally.");
        assertThat(assertThrows(AssertionError.class, () -> client.create("SELECT VALUE").map(String.class)
                .process(stream -> stream.onClose(() -> {
                    throw ordinary;
                })
                        .onClose(() -> {
                            throw fatal;
                        }))), sameInstance(fatal));
        assertThat(List.of(fatal.getSuppressed()), is(List.of(ordinary)));
        assertThat(ordinary.getSuppressed().length, is(0));
    }

    @Test
    void distinguishesExplicitCloseFromManagedFailure() throws Exception {
        for (int adapter = 0; adapter < 4; adapter++) {
            for (boolean linked : new boolean[] {false, true}) {
                prepareQuery();
                int selected = adapter;
                String description = "Stream adapter " + adapter + " with a linked failure: " + linked;
                List<Integer> order = new ArrayList<>();
                IllegalStateException first = new IllegalStateException("The first close handler failed.");
                AssertionError fatal = new AssertionError("The second close handler failed.", linked ? first : null);
                AtomicReference<Throwable> explicitFailure = new AtomicReference<>();
                assertThat(description, assertThrows(AssertionError.class,
                        () -> client.create("SELECT VALUE").map(String.class).handle(stream -> {
                            BaseStream<?, ?> pipeline = switch (selected) {
                                case 0 -> stream;
                                case 1 -> stream.mapToInt(String::length);
                                case 2 -> stream.mapToLong(String::length);
                                case 3 -> stream.mapToDouble(String::length);
                                default -> throw new AssertionError(selected);
                            };
                            pipeline.onClose(() -> {
                                order.add(1);
                                throw first;
                            });
                            pipeline.onClose(() -> {
                                order.add(2);
                                pipeline.close();
                                throw fatal;
                            });
                            pipeline.onClose(() -> order.add(3));
                            Throwable observed = null;
                            try {
                                pipeline.close();
                            } catch (RuntimeException | Error failure) {
                                observed = failure;
                            }
                            pipeline.close();
                            explicitFailure.set(observed);
                            return 0;
                        }), description), sameInstance(fatal));
                assertThat(description, explicitFailure.get(), sameInstance(first));
                assertThat(description, List.of(first.getSuppressed()), is(linked ? List.of() : List.of(fatal)));
                assertThat(description, order, is(List.of(1, 2, 3)));
                assertAcyclic(first, Collections.newSetFromMap(new IdentityHashMap<>()), description);
                assertAcyclic(fatal, Collections.newSetFromMap(new IdentityHashMap<>()), description);
                verify(statement).close();
                verify(connection).close();
            }
        }
    }

    @Test
    void retainsProcessingFailureWhenExplicitCloseReportsAnotherFailure() {
        IllegalArgumentException processing = new IllegalArgumentException("Mapping failed.");
        IllegalStateException closing = new IllegalStateException("The first close handler failed.");
        AssertionError fatal = new AssertionError("The second close handler failed.");

        assertThat(assertThrows(AssertionError.class, () -> client.create("SELECT VALUE").<String>map(_ -> {
            throw processing;
        }).process(stream -> {
            stream.onClose(() -> {
                throw closing;
            }).onClose(() -> {
                throw fatal;
            });
            assertThrows(IllegalArgumentException.class, stream::count);
            assertThrows(IllegalStateException.class, stream::close);
        })), sameInstance(fatal));
        assertThat(List.of(closing.getSuppressed()), is(List.of(fatal)));
        assertThat(List.of(fatal.getSuppressed()), is(List.of(processing)));
    }

    /**
     * Existing implementations retain a compatible default and validate null before rejection.
     */
    @Test
    void preservesUnsupportedDefaultForAlternateRows() {
        JdbcClient.Rows<String> rows = new JdbcClient.Rows<>() {
            @Override
            public String one() {
                return "value";
            }

            @Override
            public Optional<String> optional() {
                return Optional.of("value");
            }

            @Override
            public List<String> list() {
                return List.of("value");
            }
        };
        assertThrows(NullPointerException.class, () -> rows.process(null));
        assertThrows(UnsupportedOperationException.class, () -> rows.process(_ -> { }));
        assertThrows(NullPointerException.class, () -> rows.handle(null));
        assertThrows(UnsupportedOperationException.class, () -> rows.handle(Stream::count));
    }

    /**
     * A sorting failure raised by an iterator also crosses the provider processing boundary.
     */
    @Test
    void retainsBufferedIteratorFailures() {
        IllegalArgumentException comparison = new IllegalArgumentException("Comparison failed.");
        assertThat(assertThrows(IllegalArgumentException.class, () -> client.create("SELECT VALUE").map(String.class)
                .process(stream -> {
                    var iterator = stream.sorted((_, _) -> {
                        throw comparison;
                    }).iterator();
                    assertThrows(IllegalArgumentException.class, iterator::hasNext);
                })), sameInstance(comparison));
    }

    /**
     * Caught validation of linked or consumed stages does not become a processing failure.
     */
    @Test
    void keepsCaughtStreamStateValidationRecoverable() {
        AtomicInteger closed = new AtomicInteger();
        client.create("SELECT VALUE").map(String.class).process(stream -> {
            var filtered = stream.filter(_ -> true);
            assertThrows(IllegalStateException.class, stream::count);
            assertThrows(IllegalStateException.class, () -> stream.onClose(closed::incrementAndGet), "Linked stage");
            filtered.onClose(closed::incrementAndGet);
            assertThat(filtered.sequential().count(), is(3L));
            assertThrows(IllegalStateException.class, filtered::count);
            assertThrows(IllegalStateException.class, () -> filtered.onClose(closed::incrementAndGet), "Consumed stage");
        });
        assertThat(closed.get(), is(1));
    }

    /**
     * Cleanup closes a failed channel without retrying result advancement.
     */
    @Test
    void doesNotRetryFailedResultAdvancementDuringCleanup() throws Exception {
        when(statement.getMoreResults()).thenThrow(new SQLException("Secret advancement failure.", "42000"));
        assertThrows(DataException.class, () -> client.create("SELECT VALUE").map(String.class)
                .process(stream -> assertThrows(DataException.class, stream::count)));
        verify(statement, times(1)).getMoreResults();
        verify(result).close();
        verify(statement).close();
        verify(connection).close();
    }

    /**
     * The adapter preserves JDK reduction identities without allowing null mapper results.
     */
    @Test
    void preservesJdkReductionIdentitySemantics() throws Exception {
        client.create("SELECT VALUE").map(String.class).process(stream ->
                assertThat(stream.reduce(null, (_, value) -> value), is("value")));
        prepareQuery();
        client.create("SELECT VALUE").map(String.class).process(stream ->
                assertThat(stream.limit(0).reduce(null, (_, value) -> value, (_, value) -> value), nullValue()));
    }

    /**
     * Buffered processing failures retain their identity even when they resemble iterator exhaustion.
     */
    @Test
    void retainsCaughtNoSuchElementProcessingFailures() throws Exception {
        for (boolean transactional : new boolean[] {false, true}) {
            for (int kind = 0; kind < 4; kind++) {
                prepareQuery();
                int selected = kind;
                String description = "Adapter " + selected + ", transaction " + transactional;
                NoSuchElementException failure = new NoSuchElementException("Buffered processing failed.");
                Runnable operation = () -> client.create("SELECT VALUE").map(String.class).process(stream -> {
                    Iterator<?> iterator = switch (selected) {
                    case 0 -> stream.sorted((_, _) -> {
                        throw failure;
                    }).iterator();
                    case 1 -> stream.mapToInt(String::length).sorted().map(_ -> {
                        throw failure;
                    }).iterator();
                    case 2 -> stream.mapToLong(String::length).sorted().map(_ -> {
                        throw failure;
                    }).iterator();
                    case 3 -> stream.mapToDouble(String::length).sorted().map(_ -> {
                        throw failure;
                    }).iterator();
                    default -> throw new AssertionError();
                    };
                    assertThat(description, assertThrows(NoSuchElementException.class, iterator::next,
                            "Processing failure. " + description),
                            sameInstance(failure));
                });
                if (transactional) {
                    when(connection.getAutoCommit()).thenReturn(true, false);
                    assertThrows(TxException.class, () -> transactions.transaction(Tx.Type.REQUIRED, () -> {
                        assertThat(description, assertThrows(NoSuchElementException.class, operation::run,
                                                         "Terminal failure. " + description),
                                sameInstance(failure));
                        return null;
                    }), description);
                    verify(connection).rollback();
                    verify(connection, never()).commit();
                } else {
                    assertThat(description, assertThrows(NoSuchElementException.class, operation::run,
                                                         "Terminal failure. " + description),
                            sameInstance(failure));
                }
                verify(statement).close();
                verify(connection).close();
            }
        }
    }

    /**
     * Ordinary exhaustion remains recoverable and does not mark a transaction for rollback.
     */
    @Test
    void permitsCaughtIteratorExhaustionForEveryAdapter() throws Exception {
        for (int kind = 0; kind < 4; kind++) {
            prepareQuery();
            int selected = kind;
            String description = "Adapter " + selected;
            when(connection.getAutoCommit()).thenReturn(true, false);
            transactions.transaction(Tx.Type.REQUIRED, () -> {
                client.create("SELECT VALUE").map(String.class).process(stream -> {
                    Iterator<?> iterator = switch (selected) {
                    case 0 -> stream.iterator();
                    case 1 -> stream.mapToInt(String::length).iterator();
                    case 2 -> stream.mapToLong(String::length).iterator();
                    case 3 -> stream.mapToDouble(String::length).iterator();
                    default -> throw new AssertionError();
                    };
                    for (int index = 0; index < 3; index++) {
                        iterator.next();
                    }
                    assertThrows(NoSuchElementException.class, iterator::next, "First access after exhaustion. " + description);
                    assertThrows(NoSuchElementException.class, iterator::next,
                                 "Repeated access after exhaustion. " + description);
                });
                return null;
            });
            verify(connection).commit();
            verify(connection, never()).rollback();
        }
    }

    /**
     * Sorted spliterators preserve natural comparator metadata and can reconstruct JDK streams.
     */
    @Test
    void forwardsSortedSpliteratorComparatorsForEveryAdapter() throws Exception {
        for (int kind = 0; kind < 4; kind++) {
            prepareQuery();
            int selected = kind;
            String description = "Adapter " + selected;
            client.create("SELECT VALUE").map(String.class).process(stream -> {
                switch (selected) {
                case 0 -> {
                    var source = stream.sorted().spliterator();
                    assertThat(description, source.hasCharacteristics(Spliterator.SORTED), is(true));
                    assertThat(description, source.getComparator(), nullValue());
                    assertThat(description, StreamSupport.stream(source, false).count(), is(3L));
                }
                case 1 -> {
                    var source = stream.mapToInt(String::length).sorted().spliterator();
                    assertThat(description, source.getComparator(), nullValue());
                    assertThat(description, StreamSupport.intStream(source, false).count(), is(3L));
                }
                case 2 -> {
                    var source = stream.mapToLong(String::length).sorted().spliterator();
                    assertThat(description, source.getComparator(), nullValue());
                    assertThat(description, StreamSupport.longStream(source, false).count(), is(3L));
                }
                case 3 -> {
                    var source = stream.mapToDouble(String::length).sorted().spliterator();
                    assertThat(description, source.getComparator(), nullValue());
                    assertThat(description, StreamSupport.doubleStream(source, false).count(), is(3L));
                }
                default -> throw new AssertionError();
                }
            });
        }
    }

    private static void assertAcyclic(Throwable failure, Set<Throwable> path, String description) {
        assertThat(description, path, not(hasItem(sameInstance(failure))));
        path.add(failure);
        if (failure.getCause() != null) {
            assertAcyclic(failure.getCause(), path, description + " cause");
        }
        for (Throwable suppressed : failure.getSuppressed()) {
            assertAcyclic(suppressed, path, description + " suppressed");
        }
        path.remove(failure);
    }
}
