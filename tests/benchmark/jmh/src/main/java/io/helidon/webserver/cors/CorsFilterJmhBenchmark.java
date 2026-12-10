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

package io.helidon.webserver.cors;

import java.util.Set;
import java.util.concurrent.TimeUnit;

import io.helidon.webserver.WebServer;
import io.helidon.webserver.http1.HttpObservationJmhBenchmark;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

/**
 * Measures an allowed OPTIONS request through the real CORS filter, native request, and response completion.
 * Baseline and candidate must replace both the CORS and webserver artifacts with identical benchmark bytecode.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
public class CorsFilterJmhBenchmark {
    @Param({"https://example.com", "https://example.com:443"})
    public String origin = "https://example.com";
    @Param({"false", "true"})
    public boolean existingListener;

    private HttpObservationJmhBenchmark.CorsExchange exchange;

    @Setup
    public void setup() {
        var config = CorsConfig.builder().addPath(CorsPathConfig.builder().pathPattern("/*")
                .allowOrigins(Set.of(origin)).allowMethods(Set.of("GET")).build()).buildPrototype();
        exchange = new HttpObservationJmhBenchmark.CorsExchange(new CorsHttpFilter(
                CorsValidator.create(config, WebServer.DEFAULT_SOCKET_NAME), WebServer.DEFAULT_SOCKET_NAME),
                origin, existingListener);
    }

    @Benchmark
    public long allowedOptions() {
        return exchange.invoke();
    }
}
