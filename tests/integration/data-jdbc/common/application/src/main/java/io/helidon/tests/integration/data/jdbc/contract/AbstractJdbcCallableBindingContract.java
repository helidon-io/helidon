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
package io.helidon.tests.integration.data.jdbc.contract;

import java.math.BigDecimal;
import java.sql.JDBCType;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import io.helidon.config.Config;
import io.helidon.data.DataException;
import io.helidon.data.NonUniqueResultException;
import io.helidon.data.jdbc.GeneratedJdbcData;
import io.helidon.data.jdbc.JdbcClient;
import io.helidon.tests.integration.data.jdbc.declarative.repository.CallableRoutineRepository;
import io.helidon.transaction.Tx;
import io.helidon.transaction.TxException;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.comparesEqualTo;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public abstract class AbstractJdbcCallableBindingContract {
    protected abstract JdbcClient client();

    protected abstract CallableRoutineRepository callableRepository();

    protected abstract Config restartConfiguredCalls(String variant);

    protected abstract String vendor();

    protected abstract boolean generated();

    /**
     * Byte output mapping checks the range and retains caught overflow failures through transaction completion.
     */
    @Test
    protected void checksByteOutputRange() {
        switch (vendor()) {
        case "oracle" -> client().create("CREATE OR REPLACE FUNCTION sp_byte_value(p_value IN NUMBER) RETURN NUMBER "
                + "AS BEGIN RETURN p_value; END;").execute();
        case "pgsql" -> client().create("CREATE OR REPLACE FUNCTION sp_byte_value(p_value SMALLINT) RETURNS SMALLINT "
                + "LANGUAGE SQL AS 'SELECT p_value'").execute();
        case "mysql" -> {
            client().create("DROP FUNCTION IF EXISTS sp_byte_value").execute();
            client().create("CREATE FUNCTION sp_byte_value(p_value SMALLINT) RETURNS SMALLINT "
                    + "DETERMINISTIC RETURN p_value").execute();
        }
        default -> throw new IllegalArgumentException("The test vendor is unknown.");
        }
        for (Short input : new Short[] {null, -129, -128, 0, 127, 128, 256}) {
            for (int shape = 0; shape < 4; shape++) {
                String description = vendor() + ", generated=" + generated() + ", input=" + input + ", shape=" + shape;
                Supplier<?> read;
                if (generated()) {
                    CallableRoutineRepository repository = callableRepository();
                    read = switch (shape) {
                    case 0 -> () -> repository.byteValue(input);
                    case 1 -> () -> repository.boxedByteValue(input);
                    case 2 -> () -> repository.optionalByteValue(input);
                    default -> () -> repository.byteSnapshot(input).optional("return", Byte.class);
                    };
                } else {
                    JdbcClient.Statement stage = client().create("{? = call sp_byte_value(?)}");
                    if (input == null) {
                        GeneratedJdbcData.bindNull(stage, 2, JDBCType.SMALLINT);
                    } else {
                        stage.bind(2, input);
                    }
                    JdbcClient.Call call = stage.call().out("return", 1, JDBCType.TINYINT);
                    read = switch (shape) {
                    case 0 -> () -> call.map(result -> result.get("return", byte.class));
                    case 1 -> () -> call.map(result -> result.get("return", Byte.class));
                    case 2 -> () -> call.map(result -> result.optional("return", Byte.class));
                    default -> () -> call.outputs().optional("return", Byte.class);
                    };
                }
                if (input == null && shape < 2) {
                    assertThrows(IllegalArgumentException.class, read::get, description);
                } else if (input != null && (input < Byte.MIN_VALUE || input > Byte.MAX_VALUE)) {
                    assertThrows(DataException.class, read::get, description);
                } else {
                    Object expected = shape < 2 ? input.byteValue()
                            : input == null ? Optional.empty() : Optional.of(input.byteValue());
                    assertThat(description, read.get(), is(expected));
                }
                assertThat(description + " after completion", client().create("SELECT 1").map(Integer.class).one(), is(1));
            }
        }
        String description = vendor() + ", generated=" + generated() + ", caught byte overflow";
        String marker = "byte-overflow-" + generated();
        AtomicReference<DataException> retained = new AtomicReference<>();
        assertThrows(TxException.class, () -> Tx.transaction(Tx.Type.REQUIRED, () -> {
            client().create("INSERT INTO TX_MATRIX (DATA_VALUE) VALUES (?)").bind(1, marker).execute();
            if (generated()) {
                retained.set(assertThrows(DataException.class, () -> callableRepository().byteValue((short) 256), description));
            } else {
                DataException failure = assertThrows(DataException.class,
                        () -> client().create("{? = call sp_byte_value(?)}").bind(2, (short) 256).call()
                                .out("return", 1, JDBCType.TINYINT).consume(result -> {
                                    result.skipRemainingResults();
                                    retained.set(assertThrows(DataException.class,
                                            () -> result.get("return", Byte.class), description));
                                    assertThrows(IllegalStateException.class, result::next, description);
                                }), description);
                assertThat(description, failure, sameInstance(retained.get()));
            }
            // Terminal cleanup releases the reservation while the transaction remains marked for rollback.
            assertThat(description + " before rollback", client().create("SELECT COUNT(*) FROM TX_MATRIX WHERE DATA_VALUE = ?")
                    .bind(1, marker).map(Integer.class).one(), is(1));
            return null;
        }), description);
        assertThat(description + " observed overflow", retained.get(), notNullValue());
        assertThat(description + " after rollback", client().create("SELECT COUNT(*) FROM TX_MATRIX WHERE DATA_VALUE = ?")
                .bind(1, marker).map(Integer.class).one(), is(0));
        assertThat(description + " after release", client().create("{? = call sp_byte_value(?)}").bind(2, (short) 127).call()
                .out("return", 1, JDBCType.TINYINT).outputs().get("return", Byte.class), is((byte) 127));
    }

    @Test
    protected void bindsRegisteredCharacterType() {
        assumeTrue(vendor().equals("pgsql"), "This regression uses PostgreSQL procedure overloads.");
        for (String type : List.of("CHAR", "VARCHAR")) {
            client().create("CREATE OR REPLACE PROCEDURE sp_typed(INOUT p_value " + type + ", INOUT selected VARCHAR) "
                    + "LANGUAGE plpgsql AS $$ BEGIN selected := selected || '/default/" + type + "'; END $$").execute();
            client().create("CREATE OR REPLACE PROCEDURE sp_typed_reordered(INOUT selected VARCHAR, INOUT p_value " + type + ") "
                    + "LANGUAGE plpgsql AS $$ BEGIN selected := selected || '/reordered/" + type + "'; END $$").execute();
        }
        for (boolean configured : List.of(false, true)) {
            String sql = configured ? restartConfiguredCalls("typed").get("typed").asString().get()
                    : "{call sp_typed(:value, :selected)}";
            String selected = configured ? "before/reordered/CHAR" : "before/default/CHAR";
            for (boolean nullInput : List.of(false, true)) {
                String description = "The CHAR overload handles configured=" + configured + ", null=" + nullInput + ".";
                if (generated()) {
                    var result = callableRepository().typedInout("before", nullInput ? null : "x");
                    assertThat(description, result.selected(), is(selected));
                    assertThat(description, result.value(), is(nullInput ? Optional.empty() : Optional.of("x")));
                } else {
                    JdbcClient.Statement stage = client().prepare(sql, List.of("selected", "value")).get()
                            .bind("selected", "before");
                    if (nullInput) {
                        GeneratedJdbcData.bindNull(stage, "value", JDBCType.VARCHAR);
                    } else {
                        stage.bind("value", "x");
                    }
                    JdbcClient.OutParameters result = stage.call().out("selected", JDBCType.VARCHAR)
                            .out("value", JDBCType.CHAR).outputs();
                    assertThat(description, result.get("selected", String.class), is(selected));
                    assertThat(description, result.optional("value", String.class),
                               is(nullInput ? Optional.empty() : Optional.of("x")));
                }
            }
        }
    }

    @Test
    protected void preservesInoutPrecisionAndBinaryValues() {
        switch (vendor()) {
        case "oracle" -> {
            client().create("CREATE OR REPLACE PROCEDURE sp_precision(value IN OUT NUMBER) AS BEGIN "
                    + "value := value * 1000; END;").execute();
            client().create("CREATE OR REPLACE PROCEDURE sp_binary(value IN OUT RAW) AS BEGIN NULL; END;").execute();
        }
        case "pgsql" -> {
            client().create("CREATE OR REPLACE PROCEDURE sp_precision(INOUT value NUMERIC) LANGUAGE plpgsql AS $$ BEGIN "
                    + "value := value * 1000; END $$").execute();
            client().create("CREATE OR REPLACE PROCEDURE sp_binary(INOUT value BYTEA) LANGUAGE plpgsql AS $$ BEGIN NULL; END $$")
                    .execute();
        }
        case "mysql" -> {
            client().create("DROP PROCEDURE IF EXISTS sp_precision").execute();
            client().create("CREATE PROCEDURE sp_precision(INOUT value DECIMAL(20, 3)) BEGIN SET value = value * 1000; END")
                    .execute();
            client().create("DROP PROCEDURE IF EXISTS sp_binary").execute();
            client().create("CREATE PROCEDURE sp_binary(INOUT value VARBINARY(20)) BEGIN END").execute();
        }
        default -> throw new IllegalArgumentException("The test vendor is unknown.");
        }
        BigDecimal input = new BigDecimal("12.345");
        byte[] binary = {0, 1, -1, 42};
        BigDecimal result;
        byte[] bytes;
        if (generated()) {
            CallableRoutineRepository repository = callableRepository();
            result = repository.precisionInout(input);
            bytes = repository.binaryInout(binary);
        } else {
            result = client().create("{call sp_precision(?)}").bind(1, input).call().out("value", 1, JDBCType.DECIMAL, 0)
                    .outputs().get("value", BigDecimal.class);
            bytes = client().create("{call sp_binary(?)}").bind(1, binary).call().out("value", 1, JDBCType.VARBINARY)
                    .outputs().get("value", byte[].class);
        }
        assertThat(result, comparesEqualTo(new BigDecimal("12345")));
        assertThat(bytes, is(binary));
    }

    @Test
    protected void recognizesCommentedCallableReturns() {
        assumeTrue(vendor().equals("pgsql"), "This regression uses the PostgreSQL callable return fixture.");
        if (generated()) {
            CallableRoutineRepository repository = callableRepository();
            assertThat(repository.commentedReturn(41), is(42));
            assertThat(repository.configuredCommentedReturn(41), is(42));
        } else {
            for (String prefix : List.of("/* routine ? :hidden */ ", "-- routine ?\n")) {
                assertThat(prefix, client().prepare(prefix + "{? = call sp_add(:input)}").get().bind("input", 41)
                        .call().returns(JDBCType.INTEGER).outputs().get("return", Integer.class), is(42));
            }
        }
    }

    /**
     * An optional scalar accepts SQL NULL without retaining a failure or preventing commit.
     */
    @Test
    protected void nullableScalarCursorCommitsAndPreservesFailureBoundaries() {
        JdbcClient client = client();
        String context = "vendor=" + vendor() + ", generated=" + generated();
        if (vendor().equals("mysql")) {
            assertThrows(DataException.class, () -> client.create("{? = call sp_add(?)}").bind(2, 3).call()
                    .returns(JDBCType.REF_CURSOR).consume(result -> {
                        result.skipRemainingResults();
                        result.cursor("return", row -> row.optional(1, Integer.class)).optional();
                    }), context + ", unsupported cursor registration");
            return;
        }
        Tx.transaction(Tx.Type.REQUIRED, () -> {
            client.create("INSERT INTO TX_MATRIX (DATA_VALUE) VALUES (?)").bind(1, "nullable-cursor").execute();
            for (int input : new int[] {0, 1, 3}) {
                String description = context + ", input=" + input;
                Optional<Integer> expected = input == 1 ? Optional.of(42) : Optional.empty();
                if (generated()) {
                    CallableRoutineRepository repository = callableRepository();
                    assertThat(description + ", cursorOptional", repository.cursorOptional(input), is(expected));
                    assertThat(description + ", configuredCursorOptional",
                               repository.configuredCursorOptional(input), is(expected));
                    if (vendor().equals("oracle")) {
                        assertThat(description + ", aggregateNullableCursor", repository.aggregateNullableCursor(input),
                                   is(new CallableRoutineRepository.NullableBundle(expected, input + 1)));
                    }
                } else {
                    Optional<Integer> value = client.create("{? = call sp_cursor(?)}").bind(2, input).call()
                            .returns(JDBCType.REF_CURSOR).map(result -> {
                                result.skipRemainingResults();
                                return result.cursor("return", row -> row.optional(1, Integer.class))
                                        .optional().flatMap(row -> row);
                            });
                    assertThat(description + ", imperative optional cursor", value, is(expected));
                }
            }
            return null;
        });
        assertThat(context + ", after nullable cursor commit",
                   client.create("SELECT COUNT(*) FROM TX_MATRIX WHERE DATA_VALUE = ?").bind(1, "nullable-cursor")
                           .map(Integer.class).one(), is(1));

        for (int input : new int[] {-1, 3, 4}) {
            String description = context + ", input=" + input;
            Class<? extends RuntimeException> failureType = switch (input) {
            case -1 -> IllegalArgumentException.class;
            case 4 -> NonUniqueResultException.class;
            default -> DataException.class;
            };
            assertThrows(TxException.class, () -> Tx.transaction(Tx.Type.REQUIRED, () -> {
                client.create("INSERT INTO TX_MATRIX (DATA_VALUE) VALUES (?)").bind(1, "rejected-cursor").execute();
                if (generated()) {
                    CallableRoutineRepository repository = callableRepository();
                    if (input == 3) {
                        assertThrows(DataException.class, () -> repository.cursorOne(input), description + ", cursorOne");
                        assertThrows(DataException.class, () -> repository.customCursorOptional(input),
                                     description + ", customCursorOptional");
                    } else {
                        assertThrows(failureType, () -> repository.cursorOptional(input), description + ", cursorOptional");
                        assertThrows(failureType, () -> repository.configuredCursorOptional(input),
                                     description + ", configuredCursorOptional");
                    }
                } else {
                    assertThrows(failureType, () -> client.create("{? = call sp_cursor(?)}").bind(2, input).call()
                            .returns(JDBCType.REF_CURSOR).consume(result -> {
                                result.skipRemainingResults();
                                if (input == 3) {
                                    result.cursor("return", row -> row.get(1, Integer.class)).optional();
                                } else {
                                    result.cursor("return", row -> row.optional(1, Integer.class)).optional();
                                }
                            }), description + ", imperative cursor read");
                }
                assertThat(description + ", before rollback",
                           client.create("SELECT COUNT(*) FROM TX_MATRIX WHERE DATA_VALUE = ?").bind(1, "rejected-cursor")
                                   .map(Integer.class).one(), is(1));
                return null;
            }), description + ", transaction completion");
            assertThat(description + ", after rollback",
                       client.create("SELECT COUNT(*) FROM TX_MATRIX WHERE DATA_VALUE = ?").bind(1, "rejected-cursor")
                               .map(Integer.class).one(), is(0));
        }
    }
}
