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

import java.sql.JDBCType;
import java.sql.Timestamp;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BiFunction;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.data.DataException;
import io.helidon.data.jdbc.JdbcBatchException;
import io.helidon.data.jdbc.JdbcClient;
import io.helidon.tests.integration.data.jdbc.application.ContactView;
import io.helidon.tests.integration.data.jdbc.declarative.repository.BatchRepository;
import io.helidon.tests.integration.data.jdbc.declarative.repository.BatchRepository.ScalarChange;
import io.helidon.tests.integration.data.jdbc.support.DatabaseFixture;
import io.helidon.transaction.Tx;
import io.helidon.transaction.TxException;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Executes generated source adapters through the same real-driver batch contract.
 */
public abstract class AbstractDeclarativeBatchContract extends AbstractJdbcBatchContract {
    /**
     * Private cursor implementations and inherited Object records retain binding and transaction semantics.
     */
    @Test
    protected final void accessibleAdaptersPreserveCaptureAndTransactions() {
        BatchRepository.Accessible repository = service(BatchRepository.Accessible.class);
        DatabaseFixture fixture = service(DatabaseFixture.class);
        for (boolean configured : List.of(false, true)) {
            String scenario = "Accessible adapters with configured=" + configured + ".";
            String prefix = configured ? "accessible-configured" : "accessible-literal";
            var names = new BatchRepository.CursorSource<>(List.of(prefix + "-one", prefix + "-two"));
            JdbcClient.BatchResult scalars = configured ? repository.configuredScalar(names, null, new long[] {1, 2})
                    : repository.scalar(names, null, new long[] {1, 2});
            assertThat(scenario, scalars.totalUpdateCount().orElseThrow(), is(2L));
            assertThat(scenario, fixture.committedByName(prefix + "-one"),
                       is(Optional.of(new ContactView(1, prefix + "-one", Optional.empty()))));
            var unequal = new BatchRepository.CursorSource<>(List.of(prefix + "-unwritten", prefix + "-extra"));
            assertThrows(IllegalArgumentException.class, () -> {
                if (configured) {
                    repository.configuredScalar(unequal, null, new long[] {1});
                } else {
                    repository.scalar(unequal, null, new long[] {1});
                }
            }, scenario);
            assertThat(scenario, fixture.committedByName(prefix + "-unwritten"), is(Optional.empty()));

            var records = new BatchRepository.CursorSource<>(List.of(
                    new BatchRepository.RecordContract.Object(prefix + "-record", null, 1)));
            JdbcClient.BatchResult result = configured ? repository.configuredRecords(records) : repository.records(records);
            assertThat(scenario, result.totalUpdateCount().orElseThrow(), is(1L));
            assertThrows(TxException.class, () -> transactions().transaction(Tx.Type.REQUIRED, () -> {
                var rolledBack = new BatchRepository.CursorSource<>(List.of(
                        new BatchRepository.RecordContract.Object(prefix + "-rollback", null, 1)));
                if (configured) {
                    repository.configuredRecords(rolledBack);
                } else {
                    repository.records(rolledBack);
                }
                throw new IllegalStateException("The application rolled back the accessible adapter batch.");
            }), scenario);
            assertThat(scenario, fixture.committedByName(prefix + "-rollback"), is(Optional.empty()));
            assertThat(scenario, fixture.committedByName(prefix + "-record"),
                       is(Optional.of(new ContactView(1, prefix + "-record", Optional.empty()))));
        }
    }

    @Test
    protected final void adapterTypeNamesPreserveBindingsAndTransactionOwnership() {
        BatchRepository repository = service(BatchRepository.class);
        DatabaseFixture fixture = service(DatabaseFixture.class);
        for (String mode : List.of("literal", "configured")) {
            BiFunction<Iterable<String>, long[], JdbcClient.BatchResult> execute = (names, ids) -> {
                Objects.requireNonNull(names, "The batch names must not be null.");
                Objects.requireNonNull(ids, "The batch identifiers must not be null.");
                return mode.equals("configured")
                        ? repository.configuredAdapterTypeNames(names, ids, null, "bridge", "prefix")
                        : repository.adapterTypeNames(names, ids, null, "bridge", "prefix");
            };
            assertThat("The " + mode + " batch must accept empty input.",
                       execute.apply(List.of(), new long[0]).totalUpdateCount().orElseThrow(), is(0L));
            List<String> names = List.of("adapter-" + mode + "-one", "adapter-" + mode + "-two");
            assertThrows(IllegalArgumentException.class, () -> execute.apply(names, new long[] {1}),
                         "The " + mode + " batch must reject unequal sources.");
            assertThat("The " + mode + " batch must reject unequal sources before writing.",
                       fixture.committedByName(names.getFirst()), is(Optional.empty()));
            assertThat("The " + mode + " batch must update both aligned items.",
                       execute.apply(names, new long[] {1, 2}).totalUpdateCount().orElseThrow(), is(2L));
            ContactView first = new ContactView(1, names.getFirst(), Optional.empty());
            ContactView second = new ContactView(2, names.getLast(), Optional.empty());
            assertThat("The " + mode + " batch must retain the first name and SQL NULL email.",
                       fixture.committedByName(first.name()), is(Optional.of(first)));
            assertThat("The " + mode + " batch must retain the second name and SQL NULL email.",
                       fixture.committedByName(second.name()), is(Optional.of(second)));

            IllegalStateException expected =
                    new IllegalStateException("The application rejected the batch with adapter type names.");
            TxException failure = assertThrows(TxException.class, () -> transactions().transaction(Tx.Type.REQUIRED, () -> {
                assertThat("The " + mode + " batch must execute within the caller transaction.",
                           execute.apply(List.of("adapter-rollback-one", "adapter-rollback-two"), new long[] {1, 2})
                                   .totalUpdateCount().orElseThrow(), is(2L));
                throw expected;
            }), "The " + mode + " batch must propagate the failure that rolls back the transaction.");
            assertThat("The " + mode + " batch must preserve the application failure.",
                       failure.getCause(), sameInstance(expected));
            assertThat("The " + mode + " batch must leave the first committed row unchanged after rollback.",
                       fixture.committedByName(first.name()), is(Optional.of(first)));
            assertThat("The " + mode + " batch must leave the second committed row unchanged after rollback.",
                       fixture.committedByName(second.name()), is(Optional.of(second)));
            String reused = "adapter-" + mode + "-reused";
            assertThat("The " + mode + " batch must remain usable after rollback.",
                       execute.apply(List.of(reused), new long[] {1}).totalUpdateCount().orElseThrow(), is(1L));
            assertThat("The " + mode + " batch must commit the later invocation.",
                       fixture.committedByName(reused), is(Optional.of(new ContactView(1, reused, Optional.empty()))));
        }
    }

    @Override
    protected final JdbcClient.BatchResult insert(List<String> rows, String email) {
        return service(BatchRepository.class).insert(rows, email);
    }

    @Override
    protected final JdbcClient.BatchResult insertSource(Iterable<String> rows) {
        return service(BatchRepository.class).insertIterable(rows);
    }

    @Override
    protected final JdbcClient.BatchResult insertOrderedSet(Set<String> rows) {
        return service(BatchRepository.class).insertSet(rows);
    }

    @Override
    protected final JdbcClient.BatchResult insertSized(List<String> rows) {
        return service(BatchRepository.class).sizedInsert(oneShot(rows), null);
    }

    @Override
    protected final JdbcClient.BatchResult storeRepeatedBinary(Iterable<byte[]> values, long[] ids,
                                                              boolean configured, boolean sized) {
        BatchRepository repository = service(BatchRepository.class);
        if (configured) {
            return sized ? repository.repeatedBinaryConfiguredSized(values, ids)
                    : repository.repeatedBinaryConfigured(values, ids);
        }
        return sized ? repository.repeatedBinarySized(values, ids) : repository.repeatedBinary(values, ids);
    }

    @Override
    protected final JdbcClient.BatchResult storeScalars(Iterable<ScalarChange> rows) {
        return service(BatchRepository.class).scalarRecords(rows);
    }

    @Test
    protected final void literalBatchesDistinguishDeclaredArgNamesAcrossSubmissions() {
        BatchRepository repository = service(BatchRepository.class);
        DatabaseFixture fixture = service(DatabaseFixture.class);
        assertThat(repository.declaredNames(List.of(), List.of()).totalUpdateCount().orElseThrow(), is(0L));
        assertThrows(IllegalArgumentException.class,
                () -> repository.declaredNames(List.of("first@example.test", "second@example.test"),
                        List.of("declared-invalid-one", "declared-invalid-two", "declared-invalid-three")));
        assertThat(fixture.committedByName("declared-invalid-one"), is(Optional.empty()));
        assertThat(fixture.committedByName("declared-invalid-two"), is(Optional.empty()));
        assertThrows(TxException.class, () -> transactions().transaction(Tx.Type.REQUIRED, () -> {
            repository.declaredNames(List.of("first@example.test", "second@example.test", "third@example.test"),
                    List.of("declared-rollback-one", "declared-rollback-two", "declared-rollback-three"));
            throw new IllegalStateException("The application rejected the batch with declared parameter names.");
        }));
        assertThat(fixture.committedByName("declared-rollback-one"), is(Optional.empty()));
        assertThat(fixture.committedByName("declared-rollback-three"), is(Optional.empty()));
        assertThat(repository.declaredNames(Arrays.asList("first@example.test", null, "third@example.test"),
                List.of("declared-one", "declared-two", "declared-three")).totalUpdateCount().orElseThrow(), is(3L));
        assertThat(fixture.committedByName("declared-one").orElseThrow().email(), is(Optional.of("first@example.test")));
        assertThat(fixture.committedByName("declared-two").orElseThrow().email(), is(Optional.empty()));
        assertThat(fixture.committedByName("declared-three").orElseThrow().email(), is(Optional.of("third@example.test")));
    }

    @Test
    protected final void sizedConfiguredRepositoriesExecuteSupportedShapesAndRejectLateAlignmentFailures() {
        for (String variant : List.of("", "reordered/", "positional/")) {
            String scenario = "The sized batch with " + configurationName(variant) + " SQL";
            restartBatch(batchConfiguration(variant));
            BatchRepository repository = service(BatchRepository.class);
            DatabaseFixture fixture = service(DatabaseFixture.class);
            assertThat(scenario + " must insert all three items.",
                       repository.sizedConfigured(oneShot(List.of("sized-config-one", "sized-config-two", "sized-config-three")),
                                                  null).entries().size(), is(3));
            assertThat(scenario + " must commit the final insert with a null email.",
                       fixture.committedByName("sized-config-three").map(ContactView::email), is(Optional.of(Optional.empty())));
            repository.sizedSet(new LinkedHashSet<>(List.of("sized-set-one", "sized-set-two", "sized-set-three")));
            assertThat(scenario + " must commit the final set item.",
                       fixture.committedByName("sized-set-three"), not(Optional.empty()));
            assertThat(scenario + " must return all three record outcomes.",
                       repository.sizedRecords(oneShot(List.of(new BatchRepository.Change("sized-record-one", null, 1),
                               new BatchRepository.Change("sized-record-two", "two@example.test", 2),
                               new BatchRepository.Change("sized-record-last", null, 1))).iterator()).entries().size(), is(3));
            assertThat(scenario + " must return all three array outcomes.",
                       repository.sizedArrays(new String[] {"first@example.test", null, "last@example.test"}, 1, 2, 1)
                               .entries().size(), is(3));
            assertThat(scenario + " must return all three outcomes for duplicate component names.",
                       repository.sizedDuplicates(oneShot(List.of(new BatchRepository.Replacement("sized-renamed-one"),
                               new BatchRepository.Replacement("sized-renamed-two"),
                               new BatchRepository.Replacement("sized-renamed-three"))),
                               List.of(new BatchRepository.Expected(1, "sized-record-last"),
                                       new BatchRepository.Expected(1, "sized-renamed-one"),
                                       new BatchRepository.Expected(1, "sized-renamed-two")).iterator()).entries().size(), is(3));
            assertThat(scenario + " must commit the last rename for contact 1.",
                       fixture.committedByName("sized-renamed-three").map(ContactView::id), is(Optional.of(1L)));
            assertThat(scenario + " must return all three outcomes for aliased inputs.",
                       repository.sizedAliases(
                               oneShot(List.of("sized-alias-one", "sized-alias-two", "sized-alias-last")).iterator(),
                               null, 1, 2, 1).entries().size(), is(3));
            assertThrows(IllegalArgumentException.class,
                    () -> repository.sizedArrays(new String[] {"invalid-one", "invalid-two", "invalid-three", "invalid-four"},
                                                  1, 2, 1), scenario + " must reject unequal arrays.");
            assertThat(scenario + " must leave the stored email unchanged after rejecting unequal arrays.",
                       fixture.committedByName("sized-alias-last").map(ContactView::email), is(Optional.of(Optional.empty())));
            assertThat(scenario + " must report zero for an empty iterable.",
                       repository.sizedConfigured(oneShot(List.of()), null).totalUpdateCount(), is(OptionalLong.of(0)));
            assertThat(scenario + " must report zero for empty arrays.",
                       repository.sizedArrays(new String[0], new long[0]).totalUpdateCount(), is(OptionalLong.of(0)));
            assertThrows(NullPointerException.class, () -> repository.sizedRecords(
                    Arrays.asList(new BatchRepository.Change("invalid-first", null, 1),
                                  new BatchRepository.Change("invalid-second", null, 2), null).iterator()),
                         scenario + " must reject a null record after the first two items.");
            assertThat(scenario + " must leave the first record uncommitted after capture fails.",
                       fixture.committedByName("invalid-first"), is(Optional.empty()));
            assertThat(scenario + " must leave the second record uncommitted after capture fails.",
                       fixture.committedByName("invalid-second"), is(Optional.empty()));
        }
    }

    @Test
    protected final void sizedConfiguredTransactionsUseOneCompletionBoundary() {
        restartBatch(batchConfiguration(""));
        BatchRepository repository = service(BatchRepository.class);
        DatabaseFixture fixture = service(DatabaseFixture.class);
        assertThrows(TxException.class, () -> transactions().transaction(Tx.Type.REQUIRED, () -> {
            repository.sizedConfigured(oneShot(List.of("sized-config-rollback-one", "sized-config-rollback-two",
                                                       "sized-config-rollback-three")), null);
            throw new IllegalStateException("The application rejected the configured batch.");
        }));
        assertThat(fixture.committedByName("sized-config-rollback-one"), is(Optional.empty()));
        assertThat(fixture.committedByName("sized-config-rollback-three"), is(Optional.empty()));
        JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                () -> repository.sizedConfigured(oneShot(Arrays.asList(
                        "sized-config-before-one", "sized-config-before-two", null,
                        "sized-config-may-run", "sized-config-never")), null));
        assertThat(failure.result().entries().get(4).status(), is(JdbcClient.BatchResult.Status.NOT_REPORTED));
        assertThat(fixture.committedByName("sized-config-before-one"), not(Optional.empty()));
        assertThat(fixture.committedByName("sized-config-never"), is(Optional.empty()));
        assertThat(repository.sizedConfigured(List.of("sized-config-reused"), null).entries().size(), is(1));
    }

    /**
     * The same generated repository accepts reordered named SQL and compatible positional YAML replacements.
     */
    @Test
    protected final void configuredRepositoriesLoadYamlAcrossAllSupportedSourceShapes() {
        for (String variant : List.of("", "reordered/", "positional/")) {
            String scenario = "The batch with " + configurationName(variant) + " SQL";
            restartBatch(batchConfiguration(variant));
            BatchRepository repository = service(BatchRepository.class);
            DatabaseFixture fixture = service(DatabaseFixture.class);
            assertThat(scenario + " must return two insert outcomes.",
                       repository.configuredInsert(oneShot(List.of("configured-one", "configured-two")), null)
                               .entries().size(), is(2));
            assertThat(scenario + " must commit the first insert with a null email.",
                       fixture.committedByName("configured-one").map(ContactView::email), is(Optional.of(Optional.empty())));
            assertThat(scenario + " must infer a batch and return one outcome.",
                       repository.configuredAuto(oneShot(List.of("configured-auto")), "auto@example.test")
                               .entries().size(), is(1));
            repository.configuredVoid(oneShot(List.of("configured-void")), null);
            assertThat(scenario + " must commit the insert from a void method.",
                       fixture.committedByName("configured-void"), not(Optional.empty()));
            assertThat(scenario + " must return outcomes for both set items.",
                       repository.configuredSet(new LinkedHashSet<>(List.of("set-z", "set-a"))).entries().size(), is(2));
            assertThat(scenario + " must insert set items in encounter order.",
                       client().create("SELECT NAME FROM CONTACT WHERE NAME LIKE 'set-%' ORDER BY ID")
                               .map(String.class).list(), is(List.of("set-z", "set-a")));
            assertThat(scenario + " must return outcomes for both records.",
                       repository.configuredRecords(oneShot(List.of(new BatchRepository.Change("record-one", null, 1),
                               new BatchRepository.Change("record-two", "two@example.test", 2))).iterator()).entries().size(),
                       is(2));
            assertThat(scenario + " must commit the first record with a null email.",
                       fixture.committedByName("record-one").map(ContactView::email), is(Optional.of(Optional.empty())));
            assertThat(scenario + " must return outcomes for both array items.",
                       repository.configuredArrays(new String[] {"one@example.test", null}, 1, 2).entries().size(), is(2));
            assertThat(scenario + " must bind records with duplicate component names.",
                       repository.configuredDuplicates(oneShot(List.of(new BatchRepository.Replacement("renamed"))),
                               oneShot(List.of(new BatchRepository.Expected(1, "record-one"))).iterator()).entries().size(),
                       is(1));
            assertThat(scenario + " must commit the rename for contact 1.",
                       fixture.committedByName("renamed").map(ContactView::id), is(Optional.of(1L)));
            assertThat(scenario + " must align both record sources.",
                       repository.configuredAligned(oneShot(List.of(new BatchRepository.Change("aligned", null, 1))),
                               oneShot(List.of(new BatchRepository.Rename("excluded", 1))).iterator()).entries().size(), is(1));
            assertThat(scenario + " must bind explicit aliases.",
                       repository.configuredAliases(oneShot(List.of("aliased")).iterator(), null, 2).entries().size(), is(1));
            assertThat(scenario + " must bind inherited inputs.",
                       repository.configuredInherited(oneShot(List.of("inherited")), null).entries().size(), is(1));
            assertThat(scenario + " must bind inputs without retained Java parameter names.",
                       repository.configuredWithoutNames(oneShot(List.of("without-metadata")), null).entries().size(), is(1));
            assertThat(scenario + " must commit the input without parameter names with a null email.",
                       fixture.committedByName("without-metadata").map(ContactView::email), is(Optional.of(Optional.empty())));
            assertThat(scenario + " must return outcomes for both binary inputs.",
                       repository.configuredBinary(oneShot(Arrays.asList(new byte[] {3, 4}, null)), 1).entries().size(), is(2));
            assertThat(scenario + " must store SQL NULL for the last binary input.",
                       client().create("SELECT BYTES_VALUE FROM SCALAR_VALUE WHERE ID = 1").map(byte[].class).optional(),
                       is(Optional.empty()));
            assertThat(scenario + " must return an outcome for a binary constant.",
                       repository.configuredBinaryConstant(new long[] {1}, new byte[] {5, 6}).entries().size(), is(1));
            assertThat(scenario + " must store the binary constant.",
                       client().create("SELECT BYTES_VALUE FROM SCALAR_VALUE WHERE ID = 1").map(byte[].class).one(),
                       is(new byte[] {5, 6}));
            assertThat(scenario + " must return outcomes for both byte arguments.",
                       repository.configuredBytes((byte) 7, (byte) 8).entries().size(), is(2));
            assertThat(scenario + " must store the last byte argument.",
                       client().create("SELECT BYTE_VALUE FROM SCALAR_VALUE WHERE ID = 1").map(Byte.class).one(), is((byte) 8));
            assertThat(scenario + " must return an outcome for the record containing null values.",
                       repository.configuredScalars(oneShot(List.of(new ScalarChange(1, null, null, null, null, null,
                               null, null, null)))).entries().size(), is(1));
            assertThat(scenario + " must store SQL NULL for the timestamp component.",
                       client().create("SELECT TIMESTAMP_VALUE FROM SCALAR_VALUE WHERE ID = 1")
                               .map(Timestamp.class).optional(), is(Optional.empty()));
        }
    }

    /**
     * Empty and failed capture performs no database work and leaves no executed prefix.
     */
    @Test
    protected final void configuredCaptureRejectsUnequalAndFailedSourcesBeforeExecution() {
        for (String variant : List.of("", "reordered/", "positional/")) {
            String scenario = "The batch with " + configurationName(variant) + " SQL";
            restartBatch(batchConfiguration(variant));
            BatchRepository repository = service(BatchRepository.class);
            DatabaseFixture fixture = service(DatabaseFixture.class);
            assertThat(scenario + " must report zero for an empty iterable.",
                       repository.configuredInsert(oneShot(List.of()), null).totalUpdateCount(), is(OptionalLong.of(0)));
            assertThat(scenario + " must report zero for an empty record iterator.",
                       repository.configuredRecords(List.<BatchRepository.Change>of().iterator()).totalUpdateCount(),
                       is(OptionalLong.of(0)));
            assertThat(scenario + " must report zero for empty arrays.",
                       repository.configuredArrays(new String[0], new long[0]).totalUpdateCount(), is(OptionalLong.of(0)));
            assertThat(scenario + " must report zero when both record sources are empty.",
                       repository.configuredDuplicates(oneShot(List.of()), List.<BatchRepository.Expected>of().iterator())
                               .totalUpdateCount(), is(OptionalLong.of(0)));
            assertThrows(IllegalArgumentException.class,
                    () -> repository.configuredArrays(new String[] {"prefix@example.test", "late@example.test"}, 1),
                         scenario + " must reject unequal arrays.");
            assertThrows(IllegalArgumentException.class,
                    () -> repository.configuredDuplicates(oneShot(List.of(new BatchRepository.Replacement("prefix"))),
                            List.<BatchRepository.Expected>of().iterator()), scenario + " must reject unequal record sources.");
            assertThrows(NullPointerException.class, () -> repository.configuredInsert(null, null),
                         scenario + " must reject a null source.");
            assertThrows(NullPointerException.class,
                    () -> repository.configuredRecords(Arrays.asList((BatchRepository.Change) null).iterator()),
                         scenario + " must reject a null record element.");
            IllegalStateException failure = new IllegalStateException("The configured batch source failed.");
            Iterable<String> broken = () -> new Iterator<>() {
                private int position;

                @Override
                public boolean hasNext() {
                    return position < 2;
                }

                @Override
                public String next() {
                    if (position++ == 0) {
                        return "configured-prefix";
                    }
                    throw failure;
                }
            };
            IllegalStateException caught = assertThrows(IllegalStateException.class,
                                                        () -> repository.configuredInsert(broken, null),
                                                        scenario + " must propagate the source failure.");
            assertThat(scenario + " must preserve the source exception.", caught, sameInstance(failure));
            assertThat(scenario + " must leave the captured prefix uncommitted.",
                       fixture.committedByName("configured-prefix"), is(Optional.empty()));
            assertThat(scenario + " must preserve the email after rejecting unequal arrays.",
                       fixture.committedByName("alpha").map(ContactView::email),
                       is(Optional.of(Optional.of("alpha@example.test"))));
            assertThat(scenario + " must return one outcome when reused after capture fails.",
                       repository.configuredInsert(oneShot(List.of("configured-reused")), null).entries().size(), is(1));
            assertThat(scenario + " must commit the later invocation.",
                       fixture.committedByName("configured-reused"), not(Optional.empty()));
        }
    }

    /**
     * Rejected shared cursors leave no written prefix and do not prevent later work from committing.
     */
    @Test
    protected final void sharedCursorsFailBeforeWritesAndAllowReuse() {
        restartBatch(batchConfiguration("reordered/"));
        BatchRepository repository = service(BatchRepository.class);
        DatabaseFixture fixture = service(DatabaseFixture.class);
        for (boolean configured : List.of(false, true)) {
            String mode = configured ? "configured" : "literal";
            BiFunction<Iterable<String>, Iterable<String>, JdbcClient.BatchResult> execute = (names, emails) -> {
                Objects.requireNonNull(names, "The batch names must not be null.");
                Objects.requireNonNull(emails, "The batch emails must not be null.");
                return configured ? repository.configuredSources(names, emails) : repository.declaredNames(emails, names);
            };
            for (boolean transactional : List.of(false, true)) {
                String prefix = "cursor-" + mode + (transactional ? "-transaction" : "-outside");
                String beforeEmail = prefix + "-before@example.test";
                String afterEmail = prefix + "-after@example.test";
                String scenario = "Shared cursors with " + mode + " SQL and transactional=" + transactional + ".";
                List<String> rejected = List.of(prefix + "-rejected-0", prefix + "-rejected-1",
                                                prefix + "-rejected-2", prefix + "-rejected-3");
                Runnable work = () -> {
                    assertThat(scenario + " Work before the rejection must execute.",
                               execute.apply(List.of(prefix + "-before"), List.of(beforeEmail)).entries().size(),
                               is(1));
                    Iterator<String> cursor = rejected.iterator();
                    Iterable<String> shared = () -> cursor;
                    assertThrows(IllegalArgumentException.class, () -> execute.apply(shared, shared),
                                 scenario + " The shared nonempty cursor must be rejected.");
                    assertThat(scenario + " Work after the caught rejection must execute.",
                               execute.apply(List.of(prefix + "-after"), List.of(afterEmail)).entries().size(), is(1));
                };
                if (transactional) {
                    transactions().transaction(Tx.Type.REQUIRED, () -> {
                        work.run();
                        return null;
                    });
                } else {
                    work.run();
                }
                // Inspect committed state after the transaction releases its connection.
                for (String name : rejected) {
                    assertThat(scenario + " The rejected item " + name + " must not be committed.",
                               fixture.committedByName(name), is(Optional.empty()));
                }
                assertThat(scenario + " Work before the rejection must remain committed.",
                           fixture.committedByName(prefix + "-before").map(ContactView::email),
                           is(Optional.of(Optional.of(beforeEmail))));
                assertThat(scenario + " Work after the rejection must remain committed.",
                           fixture.committedByName(prefix + "-after").map(ContactView::email),
                           is(Optional.of(Optional.of(afterEmail))));
            }
        }
    }

    /**
     * Invalid deployment metadata fails at repository activation even when the requested batch would be empty.
     */
    @Test
    protected final void configuredRepositoriesRejectInvalidStylesAndCoverageAtActivation() {
        Config clean = batchConfiguration("");
        Map<String, String> invalid = Map.ofEntries(
                Map.entry("application.batches.insert", "INSERT INTO CONTACT (NAME, EMAIL) VALUES (:name, ?)"),
                Map.entry("application.batches.records", "UPDATE CONTACT SET NAME = :missing, EMAIL = :email WHERE ID = :id"),
                Map.entry("application.batches.arrays", "UPDATE CONTACT SET EMAIL = ? WHERE ID = ? OR ID = ?"),
                Map.entry("application.batches.names", "INSERT INTO CONTACT (NAME) VALUES (:name, :extra)"),
                Map.entry("application.batches.duplicates", "UPDATE CONTACT SET NAME = :name WHERE ID = :id AND NAME = :name"),
                Map.entry("application.batches.without-names", "INSERT INTO CONTACT (NAME, EMAIL) VALUES (:arg0, :arg1)"),
                Map.entry("application.batches.aliases", "UPDATE CONTACT SET NAME = ?, EMAIL = ? WHERE ID = ?"),
                Map.entry("application.batches.inherited", "INSERT INTO CONTACT (NAME, EMAIL) VALUES (?, ?)"),
                Map.entry("application.batches.bytes", " "));
        Iterable<String> forbidden = () -> {
            throw new AssertionError("Invalid configured SQL must fail before source traversal.");
        };
        for (var scenario : invalid.entrySet()) {
            Map<String, String> values = new HashMap<>(clean.asMap().get());
            values.put(scenario.getKey(), scenario.getValue());
            restartBatch(Config.just(ConfigSources.create(values)));
            assertThrows(IllegalArgumentException.class,
                    () -> service(BatchRepository.class).configuredInsert(forbidden, null),
                    "Invalid SQL at " + scenario.getKey() + " must fail before traversing the source.");
            assertThrows(IllegalArgumentException.class,
                    () -> service(BatchRepository.class).configuredInsert(List.of(), null),
                    "Invalid SQL at " + scenario.getKey() + " must fail even with empty input.");
        }
        restartBatch(clean);
        assertThrows(DataException.class, () -> service(BatchRepository.Required.class).insert(forbidden));
        assertThat(service(BatchRepository.class).configuredInsert(oneShot(List.of("after-invalid")), null)
                           .entries().size(), is(1));
    }

    @Test
    protected final void configuredDefaultsExecuteOnlyWhenTheirKeyIsMissing() {
        Config clean = batchConfiguration("");
        Map<String, String> values = new HashMap<>(clean.asMap().get());
        values.remove("application.batches.insert");
        restartBatch(Config.just(ConfigSources.create(values)));
        assertThat(service(Config.class).get("application.batches.insert").exists(), is(false));
        service(BatchRepository.class).configuredInsert(oneShot(List.of("configured-default")), null);
        assertThat(service(DatabaseFixture.class).committedByName("configured-default").orElseThrow().email(),
                   is(Optional.empty()));
        for (String shape : List.of("object", "list")) {
            Config invalid = Config.just(ConfigSources.classpath("configured-batches/invalid-" + shape + "/application.yaml"),
                    ConfigSources.create(clean.asMap().get()));
            assertThat("The fixture must supply a configuration " + shape + ".",
                       invalid.get("application.batches.insert").type(),
                       is(shape.equals("object") ? Config.Type.OBJECT : Config.Type.LIST));
            restartBatch(invalid);
            assertThrows(DataException.class, () -> service(BatchRepository.class).configuredInsert(List.of(), null),
                         "A configuration " + shape + " must fail even with empty input.");
        }
    }

    /**
     * Prepared repository batches retain propagation, caller-owned completion, and failure evidence.
     */
    @Test
    protected final void configuredTransactionsPreserveCommittedStateAndLaterReuse() {
        for (String variant : List.of("", "reordered/", "positional/")) {
            String scenario = "The batch with " + configurationName(variant) + " SQL";
            restartBatch(batchConfiguration(variant));
            BatchRepository repository = service(BatchRepository.class);
            DatabaseFixture fixture = service(DatabaseFixture.class);
            transactions().transaction(Tx.Type.REQUIRED, () -> repository.configuredInsert(List.of("configured-commit"), null));
            assertThat(scenario + " must commit in a REQUIRED transaction.",
                       fixture.committedByName("configured-commit"), not(Optional.empty()));
            assertThrows(TxException.class, () -> transactions().transaction(Tx.Type.REQUIRED, () -> {
                repository.configuredInsert(List.of("configured-rollback"), null);
                throw new IllegalStateException("Roll back the configured batch.");
            }), scenario + " must propagate the failure that rolls back the transaction.");
            assertThat(scenario + " must leave the insert uncommitted after rollback.",
                       fixture.committedByName("configured-rollback"), is(Optional.empty()));
            JdbcBatchException partial = assertThrows(JdbcBatchException.class,
                    () -> repository.configuredInsert(Arrays.asList("batch-before", null, "batch-after"), null),
                    scenario + " must report a constraint failure outside a transaction.");
            assertThat(scenario + " must retain an outcome for every item after partial failure.",
                       partial.result().entries().size(), is(3));
            assertThat(scenario + " must retain the rows committed by the driver after partial failure.",
                       List.of("batch-before", "batch-after").stream()
                    .filter(name -> fixture.committedByName(name).isPresent()).toList(), is(committedAfterPartialFailure()));
            assertThrows(TxException.class, () -> transactions().transaction(Tx.Type.REQUIRED, () -> {
                repository.configuredInsert(List.of("configured-joined"), null);
                assertThrows(TxException.class, () -> transactions().transaction(Tx.Type.REQUIRED,
                        () -> repository.configuredInsert(Arrays.asList("configured-partial", null), null)),
                             scenario + " must propagate the failure from the joined transaction.");
                return null;
            }), scenario + " must mark the outer transaction for rollback after the joined failure.");
            assertThat(scenario + " must roll back the earlier insert after the joined failure.",
                       fixture.committedByName("configured-joined"), is(Optional.empty()));
            assertThat(scenario + " must leave no committed prefix from the joined batch.",
                       fixture.committedByName("configured-partial"), is(Optional.empty()));
            transactions().transaction(Tx.Type.REQUIRED, () -> {
                repository.configuredInsert(List.of("configured-caught"), null);
                assertThrows(JdbcBatchException.class, () -> repository.configuredInsert(Arrays.asList((String) null), null),
                             scenario + " must report the failure caught inside the owning transaction.");
                return null;
            });
            assertThat(scenario + " must leave the earlier insert committed only if the driver allows it.",
                       fixture.committedByName("configured-caught"),
                       constraintFailureAbortsTransaction() ? is(Optional.empty()) : not(Optional.empty()));
            for (Tx.Type type : List.of(Tx.Type.REQUIRED, Tx.Type.SUPPORTED, Tx.Type.MANDATORY,
                                       Tx.Type.NEW, Tx.Type.UNSUPPORTED)) {
                String name = "configured-" + type;
                String propagation = scenario + " using " + type;
                IllegalStateException rollback = new IllegalStateException("Roll back the outer configured batch scope.");
                TxException failure = assertThrows(TxException.class, () -> transactions().transaction(Tx.Type.REQUIRED, () -> {
                    repository.configuredInsert(List.of(name + "-outer"), null);
                    transactions().transaction(type, () -> repository.configuredInsert(List.of(name), null));
                    throw rollback;
                }), propagation + " must reach the deliberate outer rollback.");
                assertThat(propagation + " must preserve the deliberate rollback cause.",
                           failure.getCause(), sameInstance(rollback));
                assertThat(propagation + " must roll back the outer insert.",
                           fixture.committedByName(name + "-outer"), is(Optional.empty()));
                boolean independent = type == Tx.Type.NEW || type == Tx.Type.UNSUPPORTED;
                assertThat(propagation + " must commit the inner insert only when it executes independently.",
                           fixture.committedByName(name), independent ? not(Optional.empty()) : is(Optional.empty()));
            }
            assertThrows(TxException.class, () -> transactions().transaction(Tx.Type.MANDATORY,
                    () -> repository.configuredInsert(List.of("configured-mandatory"), null)),
                         scenario + " must reject MANDATORY without an existing transaction.");
            assertThrows(TxException.class, () -> transactions().transaction(Tx.Type.REQUIRED,
                    () -> transactions().transaction(Tx.Type.NEVER,
                            () -> repository.configuredInsert(List.of("configured-never"), null))),
                         scenario + " must reject NEVER inside an existing transaction.");
            transactions().transaction(Tx.Type.NEVER, () -> repository.configuredInsert(List.of("configured-reuse"), null));
            assertThat(scenario + " must commit the later NEVER invocation.",
                       fixture.committedByName("configured-reuse"), not(Optional.empty()));
        }
    }

    /**
     * Separate queries inspect stored rows after each generated or imperative batch completes.
     */
    @Test
    protected final void inferredAndExplicitBatchesMatchImperativeOutcomesAndCommittedState() {
        BatchRepository repository = service(BatchRepository.class);
        DatabaseFixture fixture = service(DatabaseFixture.class);
        JdbcClient.BatchResult imperative = client().create("INSERT INTO CONTACT (NAME, EMAIL) VALUES (?, ?)")
                .executeBatch(List.of("imperative-one", "imperative-two"),
                        (bindings, name) -> bindings.bind(1, name).bindNull(2, JDBCType.VARCHAR));
        List<Map.Entry<String, BiFunction<List<String>, String, JdbcClient.BatchResult>>> modes = List.of(
                Map.entry("inferred", repository::insert),
                Map.entry("auto", repository::insertAuto),
                Map.entry("explicit", repository::insertExplicit));
        for (var mode : modes) {
            var execute = mode.getValue();
            String scenario = "The " + mode.getKey() + " batch";
            List<String> names = List.of("mode-" + mode.getKey() + "-one", "mode-" + mode.getKey() + "-two");
            JdbcClient.BatchResult result = execute.apply(names, null);
            assertThat(scenario + " must match the imperative update count.",
                       result.totalUpdateCount(), is(imperative.totalUpdateCount()));
            assertThat(scenario + " must match the imperative item statuses.",
                       result.entries().stream().map(JdbcClient.BatchResult.Entry::status).toList(),
                       is(imperative.entries().stream().map(JdbcClient.BatchResult.Entry::status).toList()));
            for (String name : names) {
                assertThat(scenario + " must commit " + name + " with a null email.",
                           fixture.committedByName(name).map(ContactView::email), is(Optional.of(Optional.empty())));
            }
            assertThat(scenario + " must report zero for empty input.",
                       execute.apply(List.of(), null).totalUpdateCount(), is(OptionalLong.of(0)));
        }
    }

    @Test
    protected final void executesRecordIteratorsAndAlignedRecordSources() {
        BatchRepository repository = service(BatchRepository.class);
        DatabaseFixture fixture = service(DatabaseFixture.class);
        JdbcClient.BatchResult iterator = repository.recordIterator(oneShot(List.of(
                new BatchRepository.Change("iterator-one", null, 1),
                new BatchRepository.Change("iterator-two", "two@example.test", 2))).iterator());
        assertThat(iterator.entries().size(), is(2));
        assertThat(fixture.committedByName("iterator-one").orElseThrow().email(), is(Optional.empty()));
        assertThat(fixture.committedByName("iterator-two").orElseThrow().email(), is(Optional.of("two@example.test")));
        JdbcClient.BatchResult aligned = repository.alignedRecords(oneShot(List.of(
                new BatchRepository.Change("aligned-one", "one@example.test", 1),
                new BatchRepository.Change("aligned-two", null, 2))), oneShot(List.of(
                new BatchRepository.Rename("excluded", 1), new BatchRepository.Rename("excluded", 2))).iterator());
        assertThat(aligned.entries().size(), is(2));
        assertThat(fixture.committedByName("aligned-one").orElseThrow().email(), is(Optional.of("one@example.test")));
        assertThat(fixture.committedByName("aligned-two").orElseThrow().email(), is(Optional.empty()));
        assertThat(repository.alignedRecords(oneShot(List.of()), List.<BatchRepository.Rename>of().iterator())
                           .totalUpdateCount().orElseThrow(), is(0L));
    }

    @Test
    protected final void executesObjectArraysAndNullableScalarIterables() {
        BatchRepository repository = service(BatchRepository.class);
        DatabaseFixture fixture = service(DatabaseFixture.class);
        assertThat(repository.emailArrays(new String[] {"one@example.test", null}, 1, 2).entries().size(), is(2));
        assertThat(fixture.committedByName("alpha").orElseThrow().email(), is(Optional.of("one@example.test")));
        assertThat(fixture.committedByName("beta").orElseThrow().email(), is(Optional.empty()));
        assertThat(repository.emailIterable(oneShot(Arrays.asList(null, "two@example.test")), 1, 2).entries().size(), is(2));
        assertThat(fixture.committedByName("alpha").orElseThrow().email(), is(Optional.empty()));
        assertThat(fixture.committedByName("beta").orElseThrow().email(), is(Optional.of("two@example.test")));
        assertThat(repository.emailArrays(new String[0], new long[0]).totalUpdateCount().orElseThrow(), is(0L));
    }

    @Test
    protected final void distinguishesBinaryElementsConstantsAndByteVarargs() {
        BatchRepository repository = service(BatchRepository.class);
        assertThat(repository.binaryValues(oneShot(List.of(new byte[] {1, 2}, new byte[] {3, 4})), 1)
                           .entries().size(), is(2));
        assertThat(client().create("SELECT BYTES_VALUE FROM SCALAR_VALUE WHERE ID = 1").map(byte[].class).one(),
                   is(new byte[] {3, 4}));
        assertThat(repository.binaryConstant(new long[] {1}, new byte[] {5, 6}).entries().size(), is(1));
        assertThat(client().create("SELECT BYTES_VALUE FROM SCALAR_VALUE WHERE ID = 1").map(byte[].class).one(),
                   is(new byte[] {5, 6}));
        assertThat(repository.binaryValues(oneShot(Arrays.asList((byte[]) null)), 1).entries().size(), is(1));
        assertThat(client().create("SELECT BYTES_VALUE FROM SCALAR_VALUE WHERE ID = 1").map(byte[].class).optional(),
                   is(Optional.empty()));
        assertThat(repository.byteValues((byte) 7, (byte) 8).entries().size(), is(2));
        assertThat(client().create("SELECT BYTE_VALUE FROM SCALAR_VALUE WHERE ID = 1").map(Byte.class).one(), is((byte) 8));
    }

    @Test
    protected final void rejectsNullAndUnequalSourcesBeforeApplyingAnyPrefix() {
        BatchRepository repository = service(BatchRepository.class);
        assertThrows(NullPointerException.class, () -> repository.recordIterator(null));
        assertThrows(NullPointerException.class,
                () -> repository.recordIterator(Arrays.asList((BatchRepository.Change) null).iterator()));
        assertThrows(NullPointerException.class, () -> repository.emailArrays(null, 1));
        assertThrows(NullPointerException.class, () -> repository.emailArrays(new String[] {"email"}, (long[]) null));
        assertThrows(IllegalArgumentException.class, () -> repository.emailArrays(new String[] {"prefix", "extra"}, 1));
        assertThrows(IllegalArgumentException.class, () -> repository.emailArrays(new String[0], 1));
        assertThrows(IllegalArgumentException.class, () -> repository.emailArrays(new String[] {"prefix"}, new long[0]));
        assertThrows(IllegalArgumentException.class, () -> repository.alignedRecords(oneShot(List.of(
                new BatchRepository.Change("record-prefix", null, 1), new BatchRepository.Change("record-extra", null, 2))),
                List.of(new BatchRepository.Rename("excluded", 1)).iterator()));
        assertThrows(NullPointerException.class, () -> repository.alignedRecords(oneShot(Arrays.asList(
                new BatchRepository.Change("record-prefix", null, 1), null)), List.of(
                new BatchRepository.Rename("excluded", 1), new BatchRepository.Rename("excluded", 2)).iterator()));
        DatabaseFixture fixture = service(DatabaseFixture.class);
        assertThat(fixture.committedByName("alpha").orElseThrow().email(), is(Optional.of("alpha@example.test")));
        assertThat(fixture.committedByName("beta").orElseThrow().email(), is(Optional.empty()));
        assertThat(fixture.committedByName("record-prefix"), is(Optional.empty()));
        repository.emailArrays(new String[] {"reused@example.test"}, 1);
        assertThat(fixture.committedByName("alpha").orElseThrow().email(), is(Optional.of("reused@example.test")));
    }

    @Test
    protected final void executesRecordsRepeatedMarkersAndAlignedArrays() {
        BatchRepository repository = service(BatchRepository.class);
        repository.records(List.of(new BatchRepository.Change("record-one", null, 1),
                                   new BatchRepository.Change("record-two", "email", 2)));
        assertThat(client().create("SELECT NAME FROM CONTACT WHERE ID = 1").map(String.class).one(), is("record-one"));
        repository.aligned(Arrays.asList("array-one", "array-two").iterator(), null, 1, 2);
        assertThat(client().create("SELECT EMAIL FROM CONTACT WHERE ID = 1").map(String.class).optional(),
                   is(Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> repository.aligned(List.of("mismatch").iterator(), "email", 1, 2));
        assertThat(client().create("SELECT NAME FROM CONTACT WHERE ID = 1").map(String.class).one(), is("array-one"));
    }

    @Test
    protected final void executesInheritedAliasesAndUnchangedRecordComponents() {
        BatchRepository repository = service(BatchRepository.class);
        DatabaseFixture fixture = service(DatabaseFixture.class);
        String input = "alias ' OR '1'='1";
        JdbcClient.BatchResult inserted = repository.insertAliased(List.of(input, "alias-second"), null);
        assertThat(inserted.entries().size(), is(2));
        long first = fixture.committedByName(input).orElseThrow().id();
        long second = fixture.committedByName("alias-second").orElseThrow().id();
        assertThat(fixture.committedByName(input).orElseThrow().email(), is(Optional.empty()));
        assertThat(repository.alignedAliases(List.of("alias-updated", "alias-other").iterator(), null, first, second)
                           .entries().size(), is(2));
        assertThat(fixture.committedByName("alias-updated").orElseThrow().id(), is(first));
        assertThat(repository.aliasedRecords(null, List.of(new BatchRepository.Rename("alias-record", first)))
                           .entries().size(), is(1));
        assertThat(fixture.committedByName("alias-record").orElseThrow().email(), is(Optional.empty()));
        assertThat(fixture.committedByName("alias-other").orElseThrow().id(), is(second));
    }

    @Test
    protected final void aliasedEmptyAndUnequalSourcesPreserveCommittedState() {
        BatchRepository repository = service(BatchRepository.class);
        DatabaseFixture fixture = service(DatabaseFixture.class);
        JdbcClient.BatchResult empty = repository.insertAliased(List.of(), null);
        assertThat(empty.entries(), is(List.of()));
        assertThat(empty.totalUpdateCount().orElseThrow(), is(0L));
        assertThrows(IllegalArgumentException.class,
                () -> repository.alignedAliases(List.of("mismatch-one", "mismatch-two").iterator(), null, 1));
        assertThat(fixture.committedByName("alpha"), not(Optional.empty()));
        assertThat(fixture.committedByName("beta"), not(Optional.empty()));
        assertThat(fixture.committedByName("mismatch-one"), is(Optional.empty()));
    }

    @Test
    protected final void aliasBatchesPreserveTransactionCompletionAndLaterReuse() {
        BatchRepository repository = service(BatchRepository.class);
        DatabaseFixture fixture = service(DatabaseFixture.class);
        transactions().transaction(Tx.Type.REQUIRED,
                () -> repository.insertAliased(List.of("alias-committed"), null));
        long id = fixture.committedByName("alias-committed").orElseThrow().id();
        assertThrows(TxException.class, () -> transactions().transaction(Tx.Type.REQUIRED, () -> {
            repository.alignedAliases(List.of("alias-rolled-back").iterator(), null, id);
            throw new IllegalStateException("Roll back the aliased batch.");
        }));
        assertThat(fixture.committedByName("alias-committed").orElseThrow().id(), is(id));
        assertThat(fixture.committedByName("alias-rolled-back"), is(Optional.empty()));
        assertThrows(TxException.class, () -> transactions().transaction(Tx.Type.REQUIRED, () -> {
            repository.insertAliased(List.of("alias-joined"), null);
            try {
                transactions().transaction(Tx.Type.REQUIRED,
                        () -> repository.insertAliased(Arrays.asList("alias-prefix", null), null));
            } catch (TxException _) {
                // The joined scope observed the failure and marked the transaction for rollback.
            }
            return null;
        }));
        assertThat(fixture.committedByName("alias-joined"), is(Optional.empty()));
        assertThat(fixture.committedByName("alias-prefix"), is(Optional.empty()));
        transactions().transaction(Tx.Type.REQUIRED,
                () -> repository.insertAliased(List.of("alias-reused"), null));
        assertThat(fixture.committedByName("alias-reused"), not(Optional.empty()));
    }

    @Test
    protected final void observesAliasedPartialFailuresAndCaughtTransactionEffects() {
        BatchRepository repository = service(BatchRepository.class);
        DatabaseFixture fixture = service(DatabaseFixture.class);
        JdbcBatchException failure = assertThrows(JdbcBatchException.class,
                () -> repository.insertAliased(Arrays.asList("batch-before", null, "batch-after"), null));
        assertThat(failure.result().entries().stream().map(JdbcClient.BatchResult.Entry::itemIndex).toList(),
                   is(List.of(0, 1, 2)));
        assertThat(failure.getMessage(), is("The JDBC batch failed."));
        List<String> committed = List.of("batch-before", "batch-after").stream()
                .filter(name -> fixture.committedByName(name).isPresent()).toList();
        assertThat(committed, is(committedAfterPartialFailure()));
        repository.insertAliased(List.of("alias-after-failure"), null);
        assertThat(fixture.committedByName("alias-after-failure"), not(Optional.empty()));
        transactions().transaction(Tx.Type.REQUIRED, () -> {
            repository.insertAliased(List.of("alias-before-caught"), null);
            assertThrows(JdbcBatchException.class, () -> repository.insertAliased(Arrays.asList((String) null), null));
            return null;
        });
        assertThat(fixture.committedByName("alias-before-caught"),
                   constraintFailureAbortsTransaction() ? is(Optional.empty()) : not(Optional.empty()));
    }

    private static String configurationName(String variant) {
        return variant.isEmpty() ? "default" : variant.substring(0, variant.length() - 1);
    }

    private Config batchConfiguration(String variant) {
        Map<String, String> values = new HashMap<>(service(Config.class).asMap().get());
        values.putAll(Config.just(ConfigSources.classpath("configured-batches/" + variant + "application.yaml")).asMap().get());
        return Config.just(ConfigSources.create(values));
    }

}
