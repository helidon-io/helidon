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

package io.helidon.config;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.helidon.config.spi.ChangeEventType;
import io.helidon.config.spi.ConfigContent.NodeContent;
import io.helidon.config.spi.PollingStrategy;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class ConfigSourcesJmhBenchmark {
    @Benchmark
    public NodeContent mapLoad(MapState state) {
        return state.source.load().orElseThrow();
    }

    @Benchmark
    public ChangeEventType mapUnchangedPoll(MapState state) {
        return state.polled.poll(Instant.EPOCH);
    }

    @State(Scope.Thread)
    public static class MapState {
        @Param({"16", "256", "4096"})
        public int mapSize;

        private MapConfigSource source;
        private PollingStrategy.Polled polled;
        private Config config;

        @Setup
        public void setup() {
            Map<String, String> properties = new LinkedHashMap<>();
            for (int i = 0; i < mapSize; i++) {
                properties.put("application.property-" + i, "value-" + i);
            }
            source = MapConfigSource.builder()
                    .map(properties)
                    .pollingStrategy(listener -> polled = listener)
                    .build();
            config = Config.builder()
                    .sources(source)
                    .disableEnvironmentVariablesSource()
                    .disableSystemPropertiesSource()
                    .changesExecutor(Runnable::run)
                    .build();
        }

        @TearDown
        public void tearDown() {
            config.context().stopChangeSupport();
        }
    }
}
