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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.helidon.builder.api.Prototype;
import io.helidon.codegen.apt.AptProcessor;
import io.helidon.codegen.testing.TestCompiler;
import io.helidon.common.Generated;
import io.helidon.common.types.Annotation;
import io.helidon.config.Config;
import io.helidon.faulttolerance.Ft;
import io.helidon.service.registry.Service;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThanOrEqualTo;

class FtInterceptorNameCodegenTest {
    private static final String RETRIED_METHOD = """
            @Ft.Retry(calls = 2)
            String value() {
                return "value";
            }
            """;

    @Test
    void namesAreStableWhenServicesCompileTogetherOrSeparately() throws IOException {
        var services = new LinkedHashMap<String, String>();
        services.put("Catalog", RETRIED_METHOD);
        services.put("Inventory", RETRIED_METHOD);

        Path together = compile(services);
        Path reversed = compile(services.reversed());
        for (String service : services.keySet()) {
            Path alone = compile(Map.of(service, RETRIED_METHOD));
            String target = service + ".value()";
            String name = interceptorName(alone, "Retry", target);
            assertThat(interceptorName(together, "Retry", target), is(name));
            assertThat(interceptorName(reversed, "Retry", target), is(name));
        }
    }

    @Test
    void overloadsKeepTheirNamesWhenMethodsAreReorderedOrAdded() throws IOException {
        String overload = """
                @Ft.Retry(calls = 3)
                String value(String argument) {
                    return argument;
                }
                """;
        String other = """
                @Ft.Retry(calls = 2)
                String other() {
                    return "other";
                }
                """;
        Path original = compile(Map.of("Catalog", RETRIED_METHOD + overload));
        Path reordered = compile(Map.of("Catalog", other + overload + RETRIED_METHOD));

        String noArgs = interceptorName(original, "Retry", "Catalog.value()");
        String withArg = interceptorName(original, "Retry", "Catalog.value(java.lang.String)");
        assertThat(withArg, not(is(noArgs)));
        assertThat(interceptorName(reordered, "Retry", "Catalog.value()"), is(noArgs));
        assertThat(interceptorName(reordered, "Retry", "Catalog.value(java.lang.String)"), is(withArg));
    }

    @Test
    void annotationsOnTheSameMethodHaveDistinctNames() throws IOException {
        Path original = compile(Map.of("Catalog", RETRIED_METHOD));
        Path combined = compile(Map.of("Catalog", "@Ft.Timeout(time = \"PT1S\")\n" + RETRIED_METHOD));

        String retry = interceptorName(original, "Retry", "Catalog.value()");
        assertThat(interceptorName(combined, "Retry", "Catalog.value()"), is(retry));
        assertThat(interceptorName(combined, "Timeout", "Catalog.value()"), not(is(retry)));
    }

    @Test
    void longMethodNamesWithTheSameMultibytePrefixStayDistinct() throws IOException {
        // Without truncation, both generated class filenames exceed 255 UTF-8 bytes.
        String prefix = "read" + "界".repeat(80);
        Path generated = compile(Map.of("Catalog", """
                @Ft.Retry
                String %1$sA() {
                    return "a";
                }
                @Ft.Retry
                String %1$sB() {
                    return "b";
                }
                """.formatted(prefix)));

        String first = interceptorName(generated, "Retry", "Catalog." + prefix + "A()");
        String second = interceptorName(generated, "Retry", "Catalog." + prefix + "B()");
        assertThat(first, not(is(second)));
        for (String name : List.of(first, second)) {
            assertThat(name, name.getBytes(StandardCharsets.UTF_8).length, lessThanOrEqualTo(255 - ".class".length()));
        }
    }

    private static Path compile(Map<String, String> services) {
        var compiler = TestCompiler.builder()
                .currentRelease()
                .addClasspath(List.of(Annotation.class, Config.class, Ft.class, Generated.class, Prototype.class, Service.class))
                .addProcessor(AptProcessor::new);
        services.forEach((name, methods) -> compiler.addSource(name + ".java", """
                package com.example;

                import io.helidon.faulttolerance.Ft;
                import io.helidon.service.registry.Service;

                @Service.Singleton
                class %s {
                %s
                }
                """.formatted(name, methods.indent(4).stripTrailing())));
        var result = compiler.build().compile();
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
        return result.sourceOutput().resolve("com/example");
    }

    private static String interceptorName(Path generated, String annotation, String target) throws IOException {
        String qualifier = "@Service.Named(\"com.example." + target + "\")";
        List<String> names = new ArrayList<>();
        try (var sources = Files.list(generated)) {
            for (Path source : sources.toList()) {
                String fileName = source.getFileName().toString();
                if (fileName.contains("__" + annotation) && Files.readString(source).contains(qualifier)) {
                    names.add(fileName.substring(0, fileName.length() - ".java".length()));
                }
            }
        }
        assertThat(annotation + " interceptor for " + target, names, hasSize(1));
        return names.getFirst();
    }
}
