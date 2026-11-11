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

package io.helidon.config;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

class ClasspathConfigSourceOriginBoundaryTest {
    @TempDir
    Path testRoot;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void relativeIncludePreservesUnicodeAndPercentIdentity(boolean shared) throws Exception {
        Map<String, String> names = Map.of("caf\u00e9.conf", "caf%C3%A9.conf",
                                           "cafe\u0301.conf", "cafe%CC%81.conf",
                                           "caf%c3%a9.conf", "caf%25c3%25a9.conf",
                                           "caf%C3%A9.conf", "caf%25C3%25A9.conf");
        Map<String, List<URL>> resources = new LinkedHashMap<>();
        resources.put("app.conf", List.of(memoryResource("memory:/root0/app.conf", "app=true"),
                                          memoryResource("memory:/root1/app.conf", "app=true")));
        for (var name : names.entrySet()) {
            List<URL> matches = new ArrayList<>();
            if (name.getKey().contains("%")) {
                // A literal percent name must not become equivalent to the Unicode filename at the same root.
                matches.add(memoryResource("memory:/root1/caf%C3%A9.conf", "unicode-distractor"));
            }
            matches.add(memoryResource("memory:/root0/" + name.getValue(), "root0-" + name.getKey()));
            matches.add(memoryResource("memory:/root1/" + name.getValue(), "root1-" + name.getKey()));
            resources.put(name.getKey(), matches);
        }
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try {
            Thread.currentThread().setContextClassLoader(memoryLoader(resources));
            List<ClasspathConfigSource> sources = shared
                    ? ClasspathConfigSource.createAll("app.conf").stream().map(ClasspathConfigSource.class::cast).toList()
                    : List.of(ClasspathConfigSource.create("app.conf"));
            Thread.currentThread().setContextClassLoader(previous);
            assertThat(sources.size(), is(shared ? 2 : 1));
            for (int i = 0; i < sources.size(); i++) {
                int root = shared ? i : 1;
                for (String name : names.keySet()) {
                    try (var stream = sources.get(i).relativeResolver().apply(name).orElseThrow()) {
                        assertThat("Sibling " + name + " from root " + root,
                                   new String(stream.readAllBytes(), StandardCharsets.UTF_8), is("root" + root + "-" + name));
                    }
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void relativeIncludePreservesLiteralColonWithExactNameLoader(boolean shared) throws Exception {
        Map<String, List<URL>> resources = Map.of(
                "app.conf", List.of(memoryResource("memory:/root0/app.conf", "app=true"),
                                     memoryResource("memory:/root1/app.conf", "app=true")),
                "name:part.conf", List.of(memoryResource("memory:/root0/name:part.conf", "root0"),
                                          memoryResource("memory:/root1/name:part.conf", "root1")));
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try {
            Thread.currentThread().setContextClassLoader(memoryLoader(resources));
            List<ClasspathConfigSource> sources = shared
                    ? ClasspathConfigSource.createAll("app.conf").stream().map(ClasspathConfigSource.class::cast).toList()
                    : List.of(ClasspathConfigSource.create("app.conf"));
            Thread.currentThread().setContextClassLoader(previous);
            assertThat(sources.size(), is(shared ? 2 : 1));
            for (int i = 0; i < sources.size(); i++) {
                int root = shared ? i : 1;
                try (var stream = sources.get(i).relativeResolver().apply("name:part.conf").orElseThrow()) {
                    assertThat("Literal colon sibling from root " + root,
                               new String(stream.readAllBytes(), StandardCharsets.UTF_8), is("root" + root));
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,memory:/root//,memory:/root/", "true,memory:/root//,memory:/root/",
                "false,file:////server/share/,file:/server/share/", "true,file:////server/share/,file:/server/share/"})
    void relativeIncludePreservesRepeatedSlashesInCustomOrigins(boolean shared, String firstRoot, String secondRoot)
            throws Exception {
        Map<String, List<URL>> resources = Map.of(
                "app.conf", List.of(memoryResource(firstRoot + "app.conf", "app=true"),
                                     memoryResource(secondRoot + "app.conf", "app=true")),
                "sibling.conf", List.of(memoryResource(firstRoot + "sibling.conf", "root0"),
                                        memoryResource(secondRoot + "sibling.conf", "root1")));
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try {
            Thread.currentThread().setContextClassLoader(memoryLoader(resources));
            List<ClasspathConfigSource> sources = shared
                    ? ClasspathConfigSource.createAll("app.conf").stream().map(ClasspathConfigSource.class::cast).toList()
                    : List.of(ClasspathConfigSource.create("app.conf"));
            Thread.currentThread().setContextClassLoader(previous);
            assertThat(sources.size(), is(shared ? 2 : 1));
            for (int i = 0; i < sources.size(); i++) {
                int root = shared ? i : 1;
                for (String name : List.of("sibling.conf", "sub//../sibling.conf")) {
                    try (var stream = sources.get(i).relativeResolver().apply(name).orElseThrow()) {
                        assertThat("Sibling " + name + " from root " + root,
                                   new String(stream.readAllBytes(), StandardCharsets.UTF_8), is("root" + root));
                    }
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"raw root", "raw\uD800root"})
    void relativeIncludePreservesCustomRawUrlIdentity(String rootName) throws Exception {
        Map<String, List<URL>> resources = Map.of(
                "app.conf", List.of(memoryResource("memory:/other/app.conf", "app=true"),
                                     memoryResource("memory:/" + rootName + "/app.conf", "app=true")),
                "sibling.conf", List.of(memoryResource("memory:/other/sibling.conf", "other"),
                                         memoryResource("memory:/" + rootName + "/sibling.conf", "original")));
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try {
            Thread.currentThread().setContextClassLoader(memoryLoader(resources));
            var source = ClasspathConfigSource.create("app.conf");
            Thread.currentThread().setContextClassLoader(previous);
            try (var stream = source.relativeResolver().apply("sibling.conf").orElseThrow()) {
                assertThat(new String(stream.readAllBytes(), StandardCharsets.UTF_8), is("original"));
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    void relativeIncludePreservesUnicodeSiblingFromEachDirectoryRoot() throws Exception {
        URL[] roots = new URL[2];
        for (int i = 0; i < roots.length; i++) {
            Path root = Files.createDirectories(testRoot.resolve("root" + i));
            Files.writeString(root.resolve("app.conf"), "app = true");
            Files.writeString(root.resolve("caf\u00e9.conf"), "root" + i);
            roots[i] = root.toUri().toURL();
        }
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(roots, null)) {
            Thread.currentThread().setContextClassLoader(loader);
            List<ClasspathConfigSource> sources = ClasspathConfigSource.createAll("app.conf")
                    .stream().map(ClasspathConfigSource.class::cast).toList();
            Thread.currentThread().setContextClassLoader(previous);
            assertThat(sources.size(), is(roots.length));
            for (int i = 0; i < roots.length; i++) {
                try (var stream = sources.get(i).relativeResolver().apply("caf\u00e9.conf").orElseThrow()) {
                    assertThat("Sibling from source " + i,
                               new String(stream.readAllBytes(), StandardCharsets.UTF_8), is("root" + i));
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"config/app.conf", "config//app.conf"})
    void relativeIncludePreservesDirectoryRootWithRepeatedSlashes(String resource) throws Exception {
        URL[] roots = new URL[2];
        for (int i = 0; i < roots.length; i++) {
            Path root = Files.createDirectories(testRoot.resolve("root" + i));
            Path config = Files.createDirectories(root.resolve("config"));
            Path sub = Files.createDirectories(config.resolve("sub"));
            Files.writeString(config.resolve("app.conf"), "app = true");
            Files.writeString(sub.resolve("sibling.conf"), "root" + i);
            roots[i] = root.toUri().toURL();
        }
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(roots, null)) {
            Thread.currentThread().setContextClassLoader(loader);
            List<ClasspathConfigSource> sources = ClasspathConfigSource.createAll(resource)
                    .stream().map(ClasspathConfigSource.class::cast).toList();
            Thread.currentThread().setContextClassLoader(previous);
            assertThat(sources.size(), is(roots.length));
            for (int i = 0; i < roots.length; i++) {
                for (String name : List.of("sub/sibling.conf", "sub//sibling.conf")) {
                    try (var stream = sources.get(i).relativeResolver().apply(name).orElseThrow()) {
                        assertThat("Sibling " + name + " from " + resource + " in source " + i,
                                   new String(stream.readAllBytes(), StandardCharsets.UTF_8), is("root" + i));
                    }
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    void relativeIncludePreservesUncRootWithRepeatedSourceSlashes() throws Exception {
        // In-memory handlers exercise UNC URL spelling without accessing a network share.
        Map<String, List<URL>> resources = Map.of(
                "config//app.conf", List.of(memoryResource("file:////server/share/root0/config//app.conf", "app=true"),
                                             memoryResource("file:////server/share/root1/config//app.conf", "app=true")),
                "config/sibling.conf", List.of(memoryResource("file:////server/share/root0/config/sibling.conf", "root0"),
                                               memoryResource("file:////server/share/root1/config/sibling.conf", "root1")));
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try {
            Thread.currentThread().setContextClassLoader(memoryLoader(resources));
            List<ClasspathConfigSource> sources = ClasspathConfigSource.createAll("config//app.conf")
                    .stream().map(ClasspathConfigSource.class::cast).toList();
            Thread.currentThread().setContextClassLoader(previous);
            assertThat(sources.size(), is(2));
            for (int i = 0; i < sources.size(); i++) {
                try (var stream = sources.get(i).relativeResolver().apply("sibling.conf").orElseThrow()) {
                    assertThat("UNC sibling from source " + i,
                               new String(stream.readAllBytes(), StandardCharsets.UTF_8), is("root" + i));
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,1", "false,2", "true,1", "true,2"})
    @DisabledOnOs(OS.WINDOWS)
    void relativeIncludePreservesLiteralColonAtDirectoryRoot(boolean present, int sourceCount) throws Exception {
        URL[] roots = new URL[sourceCount];
        for (int i = 0; i < sourceCount; i++) {
            Path root = Files.createDirectories(testRoot.resolve("root" + i));
            Files.writeString(root.resolve("app.conf"), "app = true");
            if (present) {
                Files.writeString(root.resolve("name:part.conf"), "root" + i);
            }
            roots[i] = root.toUri().toURL();
        }
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(roots, null)) {
            assertThat(loader.getResource("name:part.conf"), nullValue());
            assertThat(loader.getResource("./name:part.conf"), present ? notNullValue() : nullValue());
            Thread.currentThread().setContextClassLoader(loader);
            List<ClasspathConfigSource> sources = sourceCount == 1
                    ? List.of(ClasspathConfigSource.create("app.conf"))
                    : ClasspathConfigSource.createAll("app.conf").stream().map(ClasspathConfigSource.class::cast).toList();
            Thread.currentThread().setContextClassLoader(previous);
            assertThat(sources.size(), is(sourceCount));
            for (int i = 0; i < sourceCount; i++) {
                try (var stream = sources.get(i).relativeResolver().apply("name:part.conf").orElse(null)) {
                    if (present) {
                        assertThat(stream, notNullValue());
                        assertThat(new String(stream.readAllBytes(), StandardCharsets.UTF_8), is("root" + i));
                    } else {
                        assertThat(stream, nullValue());
                    }
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    void relativeIncludeCannotEscapeTheOriginalClasspathRoot() throws Exception {
        Path classpathRoot = testRoot.resolve("app");
        Path configDir = classpathRoot.resolve("config");
        Files.createDirectories(configDir);
        Files.writeString(configDir.resolve("app.conf"), "app = true");
        Files.writeString(testRoot.resolve("secret.conf"), "secret = leaked");

        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader loader = new URLClassLoader(new URL[] {classpathRoot.toUri().toURL()}, null)) {
            Thread.currentThread().setContextClassLoader(loader);
            assertThat(loader.getResource("config/app.conf"), notNullValue());
            assertThat(loader.getResource("secret.conf"), nullValue());
            assertThat(loader.getResource("config/../../secret.conf"), nullValue());
            assertThat(ClasspathConfigSource.class.getClassLoader().getResource("config/../../secret.conf"), nullValue());

            ClasspathConfigSource source = ClasspathConfigSource.builder().resource("config/app.conf").build();
            for (String name : List.of("../../secret.conf", "../..\\secret.conf", "..\\..\\secret.conf")) {
                try (InputStream included = source.relativeResolver().apply(name).orElse(null)) {
                    assertThat("A classpath include opened a file outside the original classpath root: " + name,
                               included, nullValue());
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    void relativeIncludePreservesParentsInsideRootAndLiteralPercentNames() throws Exception {
        Path configDir = Files.createDirectories(testRoot.resolve("config"));
        Files.writeString(configDir.resolve("app.conf"), "app = true");
        Files.writeString(testRoot.resolve("shared.conf"), "shared");
        Files.writeString(configDir.resolve("%2e%2e%2fsecret.conf"), "literal-percent");
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[] {testRoot.toUri().toURL()}, null)) {
            Thread.currentThread().setContextClassLoader(loader);
            var source = ClasspathConfigSource.create("/config/app.conf");
            Thread.currentThread().setContextClassLoader(previous);
            for (String name : List.of("../shared.conf", "./../shared.conf", "../config/../shared.conf")) {
                try (var stream = source.relativeResolver().apply(name).orElseThrow()) {
                    assertThat(name, new String(stream.readAllBytes(), StandardCharsets.UTF_8), is("shared"));
                }
            }
            try (var stream = source.relativeResolver().apply("%2e%2e%2fsecret.conf").orElseThrow()) {
                assertThat(new String(stream.readAllBytes(), StandardCharsets.UTF_8), is("literal-percent"));
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    void relativeIncludeCannotOpenResourceHiddenByOriginalLoader() throws Exception {
        Path configDir = Files.createDirectories(testRoot.resolve("config"));
        Files.writeString(configDir.resolve("app.conf"), "app = true");
        Files.writeString(configDir.resolve("hidden.conf"), "hidden");
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[] {testRoot.toUri().toURL()}, null) {
            @Override
            public URL getResource(String name) {
                return name.equals("config/hidden.conf") ? null : super.getResource(name);
            }

            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                return name.equals("config/hidden.conf") ? Collections.emptyEnumeration() : super.getResources(name);
            }
        }) {
            Thread.currentThread().setContextClassLoader(loader);
            var source = ClasspathConfigSource.create("config/app.conf");
            Thread.currentThread().setContextClassLoader(previous);
            try (var stream = source.relativeResolver().apply("hidden.conf").orElse(null)) {
                assertThat("Only the original loader may authorize a resource URL", stream, nullValue());
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }
    private static ClassLoader memoryLoader(Map<String, List<URL>> resources) {
        return new ClassLoader(null) {
            @Override
            public URL getResource(String name) {
                List<URL> matches = resources.getOrDefault(name, List.of());
                if (matches.isEmpty()) {
                    return null;
                }
                // The selected source comes from root1, while fallback lookup prefers root0.
                return matches.get(name.equals("app.conf") ? 1 : 0);
            }

            @Override
            public Enumeration<URL> getResources(String name) {
                return Collections.enumeration(resources.getOrDefault(name, List.of()));
            }
        };
    }

    private static URL memoryResource(String location, String value) throws IOException {
        return new URL(null, location, new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL url) {
                return new URLConnection(url) {
                    @Override
                    public void connect() {
                    }

                    @Override
                    public InputStream getInputStream() {
                        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
                    }
                };
            }
        });
    }
}
