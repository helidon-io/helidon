/*
 * Copyright (c) 2024, 2026 Oracle and/or its affiliates.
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
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

import io.helidon.common.Api;
import io.helidon.config.NamedService;
import io.helidon.metrics.api.MeterRegistry;
import io.helidon.metrics.api.Tag;
import io.helidon.service.registry.Service;

/**
 * Contract for a concurrency limiter.
 */
@Api.Preview
@Service.Contract
public interface Limit extends LimitAlgorithm, NamedService {
    /**
     * Invoke a runnable as in {@link #run(Runnable)}, allowing cancellation of pending admission.
     * The default implementation registers the calling thread before invoking {@code run(Runnable)}
     * and unregisters it before the task starts or when admission fails. If cancellation was already
     * requested, the default implementation rejects admission immediately. Custom limits must respond
     * to interruption to cancel a wait. Built-in limits register only when queuing.
     * Cancellation does not stop admitted work. The task can still run if admission is immediate
     * or races with cancellation.
     *
     * @param task runnable to execute within the limit
     * @param cancellation cancellation for pending admission
     * @return the outcome of the limit decision
     * @throws LimitException if admission is rejected, including when a wait is cancelled
     * @throws IllegalStateException if another acquisition is already registered with the cancellation
     * @throws Exception if the task fails
     */
    default Outcome run(Runnable task, LimitCancellation cancellation) throws Exception {
        Objects.requireNonNull(task);
        try (var registration = Objects.requireNonNull(cancellation).register(this)) {
            return run(() -> {
                registration.close();
                task.run();
            });
        }
    }

    /**
     * Invoke a callable as in {@link #call(Callable)}, allowing cancellation of pending admission.
     * The default implementation delegates to {@code call(Callable)} with the same registration
     * and cancellation behavior as {@link #run(Runnable, LimitCancellation)}.
     *
     * @param task callable to execute within the limit
     * @param cancellation cancellation for pending admission
     * @param <T> the callable return type
     * @return the task result and the outcome of the limit decision
     * @throws LimitException if admission is rejected, including when a wait is cancelled
     * @throws IllegalStateException if another acquisition is already registered with the cancellation
     * @throws Exception if the task fails
     */
    default <T> Result<T> call(Callable<T> task, LimitCancellation cancellation) throws Exception {
        Objects.requireNonNull(task);
        try (var registration = Objects.requireNonNull(cancellation).register(this)) {
            return call(() -> {
                registration.close();
                return task.call();
            });
        }
    }

    /**
     * Try to acquire a token, allowing a pending acquisition to be cancelled.
     * Built-in limits register for cancellation only when immediate admission fails and queueing is enabled.
     * If cancellation prevents a wait from starting, the rejection is immediate. If cancellation interrupts an
     * active wait, the rejection is deferred.
     * An accepted outcome can still be returned when cancellation races with admission.
     * Callers must complete or release every accepted token, including after cancellation.
     * <p>
     * The default implementation registers the calling thread for the entire call to
     * {@link #tryAcquireOutcome(boolean) tryAcquireOutcome(true)}. Custom implementations must respond to
     * interruption to support cancellation of a pending acquisition. An acquisition skipped because cancellation
     * was already requested returns an immediate rejection using {@link #name()} as its origin and {@link #type()}
     * as its limit type.
     *
     * @param cancellation cancellation shared with the caller of {@link LimitCancellation#cancel()}
     * @return outcome of the acquisition attempt
     * @throws IllegalStateException if another acquisition is already registered with the cancellation
     */
    default Outcome tryAcquireOutcome(LimitCancellation cancellation) {
        Objects.requireNonNull(cancellation);
        if (!cancellation.register()) {
            return Outcome.immediateRejection(name(), type());
        }
        try {
            return tryAcquireOutcome(true);
        } finally {
            cancellation.unregister();
        }
    }

    /**
     * Create a copy of this limit with the same configuration.
     *
     * @return a copy of this limit
     */
    Limit copy();

    /**
     * Initialization method for this limit. This method can be used for any
     * task, including metrics initialization.
     *
     * @param context the context for limit initialization
     */
    default void init(InitializationContext context) {
        init(context.originName());
    }

    /**
     * Initialization method for this limit. This method can be used for any
     * task, including metrics initialization.
     *
     * @param originName origin name for this limit, such as {@code "@default"}
     * @deprecated use {@link #init(InitializationContext)} to provide initialization details explicitly.
     */
    @Deprecated
    default void init(String originName) {
    }

    /**
     * Runtime context used when initializing a {@link Limit}.
     */
    interface InitializationContext {
        /**
         * Create a limit context with no metric tags.
         *
         * @param originName origin name of the work protected by the limit
         * @return a new limit context
         */
        static InitializationContext create(String originName) {
            return createContext(originName, List.of(), Optional.empty());
        }

        /**
         * Create a limit context with metric tags.
         *
         * @param originName origin name of the work protected by the limit
         * @param metricTags metric tags to use when registering limit metrics
         * @return a new limit context
         */
        static InitializationContext create(String originName, List<Tag> metricTags) {
            return createContext(originName, metricTags, Optional.empty());
        }

        /**
         * Create a limit context with metric tags and a meter registry supplier.
         *
         * @param originName origin name of the work protected by the limit
         * @param metricTags metric tags to use when registering limit metrics
         * @param meterRegistry meter registry supplier to use when metrics are enabled
         * @return a new limit context
         */
        static InitializationContext create(String originName,
                                            List<Tag> metricTags,
                                            Supplier<MeterRegistry> meterRegistry) {
            return createContext(originName, metricTags, Optional.of(Objects.requireNonNull(meterRegistry)));
        }

        /**
         * Origin name of the work protected by the limit.
         *
         * @return origin name
         */
        String originName();

        /**
         * Metric tags to use when registering limit metrics.
         *
         * @return metric tags
         */
        List<Tag> metricTags();

        /**
         * Meter registry to use when registering limit metrics.
         *
         * @return meter registry to use, if explicitly supplied
         */
        default Optional<MeterRegistry> meterRegistry() {
            return Optional.empty();
        }

        private static InitializationContext createContext(String originName,
                                                           List<Tag> metricTags,
                                                           Optional<Supplier<MeterRegistry>> meterRegistry) {
            Objects.requireNonNull(originName);
            List<Tag> copiedTags = List.copyOf(metricTags);

            return new InitializationContext() {
                @Override
                public String originName() {
                    return originName;
                }

                @Override
                public List<Tag> metricTags() {
                    return copiedTags;
                }

                @Override
                public Optional<MeterRegistry> meterRegistry() {
                    return meterRegistry.map(Supplier::get);
                }
            };
        }
    }
}
