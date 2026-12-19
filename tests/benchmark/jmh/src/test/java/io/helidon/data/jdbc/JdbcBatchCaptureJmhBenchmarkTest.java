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
package io.helidon.data.jdbc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;

class JdbcBatchCaptureJmhBenchmarkTest {
    @Test
    void heapCheckpointsPublishThePidBeforeCaptureContinues(@TempDir Path control) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> invocation = executor.submit(() -> {
            JdbcBatchCaptureJmhBenchmark.main(new String[] {"mutating", "2", "64", "true", "128", control.toString()});
            return null;
        });
        try {
            for (String phase : List.of("source", "captured")) {
                Path ready = control.resolve(phase + ".ready");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!Files.exists(ready)) {
                    if (invocation.isDone()) {
                        invocation.get(1, TimeUnit.SECONDS);
                    }
                    if (System.nanoTime() - deadline >= 0) {
                        throw new IllegalStateException("The " + phase + " checkpoint did not become ready.");
                    }
                    Thread.sleep(10);
                }
                assertThat(phase + " readiness must publish a complete PID.", Files.readString(ready),
                           is(Long.toString(ProcessHandle.current().pid())));
                Files.createFile(control.resolve(phase + ".release"));
            }
            invocation.get(10, TimeUnit.SECONDS);
        } finally {
            Files.writeString(control.resolve("source.release"), "");
            Files.writeString(control.resolve("captured.release"), "");
            executor.shutdownNow();
            assertThat("The checkpoint worker must terminate.", executor.awaitTermination(10, TimeUnit.SECONDS), is(true));
        }
    }

    @ParameterizedTest
    @CsvSource({"unchanged,0,64", "distinct,0,64", "mutating,0,64",
                "unchanged,1,64", "distinct,1,64", "mutating,1,64",
                "unchanged,129,64", "distinct,129,64", "mutating,129,64",
                "unchanged,32,65536", "distinct,32,65536", "mutating,32,65536",
                "unchanged,129,2", "distinct,129,2", "mutating,129,2",
                "columns,0,64", "columns,1,64", "columns,3,64", "columns,129,64",
                "columns,32,65536", "columns,129,2"})
    void captureRetainsEachRowAcrossRepeatedInvocations(String workload, int rowCount, int payloadBytes) {
        var input = new JdbcBatchCaptureJmhBenchmark.CrossRowState();
        input.workload = workload;
        input.rowCount = rowCount;
        input.payloadBytes = payloadBytes;
        input.setup();
        var benchmark = new JdbcBatchCaptureJmhBenchmark();
        List<?> first = (List<?>) benchmark.crossRowBinary(input);
        List<?> second = (List<?>) benchmark.crossRowBinary(input);
        String scenario = workload + ", rows=" + rowCount + ", bytes=" + payloadBytes;
        assertThat(scenario + " must retain the first capture.", first.size(), is(rowCount));
        assertThat(scenario + " must repeat complete capture.", second.size(), is(rowCount));
        for (int row = 0; row < rowCount; row++) {
            byte[] expected = new byte[payloadBytes];
            Arrays.fill(expected, (byte) 7);
            if (workload.equals("mutating")) {
                expected[0] = (byte) row;
                expected[payloadBytes - 1] = (byte) (row >>> 8);
            }
            JdbcOperation.Bind[] original = (JdbcOperation.Bind[]) first.get(row);
            JdbcOperation.Bind[] repeated = (JdbcOperation.Bind[]) second.get(row);
            String phase = scenario + ", row=" + row;
            assertThat(phase + " must retain every binding.", original.length, is(workload.equals("columns") ? 3 : 2));
            assertThat(phase + " must retain its identifier.", original[0].value(), is(row));
            assertThat(phase + " must retain its first snapshot.", (byte[]) original[1].value(), is(expected));
            assertThat(phase + " must capture the same contents again.", (byte[]) repeated[1].value(), is(expected));
            assertThat(phase + " must keep invocations independent.", original[1].value(),
                       not(sameInstance(repeated[1].value())));
            if (row > 0) {
                assertThat(phase + " must preserve the current per-row snapshot policy.", original[1].value(),
                           not(sameInstance(((JdbcOperation.Bind[]) first.get(row - 1))[1].value())));
            }
            if (workload.equals("columns")) {
                byte[] other = new byte[payloadBytes];
                Arrays.fill(other, (byte) 9);
                assertThat(phase + " must retain the second column.", (byte[]) original[2].value(), is(other));
                assertThat(phase + " must repeat the second column.", (byte[]) repeated[2].value(), is(other));
                assertThat(phase + " must keep the second column independent between invocations.",
                           original[2].value(), not(sameInstance(repeated[2].value())));
                if (row > 0) {
                    assertThat(phase + " must capture the second column separately for each row.", original[2].value(),
                               not(sameInstance(((JdbcOperation.Bind[]) first.get(row - 1))[2].value())));
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,0", "false,128", "true,0", "true,128"})
    void emptyColumnSourcesAvoidJdbc(boolean configured, int batchSize) {
        var input = new JdbcBatchCaptureJmhBenchmark.GeneratedState();
        input.workload = "columns";
        input.rowCount = 0;
        input.payloadBytes = 64;
        input.configured = configured;
        input.batchSize = batchSize;
        input.setup();
        String scenario = "configured=" + configured + ", batchSize=" + batchSize;
        var benchmark = new JdbcBatchCaptureJmhBenchmark();
        assertThat(scenario + " must preserve the empty constant declaration.",
                   benchmark.generatedCrossRowBinary(input), is(0L));
        assertThat(scenario + " must preserve the empty source declaration.",
                   benchmark.generatedCrossRowSource(input), is(0L));
    }

    @ParameterizedTest
    @CsvSource({"unchanged,false,0", "distinct,false,0", "mutating,false,0",
                "unchanged,true,0", "distinct,true,0", "mutating,true,0",
                "unchanged,false,128", "distinct,false,128", "mutating,false,128",
                "unchanged,true,128", "distinct,true,128", "mutating,true,128",
                "first,false,0", "first,true,128", "last,false,0", "last,true,128",
                "restoring,false,0", "restoring,true,128", "alternating,false,0", "alternating,true,128",
                "columns,false,0", "columns,true,0", "columns,false,128", "columns,true,128",
                "scalar,false,0", "scalar,true,128"})
    void generatedDeclarationsBindExactRowsAndPartialSubmissions(String workload, boolean configured, int batchSize) {
        var input = new JdbcBatchCaptureJmhBenchmark.GeneratedState();
        input.workload = workload;
        input.rowCount = 129;
        input.payloadBytes = 64;
        input.configured = configured;
        input.batchSize = batchSize;
        input.setup();
        long expected = 128 + 129L * 64 + 129L * 128 / 2;
        for (int row = 0; row < 129; row++) {
            expected += switch (workload) {
                case "mutating" -> (byte) row + (byte) (row >>> 8);
                case "first", "last" -> (byte) row + 7;
                case "restoring" -> (row % 3 == 1 ? 9 : 1) + 7;
                case "columns" -> 64 + 32;
                case "scalar" -> 9 - 64;
                default -> 14;
            };
        }
        String scenario = workload + ", configured=" + configured + ", batchSize=" + batchSize;
        var benchmark = new JdbcBatchCaptureJmhBenchmark();
        assertThat(scenario + " must execute the constant declaration where applicable.",
                   benchmark.generatedCrossRowBinary(input), is(expected));
        assertThat(scenario + " must execute the matching source declaration.",
                   benchmark.generatedCrossRowSource(input), is(expected));
        assertThat(scenario + " must preserve counts and mutations on reuse.",
                   benchmark.generatedCrossRowBinary(input), is(expected));
        var phase = new JdbcBatchCaptureJmhBenchmark.CapturePhase();
        phase.setup();
        assertThat(scenario + " must observe the same values with phase instrumentation.",
                   benchmark.generatedCapturePhase(input, phase), is(expected));
        assertThat(scenario + " must reach the acquisition checkpoint once.", phase.captures, is(1L));
        assertThat(scenario + " must record elapsed capture time.", phase.captureNanos, greaterThan(0L));
    }
}
