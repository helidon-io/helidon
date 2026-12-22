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

import java.sql.JDBCType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class GeneratedJdbcDataTest {

    /**
     * Verifies that the generated support boundary rejects missing inputs
     * before it delegates to a client or statement.
     */
    @Test
    void generatedSupportRejectsMissingInputs() {
        AlternateStatement statement = new AlternateStatement();

        assertThrows(NullPointerException.class,
                     () -> GeneratedJdbcData.createGenerated(null, "select 1", 0));
        assertThrows(NullPointerException.class,
                     () -> GeneratedJdbcData.bindNull(null, 1, JDBCType.VARCHAR));
        assertThrows(NullPointerException.class,
                     () -> GeneratedJdbcData.bindNull(statement, 1, null));
    }

    /**
     * Verifies that generated statement creation preserves compatibility with
     * an alternate client through its supported creation method.
     */
    @Test
    void generatedCreationFallsBackToTheSupportedAlternateProviderContract() {
        AlternateClient client = new AlternateClient();

        JdbcClient.Statement result = GeneratedJdbcData.createGenerated(client, "select ?", 1);

        assertThat(result, sameInstance(client.statement));
        assertThat(client.sql, is("select ?"));
    }

    /**
     * Verifies that typed null binding remains specific to Helidon's provider
     * and does not add a method to the statement contract.
     */
    @Test
    void typedNullDoesNotExpandTheAlternateStatementContract() {
        AlternateStatement statement = new AlternateStatement();

        UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class,
                                                              () -> GeneratedJdbcData.bindNull(statement,
                                                                                        1,
                                                                                        JDBCType.VARCHAR));

        assertThat(failure.getMessage(),
                   is("Typed SQL null binding requires a statement created by Helidon's JDBC provider."));
    }

    @Test
    void namedDefaultsPreserveAlternateImplementationsAndNullPrecedence() {
        AlternateClient client = new AlternateClient();
        AlternateStatement statement = client.statement;
        assertThrows(NullPointerException.class, () -> client.prepare(" ", null));
        assertThrows(NullPointerException.class, () -> client.prepare(" ", Arrays.asList("", null)));
        assertThrows(UnsupportedOperationException.class, () -> client.prepare("select ?", List.of("name")));
        assertThrows(NullPointerException.class, () -> client.prepare(null));
        assertThrows(UnsupportedOperationException.class, () -> client.prepare("select :name"));
        assertThrows(NullPointerException.class, () -> statement.bind(null, "value"));
        assertThrows(NullPointerException.class, () -> statement.bind("name", null));
        assertThrows(UnsupportedOperationException.class, () -> statement.bind("name", "value"));
        assertThrows(NullPointerException.class, () -> GeneratedJdbcData.bindNull(null, "name", JDBCType.INTEGER));
        assertThrows(NullPointerException.class, () -> GeneratedJdbcData.bindNull(statement, (String) null, JDBCType.INTEGER));
        assertThrows(NullPointerException.class, () -> GeneratedJdbcData.bindNull(statement, "name", null));
        assertThrows(UnsupportedOperationException.class, () -> GeneratedJdbcData.bindNull(statement, "name", JDBCType.INTEGER));
    }

    /**
     * Reference validation precedes unsupported providers and invalid content.
     */
    @Test
    void namedPreparationValidatesEveryReferenceBeforeProviderDispatch() {
        JdbcClient alternate = mock(JdbcClient.class);
        assertThrows(NullPointerException.class, () -> GeneratedJdbcData.prepareNamed(null, "select :name", List.of("name")));
        assertThrows(NullPointerException.class, () -> GeneratedJdbcData.prepareNamed(alternate, null, List.of("name")));
        assertThrows(NullPointerException.class, () -> GeneratedJdbcData.prepareNamed(alternate, " ", null));
        assertThrows(NullPointerException.class,
                () -> GeneratedJdbcData.prepareNamed(alternate, " ", Arrays.asList("", null)));
        assertThrows(UnsupportedOperationException.class,
                () -> GeneratedJdbcData.prepareNamed(alternate, " ", List.of("")));
        assertThrows(UnsupportedOperationException.class,
                () -> GeneratedJdbcData.prepareNamed(alternate, "select :name", List.of("name")));
        verifyNoInteractions(alternate);
    }

    /**
     * The alias bridge restricts only its own definitions and performs no JDBC work.
     */
    @Test
    void namedPreparationRejectsUnsupportedStylesAndInputContracts() {
        DataSource source = mock(DataSource.class);
        JdbcClient client = JdbcClient.builder().dataSource(source).build();
        assertThrows(NullPointerException.class,
                () -> GeneratedJdbcData.prepareNamed(client, " ", Arrays.asList("", null)));
        for (String sql : List.of(" ", "select ?", "select 1", "select ':name'", "select :name, ?",
                "select :absent", "select :name, :additional", "select :name /* SQL_CANARY")) {
            String scenario = "Verify named preparation with SQL [" + sql + "].";
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> GeneratedJdbcData.prepareNamed(client, sql, List.of("name")), scenario);
            assertThat(scenario, failure.toString(), not(containsString("SQL_CANARY")));
            assertThat(scenario, failure.getSuppressed().length, is(0));
        }
        for (List<String> names : List.of(List.<String>of(), List.of("name", "name"), List.of(":name"), List.of("name "))) {
            assertThrows(IllegalArgumentException.class, () -> GeneratedJdbcData.prepareNamed(client, "select :name", names),
                         "Verify named preparation with input names " + names + ".");
        }
        assertThrows(IllegalArgumentException.class, () -> GeneratedJdbcData.prepareNamed(client, "select 1", List.of()));
        client.prepare("select ?", List.of("name")).get().bind(1, "value");
        client.create("select ?").bind(1, "value");
        verifyNoInteractions(source);
    }

    /**
     * Prepared alias stages retain defensive input copies and independent assignments.
     */
    @Test
    void namedPreparationRetainsPrivateDefinitionsAndFreshStages() {
        DataSource source = mock(DataSource.class);
        JdbcClient client = JdbcClient.builder().dataSource(source).build();
        List<String> names = new ArrayList<>(List.of("𐐀name", "email"));
        var factory = GeneratedJdbcData.prepareNamed(client,
                "select :𐐀name, :email, :𐐀name, nq'[? :ignored]' /* SQL_CANARY */", names);
        names.clear();
        names.add("other");
        JdbcClient.Statement first = factory.get();
        JdbcClient.Statement second = factory.get();
        assertThat(first, not(sameInstance(second)));
        first.bind("𐐀name", "VALUE_CANARY");
        GeneratedJdbcData.bindNull(first, "email", JDBCType.VARCHAR);
        GeneratedJdbcData.bindNull(second, "𐐀name", JDBCType.VARCHAR);
        second.bind("email", "email");
        assertThrows(IllegalArgumentException.class, () -> first.bind("𐐀name", "duplicate"));
        assertThrows(IllegalArgumentException.class, () -> second.bind("other", "value"));
        assertThat(factory.toString(), not(containsString("CANARY")));
        assertThat(first.toString(), not(containsString("CANARY")));
        verifyNoInteractions(source);
    }

    @Test
    void alternateProviderRetainsDefaultBatchBoundaryWithoutTraversal() {
        AlternateStatement statement = new AlternateStatement();
        Iterable<Integer> source = () -> {
            throw new AssertionError("The source must not be traversed.");
        };
        assertThrows(NullPointerException.class, () -> statement.executeBatch(null, null));
        assertThrows(NullPointerException.class, () -> statement.executeBatch(source, null));
        assertThrows(UnsupportedOperationException.class, () -> statement.executeBatch(source, (_, _) -> { }));
    }

    @Test
    void existingBatchBindingsRetainValidatedUnsupportedNamedDefaults() {
        JdbcClient.BatchBindings bindings = new JdbcClient.BatchBindings() {
            @Override
            public JdbcClient.BatchBindings bind(int index, Object value) {
                throw new AssertionError("Named defaults must not delegate to indexed binding.");
            }

            @Override
            public JdbcClient.BatchBindings bindNull(int index, JDBCType type) {
                throw new AssertionError("Named defaults must not delegate to indexed binding.");
            }
        };
        assertThrows(NullPointerException.class, () -> bindings.bind((String) null, new Object()));
        assertThrows(NullPointerException.class, () -> bindings.bind("", null));
        assertThrows(NullPointerException.class, () -> bindings.bindNull((String) null, JDBCType.STRUCT));
        assertThrows(NullPointerException.class, () -> bindings.bindNull("", null));
        assertThrows(UnsupportedOperationException.class, () -> bindings.bind("", new Object()));
        assertThrows(UnsupportedOperationException.class, () -> bindings.bindNull("", JDBCType.STRUCT));
    }

    @Test
    void batchPreparationValidatesReferencesBeforeAlternateProviderRejection() {
        JdbcClient alternate = mock(JdbcClient.class);
        assertThrows(NullPointerException.class, () -> GeneratedJdbcData.prepareBatch(null, " ", -1, List.of(), true));
        assertThrows(NullPointerException.class, () -> GeneratedJdbcData.prepareBatch(alternate, null, -1, List.of(), true));
        assertThrows(NullPointerException.class, () -> GeneratedJdbcData.prepareBatch(alternate, " ", -1, null, true));
        assertThrows(NullPointerException.class,
                () -> GeneratedJdbcData.prepareBatch(alternate, " ", -1, Arrays.asList("", null), true));
        assertThrows(UnsupportedOperationException.class,
                () -> GeneratedJdbcData.prepareBatch(alternate, " ", -1, List.of(""), true));
        assertThrows(UnsupportedOperationException.class,
                () -> GeneratedJdbcData.prepareBatch(alternate, "select ?", 1, List.of(), false));
        verifyNoInteractions(alternate);
    }

    /**
     * Preparation rejects incompatible deployment layouts without creating a stage or acquiring JDBC resources.
     */
    @Test
    void batchPreparationRejectsInvalidSchemasAndMarkerLayouts() {
        DataSource source = mock(DataSource.class);
        JdbcClient client = JdbcClient.builder().dataSource(source).build();
        assertThrows(NullPointerException.class,
                () -> GeneratedJdbcData.prepareBatch(client, " ", -1, Arrays.asList("", null), true));
        IllegalArgumentException negativeCount = assertThrows(IllegalArgumentException.class,
                () -> GeneratedJdbcData.prepareBatch(client, "select ?", -1, List.of(), false));
        assertThat(negativeCount.getMessage(), is("The batch input count must not be negative."));
        IllegalArgumentException incompleteNames = assertThrows(IllegalArgumentException.class,
                () -> GeneratedJdbcData.prepareBatch(client, "select ?, ?", 2, List.of("one"), false));
        assertThat(incompleteNames.getMessage(), is("The number of input names must match the batch input count."));
        for (List<String> names : List.of(List.of("name", "name"), List.of("name", ""), List.of("name", ":id"))) {
            assertThrows(IllegalArgumentException.class,
                    () -> GeneratedJdbcData.prepareBatch(client, "select ?, ?", 2, names, false),
                    "Verify positional batch preparation with input names " + names + ".");
        }
        for (String sql : List.of(" ", "select :name", "select ?, ?", "select 1", "select :name, ?", "select /* SQL_CANARY")) {
            String scenario = "Verify positional batch preparation with SQL [" + sql + "].";
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> GeneratedJdbcData.prepareBatch(client, sql, 1, List.of(), false), scenario);
            assertThat(scenario, failure.toString(), not(containsString("SQL_CANARY")));
        }
        for (String sql : List.of("select ?", "select :other", "select :name, :extra")) {
            assertThrows(IllegalArgumentException.class,
                    () -> GeneratedJdbcData.prepareBatch(client, sql, 1, List.of("name"), true),
                    "Verify named batch preparation with SQL [" + sql + "].");
        }
        IllegalArgumentException missingNames = assertThrows(IllegalArgumentException.class,
                () -> GeneratedJdbcData.prepareBatch(client, "delete from T", 0, List.of(), true));
        assertThat(missingNames.getMessage(), is("Named batch preparation requires a complete list of input names "
                + "with at least one entry."));
        verifyNoInteractions(source);
    }

    @Test
    void batchPreparationKeepsSlotCountsSeparateFromNamesAndPhysicalRepeats() {
        DataSource source = mock(DataSource.class);
        JdbcClient client = JdbcClient.builder().dataSource(source).build();
        var positional = GeneratedJdbcData.prepareBatch(client, "update T set NAME = ? where ID = ? and NAME = ?",
                3, List.of(), false);
        positional.get().bind(1, "replacement").bind(2, 1).bind(3, "expected");
        assertThrows(IllegalArgumentException.class, () -> positional.get().bind("name", "ambiguous"));
        List<String> names = new ArrayList<>(List.of("𐐀name", "id"));
        var named = GeneratedJdbcData.prepareBatch(client, "update T set NAME = :𐐀name where ID = :id or NAME = :𐐀name",
                2, names, true);
        names.clear();
        named.get().bind("𐐀name", "value").bind("id", 1);
        named.get().bind("𐐀name", "other").bind("id", 2);
        var ordered = GeneratedJdbcData.prepareBatch(client, "update T set NAME = ? where ID = ?",
                2, List.of("name", "id"), false);
        ordered.get().bind("name", "value").bind("id", 1);
        var markerFree = GeneratedJdbcData.prepareBatch(client, "delete from T", 0, List.of(), false);
        assertThat(markerFree.get().executeBatch(List.of(), (_, _) -> { }).entries(), is(List.of()));
        assertThrows(IllegalArgumentException.class, () -> client.prepare("select ?, ?", List.of("name", "name")));
        verifyNoInteractions(source);
    }

    @Test
    void sizedBatchDefaultsValidateBeforeRejectingWithoutDelegation() {
        JdbcClient.Statement statement = new AlternateStatement();
        Iterable<Integer> forbidden = () -> {
            throw new AssertionError("The default must not traverse the source.");
        };
        JdbcClient.BatchBinder<Integer> binder = (_, _) -> {
            throw new AssertionError("The default must not invoke the binder.");
        };
        for (int size : new int[] {0, -1, 1, Integer.MAX_VALUE}) {
            String scenario = "Verify the default batch terminal with submission size " + size + ".";
            assertThrows(NullPointerException.class, () -> statement.executeBatch(null, size, binder),
                         scenario + " The source is null.");
            assertThrows(NullPointerException.class, () -> statement.executeBatch(forbidden, size, null),
                         scenario + " The binder is null.");
            assertThrows(NullPointerException.class, () -> statement.executeBatch(null, size, null),
                         scenario + " The source and binder are null.");
            if (size < 1) {
                assertThrows(IllegalArgumentException.class, () -> statement.executeBatch(forbidden, size, binder),
                             scenario + " The size is invalid.");
            } else {
                assertThrows(UnsupportedOperationException.class, () -> statement.executeBatch(forbidden, size, binder),
                             scenario + " The supplied source must not be traversed.");
                assertThrows(UnsupportedOperationException.class, () -> statement.executeBatch(List.of(), size, binder),
                             scenario + " The source is empty.");
            }
        }
    }

    private static final class AlternateClient implements JdbcClient {
        private static final JdbcClientConfig CONFIG = JdbcClientConfig.builder()
                .dataSourceName("test-data-source")
                .buildPrototype();

        private final AlternateStatement statement = new AlternateStatement();

        private String sql;

        @Override
        public JdbcClientConfig prototype() {
            return CONFIG;
        }

        @Override
        public Statement create(String sql) {
            this.sql = sql;
            return statement;
        }
    }

    private static final class AlternateStatement implements JdbcClient.Statement {

        @Override
        public JdbcClient.Statement bind(int index, Object value) {
            return this;
        }

        @Override
        public long execute() {
            return 0;
        }

        @Override
        public <T> JdbcClient.Rows<T> map(JdbcClient.RowMapper<T> mapper) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> JdbcClient.Rows<T> map(Class<T> scalarType) {
            throw new UnsupportedOperationException();
        }

        @Override
        public JdbcClient.GeneratedKeys generatedKeys() {
            throw new UnsupportedOperationException();
        }
    }
}
