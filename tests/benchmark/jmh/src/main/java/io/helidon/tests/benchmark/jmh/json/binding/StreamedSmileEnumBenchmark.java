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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import io.helidon.common.GenericType;
import io.helidon.json.JsonGenerator;
import io.helidon.json.binding.JsonBinding;
import io.helidon.json.smile.SmileConfig;
import io.helidon.json.smile.SmileGenerator;
import io.helidon.json.smile.SmileParser;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Measures streamed Smile list binding per decoded enum, with and without shared string references.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
@State(Scope.Thread)
public class StreamedSmileEnumBenchmark {
    private static final int ENUMS_PER_LIST = 64;
    private static final GenericType<List<Thread.State>> SHORT_NAMES = new GenericType<>() { };
    private static final GenericType<List<RequestStatus>> LONG_NAMES = new GenericType<>() { };

    @Param({"false", "true"})
    public boolean shared;

    @Param({"false", "true"})
    public boolean longNames;

    private JsonBinding binding;
    private GenericType<? extends List<?>> type;
    private byte[] document;

    @Setup
    public void setUp() {
        binding = JsonBinding.create();
        type = longNames ? LONG_NAMES : SHORT_NAMES;
        List<? extends Enum<?>> values = longNames
                ? List.of(RequestStatus.values())
                : List.of(Thread.State.NEW, Thread.State.RUNNABLE, Thread.State.BLOCKED, Thread.State.WAITING);
        var expected = new ArrayList<Enum<?>>(ENUMS_PER_LIST);
        var bytes = new ByteArrayOutputStream();
        var config = SmileConfig.builder().sharedValueStrings(shared).build();
        try (JsonGenerator generator = SmileGenerator.create(bytes, config)) {
            generator.writeArrayStart();
            for (int i = 0; i < ENUMS_PER_LIST; i++) {
                Enum<?> value = values.get(i % values.size());
                expected.add(value);
                generator.write(value.name());
            }
            generator.writeArrayEnd();
        }
        document = bytes.toByteArray();
        if (!expected.equals(decode())) {
            throw new IllegalStateException("Decoded enum list differs from the benchmark input");
        }
    }

    @Benchmark
    @OperationsPerInvocation(ENUMS_PER_LIST)
    public List<?> decode() {
        return binding.deserialize(SmileParser.create(new ByteArrayInputStream(document)), type);
    }

    private enum RequestStatus {
        REQUEST_WAITING_FOR_EXTERNAL_SERVICE_0001,
        REQUEST_WAITING_FOR_EXTERNAL_SERVICE_0002,
        REQUEST_WAITING_FOR_EXTERNAL_SERVICE_0003,
        REQUEST_WAITING_FOR_EXTERNAL_SERVICE_0004
    }
}
