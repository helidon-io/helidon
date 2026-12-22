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

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import javax.sql.DataSource;

import io.helidon.config.Config;
import io.helidon.data.Data;

import com.sun.management.ThreadMXBean;
import org.openjdk.jmh.annotations.AuxCounters;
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
 * Measures batch capture allocations before JDBC acquisition or driver buffering.
 * Every invocation retains all captured rows until it returns, as the runtime does.
 * Payloads and named parameter metadata are prepared outside the measurement.
 * Use the GC profiler to compare allocated bytes per operation across revisions.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class JdbcBatchCaptureJmhBenchmark {

    /**
     * Pauses a generated invocation for external live heap inspection.
     *
     * @param args The arguments select the workload, row count, payload size, SQL mode, submission size and control directory.
     * @throws NullPointerException The arguments are null.
     * @throws IOException A checkpoint file cannot be written.
     * @throws InterruptedException The checkpoint wait is interrupted.
     */
    public static void main(String[] args) throws IOException, InterruptedException {
        Objects.requireNonNull(args, "The arguments must not be null.");
        if (args.length != 6) {
            throw new IllegalArgumentException("Supply the workload, row count, payload size, SQL mode, submission size "
                                                       + "and control directory.");
        }
        if (!args[3].equals("true") && !args[3].equals("false")) {
            throw new IllegalArgumentException("The SQL mode must be true or false.");
        }
        Path control = Path.of(args[5]);
        Files.createDirectories(control);
        for (String phase : List.of("source", "captured")) {
            if (Files.exists(control.resolve(phase + ".ready")) || Files.exists(control.resolve(phase + ".release"))) {
                throw new IllegalArgumentException("The control directory must not contain checkpoints from an earlier run.");
            }
        }
        GeneratedState input = new GeneratedState();
        input.workload = args[0];
        input.rowCount = Integer.parseInt(args[1]);
        input.payloadBytes = Integer.parseInt(args[2]);
        input.configured = Boolean.parseBoolean(args[3]);
        input.batchSize = Integer.parseInt(args[4]);
        input.setup();
        checkpoint(control, "source");
        // The runner still holds the complete captured list when it requests its first connection.
        input.beforeAcquisition = () -> {
            try {
                checkpoint(control, "captured");
            } catch (IOException e) {
                throw new IllegalStateException("The capture checkpoint could not be written.", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("The capture checkpoint was interrupted.", e);
            }
        };
        JdbcClient.BatchResult result = input.execute(true);
        System.out.println("Completed rows=" + input.rowCount + " submissions=" + input.submissions
                                   + " total=" + result.totalUpdateCount().orElseThrow());
    }

    /**
     * Captures repeated indexed binary markers with the legacy binding control.
     *
     * @param input The state supplies the payloads and marker counts.
     * @return The list retains every captured row.
     * @throws NullPointerException The capture state is null.
     */
    @Benchmark
    public Object indexedBinary(CaptureState input) {
        Objects.requireNonNull(input, "The capture state must not be null.");
        List<JdbcOperation.Bind[]> rows = new ArrayList<>(input.rowCount);
        for (int row = 0; row < input.rowCount; row++) {
            LegacyBindings bindings = new LegacyBindings(input.repetitions + 1, null);
            try {
                bindings.bind(1, row);
                for (int marker = 2; marker <= input.repetitions + 1; marker++) {
                    bindings.bind(marker, input.payloads[row]);
                }
                rows.add(bindings.complete());
            } finally {
                bindings.close();
            }
        }
        return rows;
    }

    /**
     * Captures repeated named binary markers with the legacy binding control.
     *
     * @param input The state supplies the payloads and marker counts.
     * @return The list retains every captured row.
     * @throws NullPointerException The capture state is null.
     */
    @Benchmark
    public Object namedBinary(CaptureState input) {
        Objects.requireNonNull(input, "The capture state must not be null.");
        List<JdbcOperation.Bind[]> rows = new ArrayList<>(input.rowCount);
        for (int row = 0; row < input.rowCount; row++) {
            LegacyBindings bindings = new LegacyBindings(input.repetitions + 1, input.configured);
            try {
                bindings.bind("id", row).bind("payload", input.payloads[row]);
                rows.add(bindings.complete());
            } finally {
                bindings.close();
            }
        }
        return rows;
    }

    /**
     * Captures repeated indexed binary markers with the production binding implementation.
     *
     * @param input The state supplies the payloads and marker counts.
     * @return The list retains every captured row.
     * @throws NullPointerException The capture state is null.
     */
    @Benchmark
    public Object productionIndexedBinary(CaptureState input) {
        Objects.requireNonNull(input, "The capture state must not be null.");
        List<JdbcOperation.Bind[]> rows = new ArrayList<>(input.rowCount);
        // Match runtime ownership with fresh snapshot state shared only by rows in this capture.
        var snapshots = new JdbcBatchBindings.CaptureSnapshots(input.repetitions + 1);
        for (int row = 0; row < input.rowCount; row++) {
            JdbcBatchBindings bindings = new JdbcBatchBindings(input.repetitions + 1, null, snapshots);
            try {
                bindings.bind(1, row);
                for (int marker = 2; marker <= input.repetitions + 1; marker++) {
                    bindings.bind(marker, input.payloads[row]);
                }
                rows.add(bindings.complete());
            } finally {
                // Expire the row view while the returned rows retain their detached values.
                bindings.close();
            }
        }
        return rows;
    }

    /**
     * Captures repeated named binary markers with the production binding implementation.
     *
     * @param input The state supplies the payloads and marker counts.
     * @return The list retains every captured row.
     * @throws NullPointerException The capture state is null.
     */
    @Benchmark
    public Object productionNamedBinary(CaptureState input) {
        Objects.requireNonNull(input, "The capture state must not be null.");
        List<JdbcOperation.Bind[]> rows = new ArrayList<>(input.rowCount);
        // Keep capture state local to this invocation, as the public batch terminal does.
        var snapshots = new JdbcBatchBindings.CaptureSnapshots(input.repetitions + 1);
        for (int row = 0; row < input.rowCount; row++) {
            JdbcBatchBindings bindings = new JdbcBatchBindings(input.repetitions + 1, input.configured, snapshots);
            try {
                // One logical payload bind exercises production fan-out to every named marker.
                bindings.bind("id", row).bind("payload", input.payloads[row]);
                rows.add(bindings.complete());
            } finally {
                bindings.close();
            }
        }
        return rows;
    }

    /**
     * Binds the same immutable string at each payload position with the legacy control.
     *
     * @param input The state supplies the payloads and marker counts.
     * @return The list retains every captured row.
     * @throws NullPointerException The capture state is null.
     */
    @Benchmark
    public Object indexedScalar(CaptureState input) {
        Objects.requireNonNull(input, "The capture state must not be null.");
        List<JdbcOperation.Bind[]> rows = new ArrayList<>(input.rowCount);
        for (int row = 0; row < input.rowCount; row++) {
            LegacyBindings bindings = new LegacyBindings(input.repetitions + 1, null);
            try {
                bindings.bind(1, row);
                for (int marker = 2; marker <= input.repetitions + 1; marker++) {
                    bindings.bind(marker, "unchanged");
                }
                rows.add(bindings.complete());
            } finally {
                bindings.close();
            }
        }
        return rows;
    }

    /**
     * Mutates the final byte of each non-empty input before every indexed bind with the legacy control.
     *
     * @param input The state supplies the payloads and marker counts.
     * @return The list retains every captured row.
     * @throws NullPointerException The capture state is null.
     */
    @Benchmark
    public Object indexedMutatingBinary(CaptureState input) {
        Objects.requireNonNull(input, "The capture state must not be null.");
        List<JdbcOperation.Bind[]> rows = new ArrayList<>(input.rowCount);
        for (int row = 0; row < input.rowCount; row++) {
            LegacyBindings bindings = new LegacyBindings(input.repetitions + 1, null);
            try {
                bindings.bind(1, row);
                byte[] value = input.payloads[row];
                for (int marker = 2; marker <= input.repetitions + 1; marker++) {
                    if (value.length != 0) {
                        value[value.length - 1]++;
                    }
                    bindings.bind(marker, value);
                }
                rows.add(bindings.complete());
            } finally {
                bindings.close();
            }
        }
        return rows;
    }

    /**
     * Captures distinct binary inputs with the legacy binding control.
     *
     * @param input The state supplies independent payloads for each marker.
     * @return The list retains every captured row.
     * @throws NullPointerException The capture state is null.
     */
    @Benchmark
    public Object indexedIndependentBinary(IndependentState input) {
        Objects.requireNonNull(input, "The capture state must not be null.");
        List<JdbcOperation.Bind[]> rows = new ArrayList<>(input.rowCount);
        for (int row = 0; row < input.rowCount; row++) {
            LegacyBindings bindings = new LegacyBindings(input.repetitions + 1, null);
            try {
                bindings.bind(1, row);
                for (int marker = 2; marker <= input.repetitions + 1; marker++) {
                    bindings.bind(marker, input.independentPayloads[row][marker - 2]);
                }
                rows.add(bindings.complete());
            } finally {
                bindings.close();
            }
        }
        return rows;
    }

    /**
     * Captures binary inputs across rows using indexed bindings.
     *
     * @param input The state supplies application buffers outside measurement.
     * @return The list retains every captured row until the invocation returns.
     * @throws NullPointerException The input is null.
     */
    @Benchmark
    public Object crossRowBinary(CrossRowState input) {
        Objects.requireNonNull(input, "The benchmark input must not be null.");
        Payloads payloads = input.payloads();
        List<JdbcOperation.Bind[]> rows = new ArrayList<>(input.rowCount);
        for (int row = 0; row < input.rowCount; row++) {
            LegacyBindings bindings = new LegacyBindings(input.workload.equals("columns") ? 3 : 2, null);
            try {
                bindings.bind(1, payloads.ids.get(row));
                if (input.workload.equals("columns")) {
                    bindings.bind(2, payloads.distinct[0]).bind(3, payloads.distinct[1]);
                } else {
                    bindings.bind(2, input.workload.equals("scalar") ? "unchanged" : payloads.value(row));
                }
                rows.add(bindings.complete());
            } finally {
                bindings.close();
            }
        }
        return rows;
    }

    /**
     * Executes the generated terminal with scalar constants for single-array inputs.
     *
     * @param input The state supplies the generated repository and JDBC doubles.
     * @return The checksum observes bindings and the exact total.
     * @throws NullPointerException The input is null.
     */
    @Benchmark
    public long generatedCrossRowBinary(GeneratedState input) {
        Objects.requireNonNull(input, "The benchmark input must not be null.");
        JdbcClient.BatchResult result = input.execute(true);
        return input.checksum + result.totalUpdateCount().orElseThrow();
    }

    /**
     * Uses the generated two-source declaration for single-column binary workloads.
     *
     * @param input The state supplies the generated repository and JDBC doubles.
     * @return The checksum observes bindings and the exact total.
     * @throws NullPointerException The input is null.
     */
    @Benchmark
    public long generatedCrossRowSource(GeneratedState input) {
        Objects.requireNonNull(input, "The benchmark input must not be null.");
        JdbcClient.BatchResult result = input.execute(false);
        return input.checksum + result.totalUpdateCount().orElseThrow();
    }

    /**
     * Records elapsed time and thread allocation through the first JDBC acquisition.
     *
     * @param input The state supplies the generated repository and JDBC doubles.
     * @param phase The counters record the complete pre-acquisition path.
     * @return The checksum observes JDBC bindings and the exact total.
     * @throws NullPointerException A benchmark state is null.
     */
    @Benchmark
    public long generatedCapturePhase(GeneratedState input, CapturePhase phase) {
        Objects.requireNonNull(input, "The benchmark input must not be null.");
        Objects.requireNonNull(phase, "The phase counters must not be null.");
        input.phase = phase;
        try {
            return generatedCrossRowBinary(input);
        } finally {
            input.phase = null;
        }
    }

    private static void checkpoint(Path control, String phase) throws IOException, InterruptedException {
        Path pending = control.resolve(phase + ".pending");
        Files.writeString(pending, Long.toString(ProcessHandle.current().pid()));
        // Publish readiness only after the PID has been written completely.
        Files.move(pending, control.resolve(phase + ".ready"), StandardCopyOption.ATOMIC_MOVE);
        Path release = control.resolve(phase + ".release");
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
        while (!Files.exists(release)) {
            if (System.nanoTime() - deadline >= 0) {
                throw new IllegalStateException("The heap checkpoint was not released within five minutes.");
            }
            Thread.sleep(50);
        }
    }

    @Data.Repository
    @Data.Provider("jdbc")
    interface BinaryRepository {
        @Jdbc.Statement("INSERT INTO T VALUES (:id, :payload)")
        JdbcClient.BatchResult literalConstant(Iterable<Integer> id, byte[] payload);

        @Jdbc.Statement("INSERT INTO T VALUES (:id, :payload)")
        @Jdbc.BatchSize(128)
        JdbcClient.BatchResult literalConstantSized(Iterable<Integer> id, byte[] payload);

        @Jdbc.Statement("${batch.binary:INSERT INTO T VALUES (:id, :payload)}")
        JdbcClient.BatchResult configuredConstant(Iterable<Integer> id, byte[] payload);

        @Jdbc.Statement("${batch.binary:INSERT INTO T VALUES (:id, :payload)}")
        @Jdbc.BatchSize(128)
        JdbcClient.BatchResult configuredConstantSized(Iterable<Integer> id, byte[] payload);

        @Jdbc.Statement("INSERT INTO T VALUES (:id, :payload)")
        JdbcClient.BatchResult literalSource(Iterable<Integer> id, Iterable<byte[]> payload);

        @Jdbc.Statement("INSERT INTO T VALUES (:id, :payload)")
        @Jdbc.BatchSize(128)
        JdbcClient.BatchResult literalSourceSized(Iterable<Integer> id, Iterable<byte[]> payload);

        @Jdbc.Statement("${batch.binary:INSERT INTO T VALUES (:id, :payload)}")
        JdbcClient.BatchResult configuredSource(Iterable<Integer> id, Iterable<byte[]> payload);

        @Jdbc.Statement("${batch.binary:INSERT INTO T VALUES (:id, :payload)}")
        @Jdbc.BatchSize(128)
        JdbcClient.BatchResult configuredSourceSized(Iterable<Integer> id, Iterable<byte[]> payload);

        @Jdbc.Statement("INSERT INTO T VALUES (:id, :payload)")
        JdbcClient.BatchResult literalScalar(Iterable<Integer> id, String payload);

        @Jdbc.Statement("INSERT INTO T VALUES (:id, :first, :second)")
        JdbcClient.BatchResult literalColumns(Iterable<Integer> id, byte[] first, byte[] second);

        @Jdbc.Statement("INSERT INTO T VALUES (:id, :payload)")
        @Jdbc.BatchSize(128)
        JdbcClient.BatchResult literalScalarSized(Iterable<Integer> id, String payload);

        @Jdbc.Statement("INSERT INTO T VALUES (:id, :first, :second)")
        @Jdbc.BatchSize(128)
        JdbcClient.BatchResult literalColumnsSized(Iterable<Integer> id, byte[] first, byte[] second);

        @Jdbc.Statement("${batch.scalar:INSERT INTO T VALUES (:id, :payload)}")
        JdbcClient.BatchResult configuredScalar(Iterable<Integer> id, String payload);

        @Jdbc.Statement("${batch.columns:INSERT INTO T VALUES (:id, :first, :second)}")
        JdbcClient.BatchResult configuredColumns(Iterable<Integer> id, byte[] first, byte[] second);

        @Jdbc.Statement("${batch.scalar:INSERT INTO T VALUES (:id, :payload)}")
        @Jdbc.BatchSize(128)
        JdbcClient.BatchResult configuredScalarSized(Iterable<Integer> id, String payload);

        @Jdbc.Statement("${batch.columns:INSERT INTO T VALUES (:id, :first, :second)}")
        @Jdbc.BatchSize(128)
        JdbcClient.BatchResult configuredColumnsSized(Iterable<Integer> id, byte[] first, byte[] second);
    }

    /**
     * Supplies finite batches with a scalar identifier as well as the repeated payload.
     */
    // JMH parameter fields remain public so derived benchmark states can use the configured values.
    @SuppressWarnings("checkstyle:VisibilityModifier")
    @State(Scope.Thread)
    public static class CaptureState {
        /**
         * The number of items captured before acquisition.
         */
        @Param({"32"})
        public int rowCount;

        /**
         * The number of physical markers for one binary or scalar input.
         */
        @Param({"1", "8"})
        public int repetitions;

        /**
         * The size of each application buffer in bytes.
         */
        @Param({"64", "65536"})
        public int payloadBytes;

        private byte[][] payloads;
        private JdbcConfiguredStatement configured;

        /**
         * Prepares application buffers and named marker metadata outside the timed capture.
         */
        @Setup
        public void setup() {
            payloads = new byte[rowCount][payloadBytes];
            configured = JdbcConfiguredStatement.create("INSERT INTO T VALUES (:id, "
                    + String.join(", ", Collections.nCopies(repetitions, ":payload")) + ")");
        }
    }

    /**
     * Prepares independent inputs without charging application buffer allocation to capture.
     */
    @State(Scope.Thread)
    public static class IndependentState extends CaptureState {
        private byte[][][] independentPayloads;

        @Override
        @Setup
        public void setup() {
            super.setup();
            independentPayloads = new byte[rowCount][repetitions][payloadBytes];
        }
    }

    /**
     * Supplies one unchanged buffer, distinct buffers, or one buffer changed between rows.
     */
    @SuppressWarnings("checkstyle:VisibilityModifier")
    @State(Scope.Thread)
    public static class CrossRowState {
        /**
         * The number of rows captured by each invocation.
         */
        @Param({"32", "4096"})
        public int rowCount;

        /**
         * The size of each application buffer in bytes.
         */
        @Param({"64", "65536"})
        public int payloadBytes;

        /**
         * The workload selects identity reuse and changes between rows.
         */
        @Param({"unchanged", "distinct", "mutating", "first", "last", "restoring", "alternating", "columns", "scalar"})
        public String workload;

        private Payloads payloads;

        /**
         * Prepares only the application buffers used by the selected workload.
         *
         * @throws NullPointerException The workload is null.
         */
        @Setup
        public void setup() {
            Objects.requireNonNull(workload, "The workload must not be null.");
            if (rowCount < 0 || payloadBytes < 2) {
                throw new IllegalArgumentException("The row count must be nonnegative and payloads need at least two bytes.");
            }
            payloads = new Payloads(rowCount, payloadBytes, workload);
        }

        Payloads payloads() {
            return payloads;
        }
    }

    /**
     * Adds generated execution and controlled JDBC dispatch to the cross-row inputs.
     */
    @SuppressWarnings("checkstyle:VisibilityModifier")
    @State(Scope.Thread)
    public static class GeneratedState extends CrossRowState {
        /**
         * Selects the configured declaration instead of literal SQL.
         */
        @Param({"false", "true"})
        public boolean configured;

        /**
         * Zero selects the unsized terminal and 128 selects the annotated declaration.
         */
        @Param({"0", "128"})
        public int batchSize;

        private CapturePhase phase;
        private long captureStarted;
        private long allocationStarted;
        private BinaryRepository repository;
        private Runnable beforeAcquisition;
        private boolean verifyBytes;
        private int nextRow;
        private int queued;
        private int submitted;
        private int submissions;
        private int bindingMask;
        private int acquisitions;
        private int statementCloses;
        private int connectionCloses;
        private int clears;
        private long checksum;

        /**
         * Builds JDBC doubles and validates both generated declarations before warmup.
         *
         * @throws NullPointerException The workload is null.
         */
        @Override
        @Setup
        public void setup() {
            super.setup();
            if (batchSize != 0 && batchSize != 128) {
                throw new IllegalArgumentException("The submission size must be zero or 128.");
            }
            long[] counts = new long[Math.min(rowCount, batchSize == 0 ? rowCount : batchSize)];
            long[] remainder = new long[batchSize == 0 ? 0 : rowCount % batchSize];
            Arrays.fill(counts, 1);
            Arrays.fill(remainder, 1);
            PreparedStatement statement = (PreparedStatement) Proxy.newProxyInstance(
                    PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, (_, method, args) ->
                            switch (method.getName()) {
                                case "setInt" -> {
                                    if ((Integer) args[0] != 1 || (Integer) args[1] != nextRow || bindingMask != 0) {
                                        throw new IllegalStateException("The generated identifier binding is out of order.");
                                    }
                                    bindingMask = 1;
                                    checksum += (Integer) args[1];
                                    yield null;
                                }
                                case "setBytes" -> {
                                    byte[] bytes = (byte[]) args[1];
                                    int position = (Integer) args[0];
                                    int expectedMask = position == 2 ? 1 : 3;
                                    if (position < 2 || position > (workload.equals("columns") ? 3 : 2)
                                            || bytes.length != payloadBytes || bindingMask != expectedMask) {
                                        throw new IllegalStateException("The generated binary binding is out of order.");
                                    }
                                    if (verifyBytes) {
                                        for (int index = 0; index < bytes.length; index++) {
                                            byte expected = workload.equals("columns") && position == 3
                                                    ? (byte) 9 : payloads().expected(nextRow, index);
                                            if (bytes[index] != expected) {
                                                throw new IllegalStateException("A captured payload lost its row contents.");
                                            }
                                        }
                                    }
                                    checksum += bytes.length + bytes[0] + bytes[bytes.length - 1];
                                    bindingMask = (bindingMask << 1) | 1;
                                    yield null;
                                }
                                case "setString" -> {
                                    if (!workload.equals("scalar") || (Integer) args[0] != 2
                                            || !"unchanged".equals(args[1]) || bindingMask != 1) {
                                        throw new IllegalStateException("The generated scalar binding is out of order.");
                                    }
                                    checksum += ((String) args[1]).length();
                                    bindingMask = 3;
                                    yield null;
                                }
                                case "addBatch" -> {
                                    if (bindingMask != (workload.equals("columns") ? 7 : 3)) {
                                        throw new IllegalStateException("Every row must bind both positions before submission.");
                                    }
                                    bindingMask = 0;
                                    nextRow++;
                                    queued++;
                                    yield null;
                                }
                                case "executeLargeBatch" -> {
                                    long[] result = queued == counts.length ? counts : remainder;
                                    if (queued == 0 || queued != result.length) {
                                        throw new IllegalStateException("The JDBC submission has an unexpected row count.");
                                    }
                                    result[0] = submitted == 0 ? 0 : 1;
                                    submitted += queued;
                                    queued = 0;
                                    submissions++;
                                    yield result;
                                }
                                case "clearBatch" -> {
                                    clears++;
                                    yield null;
                                }
                                case "close" -> {
                                    statementCloses++;
                                    yield null;
                                }
                                default -> throw new UnsupportedOperationException(
                                        "The benchmark does not use this JDBC operation.");
                            });
            Connection connection = (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (_, method, _) ->
                            switch (method.getName()) {
                                case "getAutoCommit" -> true;
                                case "prepareStatement" -> statement;
                                case "close" -> {
                                    connectionCloses++;
                                    yield null;
                                }
                                default -> throw new UnsupportedOperationException(
                                        "The benchmark does not use this connection operation.");
                            });
            DataSource source = (DataSource) Proxy.newProxyInstance(
                    DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (_, method, _) -> {
                        if (!method.getName().equals("getConnection")) {
                            throw new UnsupportedOperationException("The benchmark does not use this datasource operation.");
                        }
                        if (phase != null) {
                            long allocated = phase.allocation();
                            phase.captureNanos += System.nanoTime() - captureStarted;
                            phase.captures++;
                            if (allocationStarted >= 0 && allocated >= allocationStarted) {
                                phase.captureBytes += allocated - allocationStarted;
                                phase.allocationReadings++;
                            }
                        }
                        if (beforeAcquisition != null) {
                            beforeAcquisition.run();
                        }
                        acquisitions++;
                        return connection;
                    });
            JdbcClientConfig config = JdbcClientConfig.builder().dataSourceName("capture-benchmark").buildPrototype();
            JdbcClient client = new JdbcClientImpl(config, source, JdbcConnectionLease.ownedProvider(),
                                                 JdbcClientConfigSupport.cachePolicy(config));
            repository = new JdbcBatchCaptureJmhBenchmark_BinaryRepository__Jdbc(client, Config.empty());
            verifyBytes = true;
            execute(true);
            execute(false);
            verifyBytes = false;
        }

        private JdbcClient.BatchResult execute(boolean constantDeclaration) {
            nextRow = 0;
            queued = 0;
            submitted = 0;
            submissions = 0;
            bindingMask = 0;
            acquisitions = 0;
            statementCloses = 0;
            connectionCloses = 0;
            clears = 0;
            checksum = 0;
            Payloads payloads = payloads();
            JdbcClient.BatchResult result;
            if (phase != null) {
                allocationStarted = phase.allocation();
                captureStarted = System.nanoTime();
            }
            if (workload.equals("scalar")) {
                if (configured) {
                    result = batchSize == 0 ? repository.configuredScalar(payloads.ids, "unchanged")
                            : repository.configuredScalarSized(payloads.ids, "unchanged");
                } else {
                    result = batchSize == 0 ? repository.literalScalar(payloads.ids, "unchanged")
                            : repository.literalScalarSized(payloads.ids, "unchanged");
                }
            } else if (workload.equals("columns")) {
                if (configured) {
                    result = batchSize == 0
                            ? repository.configuredColumns(payloads.ids, payloads.distinct[0], payloads.distinct[1])
                            : repository.configuredColumnsSized(payloads.ids, payloads.distinct[0], payloads.distinct[1]);
                } else {
                    result = batchSize == 0
                            ? repository.literalColumns(payloads.ids, payloads.distinct[0], payloads.distinct[1])
                            : repository.literalColumnsSized(payloads.ids, payloads.distinct[0], payloads.distinct[1]);
                }
            } else if (constantDeclaration && payloads.single != null) {
                if (configured) {
                    result = batchSize == 0 ? repository.configuredConstant(payloads.constantIds(), payloads.single)
                            : repository.configuredConstantSized(payloads.constantIds(), payloads.single);
                } else {
                    result = batchSize == 0 ? repository.literalConstant(payloads.constantIds(), payloads.single)
                            : repository.literalConstantSized(payloads.constantIds(), payloads.single);
                }
            } else if (configured) {
                result = batchSize == 0 ? repository.configuredSource(payloads.ids, payloads.source())
                        : repository.configuredSourceSized(payloads.ids, payloads.source());
            } else {
                result = batchSize == 0 ? repository.literalSource(payloads.ids, payloads.source())
                        : repository.literalSourceSized(payloads.ids, payloads.source());
            }
            int expectedSubmissions = rowCount == 0 ? 0 : batchSize == 0 ? 1 : (rowCount - 1) / batchSize + 1;
            if (submitted != rowCount || submissions != expectedSubmissions
                    || acquisitions != (rowCount == 0 ? 0 : 1) || statementCloses != acquisitions
                    || connectionCloses != acquisitions || clears != Math.max(0, expectedSubmissions - 1)
                    || result.totalUpdateCount().orElseThrow() != Math.max(0, rowCount - 1)) {
                throw new IllegalStateException("The generated batch must retain its exact counts and submission boundaries.");
            }
            return result;
        }
    }

    /**
     * Records the pre-acquisition portion of a complete generated invocation.
     * The timed method includes two clock reads and optional allocation counter reads.
     */
    @SuppressWarnings("checkstyle:VisibilityModifier")
    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class CapturePhase {
        /**
         * Accumulates elapsed nanoseconds before JDBC acquisition.
         */
        public long captureNanos;
        /**
         * Counts invocations that reached their first acquisition.
         */
        public long captures;
        /**
         * Accumulates thread allocation before acquisition when available.
         */
        public long captureBytes;
        /**
         * Counts successful pairs of allocation readings.
         */
        public long allocationReadings;

        private ThreadMXBean allocationBean;

        /**
         * Locates optional thread allocation counters outside measurement.
         */
        @Setup
        public void setup() {
            if (ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean
                    && bean.isThreadAllocatedMemorySupported() && bean.isThreadAllocatedMemoryEnabled()) {
                allocationBean = bean;
            }
        }

        private long allocation() {
            return allocationBean == null ? -1 : allocationBean.getThreadAllocatedBytes(Thread.currentThread().threadId());
        }
    }

    private static final class Payloads {
        private final List<Integer> ids;
        private final byte[] single;
        private final byte[][] distinct;
        private final String workload;
        private final int bytes;

        private Payloads(int rows, int bytes, String workload) {
            ids = IntStream.range(0, rows).boxed().toList();
            this.workload = workload;
            this.bytes = bytes;
            int arrays = switch (workload) {
                case "distinct" -> rows;
                case "alternating", "columns" -> 2;
                case "unchanged", "mutating", "first", "last", "restoring", "scalar" -> 0;
                default -> throw new IllegalArgumentException("The binary workload is not recognized.");
            };
            distinct = arrays == 0 ? null : new byte[arrays][bytes];
            single = distinct == null && !workload.equals("scalar") ? new byte[bytes] : null;
            if (single != null) {
                Arrays.fill(single, (byte) 7);
            } else if (distinct != null) {
                // Distinct column contents expose swaps that an aggregate checksum cannot detect.
                for (int array = 0; array < distinct.length; array++) {
                    Arrays.fill(distinct[array], (byte) (workload.equals("columns") && array == 1 ? 9 : 7));
                }
            }
        }

        private byte expected(int row, int index) {
            if (index == 0) {
                return switch (workload) {
                    case "mutating", "first" -> (byte) row;
                    case "restoring" -> (byte) (row % 3 == 1 ? 9 : 1);
                    default -> 7;
                };
            }
            if (index == bytes - 1) {
                return switch (workload) {
                    case "mutating" -> (byte) (row >>> 8);
                    case "last" -> (byte) row;
                    default -> 7;
                };
            }
            return 7;
        }

        private byte[] value(int row) {
            if (distinct != null) {
                return distinct[workload.equals("distinct") ? row : row % 2];
            }
            if (!workload.equals("unchanged")) {
                single[0] = expected(row, 0);
                single[single.length - 1] = expected(row, single.length - 1);
            }
            return single;
        }

        private Iterable<Integer> constantIds() {
            if (workload.equals("unchanged")) {
                return ids;
            }
            return () -> new Iterator<>() {
                private int row;

                @Override
                public boolean hasNext() {
                    return row < ids.size();
                }

                @Override
                public Integer next() {
                    if (!hasNext()) {
                        throw new NoSuchElementException();
                    }
                    value(row);
                    return ids.get(row++);
                }
            };
        }

        private Iterable<byte[]> source() {
            return () -> new Iterator<>() {
                private int row;

                @Override
                public boolean hasNext() {
                    return row < ids.size();
                }

                @Override
                public byte[] next() {
                    if (!hasNext()) {
                        throw new NoSuchElementException();
                    }
                    return value(row++);
                }
            };
        }
    }
    /**
     * Preserves per-row capture without cross-row reuse as a benchmark control.
     * This copy keeps the control independent of production snapshot storage.
     */
    private static final class LegacyBindings implements JdbcClient.BatchBindings {
        private final Thread owner = Thread.currentThread();
        private final JdbcOperation.Bind[] binds;
        private final JdbcConfiguredStatement configured;
        private BinarySnapshots binarySnapshots;
        private boolean open = true;

        private LegacyBindings(int parameterCount, JdbcConfiguredStatement configured) {
            binds = new JdbcOperation.Bind[parameterCount];
            this.configured = configured;
        }

        @Override
        public JdbcClient.BatchBindings bind(int index, Object value) {
            Objects.requireNonNull(value, "The bind value must not be null.");
            validate(index);
            if (!JdbcScalarAccess.supported(value.getClass())) {
                throw new IllegalArgumentException("The batch value must be a supported scalar.");
            }
            binds[index - 1] = snapshot(value, 1);
            return this;
        }

        @Override
        public JdbcClient.BatchBindings bindNull(int index, JDBCType type) {
            Objects.requireNonNull(type, "The JDBC type must not be null.");
            validate(index);
            validateType(type);
            binds[index - 1] = new JdbcOperation.Bind(null, type);
            return this;
        }

        @Override
        public JdbcClient.BatchBindings bind(String name, Object value) {
            Objects.requireNonNull(name, "The bind name must not be null.");
            Objects.requireNonNull(value, "The bind value must not be null.");
            List<Integer> positions = positions(name);
            if (!JdbcScalarAccess.supported(value.getClass())) {
                throw new IllegalArgumentException("The batch value must be a supported scalar.");
            }
            JdbcOperation.Bind bind = snapshot(value, positions.size());
            for (int index : positions) {
                binds[index - 1] = bind;
            }
            return this;
        }

        @Override
        public JdbcClient.BatchBindings bindNull(String name, JDBCType type) {
            Objects.requireNonNull(name, "The bind name must not be null.");
            Objects.requireNonNull(type, "The JDBC type must not be null.");
            List<Integer> positions = positions(name);
            validateType(type);
            JdbcOperation.Bind bind = new JdbcOperation.Bind(null, type);
            for (int index : positions) {
                binds[index - 1] = bind;
            }
            return this;
        }

        void close() {
            open = false;
            binarySnapshots = null;
        }

        JdbcOperation.Bind[] complete() {
            for (JdbcOperation.Bind bind : binds) {
                if (bind == null) {
                    throw new IllegalStateException("The batch binder left a SQL parameter position unbound.");
                }
            }
            return binds;
        }

        private static void validateType(JDBCType type) {
            switch (type) {
                case NULL, REF_CURSOR, ARRAY, DISTINCT, JAVA_OBJECT, REF, STRUCT ->
                        throw new IllegalArgumentException("This JDBC type is not supported for batch SQL NULL bindings.");
                default -> {
                }
            }
        }

        private void validateOpen() {
            if (!open || Thread.currentThread() != owner) {
                throw new IllegalStateException("Use batch bindings only during the callback and on its thread.");
            }
        }

        private JdbcOperation.Bind snapshot(Object value, int positions) {
            if (!(value instanceof byte[] bytes)) {
                return new JdbcOperation.Bind(value, null);
            }
            if (binarySnapshots == null) {
                JdbcOperation.Bind captured = new JdbcOperation.Bind(bytes, null);
                int unassigned = 0;
                // Keep the snapshot for reuse only if another assignment can follow this one.
                for (JdbcOperation.Bind bind : binds) {
                    if (bind == null && ++unassigned > positions) {
                        binarySnapshots = new BinarySnapshots(bytes, captured);
                        break;
                    }
                }
                return captured;
            }
            boolean first = bytes == binarySnapshots.firstValue;
            if (!first && binarySnapshots.otherSnapshots == null) {
                binarySnapshots.otherSnapshots = new IdentityHashMap<>(1);
            }
            JdbcOperation.Bind previous = first ? binarySnapshots.firstSnapshot : binarySnapshots.otherSnapshots.get(bytes);
            // Compare the bytes because the callback can mutate an array between assignments.
            if (previous != null && Arrays.equals((byte[]) previous.value(), bytes)) {
                return previous;
            }
            JdbcOperation.Bind captured = new JdbcOperation.Bind(bytes, null);
            if (first) {
                binarySnapshots.firstSnapshot = captured;
            } else {
                binarySnapshots.otherSnapshots.put(bytes, captured);
            }
            return captured;
        }

        private List<Integer> positions(String name) {
            validateOpen();
            if (configured == null) {
                throw new IllegalStateException("Named batch bindings require a prepared statement definition with input names.");
            }
            List<Integer> positions = configured.positions(name);
            for (int index : positions) {
                validate(index);
            }
            return positions;
        }

        private void validate(int index) {
            validateOpen();
            if (index < 1 || index > binds.length) {
                throw new IllegalArgumentException("The batch binding position is outside the statement parameter range.");
            }
            if (binds[index - 1] != null) {
                throw new IllegalArgumentException("The batch binding position has already been assigned.");
            }
        }

        /**
         * Keeps the first array and its snapshot in fields. A map tracks snapshots for additional arrays.
         */
        private static final class BinarySnapshots {
            private final byte[] firstValue;
            private JdbcOperation.Bind firstSnapshot;
            private Map<byte[], JdbcOperation.Bind> otherSnapshots;

            private BinarySnapshots(byte[] firstValue, JdbcOperation.Bind firstSnapshot) {
                this.firstValue = firstValue;
                this.firstSnapshot = firstSnapshot;
            }
        }

    }
}
