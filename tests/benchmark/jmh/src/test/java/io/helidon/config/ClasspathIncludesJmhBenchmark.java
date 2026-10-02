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

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class ClasspathIncludesJmhBenchmark {
    private static final String RESOURCE = "config/application.conf";

    @Benchmark
    public long createAllAndReadIncludes(IncludesState state) throws IOException {
        long bytes = 0;
        for (Object candidate : ClasspathConfigSource.createAll(RESOURCE)) {
            var source = (ClasspathConfigSource) candidate;
            var resolver = source.relativeResolver();
            for (String include : state.includes) {
                try (var stream = resolver.apply(include).orElseThrow()) {
                    bytes += stream.readAllBytes().length;
                }
            }
        }
        return bytes;
    }

    private static void writeEntry(JarOutputStream output, String name, String value) throws IOException {
        output.putNextEntry(new JarEntry(name));
        output.write(value.getBytes(StandardCharsets.UTF_8));
        output.closeEntry();
    }

    @State(Scope.Thread)
    public static class IncludesState {
        private final List<Path> jars = new ArrayList<>();

        @Param({"1", "16", "64"})
        public int jarCount;

        @Param({"1", "4"})
        public int includeCount;

        private Path directory;
        private URLClassLoader loader;
        private ClassLoader originalLoader;
        private List<String> includes;

        @Setup
        public void setup() throws IOException {
            originalLoader = Thread.currentThread().getContextClassLoader();
            directory = Files.createTempDirectory("classpath-includes-jmh-");
            includes = new ArrayList<>();
            for (int include = 0; include < includeCount; include++) {
                includes.add("sibling-" + include + ".conf");
            }
            var manifest = new Manifest();
            manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
            manifest.getMainAttributes().put(Attributes.Name.MULTI_RELEASE, "true");
            var roots = new ArrayList<URL>();
            long expectedBytes = 0;
            for (int source = 0; source < jarCount; source++) {
                Path jar = directory.resolve("source-" + source + ".jar");
                jars.add(jar);
                try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
                    writeEntry(output, RESOURCE, "root=" + source);
                    for (String include : includes) {
                        String value = "source=" + source + ",include=" + include;
                        writeEntry(output, "config/" + include, "base");
                        writeEntry(output, "META-INF/versions/17/config/" + include, value);
                        expectedBytes += value.getBytes(StandardCharsets.UTF_8).length;
                    }
                }
                roots.add(jar.toUri().toURL());
            }
            loader = new URLClassLoader(roots.toArray(URL[]::new), null);
            Thread.currentThread().setContextClassLoader(loader);
            // Warm the fixture's classloader and verify complete consumption before measuring fresh source groups.
            long bytes = new ClasspathIncludesJmhBenchmark().createAllAndReadIncludes(this);
            if (bytes != expectedBytes) {
                throw new IllegalStateException("Expected " + expectedBytes + " versioned include bytes, got " + bytes);
            }
        }

        @TearDown
        public void tearDown() throws IOException {
            Thread.currentThread().setContextClassLoader(originalLoader);
            loader.close();
            for (Path jar : jars) {
                Files.delete(jar);
            }
            Files.delete(directory);
        }
    }
}
