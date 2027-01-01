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

package io.helidon.tests.benchmark.jmh.json.binding;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.helidon.common.GenericType;
import io.helidon.common.media.type.MediaTypes;
import io.helidon.http.Headers;
import io.helidon.http.WritableHeaders;
import io.helidon.http.media.EntityReader;
import io.helidon.http.media.MediaContext;
import io.helidon.http.media.json.smile.SmileSupport;
import io.helidon.json.JsonGenerator;
import io.helidon.json.smile.SmileConfig;
import io.helidon.json.smile.SmileGenerator;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Reads two raw binary fields through the Smile HTTP entity reader.
 * Compare average decode time and, in a separate run with {@code -prof gc}, allocated bytes per entity.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 8, time = 1)
@Fork(3)
@State(Scope.Thread)
public class SmileBinaryJmhBenchmark {
    private static final GenericType<Map<String, byte[]>> TYPE = new GenericType<>() { };
    private static final int FIRST_SIZE = 1024 * 1024;

    @Param({"0", "4096"})
    private int extraBytes;

    private EntityReader<Map<String, byte[]>> reader;
    private Headers headers;
    private byte[] entity;

    @Setup
    public void setUp() {
        SmileSupport support = SmileSupport.create();
        support.init(MediaContext.create());
        headers = WritableHeaders.create().contentType(MediaTypes.APPLICATION_X_JACKSON_SMILE);
        reader = support.reader(TYPE, headers).supplier().get();

        byte[] first = new byte[FIRST_SIZE];
        byte[] second = new byte[FIRST_SIZE + extraBytes];
        Arrays.fill(first, (byte) 0xFF);
        Arrays.fill(second, (byte) 0xA5);
        var output = new ByteArrayOutputStream();
        try (JsonGenerator generator = SmileGenerator.create(output, SmileConfig.builder().rawBinaryEnabled(true).build())) {
            generator.writeObjectStart()
                    .writeBinary("first", first)
                    .writeBinary("second", second)
                    .writeObjectEnd();
        }
        entity = output.toByteArray();
        Map<String, byte[]> decoded = readEntity();
        if (decoded.size() != 2 || !Arrays.equals(decoded.get("first"), first) || !Arrays.equals(decoded.get("second"), second)) {
            throw new IllegalStateException("Unexpected Smile entity");
        }
    }

    @Benchmark
    public Map<String, byte[]> readEntity() {
        return reader.read(TYPE, new ShortReadInputStream(entity), headers);
    }

    private static final class ShortReadInputStream extends InputStream {
        private final ByteArrayInputStream input;

        private ShortReadInputStream(byte[] bytes) {
            input = new ByteArrayInputStream(bytes);
        }

        @Override
        public int read() {
            return input.read();
        }

        @Override
        public int read(byte[] bytes, int offset, int length) {
            return input.read(bytes, offset, Math.min(length, 4096));
        }
    }
}
