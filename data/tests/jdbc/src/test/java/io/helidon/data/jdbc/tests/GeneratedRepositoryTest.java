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

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.JDBCType;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.sql.DataSource;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.config.spi.ConfigNode;
import io.helidon.data.DataException;
import io.helidon.data.jdbc.JdbcClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GeneratedRepositoryTest {

    /**
     * Proves generated {@code int} update methods preserve overflow instead of
     * silently narrowing the JDBC long update count.
     */
    @Test
    void convertsUpdateCountExactly() {
        JdbcClient client = mock(JdbcClient.class);
        JdbcClient.Statement statement = mock(JdbcClient.Statement.class);
        when(client.create(anyString())).thenReturn(statement);
        when(statement.bind(anyInt(), any())).thenReturn(statement);
        when(statement.execute()).thenReturn(42L, Long.MAX_VALUE);
        OverflowRepository repository = new OverflowRepository__Jdbc(client);

        assertThat(repository.rename("updated", 1), is(42));
        assertThrows(ArithmeticException.class, () -> repository.rename("overflow", 1));
    }

    /**
     * Proves application mapper names cannot become Java keywords or replace
     * constructor parameters owned by JDBC client selection.
     *
     * @throws Exception when the compiler output cannot be inspected
     */
    @Test
    void generatesCollisionSafeMapperDependencyNames() throws Exception {
        String source = generatedSource(MapperNameCollisionRepository.class);

        assertThat(source, containsString("private final JdbcClient.RowMapper<String> classRowMapper;"));
        assertThat(source, containsString("private final JdbcClient.RowMapper<String> namedJdbcClientRowMapper;"));
        assertThat(source, containsString("private final JdbcClient.RowMapper<String> explicitRowMapper;"));
        assertThat(source, containsString("MapperNameCollisionRepository.ExplicitRowMapper explicitRowMapper"));
        assertThat(source, not(containsString("explicitRowMapperRowMapper")));
        assertThat(source, containsString("JdbcClient.RowMapper<MapperNameCollisionRepository.Box<String>> "
                                                  + "boxRowMapper;"));
        assertThat(source, containsString("JdbcClient.RowMapper<MapperNameCollisionRepository.Box<Integer>> "
                                                  + "boxRowMapper2;"));
        assertThat(source, containsString("@Service.Named(\"mapper-name-collision\")"));
        assertThat(source, not(containsString("Optional<JdbcClient>")));
        assertThat(source, not(containsString("Supplier<JdbcClient>")));
        assertThat(source, not(containsString(".orElseGet(")));
    }

    /**
     * Proves implicit record mappers are shared only when their complete mapped types are equal.
     *
     * @throws Exception when the compiler output cannot be inspected
     */
    @Test
    void reusesRecordMappersByResolvedType() throws Exception {
        String source = generatedSource(RecordMapperReuseRepository.class);

        assertThat(source.split("RowMapper<RecordMapperReuseRepository.Projection<String>> MAPPER_", -1).length - 1,
                   is(1));
        assertThat(source.split("\\.map\\(MAPPER_STRING_VALUE\\)", -1).length - 1, is(2));
        assertThat(source, not(containsString("MAPPER_OPTIONAL_STRING_VALUE")));
        assertThat(source.split("RowMapper<RecordMapperReuseRepository.Projection<Integer>> MAPPER_", -1).length - 1,
                   is(1));
        assertThat(source,
                   containsString("new RecordMapperReuseRepository.Projection<>("
                                          + "row.get(\"value\", String.class))"));
        assertThat(source,
                   containsString("new RecordMapperReuseRepository.Projection<>("
                                          + "row.get(\"value\", Integer.class))"));
    }

    /**
     * Proves an inherited generic repository method resolves a parameterized
     * record component before mapper source is emitted.
     *
     * @throws Exception when the compiler output cannot be inspected
     */
    @Test
    void resolvesInheritedParameterizedRecordComponents() throws Exception {
        String source = generatedSource(GenericHierarchyRepository.class);

        assertThat(source, containsString("JdbcClient.RowMapper<GenericProjection<String>>"));
        assertThat(source,
                   containsString("new GenericProjection<>(row.get(\"value\", String.class))"));
    }

    /**
     * Proves overload signatures and lossy constant normalization cannot produce duplicate generated fields,
     * including when one overload is inherited. Compilation of the fixture independently proves the emitted
     * identifiers are valid Java.
     *
     * @throws Exception when the compiler output cannot be inspected
     */
    @Test
    void generatesCollisionSafeMethodFieldNames() throws Exception {
        String source = generatedSource(GeneratedNameCollisionRepository.class);

        assertThat(source, containsString("SQL_FIND_VALUE = \"SELECT ?\""));
        assertThat(source, containsString("SQL_FIND_VALUE_1 = \"SELECT ?\""));
        assertThat(source, containsString("SQL_FIND_VALUE_2 = \"SELECT ?\""));
        assertThat(source, containsString("SQL_INHERITED_VALUE = \"SELECT ?\""));
        assertThat(source, containsString("SQL_INHERITED_VALUE_1 = \"SELECT ?\""));
    }

    /**
     * Proves a repository requesting more than ten key columns emits one
     * fluent {@code addColumn} call per name and no size-limited collection
     * construction in generated source.
     *
     * @throws Exception when the compiler output cannot be inspected
     */
    @Test
    void emitsEveryWideGeneratedKeyColumnAsAFluentCall() throws Exception {
        String source = generatedSource(WideGeneratedKeyRepository.class);

        assertThat(source.split("\\.addColumn\\(", -1).length - 1, is(11));
        for (int index = 1; index <= 11; index++) {
            assertThat(source, containsString(".addColumn(\"KEY_%02d\")".formatted(index)));
        }
        assertThat(source, not(containsString("List.of(")));
        assertThat(source, not(containsString("new String[]")));
    }

    /**
     * Colliding mapper fields and output locals preserve their projections while inputs remain bound values.
     */
    @Test
    void executesCollidingCallableMappers() {
        JdbcClient client = mock(JdbcClient.class);
        JdbcClient.Statement statement = mock(JdbcClient.Statement.class);
        JdbcClient.Call call = mock(JdbcClient.Call.class);
        JdbcClient.CallResult result = mock(JdbcClient.CallResult.class);
        JdbcClient.Row row = mock(JdbcClient.Row.class);
        JdbcClient.Rows<?> rows = mock(JdbcClient.Rows.class);
        when(client.create(anyString())).thenReturn(statement);
        when(statement.call()).thenReturn(call);
        when(call.map(any())).thenAnswer(invocation -> {
            JdbcClient.CallMapper<?> mapper = invocation.getArgument(0);
            return mapper.map(result);
        });
        when(result.get("count", Integer.class)).thenReturn(0);
        when(row.get("id", Integer.class)).thenReturn(42);
        when(row.get("value", String.class)).thenReturn("ordinary");
        when(result.cursor(anyString(), any())).thenAnswer(invocation -> {
            JdbcClient.RowMapper<?> mapper = invocation.getArgument(1);
            doReturn(List.of(mapper.map(row))).when(rows).list();
            return rows;
        });
        when(statement.map(ArgumentMatchers.<JdbcClient.RowMapper<Object>>any())).thenAnswer(invocation -> {
            JdbcClient.RowMapper<?> mapper = invocation.getArgument(0);
            doReturn(mapper.map(row)).when(rows).one();
            return rows;
        });
        CallableMapperCollisionRepository repository = new CallableMapperCollisionRepository__Jdbc(client);
        var expected = new CallableMapperCollisionRepository.Outputs(
                List.of(new CallableMapperCollisionRepository.Projection(42)), 0);

        assertThat(repository.aggregate("bound input", "base", "second", "fourth"), is(expected));
        InOrder outputReads = inOrder(result);
        outputReads.verify(result).skipRemainingResults();
        outputReads.verify(result).get("count", Integer.class);
        outputReads.verify(result).cursor(eq("rows"), any());
        assertThat(repository.reused("reused input"), is(expected));
        assertThat(repository.aggregate_OUTPUT_0("query input"),
                   is(new CallableMapperCollisionRepository.Other("ordinary")));
        verify(statement).bind(1, "bound input");
        verify(statement).bind(2, "base");
        verify(statement).bind(3, "second");
        verify(statement).bind(4, "fourth");
        verify(statement).bind(1, "reused input");
        verify(statement).bind(1, "query input");
    }

    /**
     * Reads source emitted by annotation processing for a repository fixture.
     *
     * @param repositoryType repository interface
     * @return generated repository source
     * @throws Exception when the compiler output cannot be located or read
     */
    private static String generatedSource(Class<?> repositoryType) throws Exception {
        Path testClasses = Path.of(GeneratedRepositoryTest.class.getProtectionDomain()
                                           .getCodeSource()
                                           .getLocation()
                                           .toURI());
        Path generatedSource = testClasses.getParent()
                .resolve("generated-sources/annotations")
                .resolve(repositoryType.getName().replace('.', '/') + "__Jdbc.java");
        return Files.readString(generatedSource);
    }

    @Nested
    class CallableValidation {
        private JdbcClient client;
        private JdbcClient.Statement statement;
        private JdbcClient.Call call;
        private JdbcClient.CallResult result;
        private CallableRepository repository;

        @BeforeEach
        void setUp() {
            client = mock(JdbcClient.class);
            statement = mock(JdbcClient.Statement.class);
            call = mock(JdbcClient.Call.class);
            result = mock(JdbcClient.CallResult.class);
            when(client.create(anyString())).thenReturn(statement);
            when(statement.call()).thenReturn(call);
            when(call.map(any())).thenAnswer(invocation -> {
                JdbcClient.CallMapper<?> mapper = invocation.getArgument(0);
                return mapper.map(result);
            });
            repository = new CallableRepository__Jdbc(client);
        }

        @Test
        void bindsTypedNullWithInheritedNames() throws Exception {
            DataSource source = mock(DataSource.class);
            Connection connection = mock(Connection.class);
            CallableStatement callable = mock(CallableStatement.class);
            when(source.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(true);
            when(connection.prepareCall(anyString())).thenReturn(callable);
            when(callable.getLargeUpdateCount()).thenReturn(-1L);
            when(callable.getInt(1)).thenReturn(42);
            JdbcClient nativeClient = JdbcClient.builder().dataSource(source).build();
            CallableRepository inherited = new CallableRepository_Inherited__Jdbc(nativeClient);
            NullPointerException failure = assertThrows(NullPointerException.class, () -> inherited.consume("input", null));
            assertThat(failure.getMessage(), is("The callable callback must not be null."));
            verify(source, never()).getConnection();
            assertThat(inherited.scalar(null), is(42));
            verify(callable).registerOutParameter(1, JDBCType.INTEGER.getVendorTypeNumber());
            verify(callable).setNull(2, JDBCType.INTEGER.getVendorTypeNumber());
            verify(callable).execute();
            verify(callable).close();
            verify(connection).close();
        }

        /**
         * Generated scalar and record mappings select JDBC getters from explicit output registrations.
         */
        @Test
        void readsNationalCharacterOutputs() throws Exception {
            for (String shape : List.of("required", "optional", "record")) {
                for (boolean sqlNull : new boolean[] {false, true}) {
                    String description = shape + " SQL NULL=" + sqlNull;
                    String expected = sqlNull ? null : "caf\u00e9 \u6f22\u5b57  ";
                    DataSource source = mock(DataSource.class);
                    Connection connection = mock(Connection.class);
                    CallableStatement callable = mock(CallableStatement.class);
                    when(source.getConnection()).thenReturn(connection);
                    when(connection.getAutoCommit()).thenReturn(true);
                    when(connection.prepareCall(anyString())).thenReturn(callable);
                    when(callable.getLargeUpdateCount()).thenReturn(-1L);
                    when(callable.getNString(1)).thenReturn(expected);
                    when(callable.getString(1)).thenThrow(new SQLException("The ordinary character getter must not run."));
                    when(callable.wasNull()).thenReturn(sqlNull);
                    JdbcClient nativeClient = JdbcClient.builder().dataSource(source).build();
                    CallableRepository national = new CallableRepository__Jdbc(nativeClient);
                    switch (shape) {
                    case "required" -> {
                        if (sqlNull) {
                            assertThrows(IllegalArgumentException.class, national::national, description);
                        } else {
                            assertThat(description, national.national(), is(expected));
                        }
                        verify(callable, times(1).description(description))
                                .registerOutParameter(1, JDBCType.NCHAR.getVendorTypeNumber());
                    }
                    case "optional" -> {
                        assertThat(description, national.optionalNational(), is(Optional.ofNullable(expected)));
                        verify(callable, times(1).description(description))
                                .registerOutParameter(1, JDBCType.NVARCHAR.getVendorTypeNumber());
                    }
                    case "record" -> {
                        when(callable.getString(2)).thenReturn("ordinary");
                        when(callable.wasNull()).thenReturn(false, sqlNull);
                        assertThat(description, national.nationalAggregate(),
                                   is(new CallableRepository.TypedOutputs("ordinary", Optional.ofNullable(expected))));
                        verify(callable, times(1).description(description))
                                .registerOutParameter(2, JDBCType.VARCHAR.getVendorTypeNumber());
                        verify(callable, times(1).description(description))
                                .registerOutParameter(1, JDBCType.LONGNVARCHAR.getVendorTypeNumber());
                        verify(callable, times(1).description(description)).getString(2);
                        verify(callable, never().description(description)).getNString(2);
                    }
                    default -> throw new AssertionError("The generated output shape " + shape + " is unknown.");
                    }
                    verify(callable, times(1).description(description)).getNString(1);
                    verify(callable, never().description(description)).getString(1);
                    verify(callable, never().description(description)).getObject(anyInt());
                    verify(callable, times(1).description(description)).execute();
                    verify(callable, times(1).description(description)).close();
                    verify(connection, times(1).description(description)).close();
                }
            }
        }

        @Test
        void usesConfiguredBridgeWithInheritedNames() throws Exception {
            for (boolean reordered : List.of(false, true)) {
                String sql = reordered ? "{call typed_reordered(?, ?)}" : "{call typed(?, ?)}";
                int valuePosition = reordered ? 2 : 1;
                int labelPosition = reordered ? 1 : 2;
                Config config = reordered
                        ? Config.just(ConfigSources.create(Map.of("application.call", "{call typed_reordered(:label, :value)}")))
                        : Config.empty();
                DataSource source = mock(DataSource.class);
                Connection connection = mock(Connection.class);
                CallableStatement callable = mock(CallableStatement.class);
                when(source.getConnection()).thenReturn(connection);
                when(connection.getAutoCommit()).thenReturn(true);
                when(connection.prepareCall(sql)).thenReturn(callable);
                when(callable.getLargeUpdateCount()).thenReturn(-1L);
                when(callable.getString(labelPosition)).thenReturn("selected");
                JdbcClient nativeClient = JdbcClient.builder().dataSource(source).build();
                CallableRepository.ConfiguredBridge configured =
                        new CallableRepository_ConfiguredBridge__Jdbc(nativeClient, config);
                verify(source, never()).getConnection();

                assertThat(sql, configured.typed("before", null), is(new CallableRepository.TypedOutputs("selected",
                                                                                                       Optional.empty())));

                InOrder order = inOrder(connection, callable);
                order.verify(connection).prepareCall(sql);
                order.verify(callable).registerOutParameter(labelPosition, JDBCType.VARCHAR.getVendorTypeNumber());
                order.verify(callable).registerOutParameter(valuePosition, JDBCType.CHAR.getVendorTypeNumber());
                if (reordered) {
                    order.verify(callable).setObject(labelPosition, "before", JDBCType.VARCHAR.getVendorTypeNumber());
                    order.verify(callable).setNull(valuePosition, JDBCType.CHAR.getVendorTypeNumber());
                } else {
                    order.verify(callable).setNull(valuePosition, JDBCType.CHAR.getVendorTypeNumber());
                    order.verify(callable).setObject(labelPosition, "before", JDBCType.VARCHAR.getVendorTypeNumber());
                }
                order.verify(callable).execute();
                order.verify(callable).getString(labelPosition);
                order.verify(callable).getString(valuePosition);
                order.verify(callable).close();
                order.verify(connection).close();
                verify(callable).execute();
            }
        }

        @Test
        void rejectsNonScalarConfiguredCallBeforeJdbc() throws Exception {
            DataSource source = mock(DataSource.class);
            JdbcClient nativeClient = JdbcClient.builder().dataSource(source).build();
            for (Config.Type type : List.of(Config.Type.OBJECT, Config.Type.LIST)) {
                ConfigNode node = type == Config.Type.OBJECT
                        ? ConfigNode.ObjectNode.simple("nested", "private-value")
                        : ConfigNode.ListNode.builder().addValue("private-value").build();
                Config config = Config.just(ConfigSources.create(ConfigNode.ObjectNode.builder()
                                                                         .addNode("application.call", node)
                                                                         .build()));
                assertThat(type.name(), config.get("application.call").type(), is(type));
                DataException failure = assertThrows(DataException.class,
                                                     () -> new CallableRepository_ConfiguredBridge__Jdbc(nativeClient, config),
                                                     type.name());
                assertThat(type.name(), failure.getMessage(), is("The configured SQL must be a scalar value."));
            }
            verify(source, never()).getConnection();
        }

        /**
         * Inherited qualifiers cannot alter direct result selection or cleanup after a failed row read.
         */
        @Test
        void mapsDirectResultsWithInheritedNames() throws Exception {
            for (boolean failRead : List.of(false, true)) {
                String description = "failRead=" + failRead;
                DataSource source = mock(DataSource.class);
                Connection connection = mock(Connection.class);
                CallableStatement callable = mock(CallableStatement.class);
                ResultSet rows = mock(ResultSet.class);
                ResultSetMetaData metadata = mock(ResultSetMetaData.class);
                when(source.getConnection()).thenReturn(connection);
                when(connection.getAutoCommit()).thenReturn(true);
                when(connection.prepareCall(anyString())).thenReturn(callable);
                when(callable.getLargeUpdateCount()).thenReturn(3L, -1L);
                when(callable.getMoreResults(Statement.CLOSE_CURRENT_RESULT)).thenReturn(true, false);
                when(callable.getResultSet()).thenReturn(rows);
                when(rows.getMetaData()).thenReturn(metadata);
                when(metadata.getColumnCount()).thenReturn(1);
                when(rows.next()).thenReturn(true, false);
                if (failRead) {
                    when(rows.getString(1)).thenThrow(new SQLException("The row read failed."));
                } else {
                    when(rows.getString(1)).thenReturn("mapped");
                }
                JdbcClient nativeClient = JdbcClient.builder().dataSource(source).build();
                CallableRepository inherited = new CallableRepository_Inherited__Jdbc(nativeClient);

                if (failRead) {
                    assertThrows(DataException.class, () -> inherited.direct("input"), description);
                } else {
                    assertThat(description, inherited.direct("input"), is(Optional.of("mapped")));
                }

                verify(callable).setString(1, "input");
                verify(callable).execute();
                verify(rows).getString(1);
                verify(rows).close();
                verify(callable).close();
                verify(connection).close();
            }
        }

        @Test
        void rejectsMissingDirectResultWithInheritedNames() {
            repository = new CallableRepository_Inherited__Jdbc(client);
            when(result.resultKind()).thenReturn(JdbcClient.CallResultKind.UPDATE_COUNT, JdbcClient.CallResultKind.END,
                                                 JdbcClient.CallResultKind.END);

            DataException failure = assertThrows(DataException.class, () -> repository.direct("input"));

            assertThat(failure.getMessage(), is("The callable statement returned no direct rows."));
            verify(result).next();
            verify(result, never()).rows(any());
            verify(call).map(any());
        }

        /**
         * A custom provider cannot bypass explicit validation of a generated callable callback argument.
         */
        @Test
        void rejectsNullCallableResultAtCallbackEntry() {
            for (boolean collision : List.of(false, true)) {
                repository = collision ? new CallableRepository_Inherited__Jdbc(client) : new CallableRepository__Jdbc(client);
                doAnswer(invocation -> {
                    JdbcClient.CallMapper<?> mapper = invocation.getArgument(0);
                    return mapper.map(null);
                }).when(call).map(any());

                NullPointerException failure = assertThrows(NullPointerException.class,
                        () -> repository.scalar(1), "collision=" + collision);

                assertThat("collision=" + collision, failure.getMessage(), is("The callable result must not be null."));
            }
        }

        /**
         * Scalar mapping validates the row before attempting a direct result read.
         */
        @Test
        void rejectsNullDirectScalarRowAtCallbackEntry() {
            for (boolean collision : List.of(false, true)) {
                repository = collision ? new CallableRepository_Inherited__Jdbc(client) : new CallableRepository__Jdbc(client);
                when(result.resultKind()).thenReturn(JdbcClient.CallResultKind.ROWS);
                doAnswer(invocation -> {
                    JdbcClient.RowMapper<?> mapper = invocation.getArgument(0);
                    return mapper.map(null);
                }).when(result).rows(any());

                NullPointerException failure = assertThrows(NullPointerException.class,
                        () -> repository.direct("input"), "collision=" + collision);

                assertThat("collision=" + collision, failure.getMessage(), is("The current row must not be null."));
            }
        }

        /**
         * Optional cursor mapping uses the same explicit scalar row boundary as direct results.
         */
        @Test
        void rejectsNullCursorScalarRowAtCallbackEntry() {
            for (boolean collision : List.of(false, true)) {
                repository = collision ? new CallableRepository_Inherited__Jdbc(client) : new CallableRepository__Jdbc(client);
                doAnswer(invocation -> {
                    JdbcClient.RowMapper<?> mapper = invocation.getArgument(1);
                    return mapper.map(null);
                }).when(result).optionalCursor(anyString(), any());

                NullPointerException failure = assertThrows(NullPointerException.class,
                        () -> repository.cursor("input"), "collision=" + collision);

                assertThat("collision=" + collision, failure.getMessage(), is("The current row must not be null."));
            }
        }

        @Test
        void mapsNullableScalarCursorsInSingleInheritedAndAggregateOutputs() {
            JdbcClient.Row row = mock(JdbcClient.Row.class);
            JdbcClient.Rows<?> rows = mock(JdbcClient.Rows.class);
            when(row.get(1, Integer.class)).thenThrow(new DataException("The result column contains SQL NULL."));
            when(result.get("value", Integer.class)).thenReturn(7);
            when(result.cursor(anyString(), any())).thenAnswer(invocation -> {
                JdbcClient.RowMapper<?> mapper = invocation.getArgument(1);
                doReturn(Optional.of(mapper.map(row))).when(rows).optional();
                return rows;
            });

            for (boolean collision : List.of(false, true)) {
                repository = collision ? new CallableRepository_Inherited__Jdbc(client) : new CallableRepository__Jdbc(client);
                for (Optional<Integer> value : List.of(Optional.<Integer>empty(), Optional.of(42))) {
                    String description = "collision=" + collision + ", value=" + value;
                    when(row.optional(1, Integer.class)).thenReturn(value);
                    assertThat(description, repository.scalarCursor(), is(value));
                    assertThat(description, repository.inheritedCursor(), is(value));
                    assertThat(description, repository.nullableAggregate(), is(new CallableRepository.NullableOutputs(7, value)));
                }
            }
            doReturn(Optional.empty()).when(rows).optional();
            doReturn(rows).when(result).cursor(anyString(), any());
            assertThat(repository.scalarCursor(), is(Optional.empty()));
            verify(row, never()).get(1, Integer.class);
        }

        /**
         * An output record cursor validates its row before reading any record component.
         */
        @Test
        void rejectsNullCursorRecordRowAtCallbackEntry() {
            for (boolean collision : List.of(false, true)) {
                repository = collision ? new CallableRepository_Inherited__Jdbc(client) : new CallableRepository__Jdbc(client);
                when(result.get("value", Integer.class)).thenReturn(1);
                doAnswer(invocation -> {
                    JdbcClient.RowMapper<?> mapper = invocation.getArgument(1);
                    return mapper.map(null);
                }).when(result).cursor(anyString(), any());

                NullPointerException failure = assertThrows(NullPointerException.class,
                        () -> repository.aggregate(1), "collision=" + collision);

                assertThat("collision=" + collision, failure.getMessage(), is("The current row must not be null."));
            }
        }

        /**
         * The shared record mapper also validates rows supplied to an ordinary query callback.
         */
        @Test
        void rejectsNullQueryRecordRowAtCallbackEntry() {
            for (boolean collision : List.of(false, true)) {
                doAnswer(invocation -> {
                    JdbcClient.RowMapper<?> mapper = invocation.getArgument(0);
                    return mapper.map(null);
                }).when(statement).map(ArgumentMatchers.<JdbcClient.RowMapper<Object>>any());
                RecordMapperReuseRepository queryRepository = collision ? new CallableRepository_InheritedRecord__Jdbc(client)
                        : new RecordMapperReuseRepository__Jdbc(client);

                NullPointerException failure = assertThrows(NullPointerException.class,
                        queryRepository::stringValue, "collision=" + collision);

                assertThat("collision=" + collision, failure.getMessage(), is("The current row must not be null."));
            }
        }
    }
}
