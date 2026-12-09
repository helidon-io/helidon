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

import java.util.Arrays;
import java.util.regex.Pattern;

import io.helidon.common.tls.Tls;

import org.junit.jupiter.api.Test;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

class TlsBlockingHandshakeJmhRunnerTest {
    @Test
    void runBlockingHandshake() throws RunnerException {
        String[] supportedGroups = Tls.builder().build().sslContext().getSupportedSSLParameters().getNamedGroups();
        String[] namedGroups = {"x25519"};
        if (supportedGroups != null && Arrays.stream(supportedGroups).anyMatch("X25519MLKEM768"::equalsIgnoreCase)) {
            namedGroups = new String[] {"x25519", "X25519MLKEM768"};
        }
        var options = new OptionsBuilder()
                .include("^" + Pattern.quote(TlsBlockingHandshakeJmhBenchmark.class.getName())
                                 + "\\.connectHandshakeAndExchange$")
                .param("namedGroup", namedGroups)
                .threads(1)
                .forks(1)
                .warmupIterations(2)
                .warmupTime(TimeValue.seconds(1))
                .measurementIterations(3)
                .measurementTime(TimeValue.seconds(1))
                .shouldFailOnError(true)
                .build();
        new Runner(options).run();
    }
}
