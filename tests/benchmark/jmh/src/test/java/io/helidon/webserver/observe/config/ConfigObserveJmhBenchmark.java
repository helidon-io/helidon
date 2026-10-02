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

package io.helidon.webserver.observe.config;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.http.Status;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.testing.junit5.DirectClient;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@State(Scope.Thread)
public class ConfigObserveJmhBenchmark {
    @Param({"server.port", "server~1port", "server.features.observe.sockets.0", "api~1key"})
    public String key;

    private Config config;
    private List<Pattern> secretPatterns;
    private List<Pattern> safePatterns;
    private DirectClient warmClient;
    private String path;

    @Setup
    public void setup() {
        config = Config.just(ConfigSources.create(Map.of("server.port", "8080",
                                                        "server~1port", "private-port",
                                                        "server.features.observe.sockets.0", "admin",
                                                        "api~1key", "private-key")));
        secretPatterns = ConfigObserverConfigDefaults.SECRETS.stream()
                .sorted()
                .map(pattern -> Pattern.compile(pattern, Pattern.CASE_INSENSITIVE))
                .toList();
        safePatterns = ConfigObserverConfigDefaults.SAFE_KEYS.stream()
                .sorted()
                .map(pattern -> Pattern.compile(pattern, Pattern.CASE_INSENSITIVE))
                .toList();
        path = "/config/values/" + key;
        warmClient = createClient();
        var response = warmClient.get(path).request(String.class);
        if (response.status() != Status.OK_200) {
            throw new IllegalStateException("Configuration lookup failed: " + response.status());
        }
    }

    @TearDown
    public void tearDown() {
        warmClient.close();
        config.context().stopChangeSupport();
    }

    @Benchmark
    public String warmValue() {
        return warmClient.get(path).request(String.class).entity();
    }

    @Benchmark
    public String coldValue(ColdState state) {
        return state.client.get(path).request(String.class).entity();
    }

    private DirectClient createClient() {
        var service = new ConfigService(secretPatterns, safePatterns, "", true, false, () -> config);
        return new DirectClient(HttpRouting.builder().register("/config", service));
    }

    @State(Scope.Thread)
    public static class ColdState {
        private DirectClient client;

        // Each measured lookup sees an empty classification cache. Client construction and disposal are excluded
        // from the timing; allocation profilers still count this invocation fixture and must not compare it as lookup cost.
        @Setup(Level.Invocation)
        public void setup(ConfigObserveJmhBenchmark state) {
            client = state.createClient();
        }

        @TearDown(Level.Invocation)
        public void tearDown() {
            client.close();
        }
    }
}
