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
import java.nio.file.Files;
import java.util.List;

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

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class JdbcBatchSizeInheritanceTest {
    @Test
    void preservesSizedGenericContractsAndRequiresExplicitDiamondResolution() throws IOException {
        for (boolean binary : List.of(false, true)) {
            for (String rightSize : List.of("@Jdbc.BatchSize(3)", "@Jdbc.BatchSize(2)", "")) {
                String contracts = """
                        package example;
                        import java.util.*;
                        import io.helidon.data.jdbc.*;
                        public class Contracts {
                            public interface Left<T> {
                                @Jdbc.Statement("insert into T values (?)") @Jdbc.BatchSize(3)
                                JdbcClient.BatchResult insert(Iterable<T> rows);
                            }
                            public interface Right {
                                @Jdbc.Statement("insert into T values (?)") %s
                                JdbcClient.BatchResult insert(Iterable<String> rows);
                            }
                        }
                        """.formatted(rightSize);
                for (boolean override : List.of(false, true)) {
                    String scenario = "Verify the sized diamond with binary=" + binary + ", right annotation [" + rightSize
                            + "] and override=" + override + ".";
                    TestCompiler.Builder builder = TestCompiler.builder().currentRelease().printDiagnostics(false)
                            .addProcessor(AptProcessor::new)
                            .addClasspath(List.of(RuntimeType.class, Config.class, OptionalValue.class, Data.class,
                                                  JdbcClient.class, Service.class, Tx.class, Generated.class, TypeName.class,
                                                  DataGeneratorProvider.class, RepositoryCodegenProvider.class,
                                                  JdbcRepositoryGeneratorProvider.class));
                    if (binary) {
                        TestCompiler.Result parent = TestCompiler.builder().currentRelease().printDiagnostics(false)
                                .addClasspath(List.of(JdbcClient.class)).addSource("Contracts.java", contracts).build().compile();
                        assertThat(scenario + " The parent must compile.\n" + String.join("\n", parent.diagnostics()),
                                   parent.success(), is(true));
                        builder.addClasspathEntry(parent.classOutput());
                    } else {
                        builder.addSource("Contracts.java", contracts);
                    }
                    TestCompiler.Result child = builder.addSource("Sized.java", """
                            package example;
                            import java.util.*;
                            import io.helidon.data.Data;
                            import io.helidon.data.jdbc.*;
                            @Data.Repository @Data.Provider("jdbc")
                            interface Sized extends Contracts.Left<String>, Contracts.Right {
                                %s
                            }
                            """.formatted(override ? """
                                    @Override @Jdbc.Statement("insert into T values (?)") @Jdbc.BatchSize(1)
                                    JdbcClient.BatchResult insert(Iterable<String> rows);
                                    """ : "")).build().compile();
                    boolean valid = override || rightSize.equals("@Jdbc.BatchSize(3)");
                    assertThat(scenario + " The child compilation must match the expected outcome.\n" + String.join("\n",
                               child.diagnostics()), child.success(),
                               is(valid));
                    if (valid) {
                        assertThat(scenario, Files.readString(child.sourceOutput().resolve("example/Sized__Jdbc.java")),
                                   containsString(", " + (override ? 1 : 3) + ", ("));
                    } else {
                        assertThat(scenario, String.join("\n", child.diagnostics()),
                                   containsString("conflicting JDBC or transaction annotations"));
                    }
                }
            }
        }
    }

    @Test
    void rejectsInvalidSizesRetainedBySeparatelyCompiledGenericParents() {
        for (int size : new int[] {0, -1}) {
            String scenario = "Verify the separately compiled parent with batch size " + size + ".";
            TestCompiler.Result parent = TestCompiler.builder().currentRelease().printDiagnostics(false)
                    .addClasspath(List.of(JdbcClient.class))
                    .addSource("Parent.java", """
                            package example;
                            import io.helidon.data.jdbc.*;
                            public interface Parent<T> {
                                @Jdbc.Statement("insert into T values (?)") @Jdbc.BatchSize(%s)
                                JdbcClient.BatchResult insert(Iterable<T> rows);
                            }
                            """.formatted(size)).build().compile();
            assertThat(scenario + " The parent must compile.\n" + String.join("\n", parent.diagnostics()), parent.success(),
                       is(true));
            TestCompiler.Result child = TestCompiler.builder().currentRelease().printDiagnostics(false)
                    .addProcessor(AptProcessor::new)
                    .addClasspath(List.of(RuntimeType.class, Config.class, OptionalValue.class, Data.class, JdbcClient.class,
                            Service.class, Tx.class, Generated.class, TypeName.class, DataGeneratorProvider.class,
                            RepositoryCodegenProvider.class, JdbcRepositoryGeneratorProvider.class))
                    .addClasspathEntry(parent.classOutput()).addSource("Child.java", """
                            package example;
                            import io.helidon.data.Data;
                            @Data.Repository @Data.Provider("jdbc")
                            interface Child extends Parent<String> { }
                            """).build().compile();
            assertThat(scenario + " The child compilation must match the expected outcome.", child.success(), is(false));
            assertThat(scenario, String.join("\n", child.diagnostics()),
                       containsString("The batch size must be greater than zero."));
        }
    }
}
