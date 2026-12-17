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
import java.math.BigInteger;
import java.util.List;
import java.util.concurrent.TimeUnit;

import io.helidon.common.GenericType;
import io.helidon.json.JsonGenerator;
import io.helidon.json.binding.JsonBinding;
import io.helidon.json.smile.SmileGenerator;
import io.helidon.json.smile.SmileParser;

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
 * Deserializes 100 Smile numbers as a list of big integers. The integer control has the same
 * results as the two small floating-point cases. Wide values exceed the small-integer cache,
 * and the expansion cases isolate exact integers that fit in a long from the mixed-magnitude case.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 8, time = 1)
@Fork(3)
@State(Scope.Thread)
public class SmileBigIntegerJmhBenchmark {
    private static final GenericType<List<BigInteger>> TYPE = new GenericType<>() { };
    private static final double[] SMALL = {1.9, -1.9, 0.125, 3.14, 11.6, -7.25, 4.75, -9.1, 0.1, 15.375};
    private static final double[] WIDE = {10_000_000.25, -2_000_000_001d, 2_500_000_000_001d, 0x1.fffffffffffffp52};
    private static final double[] EXACT = {1e7, -1e10};
    private static final double[] EXPANDING = {1e7, -1e10, 1e20, -1e25};

    @Param
    public Input input;

    private JsonBinding binding;
    private byte[] bytes;

    @Setup
    public void setUp() {
        binding = JsonBinding.create();
        var output = new ByteArrayOutputStream();
        try (JsonGenerator generator = SmileGenerator.create(output)) {
            generator.writeArrayStart();
            for (int i = 0; i < 100; i++) {
                double value = SMALL[i % SMALL.length];
                switch (input) {
                case FLOAT32 -> generator.write((float) value);
                case FLOAT64 -> generator.write(value);
                case INTEGER -> generator.write((int) value);
                case WIDE_FLOAT64 -> generator.write(WIDE[i % WIDE.length]);
                case EXACT_FLOAT32 -> generator.write((float) EXACT[i % EXACT.length]);
                case EXACT_FLOAT64 -> generator.write(EXACT[i % EXACT.length]);
                case EXPANSION -> generator.write(EXPANDING[i % EXPANDING.length]);
                }
            }
            generator.writeArrayEnd();
        }
        bytes = output.toByteArray();
    }

    @Benchmark
    public List<BigInteger> byteArray() {
        return binding.deserialize(SmileParser.create(bytes), TYPE);
    }

    @Benchmark
    public List<BigInteger> stream() {
        return binding.deserialize(SmileParser.create(new ByteArrayInputStream(bytes)), TYPE);
    }

    /**
     * Numeric representations in the Smile array.
     */
    public enum Input {
        FLOAT32, FLOAT64, INTEGER, WIDE_FLOAT64, EXACT_FLOAT32, EXACT_FLOAT64, EXPANSION
    }
}
