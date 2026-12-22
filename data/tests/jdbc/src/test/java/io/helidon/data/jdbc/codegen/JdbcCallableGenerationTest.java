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
package io.helidon.data.jdbc.codegen;

import java.io.IOException;
import java.io.Writer;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.JDBCType;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.stream.IntStream;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.sql.DataSource;

import io.helidon.builder.api.RuntimeType;
import io.helidon.codegen.apt.AptProcessor;
import io.helidon.codegen.testing.TestCompiler;
import io.helidon.common.Generated;
import io.helidon.common.mapper.OptionalValue;
import io.helidon.common.types.TypeName;
import io.helidon.config.Config;
import io.helidon.data.Data;
import io.helidon.data.codegen.DataGeneratorProvider;
import io.helidon.data.codegen.common.RepositoryCodegenProvider;
import io.helidon.data.jdbc.JdbcClient;
import io.helidon.service.registry.Service;
import io.helidon.transaction.Tx;

import org.junit.jupiter.api.Test;

import static java.util.stream.Collectors.joining;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.text.StringContainsInOrder.stringContainsInOrder;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdbcCallableGenerationTest {

    /**
     * A sibling application type must not replace a scalar class used by a generated callable method.
     */
    @Test
    void resolvesScalarClassesDespiteSiblingTypes() throws Exception {
        for (boolean configured : List.of(false, true)) {
            String sql = configured ? "${application.call:{? = call read_value()}}" : "{? = call read_value()}";
            TestCompiler.Result result = compiler().addSource("example/Repository.java", """
                    package example;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    import java.sql.JDBCType;
                    class Integer { }
                    class Byte { }
                    interface Names { Object java = new Object(); }
                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository extends Names {
                        @Jdbc.Statement("%1$s") @Jdbc.OutParameter
                        int scalar();
                        @Jdbc.Statement("%1$s") @Jdbc.OutParameter
                        java.lang.Integer boxed();
                        @Jdbc.Statement("%1$s") @Jdbc.OutParameter
                        java.util.Optional<java.lang.Integer> optional();
                        @Jdbc.Statement("%1$s") @Jdbc.OutParameter
                        byte tiny();
                        @Jdbc.Statement("{call bundle(:count, :rows)}")
                        @Jdbc.OutParameter("count")
                        @Jdbc.OutParameter(value = "rows", type = JDBCType.REF_CURSOR)
                        Outputs aggregate();
                        @Jdbc.Statement("{? = call read_cursor()}")
                        @Jdbc.OutParameter(type = JDBCType.REF_CURSOR)
                        int cursor();
                        @Jdbc.Statement("SELECT 1")
                        @Jdbc.Execution(Jdbc.ExecutionType.QUERY)
                        int ordinary();
                        record Outputs(int count, java.util.List<java.lang.Integer> rows) { }
                    }
                    """.formatted(sql)).addSource("example/Driver.java", """
                    package example;
                    import io.helidon.config.Config;
                    import io.helidon.data.jdbc.JdbcClient;
                    public final class Driver implements java.util.function.IntSupplier {
                        private final Repository repository;
                        public Driver(JdbcClient client) {
                            repository = new Repository__Jdbc(client%1$s);
                        }
                        public int getAsInt() {
                            return repository.scalar() + repository.boxed() + repository.optional().orElseThrow()
                                    + repository.tiny();
                        }
                    }
                    """.formatted(configured ? ", Config.empty()" : "")).build().compile();
            String description = "configured=" + configured;
            assertThat(description + ": " + result.diagnostics(), result.success(), is(true));
            DataSource source = mock(DataSource.class);
            Connection connection = mock(Connection.class);
            CallableStatement statement = mock(CallableStatement.class);
            when(source.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(true);
            when(connection.prepareCall(anyString())).thenReturn(statement);
            when(statement.getLargeUpdateCount()).thenReturn(-1L);
            when(statement.getInt(1)).thenReturn(42);
            when(statement.getObject(1)).thenReturn(7);
            when(statement.getShort(1)).thenThrow(new SQLException("The SMALLINT getter must not run."));
            JdbcClient client = JdbcClient.create(builder -> builder.dataSource(source));
            try (URLClassLoader loader = new URLClassLoader(new URL[] {result.classOutput().toUri().toURL()},
                                                           getClass().getClassLoader())) {
                IntSupplier driver = loader.loadClass("example.Driver").asSubclass(IntSupplier.class)
                        .getConstructor(JdbcClient.class).newInstance(client);
                assertThat(description, driver.getAsInt(), is(133));
            }
            verify(statement, times(3).description(description)).registerOutParameter(1, JDBCType.INTEGER.getVendorTypeNumber());
            verify(statement, times(1).description(description)).registerOutParameter(1, JDBCType.TINYINT.getVendorTypeNumber());
            verify(source, times(4).description(description)).getConnection();
            verify(statement, times(4).description(description)).close();
            verify(connection, times(4).description(description)).close();
        }
        for (boolean cursor : List.of(false, true)) {
            TestCompiler.Result result = compiler().addSource("example/Repository.java", """
                    package example;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    import java.sql.JDBCType;
                    class Integer { }
                    class Byte { }
                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository {
                        @Jdbc.Statement("%1$s")
                        %2$s
                        Row value();
                        @Jdbc.Statement("SELECT VALUE, TINY FROM ITEMS")
                        Row ordinary();
                        record Row(int value, byte tiny) { }
                    }
                    """.formatted(cursor ? "{? = call read_cursor()}" : "{call read_rows()}",
                                  cursor ? "@Jdbc.OutParameter(type = JDBCType.REF_CURSOR)"
                                          : "@Jdbc.Execution(Jdbc.ExecutionType.CALL)")).build().compile();
            assertThat("record cursor=" + cursor + ": " + result.diagnostics(), result.success(), is(true));
        }
    }

    @Test
    void rejectsInvalidOutputMarkerNames() {
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("${application.sql.call}")
                @Jdbc.OutParameter("bad-name")
                int read();
                """);
        assertThat(result.diagnostics().toString(), containsString("must follow SQL marker naming rules"));
        TestCompiler.Result valid = compile("""
                @Jdbc.Statement("{call routine(:résultat)}")
                @Jdbc.OutParameter("résultat")
                int read();
                """);
        assertThat(valid.diagnostics().toString(), valid.success(), is(true));
    }

    @Test
    void compilesCommentedCallableReturns() {
        for (String prefix : List.of("/* routine ? :hidden */ ", "-- routine ? :hidden\\n")) {
            for (boolean configured : List.of(false, true)) {
                String sql = prefix + "{? = call routine(:input)}";
                if (configured) {
                    sql = "${application.call:" + sql + "}";
                }
                TestCompiler.Result result = compile("""
                        @Jdbc.Statement("%s")
                        @Jdbc.OutParameter
                        int value(int input);
                        @Jdbc.Statement("SELECT routine(?)")
                        @Jdbc.Execution(Jdbc.ExecutionType.QUERY)
                        int ordinary(int input);
                        """.formatted(sql));
                assertThat(sql + ": " + result.diagnostics(), result.success(), is(true));
                TestCompiler.Result invalid = compile("""
                        @Jdbc.Statement("%s")
                        @Jdbc.OutParameter("output")
                        int value(int input);
                        """.formatted(sql.replace("? = call", ":output = call")));
                assertThat(sql, invalid.diagnostics().toString(), containsString("return must use a positional marker"));
            }
        }
    }

    @Test
    void compilesOrdinaryRecordProjections() {
        for (int width : List.of(1, 32, 128)) {
            StringBuilder components = new StringBuilder();
            for (int index = 0; index < width; index++) {
                if (index > 0) {
                    components.append(", ");
                }
                components.append("int value").append(index);
            }
            StringBuilder methods = new StringBuilder();
            for (int index = 0; index < 4; index++) {
                methods.append("@Jdbc.Statement(\"SELECT * FROM ITEMS\") List<Projection> query")
                        .append(index).append("();\n");
            }
            methods.append("record Projection(").append(components).append(") { }");
            TestCompiler.Result result = compile(methods.toString());
            assertThat("width=" + width + ": " + result.diagnostics(), result.success(), is(true));
        }
    }

    @Test
    void compilesWideCallableOutputRecords() throws IOException {
        for (int width : List.of(2, 32, 128)) {
            String components = IntStream.range(0, width).mapToObj(index -> "int value" + index).collect(joining(", "));
            String declarations = IntStream.range(0, width)
                    .mapToObj(index -> "@Jdbc.OutParameter(\"value" + (width - index - 1) + "\")")
                    .collect(joining("\n"));
            String markers = IntStream.range(0, width).mapToObj(index -> ":value" + index).collect(joining(", "));
            for (boolean collision : List.of(false, true)) {
                String parameters = collision ? "String __helidonOutput, String __helidonOutput2, String __helidonOutput4" : "";
                String inputs = collision ? ":__helidonOutput, :__helidonOutput2, :__helidonOutput4, " : "";
                String sql = "{call routine(" + inputs + markers + ")}";
                List<String> locals = IntStream.rangeClosed(1, width + (collision ? 3 : 0))
                        .filter(index -> !collision || index != 1 && index != 2 && index != 4)
                        .mapToObj(index -> index == 1 ? "__helidonOutput" : "__helidonOutput" + index)
                        .toList();
                for (boolean configured : List.of(false, true)) {
                    String statement = configured ? "${application.call:" + sql + "}" : sql;
                    String description = "width=" + width + ", collision=" + collision + ", configured=" + configured;
                    TestCompiler.Result result = compile("""
                            @Jdbc.Statement("%s")
                            %s
                            Outputs aggregate(%s);
                            record Outputs(%s) { }
                            """.formatted(statement, declarations, parameters, components));
                    assertThat(description + ": " + result.diagnostics(), result.success(), is(true));
                    String generated = Files.readString(result.sourceOutput().resolve("example/Repository__Jdbc.java"));
                    assertThat(description, generated, containsString("Outputs(" + String.join(", ", locals) + ")"));
                }
            }
        }
    }

    @Test
    void rejectsNamedReturnSlots() {
        for (String sql : List.of("{:total = call routine()}", "${application.sql.call:{ :total=CALL routine()}}")) {
            TestCompiler.Result result = compile("""
                    @Jdbc.Statement("%s")
                    @Jdbc.OutParameter("total")
                    int read();
                    """.formatted(sql));
            assertThat(sql, result.diagnostics().toString(), containsString("return must use a positional marker"));
        }
    }

    @Test
    void generatesOrdinaryPreparationForQueriesAndUpdates() throws IOException {
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("${application.query}")
                @Jdbc.Execution(Jdbc.ExecutionType.QUERY)
                int query(@Data.Param("return") int value, int input);

                @Jdbc.Statement("${application.update}")
                @Jdbc.Execution(Jdbc.ExecutionType.UPDATE)
                void update(@Data.Param("return") int value, int input);
                """);
        assertThat(result.diagnostics().toString(), result.success(), is(true));
        String generated = Files.readString(result.sourceOutput().resolve("example/Repository__Jdbc.java"));
        for (String field : List.of("SQL_QUERY", "SQL_UPDATE")) {
            assertThat(generated, containsString("this." + field + " = GeneratedJdbcData.prepareStatement(jdbcClient, data__sql, "
                                                        + "List.of(\"return\", \"input\"), true)"));
        }
    }

    @Test
    void compilesInheritedQualifierCollisions() {
        for (boolean configured : List.of(false, true)) {
            String sql = configured ? "${application.call:{? = call routine(:value)}}" : "{? = call routine(:value)}";
            for (String collision : List.of("both", "objects", "jdbc")) {
                String source = collisionSource(sql);
                if (collision.equals("objects")) {
                    source = source.replace("interface JDBCType { }", "");
                } else if (collision.equals("jdbc")) {
                    source = source.replace("interface Objects { }", "");
                }
                TestCompiler.Result result = compiler().addSource("example/Repository.java", source).build().compile();
                assertThat(collision + "/configured=" + configured + ": " + result.diagnostics(), result.success(), is(true));
            }
        }
    }

    @Test
    void compilesConfiguredConstructorWithInheritedQualifiers() {
        assertAll(List.of("Object java = new Object(); interface List { }",
                          "Object io = new Object(); interface Config { }").stream().map(inherited -> () -> {
            TestCompiler.Result result = compiler().addSource("example/Repository.java", """
                    package example;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    interface Names {
                        %s
                    }
                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository extends Names {
                        @Jdbc.Statement("${application.call:{call routine()}}")
                        @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                        void call();

                        @Jdbc.Statement("${application.query:SELECT ID FROM ITEMS WHERE NAME = :name}")
                        @Jdbc.Execution(Jdbc.ExecutionType.QUERY)
                        int query(String name);

                        @Jdbc.Statement("${application.update:UPDATE ITEMS SET NAME = :name WHERE ID = :id}")
                        @Jdbc.Execution(Jdbc.ExecutionType.UPDATE)
                        void update(String name, int id);
                    }
                    """.formatted(inherited)).build().compile();
            assertThat(inherited + ": " + result.diagnostics(), result.success(), is(true));
        }));
    }

    @Test
    void compilesWithCompetingStaticImports() {
        assertAll(List.of("List", "Objects", "JDBCType", "GeneratedJdbcData", "JdbcClient").stream().map(recordName -> () -> {
            String prefix = switch (recordName) {
                case "GeneratedJdbcData", "JdbcClient" -> "io";
                default -> "java";
            };
            boolean directCall = recordName.equals("JdbcClient");
            String sql = directCall ? "{call routine(:name)}" : "SELECT ID FROM ITEMS WHERE NAME = :name";
            TestCompiler.Result result = compiler().addSource("example/Repository.java", """
                    package example;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    record %1$s(int id) { }
                    interface Names {
                        Object %2$s = new Object();
                    }
                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository extends Names {
                        @Jdbc.Statement("${application.sql:%3$s}")
                        @Jdbc.Execution(Jdbc.ExecutionType.%4$s)
                        %1$s read(String name);
                    }
                    """.formatted(recordName, prefix, sql, directCall ? "CALL" : "QUERY")).build().compile();
            assertThat(recordName + ": " + result.diagnostics(), result.success(), is(true));
        }));
    }

    @Test
    void compilesParameterListWithCompetingStringType() {
        TestCompiler.Result result = compiler().addSource("example/Repository.java", """
                package example;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                record String(int id) { }
                interface Names {
                    Object java = new Object();
                    interface List { }
                }
                @Data.Repository @Data.Provider("jdbc")
                public interface Repository extends Names {
                    @Jdbc.Statement("${application.query:SELECT ID FROM ITEMS WHERE NAME = :name}")
                    String query(java.lang.String name);
                }
                """).build().compile();
        assertThat(result.diagnostics().toString(), result.success(), is(true));
    }

    @Test
    void compilesConfiguredCallWithInheritedBridgeNames() {
        TestCompiler.Result result = compiler().addSource("example/Repository.java", """
                package example;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                interface Names {
                    Object io = new Object();
                    interface GeneratedJdbcData { }
                    Object Repository__JdbcSupport = new Object();
                }
                @Data.Repository @Data.Provider("jdbc")
                public interface Repository extends Names {
                    @Jdbc.Statement("${application.call:{call routine()}}")
                    @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                    void call();
                }
                """).build().compile();
        assertThat(result.diagnostics().toString(), result.success(), is(true));
        assertThat(Files.exists(result.sourceOutput().resolve("example/Repository__JdbcSupport2.java")), is(true));
    }

    @Test
    void compilesLiteralAndConfiguredBindingsWithInheritedBridgeNames() {
        String source = """
                package example;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                interface Names {
                    Object io = new Object();
                    interface GeneratedJdbcData { }
                }
                @Data.Repository @Data.Provider("jdbc")
                public interface Repository extends Names {
                    @Jdbc.Statement("{call literal(:value)}")
                    @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                    void literal(Integer value);

                    @Jdbc.Statement("${application.query:SELECT VALUE FROM ITEMS WHERE ID = :id}")
                    String query(Integer id);
                }
                """;
        for (boolean collision : List.of(false, true)) {
            String declaration = collision ? source : source.replace("Object io = new Object();", "");
            TestCompiler.Result result = compiler().addSource("example/Repository.java", declaration).build().compile();
            String description = "collision=" + collision;
            assertThat(description + ": " + result.diagnostics(), result.success(), is(true));
            assertThat(description, Files.exists(result.sourceOutput().resolve("example/Repository__JdbcSupport.java")),
                       is(collision));
        }
    }

    @Test
    void compilesInheritedDirectResultQualifiers() {
        for (String sql : List.of("{call routine()}", "${application.direct:{call routine()}}")) {
            for (String shape : List.of("int", "Optional<Integer>", "List<Integer>")) {
                TestCompiler.Result result = compiler().addSource("example/Repository.java", """
                        package example;
                        import io.helidon.data.Data;
                        import io.helidon.data.jdbc.Jdbc;
                        import java.util.List;
                        import java.util.Optional;
                        interface Names {
                            Object io = new Object();
                            interface JdbcClient { }
                        }
                        @Data.Repository @Data.Provider("jdbc")
                        public interface Repository extends Names {
                            @Jdbc.Statement("%s") @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                            %s direct();
                        }
                        """.formatted(sql, shape)).build().compile();
                assertThat(shape + " with " + sql + ": " + result.diagnostics(), result.success(), is(true));
            }
        }
    }

    @Test
    void omitsResultKindSupportForOtherTerminals() {
        for (String declaration : List.of(
                "@Jdbc.Statement(\"{call routine()}\") void discard();",
                "@Jdbc.Statement(\"{call routine()}\") void consume("
                        + "Consumer<io.helidon.data.jdbc.JdbcClient.CallResult> action);",
                "@Jdbc.Statement(\"{call routine()}\") io.helidon.data.jdbc.JdbcClient.OutParameters snapshot();",
                "@Jdbc.Statement(\"{call routine(:value)}\") @Jdbc.OutParameter(\"value\") int output();")) {
            TestCompiler.Result result = compiler().addSource("example/Repository.java", """
                    package example;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    import java.util.function.Consumer;
                    interface Names {
                        Object io = new Object();
                        interface JdbcClient { }
                    }
                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository extends Names {
                        @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                        %s
                    }
                    """.formatted(declaration)).build().compile();
            assertThat(declaration + ": " + result.diagnostics(), result.success(), is(true));
            assertThat(declaration, Files.exists(result.sourceOutput().resolve("example/Repository__JdbcSupport.java")),
                       is(false));
        }
    }

    @Test
    void omitsUnneededSupport() {
        String source = collisionSource("{? = call routine(:value)}");
        for (String nonCollision : List.of(source.replace("Object java = new Object();", ""),
                                           source.replace("interface Objects { }", "").replace("interface JDBCType { }", ""))) {
            TestCompiler.Result result = compiler().addSource("example/Repository.java", nonCollision).build().compile();
            assertThat(nonCollision + ": " + result.diagnostics(), result.success(), is(true));
            assertThat(nonCollision, Files.exists(
                    result.sourceOutput().resolve("example/Repository__JdbcSupport.java")), is(false));
        }
    }

    @Test
    void allocatesSupportNamesAcrossRounds() throws IOException {
        String source = collisionSource("${application.call:{? = call routine(:Repository__JdbcSupport6)}}")
                .replace("interface Names {", """
                        interface Names {
                            Object io = new Object();
                            interface JdbcClient { }
                        """)
                .replace("interface Methods {", """
                        interface Methods {
                            @Jdbc.Statement("{call routine()}") @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                            int direct();
                        """)
                .replace("Object INTEGER = new Object();", """
                        Object INTEGER = new Object();
                        Object Repository__JdbcSupport = new Object();
                        """)
                .replace("int scalar(Integer value);", """
                        <Repository__JdbcSupport3> int scalar(
                                @Data.Param("Repository__JdbcSupport6") Integer Repository__JdbcSupport4);
                        @Jdbc.Statement("SELECT VALUE FROM ITEMS") GeneratedRow generated();
                        """)
                + "class Repository__JdbcSupport2 { }";
        TestCompiler.Result result = compiler().processors(List.of(new GeneratedTypesProcessor(source), new AptProcessor()))
                .addSource("example/Trigger.java", "package example; final class Trigger { }").build().compile();
        assertThat(result.diagnostics().toString(), result.success(), is(true));
        String support = Files.readString(result.sourceOutput().resolve("example/Repository__JdbcSupport7.java"));
        assertThat(support, containsString("class Repository__JdbcSupport7"));
        assertThat(support, containsString("JDBCType INTEGER = JDBCType.INTEGER"));
        assertThat(support, containsString("Objects.requireNonNull(value, message)"));
        assertThat(support, containsString("JdbcClient.CallResultKind UPDATE_COUNT = JdbcClient.CallResultKind.UPDATE_COUNT"));
        assertThat(support, containsString("JdbcClient.CallResultKind ROWS = JdbcClient.CallResultKind.ROWS"));
    }

    @Test
    void compilesMultipleRepositoriesAndCovariantMapper() {
        String source = collisionSource("{? = call routine(:value)}")
                .replace("interface Methods {", """
                        interface Methods {
                            @Jdbc.Statement("{call routine(:rows)}")
                            @Jdbc.OutParameter(value = "rows", type = JDBCType.REF_CURSOR)
                            @Jdbc.RowMapper(PublicMapper.class)
                            PublicMapper.Value custom();
                        """)
                + "@Data.Repository @Data.Provider(\"jdbc\") interface OtherRepository extends Names, Methods { }";
        TestCompiler.Result result = compiler().addSource("example/Repository.java", source)
                .addSource("example/PublicMapper.java", """
                        package example;
                        import java.util.Objects;
                        import io.helidon.data.jdbc.JdbcClient;
                        import io.helidon.service.registry.Service;
                        @Service.Singleton
                        public class PublicMapper implements JdbcClient.RowMapper<PublicMapper.Value> {
                            public PrivateValue map(JdbcClient.Row row) {
                                Objects.requireNonNull(row, "The current row must not be null.");
                                return new PrivateValue(row.get(1, Integer.class));
                            }
                            public interface Value { int value(); }
                            private record PrivateValue(int value) implements Value { }
                        }
                        """).build().compile();
        assertThat(result.diagnostics().toString(), result.success(), is(true));
        assertThat(Files.exists(result.sourceOutput().resolve("example/Repository__JdbcSupport.java")), is(true));
        assertThat(Files.exists(result.sourceOutput().resolve("example/OtherRepository__JdbcSupport.java")), is(true));
    }

    @Test
    void protectsGeneratedTypeQualifiers() throws IOException {
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("{? = call routine(:JDBCType)}")
                @Jdbc.OutParameter
                int total(int JDBCType);

                @Jdbc.Statement("{call routine()}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                void consume(Consumer<JdbcClient.CallResult> Objects);

                @Jdbc.Statement("SELECT :JDBCType, :GeneratedJdbcData")
                @Jdbc.Execution(Jdbc.ExecutionType.QUERY)
                int query(Integer JDBCType, Integer GeneratedJdbcData);

                @Jdbc.Statement("${application.sql.query:SELECT :Objects}")
                String queryWithObjects(String Objects);

                @Jdbc.Statement("UPDATE ITEMS SET VALUE = :Math")
                @Jdbc.Execution(Jdbc.ExecutionType.UPDATE)
                int update(int Math);
                """);
        assertThat(result.diagnostics().toString(), result.success(), is(true));
        String generated = Files.readString(result.sourceOutput().resolve("example/Repository__Jdbc.java"));
        assertThat(generated, containsString(".returns(JDBCType.INTEGER)"));
        assertThat(generated, containsString(".bind(\"Objects\", data__Objects)"));
        assertThat(generated, containsString(".bind(1, data__Math)"));
    }

    @Test
    void protectsQualifiedTypePrefixes() throws IOException {
        TestCompiler.Result result = compiler().addSource("Repository.java", """
                package example;

                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;

                @Data.Repository @Data.Provider("jdbc")
                public interface Repository {
                    @Jdbc.Statement("${application.sql.call:{? = call routine(:java)}}")
                    @Jdbc.OutParameter
                    int total(Integer java);

                    @Jdbc.Statement("SELECT :input")
                    @Jdbc.Execution(Jdbc.ExecutionType.QUERY)
                    int query(@Data.Param("input") Integer io);

                    @Jdbc.Statement("{call routine()}")
                    @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                    <io, java> int direct();

                    @Jdbc.Statement("SELECT VALUE FROM ITEMS")
                    JDBCType jdbcType();

                    @Jdbc.Statement("SELECT VALUE FROM ITEMS")
                    Objects objects();

                    @Jdbc.Statement("SELECT VALUE FROM ITEMS")
                    GeneratedJdbcData generatedJdbcData();
                }

                record JDBCType(int value) {
                }

                record Objects(int value) {
                }

                record GeneratedJdbcData(int value) {
                }
                """).build().compile();
        assertThat(result.diagnostics().toString(), result.success(), is(true));
        String generated = Files.readString(result.sourceOutput().resolve("example/Repository__Jdbc.java"));
        assertThat(generated, containsString(".returns(java.sql.JDBCType.INTEGER)"));
        assertThat(generated, containsString("java.util.Objects.requireNonNull("));
        assertThat(generated, containsString("io.helidon.data.jdbc.GeneratedJdbcData.createGenerated("));
        assertThat(generated, containsString(".bind(\"java\", data__java)"));
        assertThat(generated, containsString(".bind(1, data__io)"));
    }

    @Test
    void protectsJdbcTypeFromTypeParameters() throws IOException {
        for (String typeParameter : List.of("JDBCType", "java")) {
            TestCompiler.Result result = compiler().addSource("Repository.java", """
                    package example;

                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;

                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository {
                        @Jdbc.Statement("${application.total:{? = call routine(:JDBC_TYPE_INTEGER)}}")
                        @Jdbc.OutParameter
                        <%s> Integer total(Integer JDBC_TYPE_INTEGER);

                        %s
                    }

                    %s
                    """.formatted(typeParameter,
                                  typeParameter.equals("java") ? "@Jdbc.Statement(\"SELECT ID FROM ITEMS\") JDBCType row();" : "",
                                  typeParameter.equals("java") ? "record JDBCType(int id) { }" : ""))
                    .build().compile();
            assertThat(typeParameter + ": " + result.diagnostics(), result.success(), is(true));
            String generated = Files.readString(result.sourceOutput().resolve("example/Repository__Jdbc.java"));
            String type = typeParameter.equals("java") ? "java.sql.JDBCType" : "JDBCType";
            assertThat(typeParameter, generated, containsString(".returns(" + type + ".INTEGER)"));
            assertThat(typeParameter, generated, containsString(".bindNull("));
            assertThat(typeParameter, generated, containsString("\"JDBC_TYPE_INTEGER\", " + type + ".INTEGER)"));
            assertThat(typeParameter, generated, containsString(".bind(\"JDBC_TYPE_INTEGER\", JDBC_TYPE_INTEGER)"));
        }
    }

    @Test
    void protectsCallableTypesAndBounds() throws IOException {
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("{call routine()}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                <Objects extends Exception, data__Objects extends Objects> Integer rows() throws data__Objects, Objects;

                @Jdbc.Statement("{call routine()}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                <DataException, JdbcClient, GeneratedJdbcData, Statement, Call> Integer direct();

                @Jdbc.Statement("{? = call routine()}")
                @Jdbc.OutParameter
                <Integer> java.lang.Integer scalar();

                @Jdbc.Statement("{call routine()}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                <Objects> void consume(Consumer<JdbcClient.CallResult> action);

                @Jdbc.Statement("{call routine()}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                <Objects> Objects callback(JdbcClient.CallMapper<Objects> action);

                @Jdbc.Statement("{call routine(:name, :count)}")
                @Jdbc.OutParameter("name")
                @Jdbc.OutParameter("count")
                <Objects> Aggregate<Objects> aggregate();

                @Jdbc.Statement("{call routine(:name, :count)}")
                @Jdbc.OutParameter("name")
                @Jdbc.OutParameter("count")
                <String> Aggregate<Void> stringComponent();

                @Jdbc.Statement("{call routine(:name, :count)}")
                @Jdbc.OutParameter("name")
                @Jdbc.OutParameter("count")
                <Integer> Aggregate<Void> boxedComponent();

                record Aggregate<T>(String name, int count) {
                }
                """);
        assertThat(result.diagnostics().toString(), result.success(), is(true));
        String generated = Files.readString(result.sourceOutput().resolve("example/Repository__Jdbc.java"));
        assertThat(generated, containsString("data__Objects extends data__data__Objects"));
        assertThat(generated, containsString("throws data__Objects, data__data__Objects"));
        assertThat(generated, containsString("throw new DataException("));
        assertThat(generated, containsString(".get(\"return\", Integer.class)"));
        assertThat(generated, containsString("CallMapper<data__Objects> action"));
        assertThat(generated, containsString("return new Repository.Aggregate<>("));
    }

    @Test
    void compilesGenericRecordConstructors() {
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("{call routine(:name, :count)}")
                @Jdbc.OutParameter("name")
                @Jdbc.OutParameter("count")
                Aggregate<?> any();

                @Jdbc.Statement("{call routine(:name, :count)}")
                @Jdbc.OutParameter("name")
                @Jdbc.OutParameter("count")
                Aggregate<? extends Number> number();

                @Jdbc.Statement("{call routine(:name, :count)}")
                @Jdbc.OutParameter("name")
                @Jdbc.OutParameter("count")
                <T extends Comparable<T>> Aggregate<T> bounded();

                @Jdbc.Statement("{? = call routine()}")
                @Jdbc.OutParameter(type = JDBCType.REF_CURSOR)
                Aggregate<?> cursor();

                @Jdbc.Statement("SELECT NAME, COUNT FROM ITEMS")
                Aggregate<? extends Number> query();

                record Aggregate<T>(String name, int count) {
                }
                """);
        assertThat(result.diagnostics().toString(), result.success(), is(true));
    }

    @Test
    void protectsInheritedMemberTypes() {
        TestCompiler.Result result = compiler().addSource("Repository.java", """
                package example;

                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;

                interface Parent {
                    record Objects(int value) { }
                    record DataException(int value) { }
                    enum JDBCType { INTEGER }
                    record Config(int value) { }
                    record List(int value) { }
                    record JdbcClient(int value) { }
                    record GeneratedJdbcData(int value) { }
                }

                @Data.Repository @Data.Provider("jdbc")
                public interface Repository extends Parent {
                    @Jdbc.Statement("{call routine()}")
                    @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                    int direct();

                    @Jdbc.Statement("${application.call:{? = call routine(:input)}}")
                    @Jdbc.OutParameter
                    int output(Integer input);

                    @Jdbc.Statement("SELECT VALUE FROM ITEMS")
                    Objects mappedRecord();
                }
                """).build().compile();
        assertThat(result.diagnostics().toString(), result.success(), is(true));
    }

    @Test
    void protectsUpdateWhenBothMathNamesAreHidden() throws IOException {
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("UPDATE ITEMS SET VALUE = :Math")
                @Jdbc.Execution(Jdbc.ExecutionType.UPDATE)
                int update(int Math);

                default int toIntExact(long count) {
                    return -998;
                }

                record Math(int value) {
                    static int toIntExact(long count) {
                        return -999;
                    }
                }

                record java(int value) {
                }
                """);
        assertThat(result.diagnostics().toString(), result.success(), is(true));
        String generated = Files.readString(result.sourceOutput().resolve("example/Repository__Jdbc.java"));
        assertThat(generated, containsString(".bind(1, data__Math)"));
        assertThat(generated, containsString("Repository__JdbcUpdateCount.toIntExact(jdbcStatement.execute())"));
        String helper = Files.readString(result.sourceOutput().resolve("example/Repository__JdbcUpdateCount.java"));
        assertThat(helper, containsString("return Math.toIntExact(count);"));
    }

    @Test
    void compilesOptionalScalarCursorAndCursorPresenceMappings() {
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("{? = call routine(:input)}")
                @Jdbc.OutParameter(type = JDBCType.REF_CURSOR)
                Optional<Integer> scalar(int input);

                @Jdbc.Statement("${application.cursor:{? = call routine(?)}}")
                @Jdbc.OutParameter(type = JDBCType.REF_CURSOR)
                Optional<Integer> configured(int input);

                @Jdbc.Statement("{call routine(:scalar, :rows)}")
                @Jdbc.OutParameter(value = "scalar", type = JDBCType.REF_CURSOR)
                @Jdbc.OutParameter(value = "rows", type = JDBCType.REF_CURSOR)
                <Integer> Outputs aggregate();

                record Outputs(Optional<Integer> scalar, Optional<List<Integer>> rows) {
                }
                """);
        assertThat(result.diagnostics().toString(), result.success(), is(true));
    }

    @Test
    void preservesWideCallableMarkerLayout() throws IOException {
        int width = 64;
        List<String> outputs = IntStream.rangeClosed(1, width).mapToObj(index -> "out" + index).toList();
        List<String> markers = new ArrayList<>(outputs.reversed());
        markers.addAll(1, List.of("seed", "value", "seed"));
        String sql = "{call routine(:" + String.join(", :", markers) + ")}";
        String annotations = outputs.stream()
                .map(name -> "@Jdbc.OutParameter(value = \"" + name + "\", type = JDBCType.INTEGER)")
                .collect(joining("\n"));
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("%1$s")
                @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER)
                %2$s
                void literal(@Data.Param("value") Integer input, @Data.Param("seed") int initial);

                @Jdbc.Statement("${application.call:%1$s}")
                @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER)
                %2$s
                void configured(@Data.Param("value") Integer input, @Data.Param("seed") int initial);
                """.formatted(sql, annotations));
        assertThat(result.diagnostics().toString(), result.success(), is(true));
        String generated = Files.readString(result.sourceOutput().resolve("example/Repository__Jdbc.java"));

        List<String> literal = new ArrayList<>();
        literal.add(".out(\"value\", 3, JDBCType.INTEGER)");
        List<String> configured = new ArrayList<>();
        configured.add(".out(\"value\", JDBCType.INTEGER)");
        for (int index = 0; index < width; index++) {
            String name = outputs.get(index);
            int position = index == width - 1 ? 1 : width + 3 - index;
            literal.add(".out(\"" + name + "\", " + position + ", JDBCType.INTEGER)");
            configured.add(".out(\"" + name + "\", JDBCType.INTEGER)");
        }
        assertThat("Literal registrations follow declaration order and use physical positions.",
                   generated, stringContainsInOrder(literal));
        assertThat("Configured registrations use logical names.", generated, stringContainsInOrder(configured));
        assertThat("Every physical marker contributes to the literal count.",
                   generated, containsString(".createGenerated(jdbcClient, SQL_LITERAL, " + markers.size() + ")"));
        assertThat("The repeated input is bound at both positions, around the nullable INOUT value.",
                   generated, stringContainsInOrder(".bind(2, initial)", ".bindNull(jdbcStatement, 3, JDBCType.INTEGER)",
                                                    ".bind(3, input)", ".bind(4, initial)"));
        assertThat("Configured input and output names retain their declaration order.", generated,
                   containsString("List.of(\"value\", \"seed\", "
                                         + outputs.stream().map(name -> "\"" + name + "\"").collect(joining(", ")) + ")"));
        assertThat("The configured INOUT value binds a typed NULL by name.",
                   generated, containsString(".bindNull(jdbcStatement, \"value\", JDBCType.INTEGER)"));
    }

    @Test
    void checksMarkerCoverageBeforeMultiplicity() {
        for (String arguments : List.of(":seed", ":seed, :value, :extra", ":seed, :value, :value, :extra")) {
            for (String statement : List.of("%s", "${application.call:%s}")) {
                String sql = statement.formatted("{call routine(" + arguments + ")}");
                TestCompiler.Result result = compile("""
                        @Jdbc.Statement("%s")
                        @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER)
                        void execute(int seed);
                        """.formatted(sql));
                assertThat(sql + "\n" + result.diagnostics(), result.success(), is(false));
                assertThat(sql, result.diagnostics().toString(),
                           containsString("Callable SQL markers must match every input and output declaration."));
            }
        }
    }

    @Test
    void rejectsDuplicateOutputDeclarations() {
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("{call routine(:value)}")
                @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER)
                @Jdbc.OutParameter(value = "value", type = JDBCType.SMALLINT)
                void execute();
                """);
        assertThat(result.diagnostics().toString(), result.success(), is(false));
        assertThat(result.diagnostics().toString(), containsString("Callable output names must be unique."));
    }

    @Test
    void rejectsRepeatedOutputAndInvalidScale() {
        for (String sql : List.of("{call routine(:value, :value)}", "${application.call:{call routine(:value, :value)}}")) {
            for (String parameter : List.of("", "Integer value")) {
                TestCompiler.Result repeated = compile("""
                        @Jdbc.Statement("%s")
                        @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER)
                        int execute(%s);
                        """.formatted(sql, parameter));
                String description = "SQL " + sql + " with parameters [" + parameter + "]";
                assertThat(description + "\n" + repeated.diagnostics(), repeated.success(), is(false));
                assertThat(description, repeated.diagnostics().toString(), containsString("exactly once"));
            }
        }
        TestCompiler.Result scale = compile("""
                @Jdbc.Statement("{call routine(:value)}")
                @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER, scale = 2)
                int execute();
                """);
        assertThat(scale.success(), is(false));
        assertThat(String.join("\n", scale.diagnostics()), containsString("scale"));
    }

    @Test
    void rejectsReturnsForOrdinaryExecution() {
        for (String declaration : List.of(
                "@Jdbc.Execution(Jdbc.ExecutionType.QUERY) int execute(int first, int second);",
                "@Jdbc.Execution(Jdbc.ExecutionType.UPDATE) int execute(int first, int second);",
                "String execute(int first, int second);",
                "void execute(int first, int second);",
                "@Jdbc.GeneratedKeys int execute(int first, int second);")) {
            for (String prefix : List.of("", "/* ? :hidden */ ", "-- ? :hidden\\n")) {
                for (String template : List.of("%s", "${application.sql:%s}")) {
                    String sql = template.formatted(prefix + "{? = call routine(?)}");
                    String source = "@Jdbc.Statement(\"" + sql + "\")\n" + declaration;
                    TestCompiler.Result result = compile(source);
                    assertThat(source + result.diagnostics(), result.success(), is(false));
                    assertThat(source, result.diagnostics().toString(),
                               containsString("A leading callable return requires CALL execution."));
                }
            }
        }
    }

    @Test
    void rejectsQueryOutputsAndSnapshotCursors() {
        for (String annotations : List.of("@Jdbc.Execution(Jdbc.ExecutionType.QUERY)",
                                           "@Jdbc.Execution(Jdbc.ExecutionType.UPDATE)",
                                           "@Jdbc.GeneratedKeys")) {
            TestCompiler.Result result = compile("""
                    @Jdbc.Statement("{call routine(:value)}")
                    %s
                    @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER)
                    int execute();
                    """.formatted(annotations));
            assertThat(annotations + result.diagnostics(), result.success(), is(false));
            assertThat(annotations, result.diagnostics().toString(),
                       containsString("Callable outputs require CALL execution and cannot request generated keys."));
        }
        TestCompiler.Result cursor = compile("""
                @Jdbc.Statement("{call routine(:value)}")
                @Jdbc.OutParameter(value = "value", type = JDBCType.REF_CURSOR)
                io.helidon.data.jdbc.JdbcClient.OutParameters execute();
                """);
        assertThat(cursor.success(), is(false));
        assertThat(String.join("\n", cursor.diagnostics()), containsString("snapshot"));
    }

    @Test
    void rejectsNestedCursorRowsAndScopedResultsEvenWithAMapper() {
        for (String type : List.of("java.util.List<java.util.List<String>>",
                                   "java.util.Optional<java.util.Optional<String>>",
                                   "io.helidon.data.jdbc.JdbcClient.OutParameters", "java.sql.Blob")) {
            TestCompiler.Result result = compile("""
                    @Jdbc.Statement("{call routine(:rows)}")
                    @Jdbc.OutParameter(value = "rows", type = JDBCType.REF_CURSOR)
                    @Jdbc.RowMapper
                    """ + type + " execute();");
            assertThat(String.join("\n", result.diagnostics()), result.success(), is(false));
        }
        for (boolean cursor : List.of(false, true)) {
            List<String> types = new ArrayList<>(List.of("JdbcClient.Row", "Optional<JdbcClient.Row>",
                                                       "List<JdbcClient.Row>"));
            if (cursor) {
                types.add("Optional<List<JdbcClient.Row>>");
            }
            for (String type : types) {
                for (String mapper : List.of("@Jdbc.RowMapper", "@Jdbc.RowMapper(IdentityMapper.class)")) {
                    String declaration = cursor
                            ? "@Jdbc.Statement(\"{call routine(:rows)}\") "
                                    + "@Jdbc.OutParameter(value = \"rows\", type = JDBCType.REF_CURSOR)"
                            : "@Jdbc.Statement(\"{call routine()}\") @Jdbc.Execution(Jdbc.ExecutionType.CALL)";
                    TestCompiler.Result result = compile("""
                            class IdentityMapper implements JdbcClient.RowMapper<JdbcClient.Row> {
                                public JdbcClient.Row map(JdbcClient.Row row) { return row; }
                            }
                            %s %s %s execute();
                            """.formatted(declaration, mapper, type));
                    String description = "cursor=" + cursor + ", " + type + ", " + mapper + ": " + result.diagnostics();
                    assertThat(description, result.success(), is(false));
                    assertThat(description, result.diagnostics().toString(), containsString(
                            "Callable row mapping cannot return nested containers, snapshots, or live JDBC resources."));
                }
            }
        }
        TestCompiler.Result aggregate = compile("""
                record Outputs(int count, List<JdbcClient.Row> rows) { }
                @Jdbc.Statement("{call routine(:count, :rows)}")
                @Jdbc.OutParameter("count") @Jdbc.OutParameter("rows")
                Outputs execute();
                """);
        assertThat(aggregate.diagnostics().toString(), aggregate.success(), is(false));
        assertThat(aggregate.diagnostics().toString(), containsString(
                "Callable row mapping cannot return nested containers, snapshots, or live JDBC resources."));
    }

    @Test
    void selectsSnapshotTerminal() throws IOException {
        for (String sql : List.of("{call routine(:rows)}", "${application.cursor:{call routine(:rows)}}")) {
            TestCompiler.Result result = compile("""
                    @Jdbc.Statement("%s")
                    @Jdbc.OutParameter(value = "rows", type = JDBCType.REF_CURSOR)
                    JdbcClient.OutParameters execute(JdbcClient.CallMapper<JdbcClient.OutParameters> mapper);
                    """.formatted(sql));
            assertThat(result.diagnostics().toString(), result.success(), is(true));
            String generated = Files.readString(result.sourceOutput().resolve("example/Repository__Jdbc.java"));
            assertThat(generated, containsString(".map(mapper)"));
        }
        TestCompiler.Result empty = compile("""
                @Jdbc.Statement("{call routine()}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                JdbcClient.OutParameters snapshot();
                @Jdbc.Statement("{call routine()}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                JdbcClient.OutParameters mapped(JdbcClient.CallMapper<JdbcClient.OutParameters> mapper);
                """);
        assertThat(empty.diagnostics().toString(), empty.success(), is(true));
        String generated = Files.readString(empty.sourceOutput().resolve("example/Repository__Jdbc.java"));
        assertThat(generated, containsString(".outputs()"));
        assertThat(generated, containsString(".map(mapper)"));
    }

    /**
     * CLASS retained outputs and generic input types survive separate parent compilation.
     */
    @Test
    void generatesFromSeparatelyCompiledParent() throws IOException {
        TestCompiler.Result parent = TestCompiler.builder().currentRelease().printDiagnostics(false)
                .addClasspath(List.of(RuntimeType.class, JdbcClient.class, Data.class))
                .addSource("Parent.java", """
                        package example;
                        import io.helidon.data.jdbc.Jdbc;
                        import io.helidon.data.Data;
                        import java.sql.JDBCType;
                        public interface Parent<T> {
                            @Jdbc.Statement("{? = call routine(?)}")
                            @Jdbc.OutParameter(type = JDBCType.INTEGER)
                            <E extends Exception> T execute(T value) throws E;

                            @Jdbc.Statement("${application.total:{? = call routine(:input)}}")
                            @Jdbc.OutParameter
                            T configured(@Data.Param("input") T value);

                            @Jdbc.Statement("{call routine(:value, :rows)}")
                            @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER)
                            @Jdbc.OutParameter(value = "rows", type = JDBCType.REF_CURSOR)
                            Outputs<T> aggregate();
                        }
                        """)
                .addSource("Outputs.java", """
                        package example;
                        import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
                        import java.sql.JDBCType;
                        import io.helidon.data.jdbc.Jdbc;
                        public record Outputs<T>(int value, List<T> rows) {
                        }
                        """)
                .addSource("IntegerMapper.java", """
                        package example;
                        import io.helidon.data.jdbc.JdbcClient;
                        public final class IntegerMapper implements JdbcClient.RowMapper<Integer> {
                            public Integer map(JdbcClient.Row row) { return row.get(1, Integer.class); }
                        }
                        """).build().compile();
        assertThat(String.join("\n", parent.diagnostics()), parent.success(), is(true));
        TestCompiler.Result child = compiler().addClasspathEntry(parent.classOutput())
                .addSource("Child.java", """
                        package example;
                        import io.helidon.data.Data;
                        @Data.Repository @Data.Provider("jdbc")
                        public interface Child extends Parent<Integer> {
                        }
                        """).build().compile();
        assertThat(String.join("\n", child.diagnostics()), child.success(), is(true));
        String generated = Files.readString(child.sourceOutput().resolve("example/Child__Jdbc.java"));
        assertThat(generated, containsString("GeneratedJdbcData.prepareCall("));
        assertThat(generated, containsString("true, true)"));
    }

    /**
     * Equivalent repeated declarations retain their meaning across annotation containers, defaults, and hierarchy depths.
     */
    @Test
    void normalizesEquivalentOutputsFromUnrelatedParents() {
        TestCompiler.Result result = compiler().addSource("Child.java", """
                package example;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                import io.helidon.data.jdbc.JdbcClient;
                import java.sql.JDBCType;
                interface Root {
                    @Jdbc.Statement("{call routine(:value, :other)}")
                    @Jdbc.OutParameterDeclarations({@Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER),
                                                    @Jdbc.OutParameter(value = "other", type = JDBCType.VARCHAR)})
                    JdbcClient.OutParameters execute();
                }
                interface Middle extends Root { }
                interface Other {
                    @Jdbc.Statement("{call routine(:value, :other)}")
                    @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                    @Jdbc.OutParameter(value = "other", type = JDBCType.VARCHAR, scale = -1, typeName = "")
                    @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER)
                    JdbcClient.OutParameters execute();
                }
                @Data.Repository @Data.Provider("jdbc")
                public interface Child extends Middle, Other { }
                """).build().compile();
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
    }

    /**
     * Result records and mapper services emitted together by another processor remain available to JDBC generation.
     */
    @Test
    void compilesResultAndMapperGeneratedInTheSameRound() {
        TestCompiler.Result result = compiler().processors(List.of(new GeneratedTypesProcessor(), new AptProcessor()))
                .addSource("Trigger.java", "package example; public class Trigger { }").build().compile();
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
        assertThat(Files.exists(result.classOutput().resolve("example/GeneratedRepository__Jdbc.class")), is(true));
    }

    /**
     * Component mapper names remain distinct from ordinary repository mapper names in either declaration order.
     */
    @Test
    void reservesComponentMapperNamesAcrossRepositoryMethods() {
        String aggregate = """
                @Jdbc.Statement("{call routine(:rows, :count)}")
                @Jdbc.OutParameter(value = "rows", type = JDBCType.REF_CURSOR)
                @Jdbc.OutParameter(value = "count", type = JDBCType.INTEGER)
                Outputs aggregate();
                """;
        String query = """
                @Jdbc.Statement("SELECT value FROM TEST")
                Other aggregate_OUTPUT_0();
                """;
        String records = """
                record Outputs(List<Projection> rows, int count) { }
                record Projection(int value) { }
                record Other(String value) { }
                """;
        for (String methods : List.of(aggregate + query, query + aggregate)) {
            TestCompiler.Result result = compile(methods + records);
            assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
        }
    }

    /**
     * Parameter renaming reserves both component mapper names and mapper names reused from ordinary queries.
     */
    @Test
    void reservesFinalComponentMapperNamesAgainstInputParameters() {
        for (String mapper : List.of("MAPPER_AGGREGATE_OUTPUT_0", "MAPPER_PROJECTION")) {
            String query = mapper.equals("MAPPER_PROJECTION")
                    ? "@Jdbc.Statement(\"SELECT value FROM TEST\") Projection projection();\n" : "";
            TestCompiler.Result result = compile(query + """
                    @Jdbc.Statement("{call routine(:%s, :rows, :count)}")
                    @Jdbc.OutParameter(value = "rows", type = JDBCType.REF_CURSOR)
                    @Jdbc.OutParameter(value = "count", type = JDBCType.INTEGER)
                    Outputs aggregate(String %s);
                    record Outputs(List<Projection> rows, int count) { }
                    record Projection(int value) { }
                    """.formatted(mapper, mapper));
            assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
        }
    }

    /**
     * Callable callbacks and materialized cursors preserve their result shapes and control binding.
     */
    @Test
    void compilesCallableCallbacksAndMaterializedCursorsTogether() {
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("{? = call routine(:value)}")
                @Jdbc.OutParameter(type = JDBCType.REF_CURSOR)
                void cursor(Integer value, Consumer<JdbcClient.CallResult> SQL_CURSOR);
                @Jdbc.Statement("{call routine(:value)}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                void direct(Integer value, Consumer<JdbcClient.CallResult> result);
                @Jdbc.Statement("{? = call routine(:value)}")
                @Jdbc.OutParameter(type = JDBCType.REF_CURSOR)
                List<String> materialized(Integer value);
                """);
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
    }

    /**
     * Callable declarations retain their scoped result control and cannot return a live stream.
     */
    @Test
    void rejectsQueryStreamControlsAndLiveStreamReturnsForCalls() {
        for (String declaration : List.of(
                "void execute(Consumer<Stream<String>> action)",
                "Stream<String> execute()")) {
            TestCompiler.Result result = compile("""
                    @Jdbc.Statement("{? = call routine()}")
                    @Jdbc.OutParameter(type = JDBCType.REF_CURSOR)
                    """ + declaration + ";");
            assertThat(String.join("\n", result.diagnostics()), result.success(), is(false));
        }
    }

    /**
     * Ordinary queries reject JDBC streaming controls while callable callbacks remain available.
     */
    @Test
    void rejectsStreamingControlsForQueries() {
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("SELECT :value")
                void query(String value, Consumer<Stream<String>> action);
                """);
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(false));
    }

    @Test
    void bindsEffectiveCallableInputsAndInout() {
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("{call routine(:id, :id, :counter)}")
                @Jdbc.OutParameter("counter")
                int execute(@Data.Param("id") Integer renamed, @Data.Param("counter") int seed);
                """);
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
    }

    @Test
    void rejectsInvalidCallableAliasesAndCallbackAliases() {
        for (String declaration : List.of(
                """
                @Jdbc.Statement("{call routine(:value)}") @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                void execute(@Data.Param("different") Integer value);
                """,
                """
                @Jdbc.Statement("{call routine(?)}") @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                void execute(@Data.Param("value") Integer value);
                """,
                """
                @Jdbc.Statement("{call routine(:value)}") @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                void execute(@Data.Param("value") Integer renamed, Integer value);
                """,
                """
                @Jdbc.Statement("{call routine()}") @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                void execute(@Data.Param("action") Consumer<JdbcClient.CallResult> action);
                """,
                """
                @Jdbc.Statement("{call routine(:value)}") @Jdbc.OutParameter("value")
                int execute(@Data.Param(":value") int seed);
                """)) {
            TestCompiler.Result result = compile(declaration);
            assertThat(String.join("\n", result.diagnostics()), result.success(), is(false));
        }
    }

    @Test
    void compilesNamedConfiguredCallsWithInferredOutputs() {
        for (String sql : List.of("${application.call}",
                                  "${application.call:{call routine(:value, :input, :rows)}}",
                                  "{call routine(:value, :input, :rows)}")) {
            TestCompiler.Result result = compile("""
                    @Jdbc.Statement("%s")
                    @Jdbc.OutParameter("rows") @Jdbc.OutParameter("value")
                    Outputs execute(Integer input, Integer value);
                    record Outputs(List<Integer> rows, int value) { }
                    """.formatted(sql));
            assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
        }
    }

    @Test
    void compilesConfiguredReturnAndCallbackForms() {
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("${application.command:{call routine()}}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                void command();

                @Jdbc.Statement("${application.total:{? = call routine(:id)}}")
                @Jdbc.OutParameter
                Integer total(@Data.Param("id") Integer renamed);

                @Jdbc.Statement("${application.mixed:{call routine(:output, :input)}}")
                @Jdbc.OutParameter(value = "output", type = JDBCType.INTEGER)
                void mixed(Integer input, Consumer<JdbcClient.CallResult> action);

                @Jdbc.Statement("${application.cursor:{? = call routine(?)}}")
                @Jdbc.OutParameter
                List<Projection> cursor(int id);
                record Projection(int value) { }
                """);
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
    }

    @Test
    void rejectsPositionalOutputsAndIncompatibleConfiguredDefaults() {
        for (String sql : List.of("{call routine(?, ?)}", "${sql:{call routine(?, ?)}}")) {
            TestCompiler.Result result = compile("""
                    @Jdbc.Statement("%s")
                    @Jdbc.OutParameter("output") int execute(int input);
                    """.formatted(sql));
            assertThat(result.diagnostics().toString(), result.success(), is(false));
            assertThat(result.diagnostics().toString(), containsString("Use named SQL markers"));
        }
        for (String declaration : List.of(
                """
                @Jdbc.Statement("{call routine(?)}")
                @Jdbc.OutParameter("output") int execute();
                """,
                """
                @Jdbc.Statement("${sql:{? = call routine(:input)}}")
                @Jdbc.OutParameter("output") int execute(int input);
                """,
                """
                @Jdbc.Statement("{? = call routine(:input, ?)}")
                @Jdbc.OutParameter int execute(int input, int other);
                """,
                """
                @Jdbc.Statement("{call routine(:input, ?)}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL) void execute(int input, int other);
                """,
                """
                @Jdbc.Statement("{? = call routine(?)}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL) int execute(int input);
                """,
                """
                @Jdbc.Statement("${sql:{? = call routine(?)}}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL) int execute(int input);
                """)) {
            TestCompiler.Result result = compile(declaration);
            assertThat(declaration + "\n" + result.diagnostics(), result.success(), is(false));
        }
    }

    @Test
    void diagnosesCallableReturnMismatch() {
        for (String statement : List.of("%s", "${application.call:%s}")) {
            String withoutReturn = statement.formatted("{call routine()}");
            TestCompiler.Result missingSlot = compile("""
                    @Jdbc.Statement("%s")
                    @Jdbc.OutParameter
                    Integer value();
                    """.formatted(withoutReturn));
            assertThat(withoutReturn + missingSlot.diagnostics(), missingSlot.success(), is(false));
            assertThat(withoutReturn, missingSlot.diagnostics().toString(), containsString(
                    "An unnamed @Jdbc.OutParameter requires a leading ? = call return slot."));

            String withReturn = statement.formatted("{? = call routine()}");
            TestCompiler.Result missingOutput = compile("""
                    @Jdbc.Statement("%s")
                    @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                    Integer value();
                    """.formatted(withReturn));
            assertThat(withReturn + missingOutput.diagnostics(), missingOutput.success(), is(false));
            assertThat(withReturn, missingOutput.diagnostics().toString(), containsString(
                    "A leading callable return requires exactly one unnamed method output."));
        }
    }

    @Test
    void rejectsAdditionalOutputsOnLeadingReturns() {
        for (String sql : List.of("{? = call routine(:value)}", "${sql}", "${sql:{? = call routine(?)}}")) {
            for (String shape : List.of("void execute(Consumer<JdbcClient.CallResult> action)",
                                        "JdbcClient.OutParameters execute()")) {
                TestCompiler.Result result = compile("""
                        @Jdbc.Statement("%s")
                        @Jdbc.OutParameterDeclarations({
                            @Jdbc.OutParameter(type = JDBCType.INTEGER),
                            @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER)
                        })
                        %s;
                        """.formatted(sql, shape));
                assertThat(result.diagnostics().toString(), result.success(), is(false));
                assertThat(result.diagnostics().toString(), containsString("only output declaration"));
            }
        }
    }

    @Test
    void compilesPositionalInputsAndSpecialLeadingReturns() {
        TestCompiler.Result result = compile("""
                @Jdbc.Statement("{call routine(?, ?)}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                void command(Integer first, String second, Consumer<JdbcClient.CallResult> action);
                @Jdbc.Statement("${sql:{call routine(?, ?)}}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                void configured(Integer first, String second);
                @Jdbc.Statement("{?=call routine(?)}")
                @Jdbc.OutParameter Integer positional(Integer input);
                @Jdbc.Statement("{ ? = CALL routine(:input)}")
                @Jdbc.OutParameter Integer named(Integer input);
                @Jdbc.Statement("{? = call routine()}")
                @Jdbc.OutParameter Integer noArguments();

                @Jdbc.Statement("{call routine(:return)}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                void namedReturnArgument(@Data.Param("return") int input);
                """);
        assertThat(result.diagnostics().toString(), result.success(), is(true));
    }

    @Test
    void compilesBothEscapeFormsAcrossLiteralAndConfiguredDeclarations() {
        for (String source : List.of("literal", "default", "configured")) {
            String direct = "{call function(?)}";
            String leading = "{? = call procedure(?)}";
            if (source.equals("default")) {
                direct = "${application.direct:" + direct + "}";
                leading = "${application.leading:" + leading + "}";
            } else if (source.equals("configured")) {
                direct = "${application.direct}";
                leading = "${application.leading}";
            }
            TestCompiler.Result result = compile("""
                    @Jdbc.Statement("%s")
                    @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                    int direct(int input);
                    @Jdbc.Statement("%s")
                    @Jdbc.OutParameter
                    Integer leading(int input);
                    @Jdbc.Statement("%s")
                    @Jdbc.OutParameter(type = JDBCType.INTEGER)
                    void discard(int input);
                    """.formatted(direct, leading, leading));
            assertThat(result.diagnostics().toString(), result.success(), is(true));
        }
    }

    @Test
    void normalizesInferredAndExplicitInheritedCallableOutputs() {
        for (boolean configured : List.of(false, true)) {
            String sql = configured ? "${application.total:{? = call routine(?)}}" : "{? = call routine(?)}";
            TestCompiler.Result result = compiler().addSource("Repository.java", """
                    package example;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                import java.sql.JDBCType;
                    interface First {
                        @Jdbc.Statement("%s") @Jdbc.OutParameter Integer total(int input);
                    }
                    interface Second {
                        @Jdbc.Statement("%s")
                        @Jdbc.OutParameter(type = JDBCType.INTEGER) Integer total(int input);
                    }
                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository extends First, Second { }
                    """.formatted(sql, sql)).build().compile();
            assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
        }
    }

    @Test
    void mapsEffectiveCovariantReturn() throws IOException {
        for (String sql : List.of("{? = call routine(:input)}",
                                  "${application.total:{? = call routine(:input)}}")) {
            TestCompiler.Result result = compiler().addSource("Repository.java", """
                    package example;

                    import java.sql.JDBCType;

                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;

                    interface First {
                        @Jdbc.Statement("%s") @Jdbc.OutParameter(type = JDBCType.INTEGER)
                        Number total(@Data.Param("input") Integer value);
                    }
                    interface Second {
                        @Jdbc.Statement("%s") @Jdbc.OutParameter(type = JDBCType.INTEGER)
                        Integer total(@Data.Param("input") Integer other);
                    }
                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository extends First, Second { }
                    """.formatted(sql, sql)).build().compile();
            assertThat(sql + ": " + result.diagnostics(), result.success(), is(true));
            String generated = Files.readString(result.sourceOutput().resolve("example/Repository__Jdbc.java"));
            assertThat(sql, generated, containsString("Integer total("));
            assertThat(sql, generated, containsString(".get(\"return\", Integer.class)"));
        }
    }

    @Test
    void rejectsMapperOnVoidCall() throws IOException {
        TestCompiler.Result valid = compile("""
                @Jdbc.Statement("{call routine()}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                void discard();
                """);
        assertThat(valid.diagnostics().toString(), valid.success(), is(true));
        String generated = Files.readString(valid.sourceOutput().resolve("example/Repository__Jdbc.java"));
        assertThat(generated, containsString(".execute();"));

        TestCompiler.Result invalid = compile("""
                @Jdbc.Statement("{call routine()}")
                @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                @Jdbc.RowMapper(DiscardedMapper.class)
                void discard();

                class DiscardedMapper implements JdbcClient.RowMapper<Integer> {
                    @Override
                    public Integer map(JdbcClient.Row row) {
                        return row.get(1, Integer.class);
                    }
                }
                """);
        assertThat(invalid.diagnostics().toString(), invalid.success(), is(false));
        assertThat(invalid.diagnostics().toString(), containsString("A void callable method cannot select a row mapper."));
    }

    @Test
    void retainsAliasesAndCallableOutputsFromBinaryParents() {
        for (boolean configured : List.of(false, true)) {
            String sql = configured ? "${application.value:{call routine(:input, :value)}}" : "{call routine(:input, :value)}";
            TestCompiler.Result parent = TestCompiler.builder().currentRelease().printDiagnostics(false)
                    .addClasspath(List.of(RuntimeType.class, Data.class, JdbcClient.class))
                    .addSource("Parent.java", """
                            package example;
                            import io.helidon.data.Data;
                            import io.helidon.data.jdbc.Jdbc;
                            public interface Parent<T> {
                                @Jdbc.Statement("%s")
                                @Jdbc.OutParameter("value")
                                T execute(@Data.Param("input") T renamed, @Data.Param("value") T seed);
                            }
                            """.formatted(sql)).build().compile();
            assertThat(String.join("\n", parent.diagnostics()), parent.success(), is(true));
            TestCompiler.Result child = compiler().addClasspathEntry(parent.classOutput()).addSource("Repository.java", """
                    package example;
                    import io.helidon.data.Data;
                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository extends Parent<Integer> { }
                    """).build().compile();
            assertThat(String.join("\n", child.diagnostics()), child.success(), is(true));
        }
    }

    @Test
    void rejectsConflictingInheritedCallableOutputTypes() {
        TestCompiler.Result result = compiler().addSource("Repository.java", """
                package example;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                import java.sql.JDBCType;
                interface First {
                    @Jdbc.Statement("${application.value}")
                    @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER) int execute(int input);
                }
                interface Second {
                    @Jdbc.Statement("${application.value}")
                    @Jdbc.OutParameter(value = "value", type = JDBCType.BIGINT) int execute(int input);
                }
                @Data.Repository @Data.Provider("jdbc")
                public interface Repository extends First, Second { }
                """).build().compile();
        assertThat(result.diagnostics().toString(), result.success(), is(false));
        assertThat(result.diagnostics().toString(), containsString("conflicting"));
    }

    @Test
    void preservesInheritedDefaultBodiesWithOutputMetadata() {
        TestCompiler.Result result = compiler().addSource("Repository.java", """
                package example;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                interface Root {
                    @Jdbc.OutParameter default int value() { return 42; }
                }
                interface Parent extends Root {
                    @Override @Jdbc.OutParameter default int value() { return 43; }
                }
                @Data.Repository @Data.Provider("jdbc")
                public interface Repository extends Parent { }
                """).build().compile();
        assertThat(result.diagnostics().toString(), result.success(), is(true));
    }

    @Test
    void preservesJavaNameDifferencesForInheritedLiteralPositionalCalls() {
        TestCompiler.Result result = compiler().addSource("Repository.java", """
                package example;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                interface First {
                    @Jdbc.Statement("{? = call routine(?)}") @Jdbc.OutParameter int value(int input);
                }
                interface Second {
                    @Jdbc.Statement("{? = call routine(?)}") @Jdbc.OutParameter int value(int renamed);
                }
                @Data.Repository @Data.Provider("jdbc")
                public interface Repository extends First, Second { }
                """).build().compile();
        assertThat(result.diagnostics().toString(), result.success(), is(true));
    }

    @Test
    void rejectsInheritedLiteralCallsWithDifferentInputPositions() {
        TestCompiler.Result result = compiler().addSource("Repository.java", """
                package example;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                interface First {
                    @Jdbc.Statement("{call routine(:first, :second, :value)}")
                    @Jdbc.OutParameter("value") int value(int first, int second);
                }
                interface Second {
                    @Jdbc.Statement("{call routine(:first, :second, :value)}")
                    @Jdbc.OutParameter("value") int value(int second, int first);
                }
                @Data.Repository @Data.Provider("jdbc")
                public interface Repository extends First, Second { }
                """).build().compile();
        assertThat(result.diagnostics().toString(), result.success(), is(false));
        assertThat(result.diagnostics().toString(), containsString("incompatible named SQL"));
    }

    private static String collisionSource(String sql) {
        return """
                package example;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                import io.helidon.data.jdbc.JdbcClient;
                import java.sql.JDBCType;
                import java.util.List;
                import java.util.function.Consumer;
                interface Names {
                    interface Objects { }
                    interface JDBCType { }
                    Object java = new Object();
                    Object INTEGER = new Object();
                    default void requireNonNull(Object value, String message) {
                        throw new AssertionError("The application null check must not run.");
                    }
                }
                interface Methods {
                    @Jdbc.Statement("%s") @Jdbc.OutParameter
                    int scalar(Integer value);
                    @Jdbc.Statement("{call routine()}") @Jdbc.Execution(Jdbc.ExecutionType.CALL)
                    void consume(Consumer<JdbcClient.CallResult> callback);
                    @Jdbc.Statement("{call routine(:rows)}")
                    @Jdbc.OutParameter(value = "rows", type = JDBCType.REF_CURSOR)
                    List<Integer> rows();
                    @Jdbc.Statement("SELECT VALUE FROM ITEMS")
                    List<Row> query();
                    record Row(int value) { }
                }
                @Data.Repository @Data.Provider("jdbc")
                public interface Repository extends Names, Methods { }
                """.formatted(sql);
    }

    private static TestCompiler.Result compile(String declarations) {
        return compiler().addSource("Repository.java", """
                package example;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                import java.sql.JDBCType;
                import java.util.List;
                import java.util.Optional;
                import java.util.function.Consumer;
                import java.util.stream.Stream;
                import io.helidon.data.jdbc.JdbcClient;
                @Data.Repository @Data.Provider("jdbc")
                public interface Repository {
                """ + declarations + "\n}").build().compile();
    }

    private static TestCompiler.Builder compiler() {
        return TestCompiler.builder().currentRelease().printDiagnostics(false).addProcessor(AptProcessor::new)
                .addClasspath(List.of(RuntimeType.class, Data.class, JdbcClient.class, Service.class, Tx.class,
                                      Config.class, OptionalValue.class,
                                      Generated.class, TypeName.class, DataGeneratorProvider.class,
                                      RepositoryCodegenProvider.class, JdbcRepositoryGeneratorProvider.class));
    }
    private static final class GeneratedTypesProcessor extends AbstractProcessor {
        private final String repositorySource;
        private boolean written;

        private GeneratedTypesProcessor() {
            this(null);
        }

        private GeneratedTypesProcessor(String repositorySource) {
            this.repositorySource = repositorySource;
        }

        @Override
        public Set<String> getSupportedAnnotationTypes() {
            return Set.of("*");
        }

        @Override
        public SourceVersion getSupportedSourceVersion() {
            return SourceVersion.RELEASE_27;
        }

        @Override
        public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
            if (written || round.processingOver()) {
                return false;
            }
            written = true;
            if (repositorySource != null) {
                write("example.Repository", repositorySource);
            }
            write("example.Repository__JdbcSupport5", "package example; final class Repository__JdbcSupport5 { }");
            write("example.GeneratedRow", """
                    package example;
                    public record GeneratedRow(int value) {
                    }
                    """);
            write("example.GeneratedMapper", """
                    package example;
                    import io.helidon.data.jdbc.JdbcClient;
                    import io.helidon.service.registry.Service;
                    @Service.Singleton
                    public class GeneratedMapper implements JdbcClient.RowMapper<GeneratedRow> {
                        public GeneratedRow map(JdbcClient.Row row) { return new GeneratedRow(row.get(1, Integer.class)); }
                    }
                    """);
            write("example.GeneratedRepository", """
                    package example;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    import java.sql.JDBCType;
                    import java.util.List;
                    @Data.Repository @Data.Provider("jdbc")
                    public interface GeneratedRepository {
                        @Jdbc.Statement("{call routine(:rows)}")
                        @Jdbc.OutParameter(value = "rows", type = JDBCType.REF_CURSOR)
                        @Jdbc.RowMapper(GeneratedMapper.class)
                        List<GeneratedRow> execute();
                        @Jdbc.Statement("{call routine(:rows)}")
                        @Jdbc.OutParameter("rows")
                        @Jdbc.RowMapper(GeneratedMapper.class)
                        List<GeneratedRow> inferred();
                    }
                    """);
            return false;
        }

        private void write(String name, String source) {
            try (Writer writer = processingEnv.getFiler().createSourceFile(name).openWriter()) {
                writer.write(source);
            } catch (IOException failure) {
                throw new AssertionError(failure);
            }
        }
    }

}
