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

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Testcontainers(disabledWithoutDocker = true)
class H2SpecReportingTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesCompletedReportAndCaseOutcome(boolean failure) throws Exception {
        String xml = report(failure ? "<failure>protocol failure</failure>" : "");
        Path output = directory.resolve("h2spec-report.xml");
        try (var container = fixture(xml, failure ? 1 : 0)) {
            var results = H2SpecIT.runContainer(container, output).toList();
            assertThat(Files.readString(output), is(xml + "\n"));
            assertThat(results.size(), is(1));
            var row = results.getFirst().get();
            var test = new H2SpecIT();
            if (failure) {
                AssertionError error = assertThrows(AssertionError.class,
                        () -> test.h2spec((String) row[0], (String) row[1], (String) row[2],
                                         (String) row[3], (String) row[4]));
                assertThat(error.getMessage(), containsString("protocol failure"));
            } else {
                test.h2spec((String) row[0], (String) row[1], (String) row[2],
                            (String) row[3], (String) row[4]);
            }
        }
    }

    @Test
    void nonzeroExitWithoutReportedFailureStillFails() throws Exception {
        try (var container = fixture(report(""), 2)) {
            var results = H2SpecIT.runContainer(container, directory.resolve("report.xml")).toList();
            assertThat(results.size(), is(2));
            assertThat((String) results.get(1).get()[3], containsString("exited with code 2"));
            assertThat((String) results.get(1).get()[3], containsString("Finished in fixture"));
            var row = results.get(1).get();
            assertThrows(AssertionError.class,
                         () -> new H2SpecIT().h2spec((String) row[0], (String) row[1], (String) row[2],
                                                    (String) row[3], (String) row[4]));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "malformed", "empty"})
    void invalidReportRetainsExitAndLogs(String kind) throws Exception {
        Path output = directory.resolve("report.xml");
        Files.writeString(output, report(""));
        String xml = kind.equals("empty") ? "<testsuites/>" : "not XML";
        try (var container = fixture(xml, 2)) {
            if (kind.equals("missing")) {
                container.withCommand("sh", "-c", "echo 'Finished in fixture'; exit 2");
            }
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                                                         () -> H2SpecIT.runContainer(container, output));
            assertThat(failure.getMessage(), containsString("exit code 2"));
            assertThat(failure.getMessage(), containsString("Finished in fixture"));
            if (kind.equals("missing")) {
                assertThat(Files.exists(output), is(false));
            } else {
                assertThat(Files.readString(output), is(xml + "\n"));
            }
        }
    }

    private static GenericContainer<?> fixture(String report, int exitCode) {
        return new GenericContainer<>("alpine:3.22")
                // The summary deliberately precedes the report, as it does in h2spec.
                .withCommand("sh", "-c", "echo 'Finished in fixture'; sleep 0.1; "
                        + "cat > /junit-report.xml <<'REPORT'\n" + report + "\nREPORT\nexit " + exitCode);
    }

    private static String report(String outcome) {
        return "<testsuites><testsuite name=\"HTTP/2\"><testcase classname=\"case\" package=\"1.1\">"
                + outcome + "</testcase></testsuite></testsuites>";
    }
}
