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

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.helidon.common.Errors;
import io.helidon.webserver.http1.Http1ResponseWriteJmhBenchmark;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.abort;

class Http1ResponseWriteBenchmarkTest {
    @TempDir
    private Path directory;

    @ParameterizedTest
    @CsvSource({"direct, 32", "direct, 16384", "buffered, 32", "buffered, 16384", "chunked, 32", "chunked, 16384"})
    void verifiesAndRepeatsEachResponseWrite(String mode, int size) throws IOException {
        var benchmark = new Http1ResponseWriteJmhBenchmark();
        benchmark.writeMode = mode;
        benchmark.payloadSize = size;
        benchmark.setup();

        assertThat(benchmark.verifyResponseWrite(), greaterThan((long) size));
        assertThat(benchmark.verifyResponseWrite(), greaterThan((long) size));
    }

    @Test
    void enforcesBothBudgetsWithoutChangingBaseline() throws IOException {
        Path baselineFile = directory.resolve("baseline.json");
        Path currentFile = directory.resolve("current.json");
        String baselineJson = measurements(100, 128, "matching campaign");
        Files.writeString(baselineFile, baselineJson);
        Files.writeString(currentFile, measurements(110, 136, "matching campaign"));
        Http1ResponseWriteJmhRunnerTest.verify(BaseLine.load(baselineFile), BaseLine.load(currentFile), 15, 8);

        Files.writeString(currentFile, measurements(130, 144, "matching campaign"));
        var failure = assertThrows(AssertionError.class,
                                   () -> Http1ResponseWriteJmhRunnerTest.verify(BaseLine.load(baselineFile),
                                                                                BaseLine.load(currentFile),
                                                                                15,
                                                                                8));
        assertAll(
                () -> assertThat(failure.getMessage(), containsString("HTTP/1 direct 32 B time regression detected")),
                () -> assertThat(failure.getMessage(), containsString("HTTP/1 chunked 16384 B allocation regression detected")),
                () -> assertThat(Files.readString(baselineFile), is(baselineJson)));
    }

    @Test
    void rejectsIncompleteAndIncompatibleBaselineMeasurements() throws IOException {
        Path file = directory.resolve("baseline.json");
        Files.writeString(file, measurements(100, 0, "another campaign")
                .replace("\"score\":0,", "")
                .replace("\"lower\":0,", ""));
        Map<String, BaseLine> baseline = BaseLine.load(file);
        Files.writeString(file, measurements(100, 0, "matching campaign"));
        Map<String, BaseLine> current = BaseLine.load(file);
        // Zero allocation is a valid measurement when all required fields are present.
        Http1ResponseWriteJmhRunnerTest.verify(current, current, 15, 8);
        baseline.remove("HTTP/1 direct 32 B time");

        var failure = assertThrows(Errors.ErrorMessagesException.class,
                                   () -> Http1ResponseWriteJmhRunnerTest.verify(baseline, current, 15, 8));
        assertAll(
                () -> assertThat(failure.getMessage(), containsString("baseline is missing HTTP/1 direct 32 B time")),
                () -> assertThat(failure.getMessage(), containsString("allocation.score is required")),
                () -> assertThat(failure.getMessage(), containsString("allocation.lower is required")),
                () -> assertThat(failure.getMessage(), containsString("benchmark configuration must match")));
    }

    @Test
    void rejectsBaselinePathsUsedAsOutputs() throws IOException {
        Path general = Files.writeString(directory.resolve("general-baseline.json"), "general baseline");
        Path focused = Files.writeString(directory.resolve("http1-baseline.json"), "focused baseline");

        var failure = assertThrows(Errors.ErrorMessagesException.class,
                                   () -> JmhBaselineFiles.validate(general, focused, List.of(focused, general)));
        assertAll(
                () -> assertThat(failure.getMessage(), containsString("http1-baseline.json")),
                () -> assertThat(failure.getMessage(), containsString("general-baseline.json")),
                () -> assertThat(Files.readString(general), is("general baseline")),
                () -> assertThat(Files.readString(focused), is("focused baseline")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsLinkedOutputBeforeWritingResults(boolean symbolic) throws IOException {
        Path general = Files.writeString(directory.resolve("general-baseline.json"), "general baseline");
        Path focused = Files.writeString(directory.resolve("http1-baseline.json"), "focused baseline");
        Path output = directory.resolve("linked-output.json");
        try {
            if (symbolic) {
                Files.createSymbolicLink(output, focused);
            } else {
                Files.createLink(output, general);
            }
        } catch (UnsupportedOperationException | FileSystemException failure) {
            abort((symbolic ? "Symbolic" : "Hard") + " links are unavailable: " + failure);
        }

        var failure = assertThrows(Errors.ErrorMessagesException.class,
                                   () -> JmhBaselineFiles.validate(general, focused, List.of(output)));
        assertAll(
                () -> assertThat(failure.getMessage(), containsString("linked-output.json")),
                () -> assertThat(Files.readString(general), is("general baseline")),
                () -> assertThat(Files.readString(focused), is("focused baseline")));
    }

    @Test
    void failedBaselineSaveKeepsPreviousFile() throws IOException {
        Path file = Files.writeString(directory.resolve("baseline.json"), "retained baseline");
        Map<String, BaseLine> failingMeasurements = new LinkedHashMap<>() {
            @Override
            public Collection<BaseLine> values() {
                throw new IllegalStateException("Synthetic serialization failure");
            }
        };

        assertThrows(IllegalStateException.class, () -> BaseLine.save(file, failingMeasurements));

        assertThat(Files.readString(file), is("retained baseline"));
        try (var files = Files.list(directory)) {
            assertThat(files.toList(), is(List.of(file)));
        }
    }

    private static String measurements(int time, int allocation, String configuration) {
        var rows = new ArrayList<String>();
        for (String mode : List.of("direct", "buffered", "chunked")) {
            for (int size : List.of(32, 16384)) {
                String label = "HTTP/1 " + mode + " " + size + " B";
                rows.add(measurement(label + " time", time, "ns/op", configuration));
                rows.add(measurement(label + " allocation", allocation, "B/op", configuration));
            }
        }
        return "[" + String.join(",", rows) + "]";
    }

    private static String measurement(String name, int score, String unit, String configuration) {
        return """
                {"benchmark":"%s","configuration":"%s","primaryMetric":{"score":%d,"scoreUnit":"%s","lower":%d,"upper":%d}}
                """.formatted(name, configuration, score, unit, score, score);
    }
}
