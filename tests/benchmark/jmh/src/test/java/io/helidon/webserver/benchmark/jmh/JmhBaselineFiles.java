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
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;

import io.helidon.common.Errors;

final class JmhBaselineFiles {
    static final Path GENERAL_BASELINE = Path.of("jmh-baseline.json");
    static final Path GENERAL_RESULT = Path.of("target/benchmark-result.json");
    static final Path HTTP2_REUSE_RESULT = Path.of("target/benchmark-result-http2-reuse.json");
    static final Path HTTP2_FLOW_CONTROL_RESULT = Path.of("target/benchmark-result-http2-flow-control.json");
    static final Path RESPONSE_WRITE_RESULT = Path.of("target/http1-response-write-jmh.json");

    private static final String RESPONSE_WRITE_BASELINE_PROPERTY = "http1.response.write.jmh.baseline";
    private static final List<Path> RESULTS = List.of(GENERAL_RESULT, HTTP2_REUSE_RESULT,
                                                      HTTP2_FLOW_CONTROL_RESULT, RESPONSE_WRITE_RESULT);

    private JmhBaselineFiles() {
    }

    static Path responseWriteBaseline() {
        try {
            return Path.of(System.getProperty(RESPONSE_WRITE_BASELINE_PROPERTY, "http1-response-write-jmh-baseline.json"));
        } catch (InvalidPathException _) {
            throw new IllegalArgumentException(RESPONSE_WRITE_BASELINE_PROPERTY + " must identify a valid path");
        }
    }

    static void validate() throws IOException {
        validate(responseWriteBaseline());
    }

    static void validate(Path responseWriteBaseline) throws IOException {
        validate(GENERAL_BASELINE, responseWriteBaseline, RESULTS);
    }

    static void validate(Path generalBaseline, Path responseWriteBaseline, List<Path> results) throws IOException {
        var errors = Errors.collector();
        if (sameFile(generalBaseline, responseWriteBaseline)) {
            errors.fatal(RESPONSE_WRITE_BASELINE_PROPERTY + " must refer to a different file from the general JMH baseline");
        }
        for (Path result : results) {
            if (sameFile(generalBaseline, result)) {
                errors.fatal("The general JMH baseline and " + result + " must refer to different files");
            }
            if (sameFile(responseWriteBaseline, result)) {
                errors.fatal(RESPONSE_WRITE_BASELINE_PROPERTY + " and " + result + " must refer to different files");
            }
        }
        errors.collect().checkValid();
    }

    private static boolean sameFile(Path first, Path second) throws IOException {
        return canonical(first).equals(canonical(second))
                || (Files.exists(first) && Files.exists(second) && Files.isSameFile(first, second));
    }

    private static Path canonical(Path path) throws IOException {
        Path absolute = path.toAbsolutePath();
        Path existing = absolute;
        while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        // Resolve existing symlinks before normalizing relative segments in the remaining path.
        return existing.toRealPath().resolve(existing.relativize(absolute)).normalize();
    }
}
