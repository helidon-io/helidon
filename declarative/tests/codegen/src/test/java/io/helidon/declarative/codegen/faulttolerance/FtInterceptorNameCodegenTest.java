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

package io.helidon.declarative.codegen.faulttolerance;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import io.helidon.builder.api.Prototype;
import io.helidon.codegen.apt.AptProcessor;
import io.helidon.codegen.testing.TestCompiler;
import io.helidon.common.Generated;
import io.helidon.common.types.Annotation;
import io.helidon.config.Config;
import io.helidon.faulttolerance.Ft;
import io.helidon.service.registry.Service;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class FtInterceptorNameCodegenTest {
    @Test
    void overloadsAreNumberedBySignatureWithinEachService() throws IOException {
        Path generated = compile("""
                @Service.Singleton
                class Catalog {
                    @Ft.Retry
                    @Ft.Timeout(time = "PT1S")
                    String value(String argument) {
                        return argument;
                    }

                    @Ft.Retry
                    String value(int argument) {
                        return Integer.toString(argument);
                    }

                    @Ft.Retry
                    String name() {
                        return "catalog";
                    }
                }

                @Service.Singleton
                class Inventory {
                    @Ft.Retry
                    String value() {
                        return "value";
                    }
                }
                """);

        assertThat(Files.readString(generated.resolve("Catalog_value__Retry.java")),
                   containsString("@Service.Named(\"com.example.Catalog.value(int)\")"));
        assertThat(Files.readString(generated.resolve("Catalog_value__Retry_1.java")),
                   containsString("@Service.Named(\"com.example.Catalog.value(java.lang.String)\")"));
        assertThat(Files.readString(generated.resolve("Catalog_value__Timeout.java")),
                   containsString("@Service.Named(\"com.example.Catalog.value(java.lang.String)\")"));
        assertThat(Files.readString(generated.resolve("Catalog_name__Retry.java")),
                   containsString("@Service.Named(\"com.example.Catalog.name()\")"));
        assertThat(Files.readString(generated.resolve("Inventory_value__Retry.java")),
                   containsString("@Service.Named(\"com.example.Inventory.value()\")"));
    }

    @Test
    void methodNamesDifferingOnlyInCaseAreNumberedBySignature() throws IOException {
        Path generated = compile("""
                @Service.Singleton
                class Catalog {
                    @Ft.Retry
                    String readUrl() {
                        return "a";
                    }

                    @Ft.Retry
                    String readURL() {
                        return "b";
                    }
                }
                """);

        assertThat(Files.readString(generated.resolve("Catalog_readURL__Retry.java")),
                   containsString("@Service.Named(\"com.example.Catalog.readURL()\")"));
        assertThat(Files.readString(generated.resolve("Catalog_readUrl__Retry_1.java")),
                   containsString("@Service.Named(\"com.example.Catalog.readUrl()\")"));
    }

    @Test
    void methodsWithTheSameTruncatedPrefixAreNumberedBySignature() throws IOException {
        // Each 界 takes three UTF-8 bytes, so truncation drops the final A or B
        // and leaves both methods with the same interceptor name prefix.
        String prefix = "read" + "界".repeat(80);
        Path generated = compile("""
                @Service.Singleton
                class Catalog {
                    @Ft.Retry
                    String %1$sB() {
                        return "b";
                    }

                    @Ft.Retry
                    String %1$sA() {
                        return "a";
                    }
                }
                """.formatted(prefix));

        try (var sources = Files.newDirectoryStream(generated, "Catalog_read*__Retry.java")) {
            Path first = sources.iterator().next();
            Path second = generated.resolve(first.getFileName().toString().replace(".java", "_1.java"));
            assertThat(Files.readString(first),
                       containsString("@Service.Named(\"com.example.Catalog." + prefix + "A()\")"));
            assertThat(Files.readString(second),
                       containsString("@Service.Named(\"com.example.Catalog." + prefix + "B()\")"));
        }
    }

    private static Path compile(String services) {
        var result = TestCompiler.builder()
                .currentRelease()
                .addClasspath(List.of(Annotation.class, Config.class, Ft.class, Generated.class, Prototype.class, Service.class))
                .addProcessor(AptProcessor::new)
                .addSource("Catalog.java", """
                        package com.example;

                        import io.helidon.faulttolerance.Ft;
                        import io.helidon.service.registry.Service;

                        """ + services)
                .build()
                .compile();

        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
        return result.sourceOutput().resolve("com/example");
    }
}
