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

package io.helidon.webserver.benchmark.jmh;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.SplittableRandom;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import io.helidon.http.encoding.ContentDecoder;
import io.helidon.webserver.http.RequestContentDecoder;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

/**
 * Compares the original server request decoder boundary with request-specific error classification.
 * Both paths construct and close a decoded stream and bulk-read the same body to EOF.
 * Payload generation and compression are outside measured operations.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(NANOSECONDS)
public class RequestContentDecoderJmhBenchmark {
    private final byte[] buffer = new byte[8192];
    private final CRC32 checksum = new CRC32();

    @Param({"identity", "gzip"})
    private String encoding;

    @Param({"4096", "65536"})
    private int bytes;

    private byte[] wirePayload;
    private ContentDecoder decoder;

    /**
     * Prepare deterministic content and verify complete decoding and bulk consumption through both boundaries.
     */
    @Setup(Level.Trial)
    public void setup() {
        byte[] payload = new byte[bytes];
        var random = new SplittableRandom(0x5EED0877L ^ bytes);
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) random.nextInt(32, 127);
        }
        switch (encoding) {
            case "identity" -> {
                wirePayload = payload;
                decoder = ContentDecoder.NO_OP;
            }
            case "gzip" -> {
                var compressed = new ByteArrayOutputStream();
                try (var output = new GZIPOutputStream(compressed)) {
                    output.write(payload);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                wirePayload = compressed.toByteArray();
                decoder = stream -> {
                    try {
                        return new GZIPInputStream(stream);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                };
            }
            default -> throw new IllegalArgumentException("Unexpected encoding: " + encoding);
        }

        try (InputStream original = originalStream();
             InputStream classified = RequestContentDecoder.decode(new ByteArrayInputStream(wirePayload), decoder)) {
            if (!Arrays.equals(original.readAllBytes(), payload) || !Arrays.equals(classified.readAllBytes(), payload)) {
                throw new IllegalStateException("Request decoder boundary did not preserve the benchmark content");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        var expectedChecksum = new CRC32();
        expectedChecksum.update(payload);
        long expected = ((long) bytes << 32) ^ expectedChecksum.getValue();
        if (originalBoundary() != expected || classifiedBoundary() != expected) {
            throw new IllegalStateException("Measured bulk reads did not consume the complete benchmark content");
        }
    }

    /**
     * Decode through the original close-shield boundary.
     *
     * @return decoded byte count and checksum
     */
    @Benchmark
    public long originalBoundary() {
        try (InputStream stream = originalStream()) {
            return read(stream);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Decode through the boundary that classifies malformed request content.
     *
     * @return decoded byte count and checksum
     */
    @Benchmark
    public long classifiedBoundary() {
        try (InputStream stream = RequestContentDecoder.decode(new ByteArrayInputStream(wirePayload), decoder)) {
            return read(stream);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private InputStream originalStream() {
        InputStream transport = new FilterInputStream(new ByteArrayInputStream(wirePayload)) {
            @Override
            public void close() {
                // The transport owns raw cleanup, as in the original request entity implementation.
            }
        };
        return decoder.apply(transport);
    }

    private long read(InputStream stream) {
        checksum.reset();
        long count = 0;
        int read;
        try {
            while ((read = stream.read(buffer)) != -1) {
                checksum.update(buffer, 0, read);
                count += read;
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return (count << 32) ^ checksum.getValue();
    }
}
