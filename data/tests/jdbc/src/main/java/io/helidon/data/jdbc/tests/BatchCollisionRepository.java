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
package io.helidon.data.jdbc.tests;

import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.data.Data;
import io.helidon.data.jdbc.Jdbc;
import io.helidon.data.jdbc.JdbcClient;

/**
 * Groups literal and configured batch fixtures while preserving their separate generic contracts.
 */
final class BatchCollisionRepository {
    private BatchCollisionRepository() {
    }

    /**
     * Supplies generic aliases that remain effective when an override renames its Java parameters.
     *
     * @param <T> The repository supplies the concrete scalar type.
     */
    @SuppressWarnings("checkstyle:ConstantName")
    interface AliasContract<T> {
        // Together these fields hide both names for the generated null checks.
        int Objects = 1;
        int java = 2;

        // These parameter names exercise collisions with generated Java names.
        @SuppressWarnings("checkstyle:ParameterName")
        @Jdbc.Statement("INSERT INTO T VALUES (:payload, :IntStream, :JDBCType, :GeneratedJdbcData, :data__Objects, :payload)")
        JdbcClient.BatchResult adapterTypes(@Data.Param("payload") Iterable<T> Objects, int[] IntStream,
                                           String JDBCType, String GeneratedJdbcData, String data__Objects);

        @Jdbc.Statement("UPDATE T SET NAME = :name, LABEL = :name, EMAIL = :email WHERE ID = :id")
        @Jdbc.Execution(Jdbc.ExecutionType.BATCH)
        JdbcClient.BatchResult aliases(@Data.Param("id") long[] original,
                                      @Data.Param("name") Iterator<T> values,
                                      @Data.Param("email") T constant);
    }

    /**
     * Supplies a configured generic scalar source.
     *
     * @param <T> The concrete repository supplies the scalar type.
     */
    @SuppressWarnings("checkstyle:ConstantName")
    interface ConfiguredParent<T> {
        // These fields hide the static calls in the configured constructor and batch adapter.
        int Objects = 1;
        int IntStream = 2;
        int JDBCType = 3;
        int GeneratedJdbcData = 4;
        int List = 5;
        int Config = 6;
        int java = 7;
        int io = 8;

        // These parameter names exercise collisions with generated Java names.
        @SuppressWarnings("checkstyle:ParameterName")
        @Jdbc.Statement("${app.adapter-types:INSERT INTO T VALUES (:payload, :IntStream, :JDBCType, "
                + ":GeneratedJdbcData, :data__Objects, :payload)}")
        JdbcClient.BatchResult adapterTypes(@Data.Param("payload") Iterable<T> Objects, int[] IntStream,
                                           String JDBCType, String GeneratedJdbcData, String data__Objects);

        @Jdbc.Statement("${app.inherited:INSERT INTO T VALUES (:value, :value)}")
        JdbcClient.BatchResult inherited(@Data.Param("value") Iterable<T> original);
    }

    /**
     * Exercises generated bindings with application names that also occur in generated code.
     */
    @Data.Repository
    @Data.Provider("jdbc")
    interface Literal extends AliasContract<String> {
        @Jdbc.Statement("INSERT INTO T VALUES (:first, :second)")
        JdbcClient.BatchResult cursors(Iterator<String> first, Iterable<String> second);

        @Jdbc.Statement("INSERT INTO T VALUES (:first, :second)")
        JdbcClient.BatchResult iterables(Iterable<String> first, Iterable<String> second);

        @Jdbc.Statement("INSERT INTO T VALUES (:first, :second, :third)")
        JdbcClient.BatchResult threeCursors(Iterable<String> first, Iterator<String> second, Iterable<String> third);

        @Jdbc.Statement("INSERT INTO T VALUES (:sourceCursors, :seen, :cursor, :fourth)")
        JdbcClient.BatchResult fourCursors(Iterable<String> sourceCursors, Iterable<String> seen,
                                          Iterable<String> cursor, Iterable<String> fourth);

        @Jdbc.Statement("INSERT INTO T VALUES (:ids, :names, :counts, :labels)")
        JdbcClient.BatchResult mixedCursors(int[] ids, Iterable<String> names, Iterator<Long> counts, String[] labels);

        // These parameter names exercise collisions with generated Java names.
        @SuppressWarnings("checkstyle:ParameterName")
        @Jdbc.Statement("INSERT INTO T VALUES (:Objects, :JDBCType)")
        JdbcClient.BatchResult originalAdapterNames(Iterable<String> Objects, String JDBCType);

        @Jdbc.Statement("INSERT INTO T VALUES (:values, :values)")
        JdbcClient.BatchResult binary(Iterator<byte[]> values);

        @Jdbc.Statement("INSERT INTO T VALUES (:values, :values)")
        @Jdbc.BatchSize(1)
        JdbcClient.BatchResult binarySized(Iterator<byte[]> values);

        @Jdbc.Statement("INSERT INTO T VALUES (:id, :payload, :payload)")
        JdbcClient.BatchResult binaryConstant(Iterator<Integer> id, byte[] payload);

        @Jdbc.Statement("INSERT INTO T VALUES (:id, :payload, :payload)")
        @Jdbc.BatchSize(1)
        JdbcClient.BatchResult binaryConstantSized(Iterator<Integer> id, byte[] payload);

        @Jdbc.Statement("INSERT INTO T VALUES (:batchSize, :size, :offset, :counts)")
        @Jdbc.BatchSize(2)
        JdbcClient.BatchResult sized(Iterable<String> batchSize, String size, long[] offset, int... counts);

        // The parameter deliberately matches the generated SQL field name.
        @SuppressWarnings("checkstyle:ParameterName")
        @Jdbc.Statement("INSERT INTO T VALUES (:SQL_INSERT, :jdbcClient, :SQL_INSERT, :statement, :rows, :statement)")
        JdbcClient.BatchResult insert(List<String> SQL_INSERT, String jdbcClient, Iterator<Item> iterator);

        @Jdbc.Statement("INSERT INTO T VALUES (?, ?)")
        @Jdbc.Execution(Jdbc.ExecutionType.AUTO)
        JdbcClient.BatchResult array(int[] index, byte... element);

        @Jdbc.Statement("INSERT INTO T VALUES (?, ?)")
        JdbcClient.BatchResult inferredArray(int[] index, byte... element);

        @Jdbc.Statement("INSERT INTO T VALUES (?, ?)")
        @Jdbc.Execution(Jdbc.ExecutionType.BATCH)
        JdbcClient.BatchResult explicitArray(int[] index, byte... element);

        // The parameter deliberately matches the generated SQL field name while retaining its inherited alias.
        @SuppressWarnings("checkstyle:ParameterName")
        @Override
        @Jdbc.Statement("UPDATE T SET NAME = :name, LABEL = :name, EMAIL = :email WHERE ID = :id")
        @Jdbc.Execution(Jdbc.ExecutionType.AUTO)
        JdbcClient.BatchResult aliases(long[] rows, Iterator<String> jdbcClient, String SQL_ALIASES);

        @Jdbc.Statement("UPDATE T SET NAME = :name, EMAIL = :email WHERE ID = :id OR ID = :id")
        @Jdbc.Execution(Jdbc.ExecutionType.BATCH)
        JdbcClient.BatchResult aliasedRecords(@Data.Param("email") String jdbcClient, Iterable<ItemChange> bindings);

        record ItemChange(String name, long id) {
        }

        record Item(String statement, Integer rows) {
            static final AtomicInteger ACCESSES = new AtomicInteger();

            @Override
            public String statement() {
                ACCESSES.incrementAndGet();
                if ("fail".equals(statement)) {
                    throw new IllegalStateException("The record accessor failed.");
                }
                return statement;
            }
        }
    }

    /**
     * Compiles configured batch slots separately from deployment SQL and generated Java names.
     */
    @Data.Repository
    @Data.Provider("jdbc")
    interface Configured extends ConfiguredParent<String> {
        @Jdbc.Statement("${app.cursors:INSERT INTO T VALUES (:first, :second)}")
        JdbcClient.BatchResult cursors(Iterator<String> first, Iterable<String> second);

        @Jdbc.Statement("${app.cursors:INSERT INTO T VALUES (:first, :second)}")
        JdbcClient.BatchResult iterables(Iterable<String> first, Iterable<String> second);

        @Jdbc.Statement("${app.three-cursors:INSERT INTO T VALUES (:first, :second, :third)}")
        JdbcClient.BatchResult threeCursors(Iterable<String> first, Iterator<String> second, Iterable<String> third);

        @Jdbc.Statement("${app.four-cursors:INSERT INTO T VALUES (:sourceCursors, :seen, :cursor, :fourth)}")
        JdbcClient.BatchResult fourCursors(Iterable<String> sourceCursors, Iterable<String> seen,
                                          Iterable<String> cursor, Iterable<String> fourth);

        @Jdbc.Statement("${app.mixed-cursors:INSERT INTO T VALUES (:ids, :names, :counts, :labels)}")
        JdbcClient.BatchResult mixedCursors(int[] ids, Iterable<String> names, Iterator<Long> counts, String[] labels);

        // These parameter names exercise collisions with generated Java names.
        @SuppressWarnings("checkstyle:ParameterName")
        @Jdbc.Statement("${app.original-adapter-names:INSERT INTO T VALUES (:Objects, :JDBCType)}")
        JdbcClient.BatchResult originalAdapterNames(Iterable<String> Objects, String JDBCType);

        @Jdbc.Statement("${app.binary-constant:INSERT INTO T VALUES (:id, :payload, :payload)}")
        JdbcClient.BatchResult binaryConstant(Iterator<Integer> id, byte[] payload);

        @Jdbc.Statement("${app.binary-constant:INSERT INTO T VALUES (:id, :payload, :payload)}")
        @Jdbc.BatchSize(1)
        JdbcClient.BatchResult binaryConstantSized(Iterator<Integer> id, byte[] payload);

        @Jdbc.Statement("${app.sized:INSERT INTO T VALUES (:name, :email)}")
        @Jdbc.BatchSize(2)
        JdbcClient.BatchResult sized(Iterable<String> name, String email);

        @Jdbc.Statement("${app.sized-records:UPDATE T SET NAME = :name WHERE ID = :id}")
        @Jdbc.BatchSize(2)
        JdbcClient.BatchResult sizedRecords(Iterator<Change> rows);

        @Jdbc.Statement("${app.batch:INSERT INTO T VALUES (:name, :email)}")
        JdbcClient.BatchResult scalar(Iterable<String> name, String email);

        @Jdbc.Statement("${app.records:UPDATE T SET NAME = :name WHERE ID = :id}")
        JdbcClient.BatchResult records(Iterator<Change> bindings);

        @Jdbc.Statement("${app.duplicates:UPDATE T SET NAME = ? WHERE ID = ? AND NAME = ?}")
        JdbcClient.BatchResult duplicates(Iterable<Replacement> statement, Iterator<Expected> rows);

        // The parameter deliberately matches the generated SQL field name.
        @SuppressWarnings("checkstyle:ParameterName")
        @Jdbc.Statement("${app.arrays:UPDATE T SET NAME = :rows, EMAIL = :SQL_ARRAYS WHERE ID = :iterator}")
        @Jdbc.Execution(Jdbc.ExecutionType.BATCH)
        JdbcClient.BatchResult arrays(String[] rows, String SQL_ARRAYS, long... iterator);

        // The aliased parameter deliberately matches the generated SQL field name.
        @SuppressWarnings("checkstyle:ParameterName")
        @Jdbc.Statement("${app.alias:UPDATE T SET NAME = :name WHERE ID = :id OR ID = :id}")
        JdbcClient.BatchResult aliases(@Data.Param("name") Iterator<String> jdbcClient, @Data.Param("id") long[] SQL_ALIASES);

        @Jdbc.Statement("${app.binary:INSERT INTO T VALUES (:values, :values)}")
        JdbcClient.BatchResult binary(Iterator<byte[]> values);

        @Jdbc.Statement("${app.binary:INSERT INTO T VALUES (:values, :values)}")
        @Jdbc.BatchSize(1)
        JdbcClient.BatchResult binarySized(Iterator<byte[]> values);

        record Change(String name, Long id) {
            static final AtomicInteger ACCESSES = new AtomicInteger();

            @Override
            public String name() {
                ACCESSES.incrementAndGet();
                if ("fail".equals(name)) {
                    throw new IllegalStateException("The configured record accessor failed.");
                }
                return name;
            }
        }

        record Replacement(String name) {
        }

        record Expected(long id, String name) {
        }
    }
}
