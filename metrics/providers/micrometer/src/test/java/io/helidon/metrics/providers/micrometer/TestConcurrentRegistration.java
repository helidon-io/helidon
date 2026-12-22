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
package io.helidon.metrics.providers.micrometer;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import io.helidon.config.Config;
import io.helidon.metrics.api.Counter;
import io.helidon.metrics.api.Gauge;
import io.helidon.metrics.api.Meter;
import io.helidon.metrics.api.MeterRegistry;
import io.helidon.metrics.api.MetricsConfig;
import io.helidon.metrics.api.MetricsFactory;
import io.helidon.metrics.api.Timer;

import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TestConcurrentRegistration {

    private static final AtomicReference<Function<io.micrometer.core.instrument.Meter.Id, MeterFilterReply>> FILTER_HOOK =
            new AtomicReference<>();
    private static MicrometerMetricsFactoryProvider provider;

    private boolean deadlocked;

    @BeforeAll
    static void installGateFilter() {
        provider = new MicrometerMetricsFactoryProvider();
        io.micrometer.core.instrument.Metrics.globalRegistry.config().meterFilter(new MeterFilter() {
            @Override
            public MeterFilterReply accept(io.micrometer.core.instrument.Meter.Id id) {
                Function<io.micrometer.core.instrument.Meter.Id, MeterFilterReply> hook = FILTER_HOOK.get();
                if (hook != null) {
                    return hook.apply(id);
                }
                return MeterFilterReply.NEUTRAL;
            }
        });
    }

    @BeforeEach
    void setUp() {
        deadlocked = false;
        FILTER_HOOK.set(null);
        provider.close();
        MicrometerMetricsTestsJunitExtension.clear();
    }

    @AfterEach
    void tearDown() {
        FILTER_HOOK.set(null);
        if (!deadlocked) {
            provider.close();
            MicrometerMetricsTestsJunitExtension.clear();
        }
    }

    @Test
    void testConcurrentRegistrationAcrossRegistriesNoDeadlock() throws Exception {
        MetricsConfig config = configWithoutDuplicateWarnings();
        MetricsFactory factory = provider.create(Config.empty(), config, List.of());
        MeterRegistry registryA = factory.createMeterRegistry(config);
        MeterRegistry registryB = factory.createMeterRegistry(config);

        assertNoLockInversion(
                "crossRegistryA",
                () -> registryA.getOrCreate(Counter.builder("crossRegistryA")),
                () -> registryB.getOrCreate(Counter.builder("crossRegistryB")));

        assertThat("Counter A visible in registry A",
                   registryA.counter("crossRegistryA", List.of()).isPresent(), is(true));
        assertThat("Counter B visible in registry B",
                   registryB.counter("crossRegistryB", List.of()).isPresent(), is(true));
        assertThat("Counter A visible in registry B",
                   registryB.counter("crossRegistryA", List.of()).isPresent(), is(true));
        assertThat("Counter B visible in registry A",
                   registryA.counter("crossRegistryB", List.of()).isPresent(), is(true));
    }

    @Test
    void testConcurrentRegistrationAcrossFactoriesNoDeadlock() throws Exception {
        MetricsConfig config = configWithoutDuplicateWarnings();
        MetricsFactory factoryA = provider.create(Config.empty(), config, List.of());
        MetricsFactory factoryB = provider.create(Config.empty(), config, List.of());
        MeterRegistry registryA = factoryA.createMeterRegistry(config);
        MeterRegistry registryB = factoryB.createMeterRegistry(config);

        assertNoLockInversion(
                "crossFactoryA",
                () -> registryA.getOrCreate(Counter.builder("crossFactoryA")),
                () -> registryB.getOrCreate(Counter.builder("crossFactoryB")));

        assertThat("Counter A visible in factory A",
                   registryA.counter("crossFactoryA", List.of()).isPresent(), is(true));
        assertThat("Counter B visible in factory B",
                   registryB.counter("crossFactoryB", List.of()).isPresent(), is(true));
    }

    @Test
    void testConcurrentHelidonAndDirectMicrometerRegistrationNoDeadlock() throws Exception {
        MetricsConfig config = configWithoutDuplicateWarnings();
        MetricsFactory factory = provider.create(Config.empty(), config, List.of());
        MeterRegistry helidonRegistry = factory.createMeterRegistry(config);
        io.micrometer.core.instrument.MeterRegistry nativeRegistry =
                helidonRegistry.unwrap(io.micrometer.core.instrument.MeterRegistry.class);

        assertNoLockInversion(
                "directNativeCounter",
                () -> nativeRegistry.counter("directNativeCounter", "scope", "application"),
                () -> helidonRegistry.getOrCreate(Counter.builder("helidonSideCounter")));

        assertThat("Direct counter wrapped in Helidon registry",
                   helidonRegistry.counter("directNativeCounter", List.of()).isPresent(), is(true));
        assertThat("Helidon counter registered",
                   helidonRegistry.counter("helidonSideCounter", List.of()).isPresent(), is(true));
    }

    @Test
    void testConcurrentRegistrationAndRemovalAcrossRegistriesNoDeadlock() throws Exception {
        MetricsConfig config = configWithoutDuplicateWarnings();
        MetricsFactory factory = provider.create(Config.empty(), config, List.of());
        MeterRegistry registryA = factory.createMeterRegistry(config);
        MeterRegistry registryB = factory.createMeterRegistry(config);

        AtomicInteger removeNotifications = new AtomicInteger();
        registryB.onMeterRemoved(m -> removeNotifications.incrementAndGet());

        Counter existing = registryB.getOrCreate(Counter.builder("removableCounter"));
        assertThat(existing, is(notNullValue()));

        assertNoLockInversion(
                "registerWhileRemoving",
                () -> registryA.getOrCreate(Counter.builder("registerWhileRemoving")),
                () -> registryB.remove(existing));

        assertThat("Newly registered counter present",
                   registryA.counter("registerWhileRemoving", List.of()).isPresent(), is(true));
        assertThat("Removed counter deleted",
                   registryB.isDeleted(existing), is(true));
        assertThat("Removed counter absent from registry B",
                   registryB.counter("removableCounter", List.of()).isEmpty(), is(true));
        assertThat("Remove listener fired exactly once",
                   removeNotifications.get(), is(1));
    }

    @Test
    void testConcurrentCloseAndRegistrationAcrossRegistriesNoDeadlock() throws Exception {
        MetricsConfig config = configWithoutDuplicateWarnings();
        MetricsFactory factory = provider.create(Config.empty(), config, List.of());
        MeterRegistry registryA = factory.createMeterRegistry(config);
        MeterRegistry registryB = factory.createMeterRegistry(config);

        registryB.getOrCreate(Counter.builder("preCloseCounter"));

        assertNoLockInversion(
                "registerWhileClosing",
                () -> registryA.getOrCreate(Counter.builder("registerWhileClosing")),
                registryB::close);

        assertThat("Counter registered on open registry",
                   registryA.counter("registerWhileClosing", List.of()).isPresent(), is(true));
        assertThat("Closed registry cleared",
                   registryB.meters().isEmpty(), is(true));
    }

    @Test
    void testNestedRegistrationInOnMeterAddedPreservesBothBuilders() {
        MetricsConfig config = configWithoutDuplicateWarnings();
        MetricsFactory factory = provider.create(Config.empty(), config, List.of());
        MeterRegistry registry = factory.createMeterRegistry(config);
        AtomicReference<Timer> nestedTimerRef = new AtomicReference<>();

        registry.onMeterAdded(meter -> {
            if ("outerTimer".equals(meter.id().name())) {
                Timer nested = registry.getOrCreate(
                        Timer.builder("innerTimer").baseUnit(Meter.BaseUnits.MICROSECONDS));
                nestedTimerRef.set(nested);
            }
        });

        Timer outer = registry.getOrCreate(Timer.builder("outerTimer").baseUnit(Meter.BaseUnits.MILLISECONDS));
        Timer inner = nestedTimerRef.get();

        assertThat("Outer timer preserves baseUnit", outer.baseUnit(), is(Optional.of("MILLISECONDS")));
        assertThat("Inner timer created", inner, is(notNullValue()));
        assertThat("Inner timer preserves baseUnit", inner.baseUnit(), is(Optional.of("MICROSECONDS")));
    }

    @Test
    void testRegistrationExceptionCleansPendingState() {
        MetricsConfig config = configWithoutDuplicateWarnings();
        MetricsFactory factory = provider.create(Config.empty(), config, List.of());
        MeterRegistry registry = factory.createMeterRegistry(config);

        FILTER_HOOK.set(id -> {
            if ("failingCounter".equals(id.getName())) {
                throw new IllegalStateException("Injected filter failure");
            }
            return MeterFilterReply.NEUTRAL;
        });

        assertThrows(IllegalStateException.class,
                     () -> registry.getOrCreate(Counter.builder("failingCounter")));

        FILTER_HOOK.set(null);
        Timer healthy = registry.getOrCreate(Timer.builder("healthyAfterFailure")
                                                     .baseUnit(Meter.BaseUnits.MILLISECONDS));
        assertThat("Subsequent registration preserves builder metadata",
                   healthy.baseUnit(), is(Optional.of("MILLISECONDS")));
    }

    @Test
    void testDeniedMeterIsNotRecordedInWrapperMaps() {
        MetricsConfig config = configWithoutDuplicateWarnings();
        MetricsFactory factory = provider.create(Config.empty(), config, List.of());
        MeterRegistry registry = factory.createMeterRegistry(config);

        FILTER_HOOK.set(id -> "deniedCounter".equals(id.getName())
                ? MeterFilterReply.DENY
                : MeterFilterReply.NEUTRAL);

        Counter denied = registry.getOrCreate(Counter.builder("deniedCounter"));
        assertThat("Denied counter returned", denied, is(notNullValue()));
        assertThat("Denied counter not stored in registry",
                   registry.counter("deniedCounter", List.of()).isEmpty(), is(true));
    }

    @Test
    void testConcurrentSameMeterRegistrationPreservesSingleWrapperAndMetadata() throws Exception {
        MetricsConfig config = configWithoutDuplicateWarnings();
        MetricsFactory factory = provider.create(Config.empty(), config, List.of());
        MeterRegistry registry = factory.createMeterRegistry(config);

        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Timer[] timers = new Timer[threads];
        @SuppressWarnings("unchecked")
        Gauge<Integer>[] gauges = new Gauge[threads];

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    start.await();
                    timers[idx] = registry.getOrCreate(Timer.builder("sharedTimer").baseUnit(Meter.BaseUnits.MILLISECONDS));
                    gauges[idx] = registry.getOrCreate(Gauge.builder("sharedGauge", () -> 42));
                } catch (Throwable t) {
                    error.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        assertThat("Concurrent same-meter workers completed",
                   done.await(5, TimeUnit.SECONDS), is(true));
        if (error.get() != null) {
            throw new AssertionError("Concurrent same-meter registration failed", error.get());
        }

        Timer firstTimer = timers[0];
        Gauge<Integer> firstGauge = gauges[0];
        assertThat(firstTimer.baseUnit(), is(Optional.of("MILLISECONDS")));
        assertThat(firstGauge.value(), is(42));
        for (int i = 1; i < threads; i++) {
            assertThat("Same Timer wrapper instance", timers[i], is(sameInstance(firstTimer)));
            assertThat("Same Gauge wrapper instance", gauges[i], is(sameInstance(firstGauge)));
        }
    }

    @Test
    void testConcurrentGetOrCreateAndRemoveSameMeterLeavesNoZombie() throws Exception {
        MetricsConfig config = configWithoutDuplicateWarnings();
        MetricsFactory factory = provider.create(Config.empty(), config, List.of());
        MeterRegistry registry = factory.createMeterRegistry(config);

        int iterations = 150;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(3);
        AtomicReference<Throwable> error = new AtomicReference<>();

        Runnable registrar = () -> {
            try {
                start.await();
                for (int i = 0; i < iterations; i++) {
                    Counter counter = registry.getOrCreate(Counter.builder("churnCounter"));
                    counter.increment();
                }
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            } finally {
                done.countDown();
            }
        };

        Runnable remover = () -> {
            try {
                start.await();
                for (int i = 0; i < iterations; i++) {
                    registry.remove("churnCounter", List.of());
                }
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            } finally {
                done.countDown();
            }
        };

        Thread.ofPlatform().daemon().start(registrar);
        Thread.ofPlatform().daemon().start(registrar);
        Thread.ofPlatform().daemon().start(remover);

        start.countDown();
        assertThat("Churn workers completed", done.await(10, TimeUnit.SECONDS), is(true));
        if (error.get() != null) {
            throw new AssertionError("Concurrent getOrCreate/remove failed", error.get());
        }

        // Remove any remaining meter and verify a fresh registration creates a live counter backed by Micrometer.
        registry.remove("churnCounter", List.of());
        Counter fresh = registry.getOrCreate(Counter.builder("churnCounter"));
        fresh.increment(3);
        io.micrometer.core.instrument.Counter nativeCounter =
                io.micrometer.core.instrument.Metrics.globalRegistry.find("churnCounter").counter();
        assertThat("Fresh counter is present in Micrometer", nativeCounter, is(notNullValue()));
        assertThat("Fresh counter backed by live Micrometer counter",
                   fresh.unwrap(io.micrometer.core.instrument.Counter.class), is(sameInstance(nativeCounter)));
        assertThat("Fresh counter count visible natively", nativeCounter.count(), is(3.0));
    }

    @Test
    void testMultiRegistryVirtualThreadStressRegistration() throws Exception {
        MetricsConfig config = configWithoutDuplicateWarnings();
        MetricsFactory factory = provider.create(Config.empty(), config, List.of());
        int workerCount = 6;
        int metersPerWorker = 40;
        List<MeterRegistry> registries = new ArrayList<>();
        for (int i = 0; i < workerCount; i++) {
            registries.add(factory.createMeterRegistry(config));
        }

        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(workerCount);
        AtomicReference<Throwable> error = new AtomicReference<>();

        for (int w = 0; w < workerCount; w++) {
            final int workerId = w;
            final MeterRegistry reg = registries.get(w);
            Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    for (int m = 0; m < metersPerWorker; m++) {
                        Counter counter = reg.getOrCreate(Counter.builder("vt_stress_" + workerId + "_" + m));
                        counter.increment();
                    }
                } catch (Throwable t) {
                    error.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        assertThat("Virtual-thread stress workers completed",
                   done.await(10, TimeUnit.SECONDS), is(true));
        if (error.get() != null) {
            throw new AssertionError("Virtual-thread stress registration failed", error.get());
        }

        for (int w = 0; w < workerCount; w++) {
            for (int m = 0; m < metersPerWorker; m++) {
                String name = "vt_stress_" + w + "_" + m;
                Optional<Counter> found = registries.get(w).counter(name, List.of());
                assertThat("Missing counter " + name, found.isPresent(), is(true));
                assertThat("Counter value for " + name, found.get().count(), is(1L));
            }
        }
    }

    private static MetricsConfig configWithoutDuplicateWarnings() {
        return MetricsConfig.builder()
                .warnOnMultipleRegistries(false)
                .build();
    }

    private void assertNoLockInversion(String gatedMeterName,
                                       Runnable threadAAction,
                                       Runnable threadBAction) throws Exception {
        CountDownLatch threadAInMeterMapLock = new CountDownLatch(1);
        CountDownLatch releaseThreadA = new CountDownLatch(1);
        CountDownLatch threadADone = new CountDownLatch(1);
        CountDownLatch threadBDone = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();

        FILTER_HOOK.set(id -> {
            if (gatedMeterName.equals(id.getName())) {
                threadAInMeterMapLock.countDown();
                try {
                    releaseThreadA.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return MeterFilterReply.NEUTRAL;
        });

        Thread threadA = Thread.ofPlatform().daemon().name("reg-worker-A").start(() -> {
            try {
                threadAAction.run();
            } catch (Throwable t) {
                error.compareAndSet(null, t);
            } finally {
                threadADone.countDown();
            }
        });

        Thread threadB;
        try {
            assertThat("Thread A reached Micrometer MeterFilter inside meterMapLock",
                       threadAInMeterMapLock.await(5, TimeUnit.SECONDS), is(true));

            threadB = Thread.ofPlatform().daemon().name("reg-worker-B").start(() -> {
                try {
                    threadBAction.run();
                } catch (Throwable t) {
                    error.compareAndSet(null, t);
                } finally {
                    threadBDone.countDown();
                }
            });

            // Wait until Thread B is blocked on Micrometer's meterMapLock (or has finished).
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline
                    && threadB.isAlive()
                    && threadB.getState() != Thread.State.BLOCKED) {
                Thread.sleep(5);
            }
        } finally {
            releaseThreadA.countDown();
        }

        boolean aFinished = threadADone.await(5, TimeUnit.SECONDS);
        boolean bFinished = threadBDone.await(5, TimeUnit.SECONDS);
        if (!aFinished || !bFinished) {
            deadlocked = true;
            ThreadMXBean mxBean = ManagementFactory.getThreadMXBean();
            long[] deadlockedIds = mxBean.findDeadlockedThreads();
            throw new AssertionError("Concurrent registration did not complete (aFinished=" + aFinished
                                             + ", bFinished=" + bFinished
                                             + ", deadlockedThreads="
                                             + (deadlockedIds == null ? 0 : deadlockedIds.length)
                                             + ", threadA=" + threadA.getState()
                                             + ", threadB=" + threadB.getState() + ")");
        }
        if (error.get() != null) {
            throw new AssertionError("Worker threw unexpected exception", error.get());
        }
    }
}
