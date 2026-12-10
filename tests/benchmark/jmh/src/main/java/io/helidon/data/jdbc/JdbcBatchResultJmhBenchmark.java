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

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import io.helidon.config.Config;
import io.helidon.data.Data;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Measures generated batch execution and result construction with controlled JDBC counts.
 * JDBC doubles are created during setup and contribute the same dispatch cost to each revision.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class JdbcBatchResultJmhBenchmark {
    /**
     * Executes an actual generated void method without inspecting its discarded result.
     *
     * @param input The state supplies the repository and captured values.
     * @return The checksum makes JDBC binding observable.
     * @throws NullPointerException The input is null.
     */
    @Benchmark
    public long discarded(Input input) {
        Objects.requireNonNull(input, "The benchmark input must not be null.");
        input.checksum = 0;
        input.submitted = 0;
        if (input.configured) {
            if (input.batchSize == 0) {
                input.repository.configured(input.values, 7);
            } else {
                input.repository.configuredSized(input.values, 7);
            }
        } else if (input.batchSize == 0) {
            input.repository.literal(input.values, 7);
        } else {
            input.repository.literalSized(input.values, 7);
        }
        return input.checksum;
    }

    /**
     * Executes the equivalent result method and reads every detached outcome.
     *
     * @param input The state supplies the repository and captured values.
     * @return The checksum includes the detached counts and JDBC bindings.
     * @throws NullPointerException The input is null.
     */
    @Benchmark
    public long inspected(Input input) {
        Objects.requireNonNull(input, "The benchmark input must not be null.");
        JdbcClient.BatchResult result = input.executeResult();
        long checksum = input.checksum + result.totalUpdateCount().orElseThrow();
        for (JdbcClient.BatchResult.Entry entry : result.entries()) {
            checksum += entry.itemIndex() + entry.updateCount().orElseThrow();
        }
        return checksum;
    }

    /**
     * Reads the total without creating individual entries.
     *
     * @param input The state supplies the repository and captured values.
     * @return The checksum includes the total and JDBC bindings.
     * @throws NullPointerException The input is null.
     */
    @Benchmark
    public long totalOnly(Input input) {
        Objects.requireNonNull(input, "The benchmark input must not be null.");
        JdbcClient.BatchResult result = input.executeResult();
        return input.checksum + result.totalUpdateCount().orElseThrow();
    }

    /**
     * Reads one entry when the batch is nonempty.
     *
     * @param input The state supplies the repository and captured values.
     * @return The checksum includes the first count and JDBC bindings.
     * @throws NullPointerException The input is null.
     */
    @Benchmark
    public long firstEntry(Input input) {
        Objects.requireNonNull(input, "The benchmark input must not be null.");
        JdbcClient.BatchResult result = input.executeResult();
        return input.checksum + (result.entries().isEmpty() ? 0 : result.entries().getFirst().updateCount().orElseThrow());
    }

    /**
     * Reads every entry twice and obtains the view for each indexed read.
     *
     * @param input The state supplies the repository and captured values.
     * @return The checksum includes the repeated counts and JDBC bindings.
     * @throws NullPointerException The input is null.
     */
    @Benchmark
    public long repeatedEntries(Input input) {
        Objects.requireNonNull(input, "The benchmark input must not be null.");
        JdbcClient.BatchResult result = input.executeResult();
        long checksum = input.checksum;
        for (int pass = 0; pass < 2; pass++) {
            for (int index = 0; index < input.rowCount; index++) {
                JdbcClient.BatchResult.Entry entry = result.entries().get(index);
                checksum += entry.itemIndex() + entry.updateCount().orElseThrow();
            }
        }
        return checksum;
    }

    /**
     * Isolates accumulation and result freezing from capture and JDBC dispatch.
     *
     * @param input The state supplies exact counts.
     * @return The detached result escapes to the JMH consumer.
     * @throws NullPointerException The input is null.
     */
    @Benchmark
    public Object evidence(Input input) {
        Objects.requireNonNull(input, "The benchmark input must not be null.");
        JdbcBatchResult.Accumulator accumulator = new JdbcBatchResult.Accumulator(input.rowCount);
        if (!accumulator.record(0, input.rowCount, input.exactCounts)) {
            throw new IllegalStateException("The benchmark counts must describe successful execution.");
        }
        return accumulator.result();
    }

    /**
     * Keeps void and result methods on the same generated public execution path.
     */
    @Data.Repository
    @Data.Provider("jdbc")
    interface Repository {
        @Jdbc.Statement("UPDATE T SET VALUE = :value WHERE ID = :id")
        @Jdbc.Execution(Jdbc.ExecutionType.BATCH)
        void literal(Iterable<String> value, int id);

        @Jdbc.Statement("UPDATE T SET VALUE = :value WHERE ID = :id")
        @Jdbc.Execution(Jdbc.ExecutionType.BATCH)
        @Jdbc.BatchSize(128)
        void literalSized(Iterable<String> value, int id);

        @Jdbc.Statement("${batch.update:UPDATE T SET VALUE = :value WHERE ID = :id}")
        @Jdbc.Execution(Jdbc.ExecutionType.BATCH)
        void configured(Iterable<String> value, int id);

        @Jdbc.Statement("${batch.update:UPDATE T SET VALUE = :value WHERE ID = :id}")
        @Jdbc.Execution(Jdbc.ExecutionType.BATCH)
        @Jdbc.BatchSize(128)
        void configuredSized(Iterable<String> value, int id);

        @Jdbc.Statement("UPDATE T SET VALUE = :value WHERE ID = :id")
        JdbcClient.BatchResult literalResult(Iterable<String> value, int id);

        @Jdbc.Statement("UPDATE T SET VALUE = :value WHERE ID = :id")
        @Jdbc.BatchSize(128)
        JdbcClient.BatchResult literalSizedResult(Iterable<String> value, int id);

        @Jdbc.Statement("${batch.update:UPDATE T SET VALUE = :value WHERE ID = :id}")
        JdbcClient.BatchResult configuredResult(Iterable<String> value, int id);

        @Jdbc.Statement("${batch.update:UPDATE T SET VALUE = :value WHERE ID = :id}")
        @Jdbc.BatchSize(128)
        JdbcClient.BatchResult configuredSizedResult(Iterable<String> value, int id);
    }

    /**
     * Supplies thread confined repositories and JDBC doubles without a database server.
     */
    @State(Scope.Thread)
    // JMH assigns the public parameter fields before invoking setup.
    @SuppressWarnings("checkstyle:VisibilityModifier")
    public static class Input {
        /**
         * The logical item count includes small and bulk inputs.
         */
        @Param({"0", "1", "32", "129", "4096", "4097"})
        public int rowCount;

        /**
         * Zero selects the original overload and 128 selects the annotated method.
         */
        @Param({"0", "128"})
        public int batchSize;

        /**
         * Selects configured SQL or the literal statement.
         */
        @Param({"false", "true"})
        public boolean configured;

        private List<String> values;
        private int[] exactCounts;
        private Repository repository;
        private int queued;
        private int submitted;
        private long checksum;

        /**
         * Prepares sources, exact driver counts, and generated repositories outside measurement.
         */
        @Setup
        public void setup() {
            values = Collections.nCopies(rowCount, "x".repeat(48));
            exactCounts = new int[rowCount];
            Arrays.fill(exactCounts, 1);
            if (rowCount > 0) {
                exactCounts[0] = 0;
            }
            int[] submission = Arrays.copyOf(exactCounts, Math.min(rowCount, batchSize == 0 ? rowCount : batchSize));
            int[] remainder = new int[batchSize == 0 ? 0 : rowCount % batchSize];
            Arrays.fill(remainder, 1);
            PreparedStatement statement = (PreparedStatement) Proxy.newProxyInstance(
                    PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, (_, method, args) ->
                        switch (method.getName()) {
                            case "setString" -> {
                                checksum += ((String) args[1]).length();
                                yield null;
                            }
                            case "setInt" -> {
                                checksum += (Integer) args[1];
                                yield null;
                            }
                            case "addBatch" -> {
                                queued++;
                                yield null;
                            }
                            case "executeBatch" -> {
                                int[] counts = queued == submission.length ? submission : remainder;
                                if (queued == 0 || queued != counts.length) {
                                    throw new IllegalStateException("The JDBC submission must have the expected size.");
                                }
                                counts[0] = submitted == 0 ? 0 : 1;
                                submitted += queued;
                                queued = 0;
                                yield counts;
                            }
                            case "clearBatch", "close" -> null;
                            default -> throw new UnsupportedOperationException("The benchmark does not use this JDBC operation.");
                        });
            Connection connection = (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (_, method, _) ->
                            switch (method.getName()) {
                                case "getAutoCommit" -> true;
                                case "prepareStatement" -> statement;
                                case "close" -> null;
                                default -> throw new UnsupportedOperationException(
                                        "The benchmark does not use this connection operation.");
                            });
            DataSource source = (DataSource) Proxy.newProxyInstance(
                    DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (_, method, _) -> {
                        if (method.getName().equals("getConnection")) {
                            return connection;
                        }
                        throw new UnsupportedOperationException("The benchmark does not use this datasource operation.");
                    });
            JdbcClientConfig config = JdbcClientConfig.builder().dataSourceName("batch-benchmark").buildPrototype();
            JdbcClient client = new JdbcClientImpl(config, source, JdbcConnectionLease.ownedProvider(),
                                                   JdbcClientConfigSupport.cachePolicy(config));
            repository = new JdbcBatchResultJmhBenchmark_Repository__Jdbc(client, Config.empty());
            JdbcClient.BatchResult validation = executeResult();
            if (submitted != rowCount || checksum != 55L * rowCount || validation.entries().size() != rowCount
                    || validation.totalUpdateCount().orElseThrow() != Math.max(0, rowCount - 1)) {
                throw new IllegalStateException("The benchmark must execute every item with the expected exact counts.");
            }
            for (int index = 0; index < rowCount; index++) {
                JdbcClient.BatchResult.Entry entry = validation.entries().get(index);
                if (entry.itemIndex() != index || entry.updateCount().orElseThrow() != (index == 0 ? 0 : 1)) {
                    throw new IllegalStateException("The benchmark must retain each exact count at its global position.");
                }
            }
        }

        private JdbcClient.BatchResult executeResult() {
            checksum = 0;
            submitted = 0;
            if (configured) {
                return batchSize == 0 ? repository.configuredResult(values, 7) : repository.configuredSizedResult(values, 7);
            }
            return batchSize == 0 ? repository.literalResult(values, 7) : repository.literalSizedResult(values, 7);
        }
    }
}
