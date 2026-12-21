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

package io.helidon.builder.benchmark.jmh;

import java.util.Objects;
import java.util.Set;

import io.helidon.common.Size;
import io.helidon.http.HeaderNames;
import io.helidon.http.HttpConfig;
import io.helidon.http.HttpLogConfig;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

/**
 * Generated config hashing compared with the previous ordered {@link Objects#hash(Object...)} formula.
 * Construction is outside the measured invocation. Both formulas use the same nested config implementations.
 */
@State(Scope.Thread)
public class GeneratedHashJmhBenchmark {
    @Param({"false", "true"})
    private boolean configured;

    private HttpConfig http;
    private HttpLogConfig log;

    /**
     * Prepare default or populated config instances.
     */
    @Setup
    public void setup() {
        if (!configured) {
            http = HttpConfig.builder().build();
            log = HttpLogConfig.builder().build();
            verifyHashes();
            return;
        }
        log = HttpLogConfig.builder().receiveLog(false).sendLog(false).loggerName("hash-benchmark")
                .safeHeaders(Set.of(HeaderNames.CONTENT_TYPE)).unsafeRawData(true).build();
        http = HttpConfig.builder().maxHeadersSize(49152).maxBufferedEntitySize(Size.create(12345))
                .validateRequestHeaders(false).validateResponseHeaders(false).log(log).build();
        verifyHashes();
    }

    /**
     * Hash the http config with generated code.
     *
     * @return config hash
     */
    @Benchmark
    public int generatedHttp() {
        return http.hashCode();
    }

    /**
     * Hash the http config with the previous formula.
     *
     * @return config hash
     */
    @Benchmark
    public int objectsHttp() {
        return httpHash(http);
    }

    /**
     * Hash the log config with generated code.
     *
     * @return config hash
     */
    @Benchmark
    public int generatedLog() {
        return log.hashCode();
    }

    /**
     * Hash the log config with the previous formula.
     *
     * @return config hash
     */
    @Benchmark
    public int objectsLog() {
        return logHash(log);
    }

    private static void verifyHash(String family, int generated, int expected) {
        if (generated != expected) {
            throw new IllegalStateException(family + " generated hash " + generated + " differs from formula " + expected);
        }
    }

    private static int httpHash(HttpConfig value) {
        return Objects.hash(value.maxHeadersSize(), value.maxBufferedEntitySize(), value.validateRequestHeaders(),
                            value.validateResponseHeaders(), value.log());
    }

    private static int logHash(HttpLogConfig value) {
        return Objects.hash(value.receiveLog(), value.sendLog(), value.loggerName(), value.safeHeaders(), value.unsafeRawData());
    }

    private void verifyHashes() {
        verifyHash("http", generatedHttp(), objectsHttp());
        verifyHash("log", generatedLog(), objectsLog());
    }
}
