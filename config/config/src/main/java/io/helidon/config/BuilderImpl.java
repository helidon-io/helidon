/*
 * Copyright (c) 2017, 2026 Oracle and/or its affiliates.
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

package io.helidon.config;

import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

import io.helidon.common.GenericType;
import io.helidon.common.HelidonServiceLoader;
import io.helidon.common.Weighted;
import io.helidon.common.Weights;
import io.helidon.common.media.type.MediaType;
import io.helidon.config.ConfigMapperManager.MapperProviders;
import io.helidon.config.spi.ConfigContext;
import io.helidon.config.spi.ConfigFilter;
import io.helidon.config.spi.ConfigFilterProvider;
import io.helidon.config.spi.ConfigMapper;
import io.helidon.config.spi.ConfigMapperProvider;
import io.helidon.config.spi.ConfigParser;
import io.helidon.config.spi.ConfigSource;
import io.helidon.config.spi.MergingStrategy;
import io.helidon.config.spi.OverrideSource;
import io.helidon.service.registry.ServiceRegistry;

/**
 * {@link Config} Builder implementation.
 */
class BuilderImpl implements Config.Builder {
    private static final System.Logger LOGGER = System.getLogger(Config.Builder.class.getName());

    private final List<ConfigFilterProvider> runtimeFilterProviders = new ArrayList<>();

    /*
     * Config sources
     */
    // sources "pre-sorted" - all user defined sources without priority will be ordered
    // as added, as well as config sources from meta configuration
    private final List<ConfigSource> sources = new LinkedList<>();
    // to use when more than one source is configured
    private MergingStrategy mergingStrategy = MergingStrategy.fallback();
    private boolean hasSystemPropertiesSource;
    private boolean hasEnvVarSource;
    private boolean sourcesConfigured;
    /*
     * Config mapper providers
     */
    private final List<PrioritizedMapperProvider> prioritizedMappers = new ArrayList<>();
    private final MapperProviders mapperProviders;
    private boolean mapperServicesEnabled;
    /*
     * Config parsers
     */
    private final List<ConfigParser> parsers;
    private boolean parserServicesEnabled;
    /*
     * Config filters
     */
    private final List<Function<Config, ConfigFilter>> filterProviders;
    private boolean hasFixedFilters;
    private boolean filterServicesEnabled;

    /*
     * change support
     */
    private Executor changesExecutor;
    /*
     * Other configuration.
     */
    private OverrideSource overrideSource;
    private Optional<ServiceRegistry> serviceRegistry;

    /*
     * Other switches
     */
    private boolean cachingEnabled;
    private boolean keyResolving;
    private boolean keyResolvingFailOnMissing;
    private boolean valueResolving;
    private boolean valueResolvingFailOnMissing;
    private boolean systemPropertiesSourceEnabled;
    private boolean environmentVariablesSourceEnabled;

    BuilderImpl() {
        overrideSource = OverrideSources.empty();
        serviceRegistry = Optional.empty();
        mapperProviders = MapperProviders.create();
        mapperServicesEnabled = true;
        parsers = new ArrayList<>();
        parserServicesEnabled = true;
        filterProviders = new ArrayList<>();
        filterServicesEnabled = true;
        cachingEnabled = true;
        keyResolving = true;
        valueResolving = true;
        systemPropertiesSourceEnabled = true;
        environmentVariablesSourceEnabled = true;
    }

    @Override
    public Config.Builder sources(List<Supplier<? extends ConfigSource>> sourceSuppliers) {
        // replace current config sources with the ones provided
        sources.clear();

        sourceSuppliers.stream()
                .map(Supplier::get)
                .forEach(this::addSource);
        // this was intentional, even if empty (such as from Config.just())
        this.sourcesConfigured = true;

        return this;
    }

    @Override
    public Config.Builder addSource(ConfigSource source) {
        Objects.requireNonNull(source, "Source must be provided");
        sources.add(source);
        if (source instanceof ConfigSources.EnvironmentVariablesConfigSource) {
            hasEnvVarSource = true;
        } else if (source instanceof ConfigSources.SystemPropertiesConfigSource) {
            hasSystemPropertiesSource = true;
        }
        return this;
    }

    @Override
    public Config.Builder overrides(Supplier<? extends OverrideSource> overridingSource) {
        this.overrideSource = overridingSource.get();
        return this;
    }

    @Override
    public Config.Builder disableMapperServices() {
        this.mapperServicesEnabled = false;
        return this;
    }

    @Override
    public <T> Config.Builder addStringMapper(Class<T> type, Function<String, T> mapper) {
        Objects.requireNonNull(type);
        Objects.requireNonNull(mapper);

        if (String.class.equals(type)) {
            return this;
        }
        addMapper(type, config -> mapper.apply(config.asString().get()));

        return this;
    }

    @Override
    public <T> Config.Builder addMapper(Class<T> type, Function<Config, T> mapper) {
        Objects.requireNonNull(type);
        Objects.requireNonNull(mapper);

        addMapper(() -> Map.of(type, mapper));

        return this;
    }

    @Override
    public <T> Config.Builder addMapper(GenericType<T> type, Function<Config, T> mappingFunction) {
        Objects.requireNonNull(type);
        Objects.requireNonNull(mappingFunction);

        addMapper(new ConfigMapperProvider() {
            @Override
            public Map<Class<?>, Function<Config, ?>> mappers() {
                return Map.of();
            }

            @Override
            public Map<GenericType<?>, BiFunction<Config, ConfigMapper, ?>> genericTypeMappers() {
                return Map.of(type, (config, aMapper) -> mappingFunction.apply(config));
            }
        });

        return this;
    }

    @Override
    public Config.Builder addMapper(ConfigMapperProvider mapperProvider) {
        Objects.requireNonNull(mapperProvider);
        mapperProviders.add(mapperProvider);
        return this;
    }

    @Override
    public Config.Builder addParser(ConfigParser configParser) {
        Objects.requireNonNull(configParser);

        parsers.add(configParser);
        return this;
    }

    @Override
    public Config.Builder disableParserServices() {
        parserServicesEnabled = false;
        return this;
    }

    @Override
    public Config.Builder addFilter(ConfigFilter configFilter) {
        Objects.requireNonNull(configFilter);

        filterProviders.add((config) -> configFilter);
        hasFixedFilters = true;
        return this;
    }

    @Override
    public Config.Builder addFilterProvider(ConfigFilterProvider provider) {
        runtimeFilterProviders.add(Objects.requireNonNull(provider));
        return this;
    }

    @Override
    public Config.Builder addFilter(Function<Config, ConfigFilter> configFilterProvider) {
        Objects.requireNonNull(configFilterProvider);

        filterProviders.add(configFilterProvider);
        return this;
    }

    @Override
    public Config.Builder addFilter(Supplier<Function<Config, ConfigFilter>> configFilterSupplier) {
        Objects.requireNonNull(configFilterSupplier);

        filterProviders.add(configFilterSupplier.get());
        return this;
    }

    @Override
    public Config.Builder disableFilterServices() {
        filterServicesEnabled = false;
        return this;
    }

    @Override
    public Config.Builder disableCaching() {
        cachingEnabled = false;
        return this;
    }

    @Override
    public Config.Builder changesExecutor(Executor changesExecutor) {
        Objects.requireNonNull(changesExecutor);

        this.changesExecutor = changesExecutor;
        return this;
    }

    @Override
    public Config.Builder disableKeyResolving() {
        keyResolving = false;
        return this;
    }

    @Override
    public Config.Builder failOnMissingKeyReference(boolean shouldFail) {
        this.keyResolvingFailOnMissing = shouldFail;
        return this;
    }

    @Override
    public Config.Builder disableValueResolving() {
        this.valueResolving = false;
        return this;
    }

    @Override
    public Config.Builder failOnMissingValueReference(boolean shouldFail) {
        this.valueResolvingFailOnMissing = shouldFail;
        return this;
    }

    @Override
    public Config.Builder disableEnvironmentVariablesSource() {
        environmentVariablesSourceEnabled = false;
        return this;
    }

    @Override
    public Config.Builder disableSystemPropertiesSource() {
        systemPropertiesSourceEnabled = false;
        return this;
    }

    @Override
    public AbstractConfigImpl build() {
        List<Function<Config, ConfigFilter>> buildFilters = new ArrayList<>(filterProviders);
        List<ConfigFilterProvider> buildRuntimeFilterProviders = new ArrayList<>(runtimeFilterProviders);
        boolean buildHasFixedFilters = hasFixedFilters;
        if (valueResolving) {
            buildFilters.add(ConfigFilters.valueResolving().failOnMissingReference(valueResolvingFailOnMissing).get());
        }
        if (null == changesExecutor) {
            changesExecutor = Executors.newCachedThreadPool(new ConfigThreadFactory("config-changes"));
        }

        /*
         * Now prepare the config runtime.
         * We need the following setup:
         * 1. Mappers
         * 2. Filters
         * 3. Config Sources
         */

        /*
         Mappers
         */
        ConfigMapperManager configMapperManager = buildMappers(prioritizedMappers,
                                                               mapperProviders,
                                                               mapperServicesEnabled);

        /*
         Filters
         */
        if (filterServicesEnabled) {
            List<ConfigFilter> loadedFilters = HelidonServiceLoader.builder(ServiceLoader.load(ConfigFilter.class))
                    .build()
                    .asList();
            loadedFilters.stream()
                    .map(LoadedFilterProvider::new)
                    .forEach(buildFilters::add);
            buildHasFixedFilters |= !loadedFilters.isEmpty();
            buildRuntimeFilterProviders.addAll(HelidonServiceLoader.builder(ServiceLoader.load(ConfigFilterProvider.class))
                                                      .build()
                                                      .asList());
        }

        /*
         Config Sources
         */
        // collect all sources (in correct order)
        ConfigContextImpl context = new ConfigContextImpl(changesExecutor, buildParsers(parserServicesEnabled, parsers));
        ConfigSourcesRuntime configSources = buildConfigSources(context);

        if (LOGGER.isLoggable(Level.TRACE)) {
            for (var filterProvider : buildFilters) {
                LOGGER.log(Level.TRACE, "[" + System.identityHashCode(this)
                        + "] Adding filter provider: " + filterProvider);
            }
            LOGGER.log(Level.TRACE, "[" + System.identityHashCode(this)
                    + "] Key resolving enabled: " + keyResolving);
            LOGGER.log(Level.TRACE, "[" + System.identityHashCode(this)
                    + "] Key resolving fail on missing: " + keyResolvingFailOnMissing);
            LOGGER.log(Level.TRACE, "[" + System.identityHashCode(this)
                    + "] Cache filter results: " + cachingEnabled);
        }

        //config provider
        return createProvider(configMapperManager,
                              configSources,
                              new OverrideSourceRuntime(overrideSource),
                              List.copyOf(buildFilters),
                              List.copyOf(buildRuntimeFilterProviders),
                              buildHasFixedFilters,
                              cachingEnabled,
                              changesExecutor,
                              keyResolving,
                              keyResolvingFailOnMissing)
                .newConfig();
    }

    @Override
    public Config.Builder serviceRegistry(ServiceRegistry serviceRegistry) {
        this.serviceRegistry = Optional.of(serviceRegistry);
        return this;
    }

    private static void addBuiltInMapperServices(List<PrioritizedMapperProvider> prioritizedMappers) {
        // we must add default mappers using a known priority (200), so they can be overridden by services
        // and yet we can still define a service that is only used after these (such as config beans)
        prioritizedMappers
                .add(new HelidonMapperWrapper(new InternalMapperProvider(ConfigMappers.essentialMappers(),
                                                                         "essential"), 1));
        prioritizedMappers
                .add(new HelidonMapperWrapper(new InternalMapperProvider(ConfigMappers.builtInMappers(),
                                                                         "built-in"), 1));
    }

    @Override
    public Config.Builder config(Config metaConfig) {
        metaConfig.get("caching.enabled").asBoolean().ifPresent(this::cachingEnabled);
        metaConfig.get("key-resolving.enabled").asBoolean().ifPresent(this::keyResolvingEnabled);
        metaConfig.get("parsers.enabled").asBoolean().ifPresent(this::parserServicesEnabled);
        metaConfig.get("mappers.enabled").asBoolean().ifPresent(this::mapperServicesEnabled);

        disableSystemPropertiesSource();
        disableEnvironmentVariablesSource();

        List<ConfigSource> sourceList = new LinkedList<>();

        metaConfig.get("sources")
                .asNodeList()
                .ifPresent(list -> list.forEach(it -> sourceList.addAll(configSources(it))));

        sourceList.forEach(this::addSource);
        sourceList.clear();

        Config overrideConfig = metaConfig.get("override-source");
        if (overrideConfig.exists()) {
            overrides(() -> MetaConfig.overrideSource(overrideConfig));
        }

        return this;
    }

    @Override
    public Config.Builder mergingStrategy(MergingStrategy strategy) {
        this.mergingStrategy = Objects.requireNonNull(strategy, "Merging strategy must be provided");
        return this;
    }

    private void cachingEnabled(boolean enabled) {
        this.cachingEnabled = enabled;
    }

    private void mapperServicesEnabled(Boolean aBoolean) {
        this.mapperServicesEnabled = aBoolean;
    }

    private void parserServicesEnabled(Boolean aBoolean) {
        parserServicesEnabled = aBoolean;
    }

    private void keyResolvingEnabled(Boolean aBoolean) {
        this.keyResolving = aBoolean;
    }

    private ConfigSourcesRuntime buildConfigSources(ConfigContextImpl context) {
        List<ConfigSourceRuntimeImpl> targetSources = new LinkedList<>();

        if (systemPropertiesSourceEnabled && !hasSystemPropertiesSource) {
            hasSystemPropertiesSource = true;
            targetSources.add(context.sourceRuntimeBase(ConfigSources.systemProperties().build()));
        }

        if (environmentVariablesSourceEnabled && !hasEnvVarSource) {
            hasEnvVarSource = true;
            targetSources.add(context.sourceRuntimeBase(ConfigSources.environmentVariables()));
        }

        boolean nothingConfigured = sources.isEmpty() && !sourcesConfigured;

        if (nothingConfigured) {
            // use meta configuration to load all sources
            MetaConfigFinder.findConfigSource(mediaType -> context.findParser(mediaType).isPresent(),
                                                     context.supportedSuffixes())
                    .map(context::sourceRuntimeBase)
                    .ifPresent(targetSources::add);
        } else {
            // add all configured or discovered sources

            // configured sources are always first in the list (explicitly added by user)
            sources.stream()
                    .map(context::sourceRuntimeBase)
                    .forEach(targetSources::add);
        }

        if (LOGGER.isLoggable(Level.TRACE)) {
            for (ConfigSourceRuntimeImpl targetSource : targetSources) {
                LOGGER.log(Level.TRACE, "[" + System.identityHashCode(this)
                        + "] Adding config source: " + targetSource.configSource());
            }
        }

        // targetSources now contain runtimes correctly ordered for each config source
        return new ConfigSourcesRuntime(targetSources, mergingStrategy);
    }

    @SuppressWarnings("ParameterNumber")
    ProviderImpl createProvider(ConfigMapperManager configMapperManager,
                                ConfigSourcesRuntime targetConfigSource,
                                OverrideSourceRuntime overrideSource,
                                List<Function<Config, ConfigFilter>> filterProviders,
                                List<ConfigFilterProvider> runtimeFilterProviders,
                                boolean hasFixedFilters,
                                boolean cachingEnabled,
                                Executor changesExecutor,
                                boolean keyResolving,
                                boolean keyResolvingFailOnMissing) {
        return new ProviderImpl(configMapperManager,
                                targetConfigSource,
                                overrideSource,
                                filterProviders,
                                runtimeFilterProviders,
                                hasFixedFilters,
                                cachingEnabled,
                                changesExecutor,
                                keyResolving,
                                keyResolvingFailOnMissing);
    }

    //
    // utils
    //
    List<ConfigParser> buildParsers(boolean servicesEnabled, List<ConfigParser> userDefinedParsers) {
        List<ConfigParser> parsers = new LinkedList<>(userDefinedParsers);
        if (servicesEnabled) {
            parsers.addAll(loadParserServices());
        }
        if (LOGGER.isLoggable(Level.TRACE)) {
            for (var parser : parsers) {
                LOGGER.log(Level.TRACE, "[" + System.identityHashCode(this)
                        + "] Adding parser: " + parser);
            }
        }
        return parsers;
    }

    // this is a unit test method
    static ConfigMapperManager buildMappers(MapperProviders userDefinedProviders) {
        return buildMappers(userDefinedProviders, false);
    }

    // unit test method
    static ConfigMapperManager buildMappers(MapperProviders userDefinedProviders, boolean mapperServicesEnabled) {
        return buildMappers(new ArrayList<>(), userDefinedProviders, mapperServicesEnabled);
    }

    static ConfigMapperManager buildMappers(List<PrioritizedMapperProvider> prioritizedMappers,
                                            MapperProviders userDefinedProviders,
                                            boolean mapperServicesEnabled) {

        // prioritized mapper providers
        if (mapperServicesEnabled) {
            loadMapperServices(prioritizedMappers);
        }
        addBuiltInMapperServices(prioritizedMappers);
        Collections.sort(prioritizedMappers);

        // as the mapperProviders.add adds the last as first, we need to reverse order
        Collections.reverse(prioritizedMappers);

        MapperProviders providers = MapperProviders.create();

        // these are added first, as they end up last
        prioritizedMappers.forEach(providers::add);
        // user defined converters always have priority over anything else
        providers.addAll(userDefinedProviders);

        return new ConfigMapperManager(providers);
    }

    private static void loadMapperServices(List<PrioritizedMapperProvider> providers) {
        HelidonServiceLoader.builder(ServiceLoader.load(ConfigMapperProvider.class))
                .addService(new EnumMapperProvider())
                .build()
                .forEach(mapper -> providers.add(new HelidonMapperWrapper(mapper, Weights.find(mapper, 100))));
    }

    private static List<ConfigParser> loadParserServices() {
        return HelidonServiceLoader.builder(ServiceLoader.load(ConfigParser.class))
                .build()
                .asList();
    }

    private List<ConfigSource> configSources(Config metaConfig) {
        if (serviceRegistry.isPresent()) {
            return MetaConfig.configSource(metaConfig, serviceRegistry.get());
        }
        return MetaConfig.configSource(metaConfig);
    }

    private interface PrioritizedMapperProvider extends Weighted,
                                                        ConfigMapperProvider {
    }

    /**
     * {@link ConfigContext} implementation.
     */
    static class ConfigContextImpl implements ConfigContext {
        private final Map<ConfigSource, ConfigSourceRuntimeImpl> runtimes = new IdentityHashMap<>();

        private final Executor changesExecutor;
        private final List<ConfigParser> configParsers;

        ConfigContextImpl(Executor changesExecutor, List<ConfigParser> configParsers) {
            this.changesExecutor = changesExecutor;
            this.configParsers = configParsers;
        }

        @Override
        public ConfigSourceRuntime sourceRuntime(ConfigSource source) {
            return sourceRuntimeBase(source);
        }

        private ConfigSourceRuntimeImpl sourceRuntimeBase(ConfigSource source) {
            return runtimes.computeIfAbsent(source, it -> new ConfigSourceRuntimeImpl(this, source));
        }

        Optional<ConfigParser> findParser(MediaType mediaType) {
            Objects.requireNonNull(mediaType, "Unknown media type of resource.");

            return configParsers.stream()
                    .filter(parser -> parser.supportedMediaTypes().contains(mediaType))
                    .findFirst();
        }

        Executor changesExecutor() {
            return changesExecutor;
        }

        List<String> supportedSuffixes() {
            List<String> result = new LinkedList<>();

            configParsers.stream()
                    .map(ConfigParser::supportedSuffixes)
                    .forEach(result::addAll);

            return result;
        }
    }

    static class InternalMapperProvider implements ConfigMapperProvider {
        private final Map<Class<?>, Function<Config, ?>> converterMap;
        private final String name;

        InternalMapperProvider(Map<Class<?>, Function<Config, ?>> converterMap, String name) {
            this.converterMap = converterMap;
            this.name = name;
        }

        @Override
        public Map<Class<?>, Function<Config, ?>> mappers() {
            return converterMap;
        }

        @Override
        public String toString() {
            return name + " internal mappers";
        }
    }

    private static final class HelidonMapperWrapper implements PrioritizedMapperProvider {
        private final ConfigMapperProvider delegate;
        private final double weight;

        private HelidonMapperWrapper(ConfigMapperProvider delegate, double weight) {
            this.delegate = delegate;
            this.weight = weight;
        }

        @Override
        public double weight() {
            return weight;
        }

        @Override
        public Map<Class<?>, Function<Config, ?>> mappers() {
            return delegate.mappers();
        }

        @Override
        public Map<GenericType<?>, BiFunction<Config, ConfigMapper, ?>> genericTypeMappers() {
            return delegate.genericTypeMappers();
        }

        @Override
        public <T> Optional<Function<Config, T>> mapper(Class<T> type) {
            return delegate.mapper(type);
        }

        @Override
        public <T> Optional<BiFunction<Config, ConfigMapper, T>> mapper(GenericType<T> type) {
            return delegate.mapper(type);
        }

        @Override
        public String toString() {
            return weight + ": " + delegate;
        }
    }

    private static class LoadedFilterProvider implements Function<Config, ConfigFilter> {
        private final ConfigFilter filter;

        private LoadedFilterProvider(ConfigFilter filter) {
            this.filter = filter;
        }

        @Override
        public ConfigFilter apply(Config config) {
            return filter;
        }

        @Override
        public String toString() {
            return filter.toString();
        }
    }
}
