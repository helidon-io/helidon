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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.GZIPOutputStream;

import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.webserver.http.Filter;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.testing.junit5.DirectClient;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * Measures allowed filesystem requests through the real handler, including path validation on warm cache hits.
 * The direct client includes routing and body transfer costs, but no network transport.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@State(Scope.Thread)
public class StaticContentPathsBenchmark {
    private final Phaser requests = new Phaser(1);

    @Param({"1", "4"})
    public int depth;

    @Param({"disk", "gzip", "snapshot"})
    public String storage;

    @Param({"visible", "well-known"})
    public String pathKind = "visible";

    private Path root;
    private DirectClient client;
    private String requestPath;
    private String acceptEncoding;
    private boolean stopping;
    private int stoppingPhase;

    @Setup
    public void setup() throws IOException {
        Path target = Path.of("target");
        Files.createDirectories(target);
        setup(Files.createTempDirectory(target, "static-content-paths-"));
    }

    void setup(Path fixtureRoot, Filter... filters) throws IOException {
        root = fixtureRoot.toAbsolutePath().normalize();
        Path directory = root;
        if (pathKind.equals("well-known")) {
            directory = Files.createDirectory(root.resolve(".well-known"));
            if (!Files.isHidden(directory)) {
                var attributes = Files.getFileAttributeView(directory, DosFileAttributeView.class);
                if (attributes != null) {
                    attributes.setHidden(true);
                }
            }
            if (!Files.isHidden(directory)) {
                throw new IOException("The filesystem provider did not mark .well-known as hidden");
            }
        } else if (!pathKind.equals("visible")) {
            throw new IllegalArgumentException("Unknown benchmark path kind: " + pathKind);
        }
        for (int i = 0; i < depth; i++) {
            directory = directory.resolve("visible-" + i);
        }
        Files.createDirectories(directory);
        byte[] identity = new byte[4_096];
        Arrays.fill(identity, (byte) 'x');
        Path resource = Files.write(directory.resolve("resource.txt"), identity);
        String relative = root.relativize(resource).toString().replace('\\', '/');
        requestPath = "/" + relative;
        acceptEncoding = storage.equals("gzip") ? "gzip, identity;q=0" : "identity";
        byte[] expected = identity;
        if (storage.equals("gzip")) {
            var output = new ByteArrayOutputStream();
            try (var gzip = new GZIPOutputStream(output)) {
                gzip.write(identity);
            }
            expected = output.toByteArray();
            Files.write(resource.resolveSibling("resource.txt.gz"), expected);
        }

        var config = FileSystemHandlerConfig.builder()
                .location(root)
                .memoryCache(MemoryCache.create())
                .preCompressedEnabled(storage.equals("gzip"))
                .cachedFiles(storage.equals("snapshot") ? Set.of(relative) : Set.of())
                .build();
        var handler = new FileSystemContentHandler(config);
        handler.beforeStart();
        var routing = HttpRouting.builder()
                .addFilter((chain, _, _) -> {
                    requests.register();
                    try {
                        chain.proceed();
                    } finally {
                        requests.arriveAndDeregister();
                    }
                })
                .register(handler);
        for (Filter filter : filters) {
            routing.addFilter(filter);
        }
        client = new DirectClient(routing);

        // Prime the real metadata/sidecar cache, or verify the configured startup snapshot.
        try (var response = client.get(requestPath).header(HeaderNames.ACCEPT_ENCODING, acceptEncoding).request()) {
            if (response.status() != Status.OK_200) {
                throw new IllegalStateException("Static content request failed: " + response.status());
            }
            if (storage.equals("gzip") && !response.headers().value(HeaderNames.CONTENT_ENCODING).orElse("").equals("gzip")) {
                throw new IllegalStateException("Pre-compressed sidecar was not selected");
            }
            if (!Arrays.equals(response.as(byte[].class), expected)) {
                throw new IllegalStateException("Unexpected static content response body");
            }
        }
    }

    @TearDown
    public void tearDown() throws IOException {
        tearDown(10, TimeUnit.SECONDS);
    }

    void tearDown(long timeout, TimeUnit unit) throws IOException {
        if (!stopping) {
            stoppingPhase = requests.arriveAndDeregister();
            stopping = true;
        }
        try {
            requests.awaitAdvanceInterruptibly(stoppingPhase, timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while awaiting static-content handlers", e);
        } catch (TimeoutException e) {
            throw new IOException("Static-content handlers did not finish before cleanup", e);
        }
        if (client != null) {
            client.close();
        }
        if (root != null) {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    @Benchmark
    public byte[] allowedGet() {
        return client.get(requestPath)
                .header(HeaderNames.ACCEPT_ENCODING, acceptEncoding)
                .request(byte[].class)
                .entity();
    }
}
