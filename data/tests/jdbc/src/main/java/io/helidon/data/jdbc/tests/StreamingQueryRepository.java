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

import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import io.helidon.data.Data;
import io.helidon.data.jdbc.Jdbc;

/**
 * Exercises generated callback validation and identifier collisions.
 */
@Data.Repository
@Data.Provider("jdbc")
interface StreamingQueryRepository {
    // The parameter name deliberately matches the generated SQL field.
    // The type variable deliberately matches the null check utility.
    @SuppressWarnings("checkstyle:ParameterName")
    @Jdbc.Statement("SELECT :statement WHERE :statement = :statement")
    <Objects> void values(@Data.Param("statement") String SQL_VALUES, Consumer<Stream<String>> jdbcClient);

    // The parameter name deliberately matches the generated SQL field.
    @SuppressWarnings("checkstyle:ParameterName")
    @Jdbc.Statement("SELECT :statement WHERE :statement = :statement")
    <R> R calculate(@Data.Param("statement") String SQL_CALCULATE, Function<Stream<String>, R> jdbcClient);

    // The type variable deliberately matches the null check utility.
    @Jdbc.Statement("SELECT :statement WHERE :statement = :statement")
    <Objects> Objects calculateNamed(String statement, Function<Stream<String>, Objects> result);
}
