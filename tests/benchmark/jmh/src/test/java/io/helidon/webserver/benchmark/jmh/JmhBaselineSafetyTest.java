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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.helidon.common.Errors;

import jakarta.json.bind.JsonbBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class JmhBaselineSafetyTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({"allocation,score", "allocation,lower", "allocation,upper", "primaryMetric,lower"})
    void rejectOmittedNumericMeasurements(String section, String field) throws Exception {
        Path file = directory.resolve("baseline.json");
        var baseline = BaseLine.create(JmhBaselineTest.sample(100, 0, null, 1));
        BaseLine.save(file, Map.of(baseline.key(), baseline));
        try (var json = JsonbBuilder.create()) {
            List<?> entries = json.fromJson(Files.readString(file), List.class);
            Map<?, ?> entry = (Map<?, ?>) entries.getFirst();
            Map<?, ?> metric = section.equals("allocation")
                    ? (Map<?, ?>) ((Map<?, ?>) entry.get("secondaryMetrics")).get(BaseLine.ALLOCATION)
                    : (Map<?, ?>) entry.get("primaryMetric");
            metric.remove(field);
            Files.writeString(file, json.toJson(entries));
        }
        assertThrows(Errors.ErrorMessagesException.class, () -> BaseLine.load(file));
    }

    @Test
    void failedSerializationPreservesTheRetainedBaseline() throws Exception {
        Path file = directory.resolve("baseline.json");
        var baseline = BaseLine.create(JmhBaselineTest.sample(100, 0, null, 1));
        BaseLine.save(file, Map.of(baseline.key(), baseline));
        String original = Files.readString(file);
        Map<String, BaseLine> broken = new HashMap<>() {
            @Override
            public Collection<BaseLine> values() {
                throw new IllegalStateException("Synthetic serialization source failure");
            }
        };
        assertThrows(IllegalStateException.class, () -> BaseLine.save(file, broken));
        assertThat(Files.readString(file), is(original));
        try (var siblings = Files.list(directory)) {
            assertThat("Failed publication removes its temporary file", siblings.count(), is(1L));
        }
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void rejectSymbolicAndHardLinkedResultAliases() throws Exception {
        Path real = Files.createDirectory(directory.resolve("real"));
        Path file = Files.writeString(real.resolve("baseline.json"), "reviewed baseline");
        Path symbolic = Files.createSymbolicLink(directory.resolve("symbolic.json"), file);
        Path hard = Files.createLink(directory.resolve("hard.json"), file);
        Path parent = Files.createSymbolicLink(directory.resolve("parent"), real);
        for (Path result : List.of(symbolic, hard, parent.resolve("baseline.json"), real.resolve("./baseline.json"))) {
            assertThrows(Errors.ErrorMessagesException.class,
                         () -> JunitJmhRunnerTest.requireBaseline(file, false, List.of(result)));
        }
        assertThat(Files.readString(file), is("reviewed baseline"));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void rejectAbsentResetTargetAliasedThroughAParentSymlink() throws Exception {
        Path real = Files.createDirectory(directory.resolve("real"));
        Path child = Files.createDirectory(real.resolve("child"));
        Path link = Files.createSymbolicLink(directory.resolve("link"), child);
        Path baseline = real.resolve("not-created.json");
        Path output = link.resolve("../not-created.json");
        assertThrows(Errors.ErrorMessagesException.class,
                     () -> JunitJmhRunnerTest.requireBaseline(baseline, true, List.of(output)));
        assertThat(Files.exists(baseline), is(false));
    }

    @Test
    void successfulReplacementPublishesTheCompleteBaseline() throws Exception {
        Path file = directory.resolve("baseline.json");
        var before = BaseLine.create(JmhBaselineTest.sample(100, 0, null, 1));
        var after = BaseLine.create(JmhBaselineTest.sample(200, 0, null, 1));
        BaseLine.save(file, Map.of(before.key(), before));
        BaseLine.save(file, Map.of(after.key(), after));
        assertThat(BaseLine.load(file).get(after.key()).getPrimaryMetric().getScore(), is(200.0));
        try (var siblings = Files.list(directory)) {
            assertThat(siblings.count(), is(1L));
        }
    }

    @ParameterizedTest
    @CsvSource({"webserver.jmh.baseline", "http.observation.jmh.baseline"})
    void eitherRunnerProtectsTheOtherConfiguredBaseline(String otherBaseline) throws Exception {
        Path own = Files.writeString(directory.resolve("own.json"), "own reviewed baseline");
        Path protectedFile = Files.writeString(directory.resolve("other.json"), "other reviewed baseline");
        String previous = System.setProperty(otherBaseline, protectedFile.toString());
        try {
            assertThrows(Errors.ErrorMessagesException.class,
                    () -> JunitJmhRunnerTest.requireBaseline(own, false, List.of(protectedFile)));
            assertThat(Files.readString(protectedFile), is("other reviewed baseline"));
        } finally {
            if (previous == null) {
                System.clearProperty(otherBaseline);
            } else {
                System.setProperty(otherBaseline, previous);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void runnerRejectsAliasedOutputBeforeJmhCanOverwriteBaseline(boolean otherRunner) throws Exception {
        Path file = directory.resolve("reviewed-baseline.json");
        String original = "Retained baseline must not be overwritten";
        Files.writeString(file, original);
        Path own = otherRunner ? Files.writeString(directory.resolve("own-reviewed.json"), "own baseline") : file;
        Map<String, String> settings = Map.of(
                "webserver.jmh.baseline", (otherRunner ? file : directory.resolve("general-baseline.json")).toString(),
                "http.observation.jmh.baseline", own.toString(),
                "http.observation.jmh.result", file.toString(),
                "http.observation.jmh.forks", "0",
                "http.observation.jmh.warmupIterations", "0",
                "http.observation.jmh.measurementIterations", "4",
                "http.observation.jmh.iterationMillis", "1");
        Map<String, String> previous = new HashMap<>();
        settings.forEach((key, value) -> previous.put(key, System.setProperty(key, value)));
        try {
            var failure = assertThrows(Exception.class, () -> new HttpObservationJmhRunnerTest().run());
            assertThat(Files.readString(file), is(original));
            assertThat(failure.getMessage(), containsString("baseline"));
            assertThat(failure.getMessage(), containsString("result"));
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) {
                    System.clearProperty(key);
                } else {
                    System.setProperty(key, value);
                }
            });
        }
    }
}
