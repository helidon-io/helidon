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

import io.helidon.config.Config;
import io.helidon.data.jdbc.GeneratedJdbcData;
import io.helidon.data.jdbc.JdbcClient;
import io.helidon.tests.integration.data.jdbc.declarative.repository.CallableRoutineRepository;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.comparesEqualTo;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public abstract class AbstractJdbcCallableBindingContract {
    protected abstract JdbcClient client();

    protected abstract CallableRoutineRepository callableRepository();

    protected abstract Config restartConfiguredCalls(String variant);

    protected abstract String vendor();

    protected abstract boolean generated();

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

}
