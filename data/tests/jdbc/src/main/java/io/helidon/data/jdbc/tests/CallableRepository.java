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

import java.sql.JDBCType;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import io.helidon.data.Data;
import io.helidon.data.jdbc.Jdbc;
import io.helidon.data.jdbc.JdbcClient;

import static java.sql.JDBCType.CHAR;
import static java.sql.JDBCType.VARCHAR;

@Data.Repository
@Data.Provider("jdbc")
interface CallableRepository extends CallableParent<Integer> {
    @Jdbc.Statement("{? = call routine(:jdbcClient)}")
    @Jdbc.OutParameter(type = JDBCType.INTEGER)
    int scalar(Integer jdbcClient);

    @Jdbc.Statement("{? = call routine(?)}")
    @Jdbc.OutParameter(type = JDBCType.VARCHAR)
    String positional(int value);

    @Jdbc.Statement("{? = call routine()}")
    @Jdbc.OutParameter(type = JDBCType.NCHAR)
    String national();

    @Jdbc.Statement("{? = call routine()}")
    @Jdbc.OutParameter(type = JDBCType.NVARCHAR)
    Optional<String> optionalNational();

    @Jdbc.Statement("{call routine(:value, :label)}")
    @Jdbc.OutParameter(value = "label", type = JDBCType.VARCHAR)
    @Jdbc.OutParameter(value = "value", type = JDBCType.LONGNVARCHAR)
    TypedOutputs nationalAggregate();

    @Jdbc.Statement("{call routine(:SQL_SNAPSHOT, :value)}")
    @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER)
    // This parameter name can shadow the generated SQL field.
    @SuppressWarnings("checkstyle:ParameterName")
    JdbcClient.OutParameters snapshot(Integer SQL_SNAPSHOT);

    @Jdbc.Statement("{call routine(:statement, :value)}")
    @Jdbc.OutParameter(value = "value", type = JDBCType.REF_CURSOR)
    Optional<List<String>> cursor(String statement);

    @Jdbc.Statement("{call routine(:value)}")
    @Jdbc.OutParameter(value = "value", type = JDBCType.REF_CURSOR)
    Optional<Integer> scalarCursor();

    @Jdbc.Statement("{call routine(:value, :rows)}")
    @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER)
    @Jdbc.OutParameter(value = "rows", type = JDBCType.REF_CURSOR)
    NullableOutputs nullableAggregate();

    @Jdbc.Statement("{call routine(:result)}")
    @Jdbc.Execution(Jdbc.ExecutionType.CALL)
    void consume(String result, Consumer<JdbcClient.CallResult> rows);

    @Jdbc.Statement("{call routine(:value)}")
    @Jdbc.Execution(Jdbc.ExecutionType.CALL)
    String mapped(String value, JdbcClient.CallMapper<String> result);

    @Jdbc.Statement("{call routine(:rows)}")
    @Jdbc.Execution(Jdbc.ExecutionType.CALL)
    Optional<String> direct(String rows);

    @Jdbc.Statement("{call routine(:value, :rows, :result)}")
    @Jdbc.OutParameter(value = "value", type = JDBCType.INTEGER)
    @Jdbc.OutParameter(value = "rows", type = JDBCType.REF_CURSOR)
    @Jdbc.OutParameter(value = "result", type = JDBCType.VARCHAR)
    Outputs aggregate(Integer value);

    interface CollisionNames {
        // These names reproduce application members that hide generated static qualifiers.
        @SuppressWarnings("checkstyle:ConstantName")
        CollisionNamespace java = new CollisionNamespace();
        @SuppressWarnings("checkstyle:ConstantName")
        Object io = new Object();
        Object INTEGER = new Object();
        Object UPDATE_COUNT = new Object();
        Object ROWS = new Object();

        default <T> T requireNonNull(T value, String message) {
            throw new AssertionError("The application null check must not run.");
        }
        interface Objects {
        }

        interface JDBCType {
        }

        interface JdbcClient {
        }

        interface GeneratedJdbcData {
        }
    }

    @Data.Repository
    @Data.Provider("jdbc")
    interface Inherited extends CallableRepository, CollisionNames {
    }

    @Data.Repository
    @Data.Provider("jdbc")
    interface InheritedRecord extends RecordMapperReuseRepository, CollisionNames {
    }

    @Data.Repository
    @Data.Provider("jdbc")
    interface ConfiguredBridge extends CollisionNames {
        @Jdbc.Statement("${application.call:{call typed(:value, :label)}}")
        @Jdbc.OutParameter(value = "label", type = VARCHAR)
        @Jdbc.OutParameter(value = "value", type = CHAR)
        TypedOutputs typed(@Data.Param("label") String seed, @Data.Param("value") String input);

        interface Config {
        }

        interface List {
        }
    }

    // The accessible fields mimic package and type qualifiers so an incorrectly resolved expression can compile.
    @SuppressWarnings({"checkstyle:MemberName", "checkstyle:VisibilityModifier"})
    final class CollisionNamespace {
        final CollisionNamespace util = this;
        final CollisionNamespace sql = this;
        final CollisionNamespace Objects = this;
        final CollisionNamespace JDBCType = this;
        // Qualification is necessary because the JDBCType field hides the imported enum in expressions.
        final JDBCType INTEGER = java.sql.JDBCType.VARCHAR;
        final JDBCType VARCHAR = java.sql.JDBCType.INTEGER;
        final JDBCType REF_CURSOR = java.sql.JDBCType.INTEGER;

        <T> T requireNonNull(T value, String message) {
            throw new AssertionError(message);
        }
    }

    record Outputs(int value,
                    List<Projection> rows,
                    Optional<String> result) {
    }

    record NullableOutputs(int value, Optional<Integer> rows) {
    }

    record TypedOutputs(String label, Optional<String> value) {
    }

    record Projection(int id) {
    }
}
