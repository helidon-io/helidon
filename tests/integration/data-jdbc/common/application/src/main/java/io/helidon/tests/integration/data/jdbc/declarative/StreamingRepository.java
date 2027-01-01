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
package io.helidon.tests.integration.data.jdbc.declarative;

import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import io.helidon.data.Data;
import io.helidon.data.jdbc.Jdbc;
import io.helidon.tests.integration.data.jdbc.parameters.StreamingAlternateInputs;
import io.helidon.tests.integration.data.jdbc.parameters.StreamingInputs;
import io.helidon.transaction.Tx;

/**
 * Streams ordinary query results through generated binding and record mapping.
 */
@Data.Repository
@Data.Provider("jdbc")
public interface StreamingRepository extends StreamingInputs<String>, StreamingAlternateInputs<String> {
    /**
     * Streams mapped records with positional binding and a control before the input.
     *
     * @param action The consumer processes detached records.
     * @param minimum The input selects the first identifier.
     */
    @Jdbc.Statement("SELECT ID AS id, DATA_VALUE AS value FROM ST_VALUE WHERE ID >= ? ORDER BY ID")
    void records(Consumer<Stream<Value>> action, int minimum);

    /**
     * Streams records with an injected mapper inside an intercepted transaction.
     *
     * @param action The consumer processes detached records.
     */
    @Tx.Required
    @Jdbc.RowMapper(StreamingValueMapper.class)
    @Jdbc.Statement("SELECT ID AS id, DATA_VALUE AS value FROM ST_VALUE ORDER BY ID")
    void mapped(Consumer<Stream<Value>> action);

    /**
     * Streams records with reordered and repeated aliases inside a local transaction.
     *
     * @param SQL_FILTERED The consumer processes detached records.
     * @param jdbcClient The nullable input selects a value through its alias.
     * @param rows The input selects the first identifier through its alias.
     */
    // The parameter name deliberately matches the generated SQL field.
    @SuppressWarnings("checkstyle:ParameterName")
    @Tx.Required
    @Jdbc.Statement("SELECT ID AS id, DATA_VALUE AS value FROM ST_VALUE "
            + "WHERE ID >= :minimum AND (:value IS NULL OR DATA_VALUE = :value) ORDER BY ID")
    void filtered(Consumer<Stream<Value>> SQL_FILTERED, @Data.Param("value") String jdbcClient, @Data.Param("minimum") int rows);

    /**
     * Calculates a result from records with positional input binding.
     *
     * @param calculation The function consumes detached records within its scope.
     * @param minimum The input selects the first identifier.
     * @param <R> The calculation determines the result type.
     * @return The nonnull calculated result is returned after successful cleanup.
     */
    @Jdbc.Statement("SELECT ID AS id, DATA_VALUE AS value FROM ST_VALUE WHERE ID >= ? ORDER BY ID")
    <R> R calculateRecords(Function<Stream<Value>, R> calculation, int minimum);

    /**
     * Calculates a result with an injected mapper and an intercepted transaction.
     *
     * @param calculation The function consumes detached records within its scope.
     * @param <R> The calculation determines the result type.
     * @return The nonnull calculated result is returned after successful cleanup.
     */
    @Tx.Required
    @Jdbc.RowMapper(StreamingValueMapper.class)
    @Jdbc.Statement("SELECT ID AS id, DATA_VALUE AS value FROM ST_VALUE ORDER BY ID")
    <R> R calculateMapped(Function<Stream<Value>, R> calculation);

    // The test starts the transaction explicitly so the repository has no interceptor to mark rollback.
    @Jdbc.RowMapper(StreamingValueMapper.class)
    @Jdbc.Statement("SELECT ID AS id, DATA_VALUE AS value FROM ST_VALUE ORDER BY ID")
    <R> R calculateWithMapper(Function<Stream<Value>, R> calculation);

    // These names exercise collisions with the utility class and successive generated replacements.
    @SuppressWarnings("checkstyle:ParameterName")
    @Jdbc.Statement("SELECT DATA_VALUE FROM ST_VALUE WHERE DATA_VALUE = :data__Objects "
            + "AND :data__data__Objects = 'selected' ORDER BY ID")
    void objectsConsumer(Consumer<Stream<String>> Objects, String data__Objects, String data__data__Objects);

    // The callback name deliberately matches the null check utility class.
    @SuppressWarnings("checkstyle:ParameterName")
    @Jdbc.Statement("SELECT DATA_VALUE FROM ST_VALUE WHERE :value IS NULL OR DATA_VALUE = :value ORDER BY ID")
    <R> R objectsFunction(String value, Function<Stream<String>, R> Objects);

    // These names exercise collisions with the utility class and the first generated replacement.
    @SuppressWarnings("checkstyle:ParameterName")
    @Jdbc.Statement("SELECT DATA_VALUE FROM ST_VALUE WHERE :value IS NULL OR DATA_VALUE = :value ORDER BY ID")
    void objectsInputConsumer(@Data.Param("value") String Objects, Consumer<Stream<String>> data__Objects);

    // These names exercise collisions with the utility class and the first generated replacement.
    @SuppressWarnings("checkstyle:ParameterName")
    @Jdbc.Statement("SELECT DATA_VALUE FROM ST_VALUE WHERE :value IS NULL OR DATA_VALUE = :value ORDER BY ID")
    <R> R objectsInputFunction(@Data.Param("value") String Objects, Function<Stream<String>, R> data__Objects);

    /**
     * Represents one detached query row.
     *
     * @param id The identifier establishes ordering.
     * @param value The value is detached from JDBC.
     */
    record Value(int id, String value) {
    }
}
