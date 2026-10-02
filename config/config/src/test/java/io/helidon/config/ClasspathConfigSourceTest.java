/*
 * Copyright (c) 2019, 2026 Oracle and/or its affiliates.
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

package io.helidon.config;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import io.helidon.common.media.type.MediaType;
import io.helidon.common.media.type.MediaTypes;
import io.helidon.config.spi.ConfigSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.common.testing.junit5.OptionalMatcher.optionalValue;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests {@link io.helidon.config.ClasspathConfigSource}.
 */
public class ClasspathConfigSourceTest {

    private static final MediaType TEST_MEDIA_TYPE = MediaTypes.create("my/media/type");

    @TempDir
    Path tempDir;

    @Test
    void testRelativeResourceUsesOriginalContextClassLoader() throws IOException {
        Path resourceDir = Files.createDirectories(tempDir.resolve("config"));
        Files.writeString(resourceDir.resolve("application.conf"), "include \"sibling.conf\"");
        Files.writeString(resourceDir.resolve("sibling.conf"), "from-context-loader");
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[] {tempDir.toUri().toURL()}, null)) {
            Thread.currentThread().setContextClassLoader(loader);
            ClasspathConfigSource source = ClasspathConfigSource.create("/config/application.conf");
            Thread.currentThread().setContextClassLoader(original);

            try (var stream = source.relativeResolver().apply("sibling.conf").orElseThrow()) {
                assertThat(new String(stream.readAllBytes(), StandardCharsets.UTF_8), is("from-context-loader"));
            }
            assertThat(source.relativeResolver().apply("missing.conf"), is(Optional.empty()));
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @Test
    void testRelativeResourceFallsBackToAnotherClassPathRoot() throws IOException {
        Path applicationRoot = Files.createDirectories(tempDir.resolve("application"));
        Path applicationConfig = Files.createDirectories(applicationRoot.resolve("config"));
        Files.writeString(applicationConfig.resolve("application.conf"), "include \"sibling.conf\"");
        Path includeRoot = Files.createDirectories(tempDir.resolve("include"));
        Path includeConfig = Files.createDirectories(includeRoot.resolve("config"));
        Files.writeString(includeConfig.resolve("sibling.conf"), "from-other-root");
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[] {applicationRoot.toUri().toURL(), includeRoot.toUri().toURL()}, null)) {
            Thread.currentThread().setContextClassLoader(loader);
            ClasspathConfigSource source = ClasspathConfigSource.create("/config/application.conf");
            Thread.currentThread().setContextClassLoader(original);

            try (var stream = source.relativeResolver().apply("sibling.conf").orElseThrow()) {
                assertThat(new String(stream.readAllBytes(), StandardCharsets.UTF_8), is("from-other-root"));
            }
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @Test
    void testCreateAllResolvesSiblingFromEachResource() throws IOException {
        var roots = new ArrayList<URL>();
        for (String value : List.of("first", "second")) {
            Path root = Files.createDirectory(tempDir.resolve(value));
            Path resourceDir = Files.createDirectory(root.resolve("config"));
            Files.writeString(resourceDir.resolve("application.conf"), "include \"sibling.conf\"");
            Files.writeString(resourceDir.resolve("sibling.conf"), value);
            roots.add(root.toUri().toURL());
        }
        assertCreateAllSiblings(roots);
    }

    @Test
    void testCreateAllResolvesSiblingFromEachJar() throws IOException {
        var roots = new ArrayList<URL>();
        for (String value : List.of("first", "second")) {
            Path jar = tempDir.resolve(value + ".jar");
            try (var output = new JarOutputStream(Files.newOutputStream(jar))) {
                output.putNextEntry(new JarEntry("config/application.conf"));
                output.write("include \"sibling.conf\"".getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
                output.putNextEntry(new JarEntry("config/sibling.conf"));
                output.write(value.getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
            roots.add(jar.toUri().toURL());
        }
        assertCreateAllSiblings(roots);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testRelativeResourceSelectsMultiReleaseSibling(boolean versionedApplication) throws IOException {
        URL jar = createMultiReleaseJar(tempDir.resolve("multi release.jar"), "versioned", versionedApplication);
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[] {jar}, null)) {
            Thread.currentThread().setContextClassLoader(loader);
            ClasspathConfigSource source = ClasspathConfigSource.create("/config/application.conf");
            Thread.currentThread().setContextClassLoader(original);

            for (String sibling : List.of("sibling.conf", "./sibling.conf", "../config/sibling.conf")) {
                try (var stream = source.relativeResolver().apply(sibling).orElseThrow()) {
                    assertThat("Runtime version selected for " + sibling,
                               new String(stream.readAllBytes(), StandardCharsets.UTF_8), is("versioned"));
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @ParameterizedTest
    @CsvSource({"application.conf,false", "/application.conf,false", "config/application.conf,false",
            "/config/application.conf,false", "application.conf,true", "/application.conf,true",
            "config/application.conf,true", "/config/application.conf,true"})
    void testJarRelativeResourcesWithColonAndLeadingSlash(String resource, boolean allResources) throws IOException {
        String cleaned = resource.startsWith("/") ? resource.substring(1) : resource;
        String directory = cleaned.substring(0, cleaned.lastIndexOf('/') + 1);
        var roots = new ArrayList<URL>();
        for (String value : List.of("first", "second")) {
            Path jar = tempDir.resolve(value + ".jar");
            var manifest = new Manifest();
            manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
            manifest.getMainAttributes().put(Attributes.Name.MULTI_RELEASE, "true");
            try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
                writeJarEntry(output, cleaned, "include \"env:production.conf\"");
                writeJarEntry(output, directory + "env:production.conf", value + "-base");
                writeJarEntry(output, "META-INF/versions/17/" + directory + "env:production.conf", value);
            }
            roots.add(jar.toUri().toURL());
        }

        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(roots.toArray(URL[]::new), null)) {
            Thread.currentThread().setContextClassLoader(loader);
            Collection<?> sources = allResources ? ClasspathConfigSource.createAll(resource)
                    : List.of(ClasspathConfigSource.create(resource));
            Thread.currentThread().setContextClassLoader(original);

            for (String sibling : List.of("env:production.conf", "./env:production.conf", "sub/../env:production.conf",
                                          "/env:production.conf", "//env:production.conf")) {
                var values = new ArrayList<String>();
                for (Object candidate : sources) {
                    var source = (ClasspathConfigSource) candidate;
                    for (String missing : List.of("missing:include.conf", "/missing.conf", "//missing.conf")) {
                        assertThat("Optional include " + missing + " from " + resource,
                                   source.relativeResolver().apply(missing), is(Optional.empty()));
                    }
                    try (var stream = source.relativeResolver().apply(sibling).orElseThrow()) {
                        values.add(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
                assertThat("Same-JAR runtime version selected for " + sibling,
                           values, is(allResources ? List.of("first", "second") : List.of("first")));
            }
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testCreateAllResolvesMultiReleaseSiblingFromEachJar(boolean versionedApplication) throws IOException {
        var roots = new ArrayList<URL>();
        for (String value : List.of("first", "second")) {
            roots.add(createMultiReleaseJar(tempDir.resolve(value + ".jar"), value, versionedApplication));
        }
        assertCreateAllSiblings(roots);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testCreateAllEnumeratesSiblingOncePerSourceGroup(boolean metaConfig) throws IOException {
        var roots = new ArrayList<URL>();
        var expected = new ArrayList<String>();
        for (int i = 0; i < 16; i++) {
            String value = "source-" + i;
            roots.add(createMultiReleaseJar(tempDir.resolve(value + ".jar"), value, true));
            expected.add(value);
        }
        Config metadata = Config.just(MapConfigSource.create(Map.of("resource", "config/application.conf")));
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new CountingClassLoader(roots.toArray(URL[]::new), null)) {
            for (int group = 1; group <= 2; group++) {
                Thread.currentThread().setContextClassLoader(loader);
                Collection<?> sources = metaConfig ? ClasspathConfigSource.createAll(metadata)
                        : ClasspathConfigSource.createAll("config/application.conf");
                Thread.currentThread().setContextClassLoader(original);

                assertThat(readSiblings(sources), is(expected));
                assertThat("Each source group enumerates the sibling once", loader.enumerations.get(), is(group));
                assertThat("Each sibling candidate is visited once per group", loader.visited.get(), is(group * roots.size()));
            }
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @Test
    void testCreateAllSharesFallbackWithoutChangingClassLoaderPreference() throws IOException {
        var roots = new ArrayList<URL>();
        for (String name : List.of("first-app", "second-app", "enumerated", "preferred")) {
            Path jar = tempDir.resolve(name + ".jar");
            try (var output = new JarOutputStream(Files.newOutputStream(jar))) {
                writeJarEntry(output, name.endsWith("-app") ? "config/application.conf" : "config/sibling.conf", name);
            }
            roots.add(jar.toUri().toURL());
        }
        URL preferred = URI.create("jar:" + roots.getLast().toExternalForm() + "!/config/sibling.conf").toURL();
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new CountingClassLoader(roots.toArray(URL[]::new), preferred)) {
            Thread.currentThread().setContextClassLoader(loader);
            var sources = ClasspathConfigSource.createAll("config/application.conf");
            Thread.currentThread().setContextClassLoader(original);

            assertThat(readSiblings(sources), is(List.of("preferred", "preferred")));
            assertThat("Sibling enumeration is shared", loader.enumerations.get(), is(1));
            assertThat("The original loader's fallback is shared", loader.fallbacks.get(), is(1));
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void testSiblingEnumerationNotFoundUsesPreferredFallback(int sourceCount) throws IOException {
        List<URL> roots = createMultiReleaseJars(sourceCount);
        URL preferred = Files.writeString(tempDir.resolve("preferred.conf"), "preferred").toUri().toURL();
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new CountingClassLoader(roots.toArray(URL[]::new), preferred)) {
            loader.enumerationFailure = new FileNotFoundException("Sibling enumeration unavailable");
            Thread.currentThread().setContextClassLoader(loader);
            var sources = ClasspathConfigSource.createAll("config/application.conf");
            Thread.currentThread().setContextClassLoader(original);

            assertThat(readSiblings(sources), is(Collections.nCopies(sourceCount, "preferred")));
            assertThat(loader.fallbacks.get(), is(1));
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void testSiblingEnumerationFailurePreservesCauseAndAllowsRetry(int sourceCount) throws IOException {
        List<URL> roots = createMultiReleaseJars(sourceCount);
        var failure = new IOException("Sibling enumeration failed");
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new CountingClassLoader(roots.toArray(URL[]::new), null)) {
            loader.enumerationFailure = failure;
            Thread.currentThread().setContextClassLoader(loader);
            var sources = ClasspathConfigSource.createAll("config/application.conf");
            Thread.currentThread().setContextClassLoader(original);

            for (Object candidate : sources) {
                var source = (ClasspathConfigSource) candidate;
                var exception = assertThrows(ConfigException.class, () -> source.relativeResolver().apply("sibling.conf"));
                assertThat(exception.getMessage(),
                           is("Failed to read configuration from classpath, resource: config/sibling.conf"));
                assertThat(exception.getCause(), sameInstance(failure));
            }
            assertThat(loader.fallbacks.get(), is(0));

            loader.enumerationFailure = null;
            assertThat(readSiblings(sources), is(sourceCount == 1 ? List.of("source-0") : List.of("source-0", "source-1")));
            assertThat(loader.fallbacks.get(), is(0));
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void testMissingFallbackStreamRemainsFailure(int sourceCount) throws IOException {
        List<URL> roots = createMultiReleaseJars(sourceCount);
        URL preferred = tempDir.resolve("missing.conf").toUri().toURL();
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new CountingClassLoader(roots.toArray(URL[]::new), preferred)) {
            loader.enumerationFailure = new FileNotFoundException("Sibling enumeration unavailable");
            Thread.currentThread().setContextClassLoader(loader);
            var sources = ClasspathConfigSource.createAll("config/application.conf");
            Thread.currentThread().setContextClassLoader(original);

            for (Object candidate : sources) {
                var source = (ClasspathConfigSource) candidate;
                var exception = assertThrows(ConfigException.class, () -> source.relativeResolver().apply("sibling.conf"));
                assertThat(exception.getMessage(),
                           is("Failed to read configuration from classpath, resource: config/sibling.conf"));
                assertThat(exception.getCause(), instanceOf(FileNotFoundException.class));
            }
            assertThat(loader.fallbacks.get(), is(1));
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @Test
    void testSingletonGroupDoesNotEnumerateUnrelatedSiblings() throws IOException {
        var roots = new ArrayList<URL>();
        for (int i = 0; i < 16; i++) {
            Path jar = tempDir.resolve("source-" + i + ".jar");
            var manifest = new Manifest();
            manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
            manifest.getMainAttributes().put(Attributes.Name.MULTI_RELEASE, "true");
            try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
                if (i == 0) {
                    writeJarEntry(output, "config/application.conf", "include \"sibling.conf\"");
                }
                writeJarEntry(output, "config/sibling.conf", "base");
                writeJarEntry(output, "META-INF/versions/17/config/sibling.conf", "source-" + i);
            }
            roots.add(jar.toUri().toURL());
        }
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new CountingClassLoader(roots.toArray(URL[]::new), null)) {
            Thread.currentThread().setContextClassLoader(loader);
            var sources = ClasspathConfigSource.createAll("config/application.conf");
            Thread.currentThread().setContextClassLoader(original);

            assertThat(readSiblings(sources), is(List.of("source-0")));
            assertThat("A singleton group stops at its own sibling", loader.visited.get(), is(1));
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @Test
    public void testDescriptionMandatory() {
        ConfigSource configSource = ConfigSources.classpath("application.conf").build();

        assertThat(configSource.description(), is("ClasspathConfig[application.conf]"));
    }

    @Test
    public void testDescriptionOptional() {
        ConfigSource configSource = ConfigSources.classpath("application.conf").optional().build();

        assertThat(configSource.description(), is("ClasspathConfig[application.conf]?"));
    }

    @Test
    public void testGetMediaTypeSet() {
        ClasspathConfigSource configSource = ConfigSources.classpath("application.conf")
                .optional()
                .mediaType(TEST_MEDIA_TYPE)
                .build();

        assertThat(configSource.mediaType(), is(Optional.of(TEST_MEDIA_TYPE)));
    }

    @Test
    public void testGetMediaTypeGuessed() {
        ClasspathConfigSource configSource = ConfigSources.classpath("logging.properties")
                .optional()
                .build();

              assertThat(configSource.load().get().mediaType(),
                         optionalValue(is(MediaTypes.TEXT_PROPERTIES)));
    }

    @Test
    public void testGetMediaTypeUnknown() {
        ClasspathConfigSource configSource = ConfigSources.classpath("application.unknown")
                .optional()
                .build();

        assertThat(configSource.mediaType(), is(Optional.empty()));
    }

    @Test
    public void testLoadNotExists() {
        ClasspathConfigSource configSource = ConfigSources.classpath("application.unknown")
                .build();

        assertThat(configSource.load(), is(Optional.empty()));
    }

    @Test
    public void testLoadExists() {
        ConfigSource configSource = ConfigSources.classpath("io/helidon/config/application.conf")
                .mediaType(MediaTypes.APPLICATION_HOCON)
                .build();
    }

    @Test
    public void testBuilder() {
        ConfigSource configSource = ConfigSources.classpath("application.conf").build();

        assertThat(configSource, notNullValue());
    }

    @Test
    public void testBuilderWithMediaType() {
        ConfigSource configSource = ConfigSources.classpath("io/helidon/config/application.conf")
                .mediaType(MediaTypes.APPLICATION_HOCON)
                .build();

        assertThat(configSource, notNullValue());
    }

    @Test
    public void testLoadWithNullContextClassLoader() {
        ClassLoader original = Thread.currentThread().getContextClassLoader();

        try {
            Thread.currentThread().setContextClassLoader(null);

            ClasspathConfigSource configSource = ConfigSources.classpath("logging.properties")
                    .optional()
                    .build();

            assertThat(configSource.load().get().mediaType(),
                       optionalValue(is(MediaTypes.TEXT_PROPERTIES)));
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    private static URL createMultiReleaseJar(Path jar, String value, boolean versionedApplication) throws IOException {
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MULTI_RELEASE, "true");
        try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            writeJarEntry(output, "config/application.conf", "include \"sibling.conf\"");
            if (versionedApplication) {
                writeJarEntry(output, "META-INF/versions/9/config/application.conf", "include \"sibling.conf\"");
            }
            writeJarEntry(output, "config/sibling.conf", value + "-base");
            writeJarEntry(output, "META-INF/versions/9/config/sibling.conf", value + "-java9");
            writeJarEntry(output, "META-INF/versions/17/config/sibling.conf", value);
            writeJarEntry(output, "META-INF/versions/" + (Runtime.version().feature() + 1) + "/config/sibling.conf",
                          value + "-future");
        }
        return jar.toUri().toURL();
    }

    private static void writeJarEntry(JarOutputStream output, String name, String value) throws IOException {
        output.putNextEntry(new JarEntry(name));
        output.write(value.getBytes(StandardCharsets.UTF_8));
        output.closeEntry();
    }

    private static List<String> readSiblings(Collection<?> sources) throws IOException {
        var values = new ArrayList<String>();
        for (Object candidate : sources) {
            var source = (ClasspathConfigSource) candidate;
            try (var stream = source.relativeResolver().apply("sibling.conf").orElseThrow()) {
                values.add(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return values;
    }

    private static void assertCreateAllSiblings(List<URL> roots) throws IOException {
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(roots.toArray(URL[]::new), null)) {
            Thread.currentThread().setContextClassLoader(loader);
            var sources = ClasspathConfigSource.createAll("config/application.conf");
            Thread.currentThread().setContextClassLoader(original);

            var values = new ArrayList<String>();
            for (Object candidate : sources) {
                var source = (ClasspathConfigSource) candidate;
                assertThat(source.toString(), is("classpath: config/application.conf"));
                try (var stream = source.relativeResolver().apply("sibling.conf").orElseThrow()) {
                    values.add(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
                }
                assertThat(source.relativeResolver().apply("missing.conf"), is(Optional.empty()));
            }
            assertThat(values, contains("first", "second"));
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    private List<URL> createMultiReleaseJars(int sourceCount) throws IOException {
        var roots = new ArrayList<URL>();
        for (int i = 0; i < sourceCount; i++) {
            String value = "source-" + i;
            roots.add(createMultiReleaseJar(tempDir.resolve(value + ".jar"), value, true));
        }
        return roots;
    }

    private static final class CountingClassLoader extends URLClassLoader {
        private final AtomicInteger enumerations = new AtomicInteger();
        private final AtomicInteger visited = new AtomicInteger();
        private final AtomicInteger fallbacks = new AtomicInteger();
        private final URL preferred;
        private IOException enumerationFailure;

        private CountingClassLoader(URL[] urls, URL preferred) {
            super(urls, null);
            this.preferred = preferred;
        }

        @Override
        public URL getResource(String name) {
            if (name.equals("config/sibling.conf")) {
                fallbacks.incrementAndGet();
                if (preferred != null) {
                    return preferred;
                }
            }
            return super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (name.equals("config/sibling.conf")) {
                enumerations.incrementAndGet();
                if (enumerationFailure != null) {
                    throw enumerationFailure;
                }
            }
            Enumeration<URL> resources = super.getResources(name);
            if (!name.equals("config/sibling.conf")) {
                return resources;
            }
            return new Enumeration<>() {
                @Override
                public boolean hasMoreElements() {
                    return resources.hasMoreElements();
                }

                @Override
                public URL nextElement() {
                    visited.incrementAndGet();
                    return resources.nextElement();
                }
            };
        }
    }
}
