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

package io.helidon.webserver.staticcontent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class FileSystemContentHandlerJmhTest {
    @Benchmark
    public Path resolveAllowedFile(AllowedFile file) {
        return file.handler.resolveFilePath(file.path);
    }

    @Test
    void resolvesAllowedFilesAtEachDepth() throws Exception {
        for (String scenario : new String[] {"visible", "allowed-hidden"}) {
            for (int depth : new int[] {0, 8}) {
                AllowedFile file = new AllowedFile();
                file.depth = depth;
                file.scenario = scenario;
                file.setup();
                try {
                    assertThat(resolveAllowedFile(file), is(file.path.toRealPath()));
                } finally {
                    file.close();
                }
            }
        }
    }

    @State(Scope.Benchmark)
    public static class AllowedFile {
        @Param({"0", "8"})
        public int depth;

        @Param({"visible", "allowed-hidden"})
        public String scenario;

        private Path directory;
        private Path path;
        private FileSystemContentHandler handler;

        @Setup
        public void setup() throws Exception {
            String expectedOverlay = System.getProperty("static.content.paths.expected.overlay");
            if (expectedOverlay != null) {
                for (Class<?> type : new Class<?>[] {FileSystemContentHandler.class, FileBasedContentHandler.class,
                        StaticContentSupport.class, StaticContentSupport.FileSystemBuilder.class}) {
                    Path actual = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
                    if (!actual.equals(Path.of(expectedOverlay))) {
                        throw new IllegalStateException(type.getName() + " loaded from unexpected source: " + actual);
                    }
                    System.out.println(type.getName() + " source: " + actual);
                }
            }
            directory = Files.createTempDirectory("helidon-static-content-path-jmh");
            try {
                Path nested = directory;
                if (scenario.equals("allowed-hidden")) {
                    nested = Files.createDirectory(directory.resolve(".well-known"));
                    if (!Files.isHidden(nested) && Files.getFileStore(nested).supportsFileAttributeView("dos")) {
                        Files.setAttribute(nested, "dos:hidden", true);
                    }
                    if (!Files.isHidden(nested)) {
                        throw new IllegalStateException("The filesystem cannot create hidden benchmark fixtures");
                    }
                }
                for (int index = 0; index < depth; index++) {
                    nested = Files.createDirectory(nested.resolve("nested-" + index));
                }
                path = Files.writeString(nested.resolve("public.txt"), "public content");
                handler = new FileSystemContentHandler(StaticContentSupport.builder(directory));
                Path resolved = handler.resolveFilePath(path);
                if (!resolved.equals(path.toRealPath()) || !Files.readString(resolved).equals("public content")) {
                    throw new IllegalStateException("The handler did not resolve the expected benchmark resource");
                }
            } catch (Exception | Error failure) {
                try {
                    close();
                } catch (Exception cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        }

        @TearDown
        public void close() throws Exception {
            if (directory != null) {
                try (Stream<Path> paths = Files.walk(directory)) {
                    for (Path entry : paths.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(entry);
                    }
                }
            }
        }
    }
}
