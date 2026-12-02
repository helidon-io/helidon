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
package io.helidon.tests.integration.data.jdbc.parameters;

import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import io.helidon.data.Data;
import io.helidon.data.jdbc.Jdbc;

/**
 * Declares aliased streaming methods compiled without Java parameter names.
 *
 * @param <T> The concrete repository supplies the mapped row type.
 */
public interface StreamingInputs<T> {
    /**
     * Streams ordered values with repeated nullable input bindings.
     *
     * @param SQL_VALUES The alias supplies the SQL binding name.
     * @param action The consumer processes detached values.
     */
    // The parameter name deliberately matches the generated SQL field.
    @SuppressWarnings("checkstyle:ParameterName")
    @Jdbc.Statement("SELECT DATA_VALUE FROM ST_VALUE WHERE :value IS NULL OR DATA_VALUE = :value ORDER BY ID")
    void values(@Data.Param("value") T SQL_VALUES, Consumer<Stream<T>> action);

    /**
     * Calculates a detached result from ordered values with repeated nullable input bindings.
     *
     * @param SQL_CALCULATE The alias supplies the SQL binding name.
     * @param rows The calculation consumes detached values within its scope.
     * @param <R> The calculation determines the result type.
     * @return The nonnull calculated result is returned after successful cleanup.
     */
    // The parameter name deliberately matches the generated SQL field.
    @SuppressWarnings("checkstyle:ParameterName")
    @Jdbc.Statement("SELECT DATA_VALUE FROM ST_VALUE WHERE :value IS NULL OR DATA_VALUE = :value ORDER BY ID")
    <R> R calculate(@Data.Param("value") T SQL_CALCULATE, Function<Stream<T>, R> rows);
}
