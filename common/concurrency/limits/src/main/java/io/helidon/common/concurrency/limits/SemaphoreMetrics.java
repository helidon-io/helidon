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

package io.helidon.common.concurrency.limits;

import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.concurrency.limits.LimitAlgorithm.Outcome;
import io.helidon.metrics.api.MeterRegistry;
import io.helidon.metrics.api.MetricsFactory;
import io.helidon.metrics.api.Tag;
import io.helidon.metrics.api.Timer;
import io.helidon.service.registry.Service;
import io.helidon.service.registry.Services;

class SemaphoreMetrics {
    private final boolean enableMetrics;
    private final Semaphore semaphore;
    private final String name;
    private final AtomicInteger rejectedRequests;
    private final AtomicInteger concurrentRequests;

    // set from a thread that may not be the same that uses them, must be volatile
    private volatile Timer rttTimer;
    private volatile Timer queueWaitTimer;

    SemaphoreMetrics(boolean enableMetrics,
                     Semaphore semaphore,
                     String name,
                     AtomicInteger concurrentRequests,
                     AtomicInteger rejectedRequests) {
        this.enableMetrics = enableMetrics;
        this.semaphore = semaphore;
        this.name = name;
        this.rejectedRequests = rejectedRequests;
        this.concurrentRequests = concurrentRequests;
    }

    void init(Limit.InitializationContext context) {
        if (!enableMetrics) {
            return;
        }

        MeterRegistry registry = context.meterRegistry()
                .orElseGet(() -> Services.get(MeterRegistry.class));
        init(registry, context);
    }

    private void init(MeterRegistry meterRegistry, Limit.InitializationContext context) {
        register(meterRegistry.metricsFactory(), meterRegistry, context.metricTags());
    }

    void init(String originName) {
        if (!enableMetrics) {
            // do not access a metrics factory when metrics are not enabled
            return;
        }

        MeterRegistry registry = Services.get(MeterRegistry.class);
        init(registry, Limit.InitializationContext.create(originName, legacySocketTags(originName, registry.metricsFactory())));
    }

    boolean enabled() {
        return enableMetrics;
    }

    static List<Tag> legacySocketTags(String originName) {
        return legacySocketTags(originName, Services.get(MetricsFactory.class));
    }

    private static List<Tag> legacySocketTags(String originName, MetricsFactory metricsFactory) {
        if (originName.equals(Service.Named.DEFAULT_NAME)) {
            return List.of();
        }
        return List.of(metricsFactory.tagCreate("socketName", originName));
    }

    void register(MetricsFactory metricsFactory, MeterRegistry meterRegistry, List<Tag> tags) {
        if (semaphore != null) {
            meterRegistry.getOrCreate(metricsFactory.gaugeBuilder(name + "_queue_length", semaphore::getQueueLength)
                                              .tags(tags)
                                              .origin(SemaphoreMetrics.class.getName()));
        }

        meterRegistry.getOrCreate(metricsFactory.gaugeBuilder(name + "_concurrent_requests", concurrentRequests::get)
                                          .tags(tags)
                                          .origin(SemaphoreMetrics.class.getName()));

        meterRegistry.getOrCreate(metricsFactory.gaugeBuilder(name + "_rejected_requests", rejectedRequests::get)
                                          .tags(tags)
                                          .origin(SemaphoreMetrics.class.getName()));

        rttTimer = meterRegistry.getOrCreate(metricsFactory.timerBuilder(name + "_rtt")
                                                     .baseUnit(Timer.BaseUnits.MILLISECONDS)
                                                     .tags(tags)
                                                     .origin(SemaphoreMetrics.class.getName()));

        queueWaitTimer = meterRegistry.getOrCreate(metricsFactory.timerBuilder(name + "_queue_wait_time")
                                                           .baseUnit(Timer.BaseUnits.MILLISECONDS)
                                                           .tags(tags)
                                                           .origin(SemaphoreMetrics.class.getName()));
    }

    /**
     * Updates the round-trip time (RTT) metric with the elapsed time between the specified start and end times.
     * <p>
     * The RTT is calculated as the difference between the end time and the start time. If the timer is not null,
     * the RTT is recorded using the {@link io.helidon.metrics.api.Timer#record(long, java.util.concurrent.TimeUnit)} method with
     * the {@link java.util.concurrent.TimeUnit#NANOSECONDS} unit.
     *
     * @param startTime the start time of the operation in nanoseconds
     * @param endTime   the end time of the operation in nanoseconds
     */
    void updateRtt(long startTime, long endTime) {
        if (rttTimer == null) {
            return;
        }
        long rtt = endTime - startTime;
        rttTimer.record(rtt, TimeUnit.NANOSECONDS);
    }

    void updateRtt(long delta) {
        if (rttTimer == null) {
            return;
        }

        rttTimer.record(delta, TimeUnit.NANOSECONDS);
    }

    void recordQueuedOutcome(Outcome outcome) {
        if (outcome.disposition() == Outcome.Disposition.REJECTED) {
            rejectedRequests.incrementAndGet();
        } else if (queueWaitTimer != null && outcome instanceof Outcome.Deferred queued) {
            queueWaitTimer.record(queued.waitEndNanoTime() - queued.waitStartNanoTime(), TimeUnit.NANOSECONDS);
        }
    }
}
