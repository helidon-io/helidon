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
package io.helidon.data.sql.datasource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.sql.DataSource;

import io.helidon.common.Errors;
import io.helidon.config.Config;
import io.helidon.config.ConfigException;
import io.helidon.config.ConfigSources;
import io.helidon.health.HealthCheck;
import io.helidon.health.HealthCheckResponse;
import io.helidon.health.HealthCheckType;
import io.helidon.service.registry.GlobalServiceRegistry;
import io.helidon.service.registry.Qualifier;
import io.helidon.service.registry.Service;
import io.helidon.service.registry.ServiceRegistry;
import io.helidon.service.registry.ServiceRegistryConfig;
import io.helidon.service.registry.ServiceRegistryException;
import io.helidon.service.registry.ServiceRegistryManager;
import io.helidon.service.registry.Services;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class DataSourceHealthCheckTest {
    /**
     * Keeps policy defaults, configuration, and owner builders consistent without resolving a data source.
     */
    @Test
    void healthPolicyDefaultsAndOwnerBuilderParity() {
        DataSourceHealthConfig defaults = DataSourceHealthConfig.create();
        assertThat(defaults.enabled(), is(false));
        assertThat(defaults.query(), is("SELECT 1"));
        assertThat(defaults.queryTimeout(), is(Duration.ofSeconds(2)));
        assertThat(defaults.type(), is(HealthCheckType.READINESS));

        String query = "SELECT 'POLICY_SQL_CANARY'";
        Config config = Config.just(ConfigSources.create(Map.of("name", "orders",
                "health.enabled", "true", "health.query", query, "health.query-timeout", "PT3S",
                "health.type", "liveness")));
        ProviderConfig provider = mock(ProviderConfig.class);
        var configured = DataSourceConfig.builder().config(config).provider(provider);
        var policy = DataSourceHealthConfig.builder().enabled(true).query(query).queryTimeout(Duration.ofSeconds(3))
                .type(HealthCheckType.LIVENESS);
        var typed = DataSourceConfig.builder().name("orders").provider(provider).health(policy.build());
        var nested = DataSourceConfig.builder().name("orders").provider(provider)
                .health(health -> health.enabled(true).query(query).queryTimeout(Duration.ofSeconds(3))
                        .type(HealthCheckType.LIVENESS));
        assertThat(DataSourceConfig.builder().provider(provider).build().health(), is(defaults));
        for (var entry : List.of(Map.entry("Configuration", configured), Map.entry("Typed policy", typed),
                                 Map.entry("Nested builder", nested))) {
            String phase = entry.getKey();
            var builder = entry.getValue();
            DataSourceConfig owner = builder.build();
            assertThat(phase, owner.health(), is(policy.build()));
            assertThat(phase, builder.toString(), not(containsString("POLICY_SQL_CANARY")));
            assertThat(phase, owner.toString(), not(containsString("POLICY_SQL_CANARY")));
            assertThat(phase, owner.health().query(), is(query));
        }
        assertThat(policy.toString(), containsString("query=****"));
        assertThat(policy.build().toString(), not(containsString("POLICY_SQL_CANARY")));
    }

    /**
     * Ignores obsolete naming nodes while retaining policy values and confidential rendering.
     */
    @Test
    void obsoletePolicyNamesDoNotChangeDiscovery() {
        DataSource source = mock(DataSource.class);
        for (Map<String, String> obsolete : List.of(Map.<String, String>of(), Map.of("name", "legacy-db"),
                Map.of("name", " "), Map.of("name.child", "legacy-db"), Map.of("name.0", "legacy-db"))) {
            String phase = "The obsolete naming configuration is " + obsolete + ".";
            Map<String, String> values = new HashMap<>(obsolete);
            values.putAll(Map.of("enabled", "true", "query", "SELECT 'SQL_CANARY'", "query-timeout", "PT3S",
                    "type", "liveness"));
            DataSourceHealthConfig policy = DataSourceHealthConfig.create(Config.just(ConfigSources.create(values)));
            DataSourceHealthConfig expected = DataSourceHealthConfig.builder().enabled(true).query("SELECT 'SQL_CANARY'")
                    .queryTimeout(Duration.ofSeconds(3)).type(HealthCheckType.LIVENESS).build();
            assertThat(phase, policy, is(expected));
            assertThat(phase, policy.toString(), not(containsString("legacy-db")));
            assertThat(phase, policy.toString(), not(containsString("SQL_CANARY")));
            Map<String, String> ownerValues = new HashMap<>();
            values.forEach((key, value) -> ownerValues.put("health." + key, value));
            ownerValues.put("name", "logical");
            DataSourceConfig definition = DataSourceConfig.builder()
                    .config(Config.just(ConfigSources.create(ownerValues))).name("orders")
                    .provider(mock(ProviderConfig.class)).build();
            assertThat(phase, definition.health(), is(policy));
            assertThat(phase, definition.toString(), not(containsString("SQL_CANARY")));
            ServiceRegistry registry = sourceRegistry(source, "orders");
            List<HealthCheck> checks = new DataSourceHealthCheckFactory(() -> List.of(definition), registry)
                    .services().stream().map(service -> service.get()).toList();
            assertThat(phase, checks, hasSize(1));
            var check = (DataSourceHealthCheck) checks.getFirst();
            assertThat(phase, check.name(), is("orders"));
            assertThat(phase, check.prototype().query(), is(policy.query()));
            assertThat(phase, check.prototype().queryTimeout(), is(policy.queryTimeout()));
            assertThat(phase, check.type(), is(policy.type()));
            DataSourceHealthConfig nameOnly = DataSourceHealthConfig.create(Config.just(ConfigSources.create(obsolete)));
            assertThat(phase, nameOnly, is(DataSourceHealthConfig.create()));
        }
        verifyNoInteractions(source);
    }

    /**
     * Validates SQL and timeout settings before accessing the data source.
     */
    @Test
    void validatesBeforeAcquisition() {
        DataSource source = mock(DataSource.class);
        for (String sql : List.of("", "WITH x AS (SELECT 1) SELECT * FROM x", "CALL x()", "EXPLAIN SELECT 1",
                                  "SELECTED 1", "SELECTé 1", "'SELECT'", "SELECT ?", "SELECT :value", "SELECT 1;;",
                                  "SELECT 1; SELECT 2", "SELECT 1; 'x'", "SELECT /* unfinished",
                                  "# MySQL comment\nSELECT 1", "SELECT 1; # MySQL comment",
                                  "SELECT 1; /* outer /* nested */ */", "--comment\nSELECT 1")) {
            assertThrows(IllegalArgumentException.class, () -> probe(source, sql, Duration.ofSeconds(2)),
                         "The validation SQL is " + sql + ".");
        }
        for (Duration timeout : List.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofMillis(1500),
                                        Duration.ofSeconds((long) Integer.MAX_VALUE + 1))) {
            assertThrows(IllegalArgumentException.class, () -> probe(source, "SELECT 1", timeout),
                         "The timeout is " + timeout + ".");
        }
        for (String sql : List.of("SELECT 1", " /* comment */ select 1; -- end\n", "SELECT '?;:x'", "SELECT $$?;:x$$",
                                  "SELECT q'[?;:x]'", "SELECT nq'[?;:x]'", "SELECT `?`, \":x\"", "SELECT 1 /* ? */",
                                  "-- comment; ?\nSELECT 1; /* comment; ? */", "SELECT 1; --",
                                  "SELECT '#;?'; -- comment", "SELECT 1; --\tcomment; ?")) {
            try {
                probe(source, sql, Duration.ofSeconds(Integer.MAX_VALUE));
            } catch (IllegalArgumentException failure) {
                throw new AssertionError(sql, failure);
            }
        }
        assertThrows(NullPointerException.class, () -> probe(source, "", null));
        assertThrows(NullPointerException.class, () -> probe(null, "", Duration.ZERO));
        verifyNoInteractions(source);
    }

    /**
     * Rejects executable comments before acquisition while keeping ordinary comments and quoted text valid.
     */
    @Test
    void rejectsExecutableCommentsWithoutAcquisition() {
        DataSource source = mock(DataSource.class);
        for (String sql : List.of("/*! EXPLAIN */ SELECT 1", "/*!50700 EXPLAIN */ SELECT 1",
                "SELECT /*! SQL_CANARY */ 1", "SELECT 1 /*!99999 SQL_CANARY */",
                "SELECT 1; /*! SELECT 2 */", "SELECT /*! ? :secret ; */ 1")) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> DataSourceHealthCheck.builder().dataSource(source).query(sql).build(),
                    "The validation SQL is " + sql + ".");
            assertThat("The validation SQL is " + sql + ".", failure.getMessage(), not(containsString("SQL_CANARY")));
        }
        for (String sql : List.of("/* ordinary */ SELECT 1 /* ordinary */; -- ordinary\n",
                "SELECT /*+ ordinary_hint */ 1", "SELECT '/*! EXPLAIN */'", "SELECT $$/*! EXPLAIN */$$",
                "SELECT q'[/*! EXPLAIN */]'", "SELECT `/*!`, \"/*!\"")) {
            var check = DataSourceHealthCheck.builder().dataSource(source).query(sql).build();
            assertThat("The validation SQL is " + sql + ".", check.prototype().query(), is(sql));
        }
        verifyNoInteractions(source);
    }

    /**
     * Retains the supplied source and drains each fresh result without reading column values.
     */
    @Test
    void retainsActualResolvedSourceAndExecutesFreshEmptyAndNonemptyProbes() throws Exception {
        Fixture fixture = fixture();
        when(fixture.rows().next()).thenReturn(true, true, false);
        DataSourceHealthCheck probe = probe(fixture.source(), "SELECT 1;", Duration.ofSeconds(3));
        verifyNoInteractions(fixture.source());
        assertThat(probe.call().status(), is(HealthCheckResponse.Status.UP));
        assertThat(probe.call().status(), is(HealthCheckResponse.Status.UP));
        verify(fixture.source(), times(2)).getConnection();
        verify(fixture.connection(), times(2)).prepareStatement("SELECT 1");
        InOrder execution = inOrder(fixture.statement());
        for (int invocation = 0; invocation < 2; invocation++) {
            execution.verify(fixture.statement()).setQueryTimeout(3);
            execution.verify(fixture.statement()).execute();
        }
        verify(fixture.rows(), times(4)).next();
        verify(fixture.rows(), times(2)).close();
        verifyNoMoreInteractions(fixture.rows());
        verify(fixture.statement(), times(2)).close();
        verify(fixture.connection(), times(2)).close();
        noTransactionControl(fixture.connection());
    }

    /**
     * Returns DOWN for driver failures and releases every resource already acquired by the probe.
     */
    @Test
    void containsEveryInfrastructureFailureAndAttemptsCleanup() throws Exception {
        for (String fault : List.of("acquire", "mode", "prepare", "timeout", "execute", "rows", "next", "rowClose",
                                    "more", "count", "statementClose", "connectionClose", "runtime")) {
            Fixture fixture = fixture();
            SQLException failure = new SQLException("Secret SQL and credentials", "08001", 123);
            switch (fault) {
                case "acquire" -> when(fixture.source().getConnection()).thenThrow(failure);
                case "mode" -> when(fixture.connection().getAutoCommit()).thenThrow(failure);
                case "prepare" -> when(fixture.connection().prepareStatement(anyString())).thenThrow(failure);
                case "timeout" -> doThrow(failure).when(fixture.statement()).setQueryTimeout(anyInt());
                case "execute" -> when(fixture.statement().execute()).thenThrow(failure);
                case "rows" -> when(fixture.statement().getResultSet()).thenThrow(failure);
                case "next" -> when(fixture.rows().next()).thenThrow(failure);
                case "rowClose" -> doThrow(failure).when(fixture.rows()).close();
                case "more" -> when(fixture.statement().getMoreResults(anyInt())).thenThrow(failure);
                case "count" -> when(fixture.statement().getUpdateCount()).thenThrow(failure);
                case "statementClose" -> doThrow(failure).when(fixture.statement()).close();
                case "connectionClose" -> doThrow(failure).when(fixture.connection()).close();
                case "runtime" -> when(fixture.rows().next()).thenThrow(new IllegalStateException("Secret driver state."));
                default -> throw new AssertionError(fault);
            }
            HealthCheckResponse response = probe(fixture).call();
            assertThat(fault, response.status(), is(HealthCheckResponse.Status.DOWN));
            assertThat(fault, response.details(), anEmptyMap());
            if (fault.equals("timeout")) {
                verify(fixture.statement(), never()).execute();
            }
            noTransactionControl(fixture.connection());
            if (List.of("mode", "rowClose", "statementClose", "connectionClose").contains(fault)) {
                verify(fixture.connection()).abort(any());
            }
            if (List.of("timeout", "execute", "rows", "next", "rowClose", "more", "count", "statementClose", "connectionClose")
                    .contains(fault)) {
                verify(fixture.statement()).close();
            }
        }
    }

    /**
     * Rejects unsafe connection modes and drains unexpected channels without changing transaction mode.
     */
    @Test
    void rejectsUnsafeModesAndWrongChannels() throws Exception {
        for (String fault : List.of("initialMode", "finalMode", "unreadableFinalMode", "noRows",
                                    "missingRows", "extraRows", "extraCount")) {
            Fixture fixture = fixture();
            switch (fault) {
                case "initialMode" -> when(fixture.connection().getAutoCommit()).thenReturn(false);
                case "finalMode" -> when(fixture.connection().getAutoCommit()).thenReturn(true, false);
                case "unreadableFinalMode" -> when(fixture.connection().getAutoCommit()).thenReturn(true)
                        .thenThrow(new SQLException("Secret mode diagnostic."));
                case "noRows" -> when(fixture.statement().execute()).thenReturn(false);
                case "missingRows" -> when(fixture.statement().getResultSet()).thenReturn(null);
                case "extraRows" -> when(fixture.statement().getMoreResults(anyInt())).thenReturn(true, false);
                case "extraCount" -> when(fixture.statement().getUpdateCount()).thenReturn(0, -1);
                default -> throw new AssertionError(fault);
            }
            HealthCheckResponse response = probe(fixture).call();
            assertThat(fault, response.status(), is(HealthCheckResponse.Status.DOWN));
            assertThat(fault, response.details(), anEmptyMap());
            if (fault.equals("initialMode") || fault.equals("finalMode") || fault.equals("unreadableFinalMode")) {
                verify(fixture.connection()).abort(any());
            }
            noTransactionControl(fixture.connection());
        }
    }

    /**
     * Preserves a fatal cleanup error over an earlier SQL failure and still releases the connection.
     */
    @Test
    void cleanupFatalErrorTakesPrecedenceOverSqlFailure() throws Exception {
        Fixture fixture = fixture();
        when(fixture.rows().next()).thenThrow(new SQLException("Secret"));
        Error fatal = new OutOfMemoryError("fatal");
        doThrow(fatal).when(fixture.statement()).close();
        assertThat(assertThrows(OutOfMemoryError.class, () -> probe(fixture).call()), sameInstance(fatal));
        assertThat(Arrays.stream(fatal.getSuppressed()).map(Throwable::getMessage).toList(),
                   contains("The database health probe failed while executing an independent probe.",
                            "An earlier cleanup failure made the connection unsafe to reuse."));
        verify(fixture.connection()).close();
        noTransactionControl(fixture.connection());
    }

    @Test
    void fatalCleanupRetainsSanitizedResultChannelFailure() throws Exception {
        for (boolean missingRows : List.of(true, false)) {
            Fixture fixture = fixture();
            String condition;
            if (missingRows) {
                when(fixture.statement().getResultSet()).thenReturn(null);
                condition = "The statement reported a result set but returned none.";
            } else {
                // An update count after the first result set is an unexpected channel.
                when(fixture.statement().getUpdateCount()).thenReturn(1, -1);
                condition = "The statement returned an unexpected result channel.";
            }
            Error fatal = new OutOfMemoryError("fatal");
            doThrow(fatal).when(fixture.statement()).close();

            assertThat(condition, assertThrows(OutOfMemoryError.class, () -> probe(fixture).call(), condition),
                       sameInstance(fatal));
            assertThat(condition, Arrays.stream(fatal.getSuppressed()).map(Throwable::getMessage).toList(),
                       contains(condition, "An earlier cleanup failure made the connection unsafe to reuse."));
            verify(fixture.connection()).abort(any());
            verify(fixture.connection()).close();
            noTransactionControl(fixture.connection());
        }
    }

    /**
     * Preserves a fatal abort error while attempting the close fallback without transaction recovery.
     */
    @Test
    void invalidationPreservesFatalErrorsAndStillAttemptsClose() throws Exception {
        for (boolean initiallyDisabled : List.of(true, false)) {
            Fixture fixture = fixture();
            when(fixture.connection().getAutoCommit()).thenReturn(!initiallyDisabled, false);
            String condition = initiallyDisabled ? "The acquired connection has auto-commit disabled."
                    : "The connection has auto-commit disabled before release.";
            Error fatal = new OutOfMemoryError("fatal");
            doThrow(fatal).when(fixture.connection()).abort(any());
            doThrow(new SQLException("Secret close diagnostic.")).when(fixture.connection()).close();
            assertThat(condition, assertThrows(OutOfMemoryError.class, () -> probe(fixture).call(), condition),
                       sameInstance(fatal));
            assertThat(condition, Arrays.stream(fatal.getSuppressed()).map(Throwable::getMessage).toList(),
                       contains(condition, "The database health probe failed while closing an invalidated connection."));
            verify(fixture.connection()).close();
            noTransactionControl(fixture.connection());
        }
    }

    /**
     * Holds both invocations open together to prove that their connections and statements remain independent.
     */
    @Test
    void concurrentInvocationsOwnDistinctResources() throws Exception {
        Fixture first = fixture();
        Fixture second = fixture();
        when(first.source().getConnection()).thenReturn(first.connection(), second.connection());
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        for (Fixture fixture : List.of(first, second)) {
            when(fixture.statement().execute()).thenAnswer(_ -> {
                entered.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new SQLException("The coordination wait expired.");
                }
                return true;
            });
        }
        var executor = Executors.newFixedThreadPool(2);
        var probe = probe(first);
        List<Future<HealthCheckResponse>> workers = new ArrayList<>();
        Throwable primary = null;
        try {
            workers.add(executor.submit(probe::call));
            workers.add(executor.submit(probe::call));
            assertThat(entered.await(5, TimeUnit.SECONDS), is(true));
            release.countDown();
            for (int index = 0; index < workers.size(); index++) {
                assertThat("Probe " + index, workers.get(index).get(5, TimeUnit.SECONDS).status(),
                           is(HealthCheckResponse.Status.UP));
            }
            for (Fixture fixture : List.of(first, second)) {
                verify(fixture.connection()).close();
                noTransactionControl(fixture.connection());
            }
        } catch (Exception | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            finishWorkers(release, workers, executor, primary);
        }
    }

    /**
     * Reports acquisition failure before waiting for the peer and releases the successful probe independently.
     */
    @Test
    void failedConcurrentProbeDoesNotStrandItsPeer() throws Exception {
        Fixture fixture = fixture();
        when(fixture.source().getConnection()).thenThrow(new SQLException("Secret acquisition failure."))
                .thenReturn(fixture.connection());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(fixture.statement().execute()).thenAnswer(_ -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new SQLException("The coordination wait expired.");
            }
            return true;
        });
        var executor = Executors.newFixedThreadPool(2);
        var completed = new ExecutorCompletionService<HealthCheckResponse>(executor);
        DataSourceHealthCheck probe = probe(fixture);
        List<Future<HealthCheckResponse>> workers = new ArrayList<>();
        Throwable primary = null;
        try {
            workers.add(completed.submit(probe::call));
            workers.add(completed.submit(probe::call));
            Future<HealthCheckResponse> failure = completed.poll(5, TimeUnit.SECONDS);
            assertThat(failure, notNullValue());
            HealthCheckResponse response = failure.get(5, TimeUnit.SECONDS);
            assertThat(response.status(), is(HealthCheckResponse.Status.DOWN));
            assertThat(response.details(), anEmptyMap());
            assertThat(entered.await(5, TimeUnit.SECONDS), is(true));
            release.countDown();
            Future<HealthCheckResponse> success = completed.poll(5, TimeUnit.SECONDS);
            assertThat(success, notNullValue());
            assertThat(success.get(5, TimeUnit.SECONDS).status(), is(HealthCheckResponse.Status.UP));
        } catch (Exception | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            finishWorkers(release, workers, executor, primary);
        }
        verify(fixture.rows()).close();
        verify(fixture.statement()).close();
        verify(fixture.connection()).close();
        noTransactionControl(fixture.connection());
        assertThat(probe.call().status(), is(HealthCheckResponse.Status.UP));
    }

    /**
     * Verifies builder and configuration parity, redaction, and construction without acquisition.
     */
    @Test
    void defaultsConfigurationAndConfidentialRendering() {
        String query = "SELECT 'SQL_LITERAL_CANARY'";
        DataSource source = mock(DataSource.class);
        when(source.toString()).thenReturn("SOURCE_CREDENTIAL_CANARY");
        DataSourceHealthCheck defaults = DataSourceHealthCheck.builder().dataSource(source).build();
        assertThat(defaults.name(), is("DataSourceHealthCheck"));
        assertThat(defaults.path(), is(defaults.name()));
        assertThat(defaults.type(), is(HealthCheckType.READINESS));
        assertThat(defaults.prototype().query(), is("SELECT 1"));
        assertThat(defaults.prototype().queryTimeout(), is(Duration.ofSeconds(2)));
        Config config = Config.just(ConfigSources.create(Map.of("query", query, "name", "source-db",
                                                               "query-timeout", "PT3S", "type", "liveness")));
        var configured = DataSourceHealthCheck.builder().dataSource(source).config(config);
        var programmatic = DataSourceHealthCheck.builder().dataSource(source).query(query).name("source-db")
                .queryTimeout(Duration.ofSeconds(3)).type(HealthCheckType.LIVENESS);
        assertThat(configured.buildPrototype(), is(programmatic.buildPrototype()));
        for (var entry : List.of(Map.entry("Configuration", configured), Map.entry("Programmatic", programmatic))) {
            String phase = entry.getKey();
            var builder = entry.getValue();
            assertThat(phase, builder.toString(), containsString("query=****"));
            assertThat(phase, builder.toString(), containsString("dataSource=****"));
            assertThat(phase, builder.toString(), not(containsString("SQL_LITERAL_CANARY")));
            assertThat(phase, builder.toString(), not(containsString("SOURCE_CREDENTIAL_CANARY")));
            var check = builder.build();
            assertThat(phase, check.prototype().query(), is(query));
            assertThat(phase, check.prototype().dataSource(), sameInstance(source));
            assertThat(phase, check.prototype().toString(), not(containsString("SQL_LITERAL_CANARY")));
            assertThat(phase, check.prototype().toString(), not(containsString("SOURCE_CREDENTIAL_CANARY")));
        }
        assertThrows(IllegalArgumentException.class, () -> DataSourceHealthCheck.builder().dataSource(source).name(" ").build());
        assertThrows(NullPointerException.class, () -> DataSourceHealthCheck.create((DataSourceHealthCheckConfig) null));
        assertThrows(NullPointerException.class,
                     () -> DataSourceHealthCheck.create((Consumer<DataSourceHealthCheckConfig.Builder>) null));
        assertThrows(Errors.ErrorMessagesException.class, () -> DataSourceHealthCheck.builder().build());
        verifyNoInteractions(source);
    }

    /**
     * Preserves fatal error identity without attaching earlier confidential infrastructure diagnostics.
     */
    @Test
    void fatalInvalidationSanitizesEarlierFailure() throws Exception {
        Fixture fixture = fixture();
        when(fixture.connection().getAutoCommit()).thenThrow(new SQLException("SQL_CREDENTIAL_CANARY", "SECRET", 123));
        Error fatal = new OutOfMemoryError("fatal");
        doThrow(fatal).when(fixture.connection()).abort(any());
        assertThat(assertThrows(OutOfMemoryError.class, () -> probe(fixture).call()), sameInstance(fatal));
        assertThat(fatal.getSuppressed().length, is(1));
        assertThat(fatal.getSuppressed()[0].toString(), not(containsString("SQL_CREDENTIAL_CANARY")));
        assertThat(fatal.getSuppressed()[0].getCause(), is((Throwable) null));
        verify(fixture.connection()).close();
        noTransactionControl(fixture.connection());
    }

    /**
     * Avoids resolving data source services when discovery is disabled or absent.
     */
    @Test
    void disabledDiscoveryDoesNotResolveSources() {
        ServiceRegistry registry = mock(ServiceRegistry.class);
        for (Map<String, String> values : List.of(Map.<String, String>of(),
                Map.of("data.sources.sql.0.health.enabled", "false"),
                Map.of("data.sources.sql.0.health-check.enabled", "true"),
                Map.of("data.sources.sql.provider.hikari.url", "unused", "data.sources.sql.health.enabled", "false"))) {
            var factory = new DataSourceHealthCheckFactory(() -> configurations(Config.just(ConfigSources.create(values))),
                    registry);
            assertThat("Discovery must remain disabled for configuration " + values + ".", factory.services(), empty());
        }
        Config invalid = mock(Config.class);
        when(invalid.get("data.sources.sql")).thenThrow(new ConfigException("CONFIG_CANARY"));
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> new DataSourceHealthCheckFactory(() -> configurations(invalid), registry).services());
        assertThat(failure.getMessage(), not(containsString("CONFIG_CANARY")));
        assertThat(failure.getCause(), is((Throwable) null));
        verifyNoInteractions(registry);
    }

    /**
     * Uses the selected source with an independent health policy in both data source configuration forms.
     */
    @Test
    void listAndSingleSourceDefinitionsBindEffectiveServices() {
        DataSource source = mock(DataSource.class);
        ServiceRegistry registry = sourceRegistry(source, "orders");
        ServiceRegistry missing = mock(ServiceRegistry.class);
        when(missing.first(DataSource.class, Qualifier.createNamed("orders"))).thenReturn(Optional.empty());
        for (boolean single : List.of(false, true)) {
            String prefix = single ? "data.sources.sql" : "data.sources.sql.0";
            Map<String, String> values = new HashMap<>();
            values.put(prefix + ".name", "orders");
            values.put(prefix + ".health.enabled", "true");
            values.put(prefix + ".health.query", "SELECT 2");
            values.put(prefix + ".health.name", "source-db");
            values.put(prefix + ".health.type", "liveness");
            values.put(prefix + ".provider.hikari.url", "unused");
            values.put(prefix + ".provider.hikari.connection-test-query", "SELECT 3");
            Config config = Config.just(ConfigSources.create(values));
            assertThrows(IllegalStateException.class,
                         () -> new DataSourceHealthCheckFactory(() -> configurations(config), missing).services(),
                         "The source configuration path is " + prefix + ".");
            var services = new DataSourceHealthCheckFactory(() -> configurations(config), registry).services();
            assertThat("The source configuration path is " + prefix + ".", services, hasSize(1));
            assertThat("The source configuration path is " + prefix + ".", services.getFirst().qualifiers(), empty());
            var check = (DataSourceHealthCheck) services.getFirst().get();
            assertThat("The source configuration path is " + prefix + ".", check.name(), is("orders"));
            assertThat("The source configuration path is " + prefix + ".", check.type(), is(HealthCheckType.LIVENESS));
            assertThat("The source configuration path is " + prefix + ".", check.prototype().query(), is("SELECT 2"));
            assertThat("The source configuration path is " + prefix + ".", check.prototype().dataSource(), sameInstance(source));
        }
        verifyNoInteractions(source);
        Config invalid = Config.just(ConfigSources.create(Map.of("data.sources.sql.0.name", "orders",
                "data.sources.sql.0.health.enabled", "true",
                "data.sources.sql.0.health.query-timeout", "CONFIG_CANARY")));
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> new DataSourceHealthCheckFactory(() -> configurations(invalid), registry).services());
        assertThat(failure.getMessage(), not(containsString("CONFIG_CANARY")));
        assertThat(failure.getCause(), is((Throwable) null));
        verifyNoInteractions(source);
    }

    /**
     * Uses the preferred definition policy while retaining registration names and the effective source.
     */
    @Test
    void preferredDefinitionsRetainResourceNamesAndIndependentPolicies() {
        ProviderConfig provider = mock(ProviderConfig.class);
        DataSourceConfig preferred = DataSourceConfig.builder().name("orders").provider(provider)
                .health(health -> health.enabled(true).query("SELECT 2")).build();
        DataSourceConfig shadowed = DataSourceConfig.builder().name("orders").provider(provider)
                .health(health -> health.enabled(true).query("UPDATE invalid")).build();
        DataSourceConfig other = DataSourceConfig.builder().name("other").provider(provider)
                .health(health -> health.enabled(true)).build();
        DataSource source = mock(DataSource.class);
        ServiceRegistry registry = sourceRegistry(source, "orders", "other");
        var checks = new DataSourceHealthCheckFactory(() -> List.of(preferred, shadowed, other), registry)
                .services();
        assertThat(checks, hasSize(2));
        assertThat(checks.get(0).get().name(), is("orders"));
        assertThat(checks.get(1).get().name(), is("other"));
        assertThat(((DataSourceHealthCheck) checks.get(0).get()).prototype().query(), is("SELECT 2"));
        assertThat(((DataSourceHealthCheck) checks.get(1).get()).prototype().query(), is("SELECT 1"));
        DataSourceConfig disabled = DataSourceConfig.builder(preferred).health(DataSourceHealthConfig.create()).build();
        ServiceRegistry unresolved = mock(ServiceRegistry.class);
        assertThat(new DataSourceHealthCheckFactory(() -> List.of(disabled, shadowed), unresolved).services(), empty());
        verifyNoInteractions(unresolved);
        for (DataSourceHealthConfig invalid : List.of(
                DataSourceHealthConfig.builder().enabled(true).query("UPDATE invalid").build(),
                DataSourceHealthConfig.builder().enabled(true).query("/*!50700 EXPLAIN */ SELECT 1").build(),
                DataSourceHealthConfig.builder().enabled(true).queryTimeout(Duration.ZERO).build())) {
            String phase = "The policy query is " + invalid.query()
                    + " and the timeout is " + invalid.queryTimeout() + ".";
            DataSourceConfig definition = DataSourceConfig.builder(preferred).health(invalid).build();
            assertThrows(IllegalArgumentException.class,
                         () -> new DataSourceHealthCheckFactory(() -> List.of(definition), registry).services(), phase);
        }
        verifyNoInteractions(source);
    }

    /**
     * Resolves only enabled names and conceals provider initialization failures without intercepting fatal errors.
     */
    @Test
    void namedDiscoveryIsGatedAndSanitizesInitializationFailures() {
        ProviderConfig provider = mock(ProviderConfig.class);
        DataSourceConfig disabled = DataSourceConfig.builder().name("unused").provider(provider).build();
        DataSourceConfig enabled = DataSourceConfig.builder().name("orders").provider(provider)
                .health(health -> health.enabled(true)).build();
        DataSource source = mock(DataSource.class);
        ServiceRegistry registry = sourceRegistry(source, "orders");
        var factory = new DataSourceHealthCheckFactory(() -> List.of(disabled, enabled), registry);
        assertThat(factory.services(), hasSize(1));
        verify(registry).first(DataSource.class, Qualifier.createNamed("orders"));
        verifyNoMoreInteractions(registry);
        when(registry.first(DataSource.class, Qualifier.createNamed("orders")))
                .thenThrow(new IllegalArgumentException("PROVIDER_SECRET_CANARY"));
        IllegalStateException failure = assertThrows(IllegalStateException.class, factory::services);
        assertThat(failure.getMessage(), is("The data source for the health check could not be resolved."));
        assertThat(failure.getCause(), is((Throwable) null));
        LinkageError fatal = new LinkageError("FATAL_CANARY");
        doThrow(fatal).when(registry).first(DataSource.class, Qualifier.createNamed("orders"));
        assertThat(assertThrows(LinkageError.class, factory::services), sameInstance(fatal));
        verifyNoInteractions(source);
    }

    /**
     * Keeps identical source names isolated across live registries without a client runtime.
     */
    @Test
    void registryDiscoveryRetainsItsOwningSource() throws Exception {
        Fixture healthy = fixture();
        DataSource broken = mock(DataSource.class);
        when(broken.getConnection()).thenThrow(new SQLException("SECRET_SQL_CREDENTIAL"));
        Config config = Config.just(ConfigSources.create(Map.of("data.sources.sql.0.name", "orders",
                "data.sources.sql.0.health.enabled", "true", "data.sources.sql.0.health.name", "source-db")));
        var first = registry(config, healthy.source());
        var second = registry(config, broken);
        try {
            HealthCheck a = first.registry().all(HealthCheck.class).getFirst();
            HealthCheck b = second.registry().all(HealthCheck.class).getFirst();
            verifyNoInteractions(healthy.source(), broken);
            assertThat(a.call().status(), is(HealthCheckResponse.Status.UP));
            assertThat(b.call().status(), is(HealthCheckResponse.Status.DOWN));
            GlobalServiceRegistry.registry(first.registry());
            assertThrows(ServiceRegistryException.class, () -> Services.setNamed(DataSource.class, broken, "orders"));
            assertThat(a.call().status(), is(HealthCheckResponse.Status.UP));
            noTransactionControl(healthy.connection());
        } finally {
            try {
                first.shutdown();
            } finally {
                second.shutdown();
            }
        }
    }

    /**
     * Replaces datasource configuration independently of the raw source and keeps disabled policy ahead of source access.
     */
    @Test
    void selectedDatasourceConfigurationOwnsHealthPolicy() {
        for (boolean enabled : List.of(false, true)) {
            String phase = "The health enabled setting is " + enabled + ".";
            DataSource source = mock(DataSource.class);
            var manager = ServiceRegistryManager.create(ServiceRegistryConfig.builder()
                    .discoverServices(false).discoverServicesFromServiceLoader(false)
                    .addServiceDescriptor(DataSourceHealthCheckFactory__ServiceDescriptor.INSTANCE)
                    .addServiceDescriptor(DataSourceHealthCheckTest_Sources__ServiceDescriptor.INSTANCE)
                    .addServiceDescriptor(DataSourceConfigFactory__ServiceDescriptor.INSTANCE).build());
            GlobalServiceRegistry.registry(manager.registry());
            try {
                Services.set(Config.class, Config.just(ConfigSources.create(Map.of(
                        "data.sources.sql.0.name", "orders", "data.sources.sql.0.health.enabled", Boolean.toString(!enabled),
                        "data.sources.sql.0.health.query", "UPDATE invalid"))));
                Services.set(DataSourceConfig.class, DataSourceConfig.builder().name("orders")
                        .provider(mock(ProviderConfig.class))
                        .health(health -> health.enabled(enabled).query("SELECT 2")).build());
                // Disabled source policy needs no source registration at all.
                if (enabled) {
                    Services.setNamed(DataSource.class, source, "orders");
                }
                List<HealthCheck> checks = manager.registry().all(HealthCheck.class);
                assertThat("The data source health enabled setting is " + enabled + ".", checks, hasSize(enabled ? 1 : 0));
                if (enabled) {
                    var check = (DataSourceHealthCheck) checks.getFirst();
                    assertThat(phase, check.name(), is("orders"));
                    assertThat(phase, check.prototype().query(), is("SELECT 2"));
                    assertThat(phase, check.prototype().dataSource(), sameInstance(source));
                }
                verifyNoInteractions(source);
            } finally {
                manager.shutdown();
            }
        }
    }

    private static void finishWorkers(CountDownLatch release,
                                      List<Future<HealthCheckResponse>> workers,
                                      ExecutorService executor,
                                      Throwable primary) throws InterruptedException {
        try {
            release.countDown();
            workers.forEach(worker -> worker.cancel(true));
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS), is(true));
        } catch (InterruptedException | RuntimeException | Error failure) {
            if (primary == null) {
                throw failure;
            }
            if (primary != failure) {
                primary.addSuppressed(failure);
            }
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static ServiceRegistry sourceRegistry(DataSource source, String... names) {
        ServiceRegistry registry = mock(ServiceRegistry.class);
        for (String name : names) {
            when(registry.first(DataSource.class, Qualifier.createNamed(name))).thenReturn(Optional.of(source));
        }
        return registry;
    }

    private static List<DataSourceConfig> configurations(Config config) {
        Config sources = config.get("data.sources.sql");
        List<Config> definitions = sources.get("provider").exists() ? List.of(sources) : sources.asNodeList().orElse(List.of());
        return definitions.stream()
                .map(definition -> DataSourceConfig.builder().config(definition).provider(mock(ProviderConfig.class)).build())
                .toList();
    }

    private static ServiceRegistryManager registry(Config config, DataSource source) {
        var manager = ServiceRegistryManager.create(ServiceRegistryConfig.builder()
                .discoverServices(false)
                .discoverServicesFromServiceLoader(false)
                .addServiceDescriptor(DataSourceHealthCheckFactory__ServiceDescriptor.INSTANCE)
                .addServiceDescriptor(DataSourceHealthCheckTest_Sources__ServiceDescriptor.INSTANCE)
                .build());
        GlobalServiceRegistry.registry(manager.registry());
        Services.set(DataSourceConfig.class, configurations(config).getFirst());
        Services.setNamed(DataSource.class, source, "orders");
        return manager;
    }

    private static DataSourceHealthCheck probe(DataSource source, String query, Duration timeout) {
        return DataSourceHealthCheck.builder()
                .dataSource(source).query(query).queryTimeout(timeout).build();
    }

    private static DataSourceHealthCheck probe(Fixture fixture) {
        return probe(fixture.source(), "SELECT 1", Duration.ofSeconds(2));
    }

    private static void noTransactionControl(Connection connection) throws Exception {
        verify(connection, never()).setAutoCommit(anyBoolean());
        verify(connection, never()).commit();
        verify(connection, never()).rollback();
    }

    private static Fixture fixture() throws Exception {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        return new Fixture(source, connection, statement, rows);
    }

    @Service.Singleton
    @Service.Named("orders")
    static class Sources implements Supplier<DataSource> {
        @Override
        public DataSource get() {
            throw new AssertionError("The test must supply its application data source.");
        }
    }

    private record Fixture(DataSource source, Connection connection, PreparedStatement statement, ResultSet rows) {
    }
}
