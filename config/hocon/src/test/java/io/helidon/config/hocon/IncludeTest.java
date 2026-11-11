/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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

package io.helidon.config.hocon;

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import io.helidon.common.media.type.MediaTypes;
import io.helidon.config.ClasspathConfigSource;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.config.FileConfigSource;
import io.helidon.config.spi.ConfigParserException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IncludeTest {

    private static final String RELATIVE_PATH_TO_RESOURCE = "./src/test/resources/";

    @TempDir
    Path tempDir;

    @Test
    void testClasspathIncludesStayInsideRoot() throws IOException {
        Path root = Files.createDirectories(tempDir.resolve("classpath"));
        Path configDir = Files.createDirectories(root.resolve("config"));
        Files.writeString(configDir.resolve("application.conf"), """
                include "../shared.conf"
                include "../../outside.conf"
                """);
        Files.writeString(root.resolve("shared.conf"), "inside=value");
        Files.writeString(tempDir.resolve("outside.conf"), "outside=leaked");
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[] {root.toUri().toURL()}, null)) {
            Thread.currentThread().setContextClassLoader(loader);
            var source = ClasspathConfigSource.builder()
                    .resource("config/application.conf")
                    .parser(HoconConfigParser.create())
                    .build();
            Thread.currentThread().setContextClassLoader(original);
            Config config = Config.just(source);
            assertThat(config.get("inside").asString().get(), is("value"));
            assertThat(config.get("outside").exists(), is(false));
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @Test
    void testClasspathIncludesSelectMultiReleaseSibling() throws IOException {
        Path jar = tempDir.resolve("multi-release-config.jar");
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MULTI_RELEASE, "true");
        try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            var entries = Map.of("config/application.conf", "include \"sibling.conf\"",
                                 "config/sibling.conf", "selected=base",
                                 "META-INF/versions/9/config/sibling.conf", "selected=versioned");
            for (var entry : entries.entrySet()) {
                output.putNextEntry(new JarEntry(entry.getKey()));
                output.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        // Close the cached root-content JAR explicitly so temporary-file cleanup also works on Windows.
        try (var loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null);
             var jarFile = ((JarURLConnection) loader.getResource("config/application.conf").openConnection()).getJarFile()) {
            Thread.currentThread().setContextClassLoader(loader);
            ClasspathConfigSource source = ClasspathConfigSource.builder()
                    .resource("config/application.conf")
                    .parser(HoconConfigParser.create())
                    .build();
            Thread.currentThread().setContextClassLoader(original);

            Config config = Config.just(source);
            assertThat(config.get("selected").asString().get(), is("versioned"));
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @Test
    void testClasspathOptionalIncludeWithColonAbsent() throws IOException {
        assertClasspathIncludesAtJarRoot(Map.of("application.conf", """
                selected=main-value
                include "env:production.conf"
                """), "main-value");
    }

    @Test
    void testClasspathOptionalIncludeWithColonPresent() throws IOException {
        assertClasspathIncludesAtJarRoot(Map.of("application.conf", """
                selected=main-value
                include "env:production.conf"
                """, "env:production.conf", "selected=included-value"), "included-value");
    }

    @Test
    void testClasspathOptionalIncludeWithLeadingSlashAbsent() throws IOException {
        assertClasspathIncludesAtJarRoot(Map.of("application.conf", """
                selected=main-value
                include "/missing.conf"
                """), "main-value");
    }

    @Test
    void testClasspathOptionalIncludeWithLeadingSlashPresent() throws IOException {
        assertClasspathIncludesAtJarRoot(Map.of("application.conf", """
                selected=main-value
                include "/included.conf"
                """, "included.conf", "selected=included-value"), "included-value");
    }

    @Test
    void testClasspathOptionalIncludeWithRepeatedLeadingSlashesAbsent() throws IOException {
        assertClasspathIncludesAtJarRoot(Map.of("application.conf", """
                selected=main-value
                include "//missing.conf"
                """), "main-value");
    }

    @Test
    void testClasspathOptionalIncludeWithRepeatedLeadingSlashesPresent() throws IOException {
        assertClasspathIncludesAtJarRoot(Map.of("application.conf", """
                selected=main-value
                include "//included.conf"
                """, "included.conf", "selected=included-value"), "included-value");
    }

    @Test
    void testClasspathIncludes() {
        Config config = Config.just(ClasspathConfigSource.create("conf/application.conf"));

        String value = config.get("app.greeting").asString().orElse(null);

        assertThat("app.greeting should be loaded from application.conf", value, notNullValue());
        assertThat(value, is("Hello"));

        value = config.get("server.host").asString().orElse(null);

        assertThat("server.host should be loaded from included.conf", value, notNullValue());
        assertThat(value, is("localhost"));
    }

    @Test
    void testFilesIncludes() {
        Config config = Config.just(FileConfigSource.builder()
                                              .path(Paths.get(RELATIVE_PATH_TO_RESOURCE + "conf/application2.conf")));

        String value = config.get("app.greeting").asString().orElse(null);

        assertThat("app.greeting should be loaded from application2.conf", value, notNullValue());
        assertThat(value, is("Hello"));

        value = config.get("server.host").asString().orElse(null);

        assertThat("server.host should be loaded from sub/included.conf", value, notNullValue());
        assertThat(value, is("127.0.0.1"));
    }

    @Test
    void testSelfReferenceFromIncludedValue() {
        Config config = Config.just(ClasspathConfigSource.create("conf/self-reference-override.conf"));

        List<String> value = config.get("items")
                .asList(String.class)
                .orElse(List.of());

        assertThat(value, is(List.of("base-alpha",
                                     "base-beta",
                                     "override-alpha",
                                     "override-beta",
                                     "override-gamma")));
    }

    @Test
    void testBasicAuthEnabledServicesSelfReferenceFromIncludedProd() {
        Config config = Config.just(ClasspathConfigSource.create("conf/basic-auth-services.conf"));

        List<String> value = config.get("basicAuthEnabledServices")
                .asList(String.class)
                .orElse(List.of());

        assertThat(value, is(List.of("prod-alpha",
                                     "prod-beta",
                                     "canary-unstable-alpha",
                                     "canary-unstable-beta",
                                     "canary-unstable-gamma")));
    }

    @Test
    void testBasicAuthEnabledServicesSelfReferenceWithoutIncludedValueFails() {
        String hocon = ""
                + "basicAuthEnabledServices: ${basicAuthEnabledServices} [\n"
                + "  \"canary-unstable-alpha\",\n"
                + "  \"canary-unstable-beta\",\n"
                + "  \"canary-unstable-gamma\"\n"
                + "]\n";

        Config config = Config.just(ConfigSources.create(hocon, MediaTypes.APPLICATION_HOCON));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                                                () -> config.get("basicAuthEnabledServices")
                                                        .asList(String.class)
                                                        .get());

        assertThat(ex.getMessage(), is("Recursive update"));
    }

    @Test
    void testSelfReferenceKeepsNestedReferencesDeferred() {
        Config config = Config.builder(ConfigSources.create(Map.of("itemName", "external")),
                                       ClasspathConfigSource.create("conf/self-reference-deferred-override.conf"))
                .disableEnvironmentVariablesSource()
                .disableSystemPropertiesSource()
                .build();

        List<String> value = config.get("items")
                .asList(String.class)
                .orElse(List.of());

        assertThat(value, is(List.of("external", "override")));
    }

    @Test
    void testIncludesWithRequiredIncludeNotPresent() {
        ConfigParserException cpe = assertThrows(ConfigParserException.class, () ->
                Config.just(FileConfigSource.builder()
                                      .path(Paths.get(RELATIVE_PATH_TO_RESOURCE + "conf/application3.conf"))));
        assertThat(cpe.getMessage(), is("bogus.conf is missing"));
    }

    @Test
    void testClasspathIncludesNoExtension() {
        Config config = Config.just(ClasspathConfigSource.create("conf/application4.conf"));

        String value = config.get("app.greeting").asString().orElse(null);

        assertThat("app.greeting should be loaded from application.conf", value, notNullValue());
        assertThat(value, is("Hello"));

        value = config.get("server.host").asString().orElse(null);

        assertThat("server.host should be loaded from included.conf", value, notNullValue());
        assertThat(value, is("localhost"));

        value = config.get("server.port").asString().orElse(null);

        assertThat("server.port should be loaded from sub/included.conf", value, notNullValue());
        assertThat(value, is("8080"));
    }

    @Test
    void testIncludedReferenceOverridesBaseValue() {
        Config config = Config.builder()
                .disableEnvironmentVariablesSource()
                .disableSystemPropertiesSource()
                .addSource(ConfigSources.create(Map.of("T2_PROJECT", "ed_dedicated_intc",
                                                       "T2_FLEET", "ed-intc-omta")))
                .addSource(ClasspathConfigSource.create("conf/merge-reference-override.conf"))
                .build();

        assertThat(config.get("metrics.publishers.oci.enabled").asString().orElse(null), is("true"));
        assertThat(config.get("metrics.publishers.oci.gauge-sample-interval").asString().orElse(null), is("PT3S"));
        assertThat(config.get("metrics.publishers.oci.project").asString().orElse(null), is("ed_dedicated_intc"));
        assertThat(config.get("metrics.publishers.oci.fleet").asString().orElse(null), is("ed-intc-omta"));
        assertThat(config.get("metrics.publishers.oci.default-dimensions.project").asString().orElse(null),
                   is("ed_dedicated_intc"));
        assertThat(config.get("metrics.publishers.oci.default-dimensions.fleet").asString().orElse(null),
                   is("ed-intc-omta"));
    }

    private void assertClasspathIncludesAtJarRoot(Map<String, String> entries, String expectedValue) throws IOException {
        Path jar = tempDir.resolve("root-config.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar))) {
            for (var entry : entries.entrySet()) {
                output.putNextEntry(new JarEntry(entry.getKey()));
                output.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        // Close the cached root-content JAR explicitly so temporary-file cleanup also works on Windows.
        try (var loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, null);
             var jarFile = ((JarURLConnection) loader.getResource("application.conf").openConnection()).getJarFile()) {
            for (String resource : List.of("application.conf", "/application.conf")) {
                Thread.currentThread().setContextClassLoader(loader);
                ClasspathConfigSource source = ClasspathConfigSource.builder()
                        .resource(resource)
                        .parser(HoconConfigParser.create())
                        .build();
                Thread.currentThread().setContextClassLoader(original);

                Config config = Config.just(source);
                assertThat("Included value from " + resource, config.get("selected").asString().get(), is(expectedValue));
            }
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }
}
