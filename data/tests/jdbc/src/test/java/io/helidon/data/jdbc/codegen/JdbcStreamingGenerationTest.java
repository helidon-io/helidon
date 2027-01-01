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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;

import io.helidon.builder.api.RuntimeType;
import io.helidon.codegen.apt.AptProcessor;
import io.helidon.codegen.testing.TestCompiler;
import io.helidon.common.Generated;
import io.helidon.common.types.TypeName;
import io.helidon.data.Data;
import io.helidon.data.codegen.DataGeneratorProvider;
import io.helidon.data.codegen.common.RepositoryCodegenProvider;
import io.helidon.data.jdbc.JdbcClient;
import io.helidon.service.registry.Service;
import io.helidon.transaction.Tx;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class JdbcStreamingGenerationTest {
    /**
     * Callback and input names can match the null check utility and repeated generated prefixes.
     */
    @Test
    void compilesObjectsParameterCollisions() throws IOException {
        for (var entry : List.of(
                Map.entry("SELECT VALUE", "void find(Consumer<Stream<String>> Objects)"),
                Map.entry("SELECT VALUE", "long find(Function<Stream<String>, Long> Objects)"),
                Map.entry("SELECT :Objects", "void find(String Objects, Consumer<Stream<String>> action)"),
                Map.entry("SELECT :Objects", "long find(String Objects, Function<Stream<String>, Long> action)"),
                Map.entry("SELECT :data__Objects WHERE :data__Objects = :data__data__Objects",
                          "void find(Consumer<Stream<String>> Objects, String data__Objects, String data__data__Objects)"),
                Map.entry("SELECT :data__Objects WHERE :data__Objects = :data__data__Objects",
                          "long find(Function<Stream<String>, Long> Objects, "
                                  + "String data__Objects, String data__data__Objects)"),
                Map.entry("SELECT ?", "void find(String data__Objects, Consumer<Stream<String>> Objects)"),
                Map.entry("SELECT ?", "long find(String data__Objects, Function<Stream<String>, Long> Objects)"))) {
            String declaration = entry.getValue();
            TestCompiler.Result result = compile("Repository.java", """
                    package example;
                    import java.util.function.Consumer;
                    import java.util.function.Function;
                    import java.util.stream.Stream;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    @Data.Repository @Data.Provider("jdbc")
                    interface Repository {
                        @Jdbc.Statement("%s")
                        %s;
                    }
                    """.formatted(entry.getKey(), declaration));
            assertThat(declaration + "\n" + String.join("\n", result.diagnostics()), result.success(), is(true));
            String generated = Files.readString(result.sourceOutput().resolve("example/Repository__Jdbc.java"));
            String callback = declaration.contains("String Objects") ? "action" : "Objects";
            assertThat(declaration, generated, containsString("GeneratedJdbcData.requireStreamCallback(" + callback + ");"));
        }
    }

    @Test
    void compilesStreamingMethodsWithCollidingTypeVariables() {
        TestCompiler.Result result = compile("Repository.java", """
                package example;
                import java.io.IOException;
                import java.util.List;
                import java.util.Map;
                import java.util.Optional;
                import java.util.function.Consumer;
                import java.util.function.Function;
                import java.util.stream.Stream;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                record data__Objects(String value) { }
                interface Parent {
                    class Object { }
                    default void data__requireStreamCallback(java.lang.Object callback) {
                        throw new AssertionError(callback);
                    }
                }
                @Data.Repository @Data.Provider("jdbc")
                interface Repository extends Parent {
                    @Jdbc.Statement("SELECT VALUE")
                    <Objects> Objects calculate(Function<Stream<String>, Objects> rows);
                    @Jdbc.Statement("SELECT VALUE")
                    <Objects> Map<Objects, data__Objects> calculateMap(
                            Function<Stream<String>, Map<Objects, data__Objects>> rows);
                    @Jdbc.Statement("SELECT :bound")
                    <Objects extends Comparable<Objects>, data__Objects extends Objects>
                    Optional<? extends data__Objects> bounded(
                            @Data.Param("bound") String value,
                            Function<Stream<String>, Optional<? extends data__Objects>> rows);
                    @Jdbc.Statement("SELECT ?")
                    <Objects extends IOException> void export(int value, Consumer<Stream<String>> rows)
                            throws Objects;
                }
                final class Caller {
                    static void invoke(Repository repository) throws IOException {
                        long _ = repository.calculate(Stream::count);
                        List<String> _ = repository.calculate(Stream::toList);
                        Map<Integer, data__Objects> _ = repository.calculateMap(
                                stream -> Map.of(1, new data__Objects(stream.findFirst().orElseThrow())));
                        Optional<? extends String> _ = repository.<String, String>bounded(null, Stream::findFirst);
                        repository.<IOException>export(1, Stream::count);
                    }
                }
                """);

        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
    }

    @Test
    void compilesStreamingMethodsWithInheritedUtilityNames() {
        TestCompiler.Result result = compile("Repository.java", """
                package example;
                import java.util.function.Consumer;
                import java.util.function.Function;
                import java.util.stream.Stream;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                interface Parent {
                    class Objects { }
                    int java = 0;
                }
                @Data.Repository @Data.Provider("jdbc")
                interface Repository extends Parent {
                    @Jdbc.Statement("SELECT VALUE")
                    long calculate(Function<Stream<String>, Long> callback);
                    @Jdbc.Statement("SELECT VALUE")
                    void export(Consumer<Stream<String>> callback);
                }
                """);

        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
    }

    /**
     * Calculations map their stream elements independently of generic and boxed return values.
     */
    @Test
    void compilesCalculationControlsAndExpressionLambdas() {
        TestCompiler.Result result = compile("Repository.java", """
                package example;
                import java.util.List;
                import java.util.function.Consumer;
                import java.util.function.Function;
                import java.util.stream.Stream;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                import io.helidon.data.jdbc.JdbcClient;
                final class ValueMapper implements JdbcClient.RowMapper<String> {
                    public String map(JdbcClient.Row row) { return row.get(1, String.class); }
                }
                interface Left<T> {
                    @Jdbc.Statement("SELECT :bound")
                    <R> R calculate(@Data.Param("bound") String value, Function<Stream<T>, R> rows);
                }
                interface Right<T> extends Left<T> { }
                @Data.Repository @Data.Provider("jdbc")
                interface Repository extends Left<String>, Right<String> {
                    @Jdbc.Statement("SELECT ? AS value")
                    <R> R records(Function<Stream<Projection>, R> SQL_RECORDS, String statement);
                    @Jdbc.Statement("SELECT ?") @Jdbc.RowMapper(ValueMapper.class)
                    long mapped(String jdbcClient, Function<Stream<String>, Long> statement);
                    @Jdbc.Statement("SELECT ?")
                    Number number(String value, Function<Stream<String>, Integer> statement);
                    @Jdbc.Statement("SELECT :value WHERE :value = :value")
                    <R> R named(String value, Function<Stream<String>, R> result);
                    @Jdbc.Statement("SELECT ?")
                    void export(String value, Consumer<Stream<String>> action);
                }
                record Projection(String value) { }
                final class Caller {
                    static void invoke(Repository repository, JdbcClient.Rows<String> rows) {
                        long count = repository.calculate(null, Stream::count);
                        List<String> values = repository.calculate("value", Stream::toList);
                        long boxed = repository.mapped("value", Stream::count);
                        long expression = rows.handle(s -> s.count());
                        long reference = rows.handle(Stream::count);
                        rows.process(s -> s.forEach(System.out::println));
                        repository.export("value", s -> s.forEach(System.out::println));
                    }
                }
                """);
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
    }

    /**
     * Compiled generic parents retain calculation controls and binding aliases without parameter names.
     */
    @Test
    void compilesCalculationControlsFromCompiledParents() {
        for (boolean invalidAlias : new boolean[] {false, true}) {
            TestCompiler.Result parent = TestCompiler.builder().currentRelease().printDiagnostics(false)
                    .addClasspath(List.of(RuntimeType.class, JdbcClient.class, Data.class))
                    .addSource("Parent.java", """
                            package example;
                            import java.util.function.Function;
                            import java.util.stream.Stream;
                            import io.helidon.data.Data;
                            import io.helidon.data.jdbc.Jdbc;
                            public interface Parent<T> {
                                @Jdbc.Statement("SELECT :bound")
                                <R> R calculate(@Data.Param("bound") String value,
                                                %s Function<Stream<T>, R> rows);
                            }
                            """.formatted(invalidAlias ? "@Data.Param(\"callback\")" : ""))
                    .build().compile();
            assertThat(String.join("\n", parent.diagnostics()), parent.success(), is(true));
            TestCompiler.Result child = compiler().addClasspathEntry(parent.classOutput())
                    .addSource("Repository.java", """
                            package example;
                            import io.helidon.data.Data;
                            @Data.Repository @Data.Provider("jdbc")
                            public interface Repository extends Parent<String> { }
                            """).build().compile();
            assertThat(String.join("\n", child.diagnostics()), child.success(), is(!invalidAlias));
            if (invalidAlias) {
                assertThat(String.join("\n", child.diagnostics()), containsString("streaming control"));
            }
        }
    }

    /**
     * Calculation aliases are rejected on direct and inherited controls before binding planning.
     */
    @Test
    void rejectsCalculationAliasesThroughDiamonds() {
        for (String inheritance : List.of("", "extends Parent", "extends Left, Right")) {
            TestCompiler.Result result = compile("Repository.java", """
                    package example;
                    import java.util.function.Function;
                    import java.util.stream.Stream;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    interface Parent {
                        @Jdbc.Statement("SELECT :bound")
                        <R> R find(@Data.Param("bound") String value,
                                   @Data.Param("callback") Function<Stream<String>, R> action);
                    }
                    interface Left extends Parent { }
                    interface Right extends Parent { }
                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository %s {
                        @Jdbc.Statement("SELECT :bound")
                        <R> R find(@Data.Param("bound") String value, %s Function<Stream<String>, R> action);
                    }
                    """.formatted(inheritance, inheritance.isEmpty() ? "@Data.Param(\"callback\")" : ""));
            assertThat(String.join("\n", result.diagnostics()), result.success(), is(false));
            assertThat(String.join("\n", result.diagnostics()), containsString("streaming control"));
        }
    }

    /**
     * Compiles scalar, record, mapper and collision cases through the existing processor.
     */
    @Test
    void compilesStreamingControlsAndExistingBindings() {
        for (String mapping : List.of("", "@Jdbc.RowMapper", "@Jdbc.RowMapper(ValueMapper.class)")) {
            TestCompiler.Result result = compile("StreamingRepository.java", """
                    package example;
                    import java.util.function.Consumer;
                    import java.util.stream.Stream;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    import io.helidon.data.jdbc.JdbcClient;
                    final class ValueMapper implements JdbcClient.RowMapper<String> {
                        public String map(JdbcClient.Row row) { return row.get(1, String.class); }
                    }
                    @Data.Repository @Data.Provider("jdbc")
                    interface StreamingRepository {
                        @Jdbc.Statement("SELECT :value WHERE :value = :value")
                        %s
                        void find(String value, Consumer<Stream<String>> jdbcClient);
                        @Jdbc.Statement("SELECT ? AS value")
                        void records(Consumer<Stream<Projection>> SQL_RECORDS, String statement);
                    }
                    record Projection(String value) { }
                    """.formatted(mapping));
            assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
        }
    }

    /**
     * Streaming repositories compile with record elements and explicit mappers generated in the same round.
     */
    @Test
    void compilesGeneratedStreamingElementsAndMappers() {
        TestCompiler.Result result = compiler()
                .addProcessor(new AbstractProcessor() {
                    private boolean generated;

                    @Override
                    public Set<String> getSupportedAnnotationTypes() {
                        return Set.of("*");
                    }

                    @Override
                    public SourceVersion getSupportedSourceVersion() {
                        return SourceVersion.latestSupported();
                    }

                    @Override
                    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
                        if (generated || roundEnv.processingOver()) {
                            return false;
                        }
                        generated = true;
                        Map<String, String> sources = Map.of(
                                "GeneratedRow", """
                                        package example;
                                        public record GeneratedRow<T>(T value) { }
                                        """,
                                "GeneratedMapper", """
                                        package example;
                                        import io.helidon.data.jdbc.JdbcClient;
                                        public final class GeneratedMapper implements JdbcClient.RowMapper<GeneratedRow<String>> {
                                            public GeneratedRow<String> map(JdbcClient.Row row) {
                                                return new GeneratedRow<>(row.get("value", String.class));
                                            }
                                        }
                                        """,
                                "Repository", """
                                        package example;
                                        import java.util.function.Consumer;
                                        import java.util.function.Function;
                                        import java.util.stream.Stream;
                                        import io.helidon.data.Data;
                                        import io.helidon.data.jdbc.Jdbc;
                                        @Data.Repository @Data.Provider("jdbc")
                                        public interface Repository {
                                            @Jdbc.Statement("SELECT :bound AS value")
                                            void records(@Data.Param("bound") String value,
                                                         Consumer<Stream<GeneratedRow<String>>> action);
                                            @Jdbc.Statement("SELECT :bound AS value")
                                            @Jdbc.RowMapper(GeneratedMapper.class)
                                            void mapped(Consumer<Stream<GeneratedRow<String>>> action,
                                                        @Data.Param("bound") String value);
                                            @Jdbc.Statement("SELECT :bound AS value")
                                            <R> R recordsResult(@Data.Param("bound") String value,
                                                                Function<Stream<GeneratedRow<String>>, R> calculation);
                                            @Jdbc.Statement("SELECT :bound AS value")
                                            @Jdbc.RowMapper(GeneratedMapper.class)
                                            <R> R mappedResult(Function<Stream<GeneratedRow<String>>, R> calculation,
                                                               @Data.Param("bound") String value);
                                        }
                                        """);
                        for (var source : sources.entrySet()) {
                            try (var writer = processingEnv.getFiler()
                                    .createSourceFile("example." + source.getKey()).openWriter()) {
                                writer.write(source.getValue());
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                        }
                        return false;
                    }
                })
                .addSource("Trigger.java", """
                        package example;
                        @Deprecated final class Trigger { }
                        """).build().compile();

        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
        assertThat(Files.isRegularFile(result.classOutput().resolve("example/Repository__Jdbc.class")), is(true));
        assertThat(Files.isRegularFile(result.classOutput().resolve("example/GeneratedRow.class")), is(true));
        assertThat(Files.isRegularFile(result.classOutput().resolve("example/GeneratedMapper.class")), is(true));
    }

    /**
     * Supported method type parameters and checked exceptions survive direct and inherited streaming declarations.
     */
    @Test
    void preservesStreamingMethodGenericsAndCheckedExceptions() {
        for (boolean inherited : new boolean[] {false, true}) {
            TestCompiler.Result result = compile("Repository.java", """
                    package example;
                    import java.io.IOException;
                    import java.io.UncheckedIOException;
                    import java.util.function.Consumer;
                    import java.util.stream.Stream;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    interface Parent {
                        @Jdbc.Statement("SELECT :bound")
                        <E extends Exception> void find(@Data.Param("bound") String value,
                                                       Consumer<Stream<String>> action) throws E;
                    }
                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository %s {
                        %s
                    }
                    final class Caller {
                        static <E extends Exception> void consume(Repository__Jdbc repository,
                                                                 Consumer<Stream<String>> action) throws E {
                            repository.<E>find("value", action);
                        }
                        static void checked(Repository__Jdbc repository, Consumer<Stream<String>> action) {
                            try {
                                repository.<IOException>find("value", action);
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                        }
                    }
                    """.formatted(inherited ? "extends Parent" : "", inherited ? "" : """
                            @Jdbc.Statement("SELECT :bound")
                            <E extends Exception> void find(@Data.Param("bound") String value,
                                                           Consumer<Stream<String>> action) throws E;
                            """));
            assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
        }
    }

    /**
     * Unsupported controls and returned streams fail during generation.
     */
    @Test
    void rejectsUnsupportedStreamingShapes() {
        for (var invalid : List.of(
                Map.entry("void find(Consumer action)",
                          "must declare its stream type"),
                Map.entry("String find(Function action)",
                          "must declare its stream type"),
                Map.entry("String find(Function<Stream, String> action)",
                          "must have one concrete generic argument"),
                Map.entry("String find(Function<Stream<?>, String> action)",
                          "must have one concrete generic argument"),
                Map.entry("String find(Function<Stream<String>, ?> action)",
                          "without wildcards"),
                Map.entry("String find(Function<String, String> action)",
                          "must consume Stream<T>"),
                Map.entry("<T> String find(Function<Stream<T>, String> action)",
                          "cannot use the method type parameter"),
                Map.entry("void find(Function<Stream<String>, String> action)",
                          "must return a compatible value"),
                Map.entry("String find(Function<Stream<String>, Integer> action)",
                          "The Function callback result type"),
                Map.entry("String find(Function<Stream<String>, String> first, Consumer<Stream<String>> second)",
                          "exactly one Function"),
                Map.entry("@Jdbc.Execution(Jdbc.ExecutionType.UPDATE) long find(Function<Stream<String>, Long> action)",
                          "exactly one Function"),
                Map.entry("@Jdbc.GeneratedKeys long find(Function<Stream<String>, Long> action)",
                          "exactly one Function"),
                Map.entry("void find(Consumer<Stream> action)",
                          "must have one concrete generic argument"),
                Map.entry("void find(Consumer<Stream<?>> action)",
                          "must have one concrete generic argument"),
                Map.entry("<T> void find(Consumer<Stream<T>> action)",
                          "cannot use the method type parameter"),
                Map.entry("void find(Consumer<String> action)",
                          "must consume Stream<T>"),
                Map.entry("void find(Consumer<Stream<String>> first, Consumer<Stream<String>> second)",
                          "exactly one Function"),
                Map.entry("String find(Consumer<Stream<String>> action)",
                          "must return void"),
                Map.entry("Stream<String> find()",
                          "Collection, Map, and Stream types are not supported as row types"),
                Map.entry("@Jdbc.Execution(Jdbc.ExecutionType.UPDATE) void find(Consumer<Stream<String>> action)",
                          "exactly one Function"),
                Map.entry("@Jdbc.GeneratedKeys void find(Consumer<Stream<String>> action)",
                          "exactly one Function"))) {
            String declaration = invalid.getKey();
            TestCompiler.Result result = compile("InvalidRepository.java", """
                    package example;
                    import java.util.function.Consumer;
                    import java.util.function.Function;
                    import java.util.stream.Stream;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    @Data.Repository @Data.Provider("jdbc")
                    interface InvalidRepository {
                        @Jdbc.Statement("SELECT VALUE")
                        %s;
                    }
                    """.formatted(declaration));
            String diagnostics = String.join("\n", result.diagnostics());
            assertThat(declaration + "\n" + diagnostics, result.success(), is(false));
            assertThat(declaration, diagnostics, containsString(invalid.getValue()));
            assertThat(declaration, diagnostics, containsString("/InvalidRepository.java:"));
        }
    }

    /**
     * Calculation results follow Java assignment rules independently of row mapping.
     */
    @Test
    void validatesCalculationResultAssignments() {
        for (boolean compatible : new boolean[] {false, true}) {
            List<String> declarations = compatible ? List.of(
                    "long find(Function<Stream<String>, Integer> action)",
                    "Number find(Function<Stream<String>, Integer> action)",
                    "<R extends Number> Number find(Function<Stream<String>, R> action)",
                    "<R extends Integer> long find(Function<Stream<String>, R> action)",
                    "<R, S extends R> R find(Function<Stream<String>, S> action)",
                    "List<? extends Number> find(Function<Stream<String>, List<Integer>> action)",
                    "List<? super Integer> find(Function<Stream<String>, List<Number>> action)",
                    "List<?> find(Function<Stream<String>, List<String>> action)",
                    "Object[] find(Function<Stream<String>, String[]> action)",
                    "Object find(Function<Stream<String>, int[]> action)",
                    "<R> Object find(Function<Stream<String>, R[]> action)",
                    "<R> Object[] find(Function<Stream<String>, R[]> action)",
                    "Cloneable find(Function<Stream<String>, String[]> action)",
                    "<R> Cloneable find(Function<Stream<String>, R[]> action)",
                    "<R> Serializable find(Function<Stream<String>, R[]> action)",
                    "<R extends Comparable<R>> Object find(Function<Stream<String>, R> action)",
                    "Iterable<Integer> find(Function<Stream<String>, ArrayList<Integer>> action)",
                    "<R> List<R> find(Function<Stream<String>, ArrayList<R>> action)") : List.of(
                    "List<String> find(Function<Stream<String>, List<Integer>> action)",
                    "List<? extends Number> find(Function<Stream<String>, List<String>> action)",
                    "List<? super Number> find(Function<Stream<String>, List<Integer>> action)",
                    "Integer find(Function<Stream<String>, Long> action)",
                    "int find(Function<Stream<String>, Long> action)",
                    "Long find(Function<Stream<String>, Integer> action)",
                    "<R extends Number> R find(Function<Stream<String>, Integer> action)",
                    "<R> R find(Function<Stream<String>, Object> action)",
                    "int[] find(Function<Stream<String>, Integer[]> action)");
            for (String declaration : declarations) {
                TestCompiler.Result result = compile("AssignmentRepository.java", """
                        package example;
                        import java.io.Serializable;
                        import java.util.ArrayList;
                        import java.util.List;
                        import java.util.function.Function;
                        import java.util.stream.Stream;
                        import io.helidon.data.Data;
                        import io.helidon.data.jdbc.Jdbc;
                        @Data.Repository @Data.Provider("jdbc")
                        interface AssignmentRepository {
                            @Jdbc.Statement("SELECT VALUE")
                            %s;
                        }
                        """.formatted(declaration));
                String diagnostics = String.join("\n", result.diagnostics());
                assertThat(declaration + "\n" + diagnostics, result.success(), is(compatible));
                if (!compatible) {
                    assertThat(declaration, diagnostics, containsString("The Function callback result type"));
                    assertThat(declaration, diagnostics, containsString("/AssignmentRepository.java:"));
                    assertThat(declaration, diagnostics, containsString(declaration + ";"));
                }
            }
        }
    }


    /**
     * Retained JDBC declarations resolve stream elements from a separately compiled generic parent.
     */
    @Test
    void compilesInheritedGenericStreamingControl() {
        TestCompiler.Result parent = TestCompiler.builder().currentRelease().printDiagnostics(false)
                .addClasspath(List.of(RuntimeType.class, JdbcClient.class))
                .addSource("Parent.java", """
                        package example;
                        import java.util.function.Consumer;
                        import java.util.stream.Stream;
                        import io.helidon.data.jdbc.Jdbc;
                        public interface Parent<T> {
                            @Jdbc.Statement("SELECT ?")
                            void values(Consumer<Stream<T>> action, String value);
                        }
                        """).build().compile();
        assertThat(String.join("\n", parent.diagnostics()), parent.success(), is(true));
        TestCompiler.Result child = TestCompiler.builder().currentRelease().printDiagnostics(false)
                .addProcessor(AptProcessor::new)
                .addClasspath(List.of(RuntimeType.class, Data.class, JdbcClient.class, Service.class,
                                      Tx.class, Generated.class, TypeName.class, DataGeneratorProvider.class,
                                      RepositoryCodegenProvider.class, JdbcRepositoryGeneratorProvider.class))
                .addClasspathEntry(parent.classOutput())
                .addSource("Child.java", """
                        package example;
                        import io.helidon.data.Data;
                        @Data.Repository @Data.Provider("jdbc")
                        public interface Child extends Parent<String> { }
                        """).build().compile();
        assertThat(String.join("\n", child.diagnostics()), child.success(), is(true));
    }

    /**
     * Unrelated generic parents can declare the same streaming contract with either callback position.
     */
    @Test
    void compilesStreamingDiamondsWithNamedAndPositionalInputs() {
        for (boolean first : new boolean[] {false, true}) {
            for (String sql : List.of("SELECT ?", "SELECT :value")) {
                String parameters = first ? "Consumer<Stream<T>> action, T value"
                        : "T value, Consumer<Stream<T>> action";
                TestCompiler.Result result = compile("Repository.java", """
                        package example;
                        import java.util.function.Consumer;
                        import java.util.stream.Stream;
                        import io.helidon.data.Data;
                        import io.helidon.data.jdbc.Jdbc;
                        interface Left<T> {
                            @Jdbc.Statement("%s") void find(%s);
                        }
                        interface Right<T> {
                            @Jdbc.Statement("%s") void find(%s);
                        }
                        @Data.Repository @Data.Provider("jdbc")
                        public interface Repository extends Left<String>, Right<String> { }
                        """.formatted(sql, parameters, sql, parameters.replace("action", "rows")));
                assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
            }
        }
    }

    /**
     * Generic streaming diamonds retain their inputs and controls across separate parent compilation.
     */
    @Test
    void compilesSeparatelyCompiledStreamingDiamonds() {
        for (boolean first : new boolean[] {false, true}) {
            for (boolean named : new boolean[] {false, true}) {
                String parameters = first ? "Consumer<Stream<T>> action, T value"
                        : "T value, Consumer<Stream<T>> action";
                String sql = named ? "SELECT :value" : "SELECT ?";
                TestCompiler.Builder parents = TestCompiler.builder().currentRelease().printDiagnostics(false)
                        .addClasspath(List.of(RuntimeType.class, JdbcClient.class));
                if (named) {
                    parents.addOption("-parameters");
                }
                for (String name : List.of("Left", "Right")) {
                    parents.addSource(name + ".java", """
                            package example;
                            import java.util.function.Consumer;
                            import java.util.stream.Stream;
                            import io.helidon.data.jdbc.Jdbc;
                            public interface %s<T> {
                                @Jdbc.Statement("%s") void find(%s);
                            }
                            """.formatted(name, sql, parameters));
                }
                TestCompiler.Result parent = parents.build().compile();
                assertThat(String.join("\n", parent.diagnostics()), parent.success(), is(true));
                TestCompiler.Result result = compiler().addClasspathEntry(parent.classOutput())
                        .addSource("Repository.java", """
                                package example;
                                import io.helidon.data.Data;
                                @Data.Repository @Data.Provider("jdbc")
                                public interface Repository extends Left<String>, Right<String> { }
                                """).build().compile();
                assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
            }
        }
    }

    /**
     * Inheritance comparison uses original argument positions and still rejects incompatible named bindings.
     */
    @Test
    void rejectsConflictingStreamingDiamondBindings() {
        TestCompiler.Result result = compile("Repository.java", """
                package example;
                import java.util.function.Consumer;
                import java.util.stream.Stream;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                interface Left {
                    @Jdbc.Statement("SELECT :first, :second")
                    void find(String first, Consumer<Stream<String>> action, String second);
                }
                interface Right {
                    @Jdbc.Statement("SELECT :first, :second")
                    void find(String second, Consumer<Stream<String>> rows, String first);
                }
                @Data.Repository @Data.Provider("jdbc")
                public interface Repository extends Left, Right { }
                """);
        assertThat(result.success(), is(false));
        assertThat(String.join("\n", result.diagnostics()),
                   containsString("incompatible named SQL parameter bindings"));
    }

    /**
     * Filtering controls during inheritance does not admit invalid streaming declarations.
     */
    @Test
    void rejectsInvalidInheritedStreamingControls() {
        for (String declaration : List.of("void find(Consumer action)", "void find(Consumer<Stream> action)",
                "void find(Consumer<Stream<?>> action)", "void find(Consumer<String> action)",
                "String find(Consumer<Stream<String>> action)",
                "void find(Consumer<Stream<String>> first, Consumer<Stream<String>> second)")) {
            TestCompiler.Result result = compile("Repository.java", """
                    package example;
                    import java.util.function.Consumer;
                    import java.util.stream.Stream;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    interface Left { @Jdbc.Statement("SELECT VALUE") %s; }
                    interface Right { @Jdbc.Statement("SELECT VALUE") %s; }
                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository extends Left, Right { }
                    """.formatted(declaration, declaration));
            assertThat(declaration + String.join("\n", result.diagnostics()), result.success(), is(false));
        }
    }

    /**
     * Aliases survive generic parent compilation without Java parameter names and an override that omits them.
     */
    @Test
    void compilesAliasedStreamingDiamondsWithoutParameterNames() {
        for (boolean override : new boolean[] {false, true}) {
            for (boolean first : new boolean[] {false, true}) {
                TestCompiler.Builder parents = TestCompiler.builder().currentRelease().printDiagnostics(false)
                        .addClasspath(List.of(RuntimeType.class, JdbcClient.class, Data.class));
                for (String name : List.of("Left", "Right")) {
                    String parameter = name.equals("Left") ? "SQL_FIND" : "jdbcClient";
                    String input = "@Data.Param(\"bound\") T " + parameter;
                    String control = "Consumer<Stream<T>> rows";
                    parents.addSource(name + ".java", """
                            package example;
                            import java.util.function.Consumer;
                            import java.util.stream.Stream;
                            import io.helidon.data.Data;
                            import io.helidon.data.jdbc.Jdbc;
                            public interface %s<T> {
                                @Jdbc.Statement("SELECT :bound WHERE :bound = :bound") void find(%s);
                            }
                            """.formatted(name, first ? control + ", " + input : input + ", " + control));
                }
                TestCompiler.Result parent = parents.build().compile();
                assertThat(String.join("\n", parent.diagnostics()), parent.success(), is(true));
                String declaration = override ? """
                        @Override @Jdbc.Statement("SELECT :bound WHERE :bound = :bound")
                        void find(%s);
                        """.formatted(first ? "Consumer<Stream<String>> action, String renamed"
                                : "String renamed, Consumer<Stream<String>> action") : "";
                TestCompiler.Result child = compiler().addClasspathEntry(parent.classOutput())
                        .addSource("Repository.java", """
                                package example;
                                import java.util.function.Consumer;
                                import java.util.stream.Stream;
                                import io.helidon.data.Data;
                                import io.helidon.data.jdbc.Jdbc;
                                @Data.Repository @Data.Provider("jdbc")
                                public interface Repository extends Left<String>, Right<String> { %s }
                                """.formatted(declaration)).build().compile();
                assertThat(String.join("\n", child.diagnostics()), child.success(), is(true));
            }
        }
    }

    /**
     * A callback alias is rejected even when inherited or omitted by a child override.
     */
    @Test
    void rejectsAliasesOnStreamingControls() {
        for (String inheritance : List.of("", "extends Parent", "extends Left, Right")) {
            TestCompiler.Result result = compile("Repository.java", """
                    package example;
                    import java.util.function.Consumer;
                    import java.util.stream.Stream;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    interface Parent {
                        @Jdbc.Statement("SELECT :bound")
                        void find(@Data.Param("bound") String value, @Data.Param("callback") Consumer<Stream<String>> action);
                    }
                    interface Left extends Parent { }
                    interface Right extends Parent { }
                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository %s {
                        @Jdbc.Statement("SELECT :bound")
                        void find(@Data.Param("bound") String value, %s Consumer<Stream<String>> action);
                    }
                    """.formatted(inheritance, inheritance.isEmpty() ? "@Data.Param(\"callback\")" : ""));
            assertThat(String.join("\n", result.diagnostics()), result.success(), is(false));
            assertThat(String.join("\n", result.diagnostics()), containsString("@Data.Param"));
            assertThat(String.join("\n", result.diagnostics()), containsString("streaming control"));
        }
    }

    /**
     * A callback alias retained in a compiled parent remains invalid after an unannotated override.
     */
    @Test
    void rejectsCompiledAliasesOnStreamingControls() {
        TestCompiler.Result parent = TestCompiler.builder().currentRelease().printDiagnostics(false)
                .addClasspath(List.of(RuntimeType.class, JdbcClient.class, Data.class))
                .addSource("Parent.java", """
                        package example;
                        import java.util.function.Consumer;
                        import java.util.stream.Stream;
                        import io.helidon.data.Data;
                        import io.helidon.data.jdbc.Jdbc;
                        public interface Parent<T> {
                            @Jdbc.Statement("SELECT :bound")
                            void find(@Data.Param("bound") T value,
                                      @Data.Param("callback") Consumer<Stream<T>> action);
                        }
                        """).build().compile();
        assertThat(String.join("\n", parent.diagnostics()), parent.success(), is(true));
        TestCompiler.Result child = compiler().addClasspathEntry(parent.classOutput())
                .addSource("Repository.java", """
                        package example;
                        import java.util.function.Consumer;
                        import java.util.stream.Stream;
                        import io.helidon.data.Data;
                        import io.helidon.data.jdbc.Jdbc;
                        @Data.Repository @Data.Provider("jdbc")
                        public interface Repository extends Parent<String> {
                            @Override @Jdbc.Statement("SELECT :bound")
                            void find(String renamedValue, Consumer<Stream<String>> renamed);
                        }
                        """).build().compile();
        assertThat(String.join("\n", child.diagnostics()), child.success(), is(false));
        assertThat(String.join("\n", child.diagnostics()), containsString("@Data.Param"));
        assertThat(String.join("\n", child.diagnostics()), containsString("streaming control"));
    }

    /**
     * Aliased streaming inputs retain ordinary positional and duplicate binding restrictions.
     */
    @Test
    void rejectsInvalidAliasedStreamingInputs() {
        for (String declaration : List.of(
                "@Jdbc.Statement(\"SELECT ?\") void find(@Data.Param(\"bound\") String value, Consumer<Stream<String>> action)",
                "@Jdbc.Statement(\"SELECT ?\") String find(@Data.Param(\"bound\") String value, "
                        + "Function<Stream<String>, String> action)",
                "@Jdbc.Statement(\"SELECT :bound\") String find(@Data.Param(\"bound\") String first, "
                        + "Function<Stream<String>, String> action, @Data.Param(\"bound\") String second)",
                "@Jdbc.Statement(\"SELECT :bound\") void find(@Data.Param(\"bound\") String first, "
                        + "Consumer<Stream<String>> action, @Data.Param(\"bound\") String second)")) {
            TestCompiler.Result result = compile("Repository.java", """
                    package example;
                    import java.util.function.Consumer;
                    import java.util.function.Function;
                    import java.util.stream.Stream;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    @Data.Repository @Data.Provider("jdbc")
                    public interface Repository { %s; }
                    """.formatted(declaration));
            assertThat(String.join("\n", result.diagnostics()), result.success(), is(false));
        }
    }

    private static TestCompiler.Result compile(String fileName, String source) {
        return compiler().addSource(fileName, source).build().compile();
    }

    private static TestCompiler.Builder compiler() {
        return TestCompiler.builder()
                .currentRelease()
                .printDiagnostics(false)
                .addProcessor(AptProcessor::new)
                .addClasspath(List.of(RuntimeType.class,
                                      Data.class,
                                      JdbcClient.class,
                                      Service.class,
                                      Tx.class,
                                      Generated.class,
                                      TypeName.class,
                                      DataGeneratorProvider.class,
                                      RepositoryCodegenProvider.class,
                                      JdbcRepositoryGeneratorProvider.class));
    }
}
