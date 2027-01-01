/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;

import io.helidon.common.HelidonServiceLoader;
import io.helidon.common.LazyValue;
import io.helidon.common.context.Contexts;
import io.helidon.config.Config;
import io.helidon.metrics.api.Clock;
import io.helidon.metrics.api.Counter;
import io.helidon.metrics.api.DistributionStatisticsConfig;
import io.helidon.metrics.api.DistributionSummary;
import io.helidon.metrics.api.FunctionalCounter;
import io.helidon.metrics.api.Gauge;
import io.helidon.metrics.api.HistogramSnapshot;
import io.helidon.metrics.api.Meter;
import io.helidon.metrics.api.MeterRegistry;
import io.helidon.metrics.api.MetricsConfig;
import io.helidon.metrics.api.MetricsFactory;
import io.helidon.metrics.api.MetricsPublisher;
import io.helidon.metrics.api.Tag;
import io.helidon.metrics.api.Timer;
import io.helidon.metrics.providers.micrometer.spi.SpanContextSupplierProvider;
import io.helidon.metrics.spi.MeterRegistryLifeCycleListener;
import io.helidon.metrics.spi.MetersProvider;
import io.helidon.service.registry.Services;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import io.prometheus.client.CollectorRegistry;
import io.prometheus.client.exemplars.DefaultExemplarSampler;

/**
 * Implementation of the neutral Helidon metrics factory based on Micrometer.
 */
class MicrometerMetricsFactory implements MetricsFactory {

    private static final System.Logger LOGGER = System.getLogger(MicrometerMetricsFactory.class.getName());

    private final Collection<MetersProvider> metersProviders;

    private final Collection<MMeterRegistry> meterRegistries = new ConcurrentLinkedQueue<>();
    /*
     Publisher registries added to Micrometer's static {@code Metrics.globalRegistry}.
     That composite retains each child for the life of the JVM, so close() must remove and close them.
     */
    private final Collection<io.micrometer.core.instrument.MeterRegistry> publisherRegistries = new ConcurrentLinkedQueue<>();
    private final ReentrantLock lock = new ReentrantLock();

    private final LazyValue<Collection<MeterRegistryLifeCycleListener>> meterRegistryLifeCycleListeners =
            LazyValue.create(() -> HelidonServiceLoader.create(ServiceLoader.load(MeterRegistryLifeCycleListener.class))
                    .asList());

    private final LazyValue<SpanContextSupplierProvider> spanContextSupplierProvider =
            LazyValue.create(() -> HelidonServiceLoader.builder(ServiceLoader.load(SpanContextSupplierProvider.class))
                    .addService(new NoOpSpanContextSupplierProvider(), Double.MIN_VALUE)
                    .build()
                    .iterator()
                    .next());

    private MMeterRegistry globalMeterRegistry;
    private List<io.micrometer.core.instrument.MeterRegistry> globalPublisherRegistries = List.of();
    private MetricsConfig metricsConfig;

    private MicrometerMetricsFactory(MetricsConfig metricsConfig,
                                     Collection<MetersProvider> metersProviders) {
        this.metricsConfig = metricsConfig;
        this.metersProviders = metersProviders;
    }

    static MicrometerMetricsFactory create(MetricsConfig metricsConfig, Collection<MetersProvider> metersProviders) {
        return new MicrometerMetricsFactory(metricsConfig, metersProviders);
    }

    void onMeterAdded(io.micrometer.core.instrument.Meter meter) {
        meterRegistries.forEach(mr -> mr.onMeterAdded(meter));
    }

    void onMeterRemoved(io.micrometer.core.instrument.Meter meter) {
        meterRegistries.forEach(mr -> mr.onMeterRemoved(meter));
    }

    @Override
    public MeterRegistry globalRegistry(Consumer<Meter> onAddListener, Consumer<Meter> onRemoveListener, boolean backfill) {
        globalMeterRegistry.onMeterAdded(onAddListener);
        globalMeterRegistry.onMeterRemoved(onRemoveListener);

        if (backfill) {
            globalMeterRegistry.meters().forEach(onAddListener);
        }
        return globalMeterRegistry;
    }

    @Override
    public MMeterRegistry.Builder meterRegistryBuilder() {
        return MMeterRegistry.builder(Metrics.globalRegistry, this);
    }

    @Override
    public MeterRegistry createMeterRegistry(MetricsConfig metricsConfig) {
        var result = save(metricsConfig, MMeterRegistry.builder(Metrics.globalRegistry, this)
                            .metricsConfig(metricsConfig)
                            .build());
        addMeterRegistriesForPublishers(Metrics.globalRegistry, metricsConfig);
        return result;
    }

    @SuppressWarnings("unchecked")
    @Override
    public MeterRegistry createMeterRegistry(MetricsConfig metricsConfig,
                                             Consumer<Meter> onAddListener,
                                             Consumer<Meter> onRemoveListener) {
        var result = save(metricsConfig, MMeterRegistry.builder(Metrics.globalRegistry,
                                           this)
                            .metricsConfig(metricsConfig)
                            .onMeterAdded(onAddListener)
                            .onMeterRemoved(onRemoveListener)
                            .build());
        addMeterRegistriesForPublishers(Metrics.globalRegistry, metricsConfig);
        return result;
    }

    @SuppressWarnings("unchecked")
    @Override
    public MeterRegistry createMeterRegistry(Clock clock,
                                             MetricsConfig metricsConfig,
                                             Consumer<Meter> onAddListener,
                                             Consumer<Meter> onRemoveListener) {

        var result = save(metricsConfig, MMeterRegistry.builder(Metrics.globalRegistry,
                                           this)
                            .metricsConfig(metricsConfig)
                            .clock(clock)
                            .onMeterAdded(onAddListener)
                            .onMeterRemoved(onRemoveListener)
                            .build());
        addMeterRegistriesForPublishers(Metrics.globalRegistry, metricsConfig);
        return result;
    }

    @Override
    public MeterRegistry createMeterRegistry(Clock clock, MetricsConfig metricsConfig) {
        var result = save(metricsConfig, MMeterRegistry.builder(Metrics.globalRegistry, this)
                            .clock(clock)
                            .metricsConfig(metricsConfig)
                            .build());
        addMeterRegistriesForPublishers(Metrics.globalRegistry, metricsConfig);
        return result;
    }

    @Override
    public MeterRegistry globalRegistry() {
        return globalMeterRegistry != null
                ? globalMeterRegistry
                : globalRegistry(MetricsConfig.create(Services.get(Config.class).get(MetricsConfig.METRICS_CONFIG_KEY)));
    }

    @Override
    public MeterRegistry globalRegistry(MetricsConfig metricsConfig) {
        lock.lock();
        try {
            if (globalMeterRegistry != null) {
                if (metricsConfig.equals(this.metricsConfig)) {
                    return globalMeterRegistry;
                }
                // Ideally this method will be invoked once with the proper MetricsConfig settings.
                // But it's possible for it to be invoked more than once with different
                // settings. In such a case we need to clear the old global registry and create a new one because
                // the new settings might affect its behavior.
                globalMeterRegistry.close();
                meterRegistries.remove(globalMeterRegistry);
                // Publisher registries were built from the previous settings and are held by Micrometer's
                // static global registry. Drop them before enrolling registries for the new settings.
                List<io.micrometer.core.instrument.MeterRegistry> previousPublishers = globalPublisherRegistries;
                globalPublisherRegistries = List.of();
                detachPublisherRegistries(previousPublishers);
            }

            globalPublisherRegistries = addMeterRegistriesForPublishers(Metrics.globalRegistry, metricsConfig);

            globalMeterRegistry = save(metricsConfig, MMeterRegistry.builder(Metrics.globalRegistry, this)
                                               .metricsConfig(metricsConfig)
                                               .build());

            /*
             Let listeners enroll their callbacks for meter creation and removal with the new registry if they want before
             we apply any meters providers. This way the listeners get to learn of the meters which the registry creates from
             the builders.
             */
            notifyListenersOfCreate(globalMeterRegistry, metricsConfig);

            applyMetersProvidersToRegistry(this, globalMeterRegistry, metersProviders);

            return globalMeterRegistry;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        List<MMeterRegistry> registries = List.copyOf(meterRegistries);
        registries.forEach(MMeterRegistry::close);
        meterRegistries.clear();
        globalMeterRegistry = null;
        // Micrometer keeps child registries in Metrics.globalRegistry until they are removed.
        // Closing only the Helidon wrappers leaves those Prometheus registries, and their meters, live.
        detachPublisherRegistries(List.copyOf(publisherRegistries));
        globalPublisherRegistries = List.of();
    }

    @Override
    public MetricsConfig metricsConfig() {
        return metricsConfig;
    }

    @Override
    public Clock clockSystem() {
        return new Clock() {

            private final io.micrometer.core.instrument.Clock delegate = io.micrometer.core.instrument.Clock.SYSTEM;

            @Override
            public long wallTime() {
                return delegate.wallTime();
            }

            @Override
            public long monotonicTime() {
                return delegate.monotonicTime();
            }

            @Override
            public <R> R unwrap(Class<? extends R> c) {
                return c.cast(delegate);
            }
        };
    }

    @Override
    public Counter.Builder counterBuilder(String name) {
        return MCounter.builder(name);
    }

    @Override
    public <T> FunctionalCounter.Builder<T> functionalCounterBuilder(String name,
                                                                     T stateObject,
                                                                     Function<T, Long> fn) {
        return MFunctionalCounter.builder(name, stateObject, fn);
    }

    @Override
    public DistributionStatisticsConfig.Builder distributionStatisticsConfigBuilder() {
        return MDistributionStatisticsConfig.Unconnected.builder();
    }

    @Override
    public DistributionSummary.Builder distributionSummaryBuilder(String name,
                                                                  DistributionStatisticsConfig.Builder configBuilder) {
        return MDistributionSummary.builder(name, configBuilder);
    }

    @Override
    public <N extends Number> Gauge.Builder<N> gaugeBuilder(String name, Supplier<N> supplier) {
        return MGauge.builder(name, supplier);
    }

    @Override
    public <T> Gauge.Builder<Double> gaugeBuilder(String name, T stateObject, ToDoubleFunction<T> fn) {
        return MGauge.builder(name, stateObject, fn);
    }

    @Override
    public Timer.Builder timerBuilder(String name) {
        return MTimer.builder(name);
    }

    @Override
    public Timer.Sample timerStart() {
        return MTimer.start();
    }

    @Override
    public Timer.Sample timerStart(MeterRegistry registry) {
        return MTimer.start(registry);
    }

    @Override
    public Timer.Sample timerStart(Clock clock) {
        return MTimer.start(clock);
    }

    @Override
    public Tag tagCreate(String key, String value) {
        return MTag.of(key, value);
    }

    @Override
    public HistogramSnapshot histogramSnapshotEmpty(long count, double total, double max) {
        return MHistogramSnapshot.create(io.micrometer.core.instrument.distribution.HistogramSnapshot.empty(count, total, max));
    }

    private List<io.micrometer.core.instrument.MeterRegistry> prepareMeterRegistries(MetricsConfig metricsConfig) {
        /*
        If the user specified no publishers, then use an inferred Prometheus one
        for backward compatibility. If the user specified at least one publisher, then do not
        provide a default Prometheus one and use only those the user set up that are enabled.
         */
        SpanContextSupplierProvider spanCtxSupplierProvider = spanContextSupplierProvider.get();

        var enabledMicrometerPublishers = new ArrayList<io.micrometer.core.instrument.MeterRegistry>();
        metricsConfig.publishers().stream()
                .filter(p -> p instanceof MicrometerMetricsPublisher)
                .filter(MetricsPublisher::enabled)
                .map(p -> (MicrometerMetricsPublisher) p)
                .map(p -> p instanceof PrometheusPublisher pp
                     ? pp.prometheusRegistry().apply(key -> metricsConfig.lookupConfig(key).orElse(null),
                                                     spanCtxSupplierProvider)
                        : p.registry().get())
                .forEach(enabledMicrometerPublishers::add);
        /*
        Configured provider handling omits disabled services, so if the user disabled the Prometheus publisher
        the list of publishers in the build config object is empty. To see
         */
        if (!metricsConfig.publishersConfigured()) {
            enabledMicrometerPublishers.add(spanContextSupplierProvider instanceof NoOpSpanContextSupplierProvider
                    ? new PrometheusMeterRegistry(key -> metricsConfig.lookupConfig(key).orElse(null))
                    : new PrometheusMeterRegistry(key -> metricsConfig.lookupConfig(key).orElse(null),
                                                  new CollectorRegistry(),
                                                  io.micrometer.core.instrument.Clock.SYSTEM,
                                                  new DefaultExemplarSampler(spanCtxSupplierProvider.get())));
        }

        if (enabledMicrometerPublishers.isEmpty()) {
            LOGGER.log(System.Logger.Level.WARNING, "No active Micrometer publishers are configured");
        }
        return enabledMicrometerPublishers;

    }

    private void notifyListenersOfCreate(MeterRegistry meterRegistry, MetricsConfig metricsConfig) {
        meterRegistryLifeCycleListeners.get().forEach(listener -> listener.onCreate(meterRegistry, metricsConfig));
    }

    @SuppressWarnings("unchecked")
    private <B extends Meter.Builder<B, M>, M extends Meter> MeterRegistry applyMetersProvidersToRegistry(
            MetricsFactory factory,
            MeterRegistry registry,
            Collection<MetersProvider> metersProviders) {
        metersProviders.stream()
                .flatMap(mp -> mp.meterBuilders(factory).stream())
                .forEach(b -> registry.getOrCreate((B) b));

        return registry;
    }

    private List<io.micrometer.core.instrument.MeterRegistry> addMeterRegistriesForPublishers(
            CompositeMeterRegistry meterRegistry,
            MetricsConfig metricsConfig) {
        var prepared = prepareMeterRegistries(metricsConfig);
        prepared.forEach(registry -> {
            meterRegistry.add(registry);
            publisherRegistries.add(registry);
        });
        Contexts.globalContext().register(MetricsFactory.PULL_PUBLISHERS_PRESENT,
                                          prepared.stream()
                                                  .anyMatch(r -> r instanceof PrometheusMeterRegistry));
        return List.copyOf(prepared);
    }

    private void detachPublisherRegistries(Collection<io.micrometer.core.instrument.MeterRegistry> registries) {
        for (io.micrometer.core.instrument.MeterRegistry registry : registries) {
            publisherRegistries.remove(registry);
            Metrics.globalRegistry.remove(registry);
            registry.close();
        }
    }

    private MMeterRegistry save(MetricsConfig metricsConfig, MMeterRegistry meterRegistry) {
        this.metricsConfig = metricsConfig;
        meterRegistries.add(meterRegistry);
        return meterRegistry;
    }
}
