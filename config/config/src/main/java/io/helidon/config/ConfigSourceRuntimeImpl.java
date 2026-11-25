/*
 * Copyright (c) 2020, 2026 Oracle and/or its affiliates.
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
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import io.helidon.common.media.type.MediaType;
import io.helidon.config.spi.ChangeEventType;
import io.helidon.config.spi.ChangeWatcher;
import io.helidon.config.spi.ConfigNode;
import io.helidon.config.spi.ConfigNode.ObjectNode;
import io.helidon.config.spi.ConfigParser;
import io.helidon.config.spi.ConfigSource;
import io.helidon.config.spi.EventConfigSource;
import io.helidon.config.spi.LazyConfigSource;
import io.helidon.config.spi.NodeConfigSource;
import io.helidon.config.spi.ParsableSource;
import io.helidon.config.spi.PollableSource;
import io.helidon.config.spi.PollingStrategy;
import io.helidon.config.spi.WatchableSource;

/**
 * The runtime of a config source. For a single {@link io.helidon.config.Config}, there is one source runtime for each configured
 * config source.
 *
 */
class ConfigSourceRuntimeImpl implements ConfigSourceRuntime {
    private static final System.Logger LOGGER = System.getLogger(ConfigSourceRuntimeImpl.class.getName());

    private final List<BiConsumer<String, ConfigNode>> listeners = new LinkedList<>();
    private final BuilderImpl.ConfigContextImpl configContext;
    private final ConfigSource configSource;
    private final boolean changesSupported;
    private final Supplier<Optional<ObjectNode>> reloader;
    private final ChangeSupport changeSupport;
    private final Function<String, Optional<ConfigNode>> singleNodeFunction;
    private final boolean isLazy;
    private final ConfigSourceUpdates updates;

    // we only want to start change support if somebody listens for changes
    private boolean changesWanted = false;
    // set to true if changes started
    private boolean changesStarted = false;
    // set to true when the content is loaded (to start changes whether the registration for change is before or after load)
    private boolean dataLoaded = false;

    // for eager sources, this is the data we get initially, everything else is handled through change listeners
    private Optional<ObjectNode> initialData;
    private Map<String, ConfigNode> loadedData;

    @SuppressWarnings("unchecked")
    ConfigSourceRuntimeImpl(BuilderImpl.ConfigContextImpl configContext, ConfigSource source) {
        this.configContext = configContext;
        this.configSource = source;
        this.updates = new ConfigSourceUpdates(source);

        Supplier<Optional<ObjectNode>> reloader = null;
        Function<String, Optional<ConfigNode>> singleNodeFunction = null;

        // a config source may implement a combination of a lazy config source and one other type
        boolean lazy = configSource instanceof LazyConfigSource;

        // content source
        AtomicReference<Object> lastStamp = new AtomicReference<>();
        if (configSource instanceof ParsableSource parsableSource) {
            // eager parsable config source
            reloader = new ParsableConfigSourceReloader(configContext, parsableSource, lastStamp);
            singleNodeFunction = objectNodeToSingleNode();
        } else if (configSource instanceof NodeConfigSource nodeConfigSource) {
            // eager node config source
            reloader = new NodeConfigSourceReloader(nodeConfigSource, lastStamp);
            singleNodeFunction = objectNodeToSingleNode();
        } else if (!lazy) {
            throw new ConfigException("Config source " + source + ", class: " + source.getClass().getName() + " does not "
                                              + "implement any of required interfaces. A config source must at least "
                                              + "implement one of the following: ParsableSource, or NodeConfigSource, or "
                                              + "LazyConfigSource");
        }

        if (lazy) {
            LazyConfigSource lazySource = (LazyConfigSource) source;
            // lazy config source - only have empty reloader if not some other type as well
            reloader = reloader == null ? Optional::empty : reloader;
            // always invoke the lazy method for one value
            singleNodeFunction = lazySource::node;
        }

        this.isLazy = lazy;
        this.reloader = reloader;
        this.singleNodeFunction = singleNodeFunction;
        Supplier<Optional<ObjectNode>> observedReloader = () -> updates.load(this.reloader);

        // change support
        boolean changesSupported = false;
        ChangeSupport changeSupport = null;

        if (configSource instanceof WatchableSource) {
            WatchableSource<Object> watchable = (WatchableSource<Object>) source;
            Optional<ChangeWatcher<Object>> changeWatcher = watchable.changeWatcher();

            if (changeWatcher.isPresent()) {
                changesSupported = true;
                changeSupport = new WatchableChangesStarter(configContext,
                                                            listeners,
                                                            observedReloader,
                                                            source,
                                                            watchable,
                                                            changeWatcher.get());
            }
        }

        if (!changesSupported && (configSource instanceof PollableSource)) {
            PollableSource<Object> pollable = (PollableSource<Object>) source;
            Optional<PollingStrategy> pollingStrategy = pollable.pollingStrategy();

            if (pollingStrategy.isPresent()) {
                changesSupported = true;
                changeSupport = new PollingStrategyStarter(configContext,
                                                           listeners,
                                                           observedReloader,
                                                           source,
                                                           pollable,
                                                           pollingStrategy.get(),
                                                           lastStamp,
                                                           updates);
            }
        }

        if (!changesSupported && (configSource instanceof EventConfigSource event)) {
            changesSupported = true;
            changeSupport = new ChangeSupport() {
                @Override
                public void start() {
                    event.onChange((key, config) -> {
                        updates.changed();
                        listeners.forEach(it -> it.accept(key, config));
                    });
                }

                @Override
                public void stop() {
                    event.stopChangeSupport();
                }
            };
        }

        this.changeSupport = changeSupport;
        this.changesSupported = changesSupported;
    }

    @Override
    public synchronized void onChange(BiConsumer<String, ConfigNode> change) {
        if (!changesSupported) {
            return;
        }

        this.listeners.add(change);
        this.changesWanted = true;
        startChanges();
    }

    @Override
    public void stopChangeSupport() {
        stopChanges();
    }

    @Override
    public synchronized Optional<ObjectNode> load() {
        if (dataLoaded) {
            throw new ConfigException("Attempting to load a single config source multiple times. This is a bug.");
        }

        initialLoad();

        return this.initialData;
    }

    @Override
    public boolean isLazy() {
        return isLazy;
    }

    boolean changesSupported() {
        return changesSupported;
    }

    @Override
    public String toString() {
        return "Runtime for " + configSource;
    }

    @Override
    public int hashCode() {
        return Objects.hash(configSource);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if ((o == null) || (getClass() != o.getClass())) {
            return false;
        }
        ConfigSourceRuntimeImpl that = (ConfigSourceRuntimeImpl) o;
        return configSource.equals(that.configSource);
    }

    ConfigSource configSource() {
        return configSource;
    }

    private synchronized void initialLoad() {
        if (dataLoaded) {
            return;
        }

        Optional<ObjectNode> loadedData = updates.load(() -> {
            configSource.init(configContext);
            return configSource.retryPolicy()
                    .map(policy -> policy.execute(reloader))
                    .orElseGet(reloader);
        }, data -> {
            // we may have media type mapping per node configured as well
            if (configSource instanceof AbstractConfigSource abstractConfigSource) {
                return data.map(it -> abstractConfigSource
                        .processNodeMapping(configContext::findParser, ConfigKeyImpl.of(), it));
            }
            return data;
        });

        if (loadedData.isEmpty() && !configSource.optional() && !isLazy) {
            // only fail if the data is empty and the config source is not optional
            // never fail for lazy config sources, as these may provide values through single properties
            throw new ConfigException("Cannot load data from mandatory source: " + configSource);
        }

        this.initialData = loadedData;

        this.loadedData = new HashMap<>();

        initialData.ifPresent(data -> {
            Map<ConfigKeyImpl, ConfigNode> keyToNodeMap = ConfigHelper.createFullKeyToNodeMap(data);

            keyToNodeMap.forEach((key, value) -> this.loadedData.put(key.toString(), value));
        });

        dataLoaded = true;
        startChanges();
    }

    @Override
    public Optional<ConfigNode> node(String key) {
        return singleNodeFunction.apply(key);
    }


    @Override
    public String description() {
        return configSource.description();
    }

    /*
     Runtime impl base
     */

    private Function<String, Optional<ConfigNode>> objectNodeToSingleNode() {
        return key -> {
            if (null == loadedData) {
                throw new IllegalStateException("Single node of an eager source requested before load method was called."
                                                        + " This is a bug.");
            }

            return Optional.ofNullable(loadedData.get(key));
        };
    }

    private void startChanges() {
        if (!changesStarted && changesWanted && (dataLoaded || isLazy)) {
            changesStarted = true;
            changeSupport.start();
        }
    }

    void stopChanges() {
        if (changesSupported && changesStarted) {
            changesStarted = false;
            changeSupport.stop();
        }
    }

    private static void triggerChanges(BuilderImpl.ConfigContextImpl configContext,
                                       List<BiConsumer<String, ConfigNode>> listeners,
                                       Optional<ObjectNode> objectNode) {

        configContext.changesExecutor()
                .execute(() -> {
                    for (BiConsumer<String, ConfigNode> listener : listeners) {
                        listener.accept("", objectNode.orElse(ObjectNode.empty()));
                    }
                });

    }

    private interface ChangeSupport {
        void start();

        default void stop() {
        }
    }

    private static final class PollingStrategyStarter implements ChangeSupport {
        private final PollingStrategy pollingStrategy;
        private final PollingStrategyListener listener;

        private PollingStrategyStarter(BuilderImpl.ConfigContextImpl configContext,
                                       List<BiConsumer<String, ConfigNode>> listeners,
                                       Supplier<Optional<ObjectNode>> reloader,
                                       ConfigSource source,
                                       PollableSource<Object> pollable,
                                       PollingStrategy pollingStrategy,
                                       AtomicReference<Object> lastStamp,
                                       ConfigSourceUpdates updates) {

            this.pollingStrategy = pollingStrategy;
            this.listener = new PollingStrategyListener(configContext, listeners, reloader, source, pollable, lastStamp, updates);
        }

        @Override
        public void start() {
            pollingStrategy.start(listener);
        }

        @Override
        public void stop() {
            pollingStrategy.stop();
        }
    }

    private static final class PollingStrategyListener implements PollingStrategy.Polled {

        private final BuilderImpl.ConfigContextImpl configContext;
        private final List<BiConsumer<String, ConfigNode>> listeners;
        private final Supplier<Optional<ObjectNode>> reloader;
        private final ConfigSource source;
        private final PollableSource<Object> pollable;
        private final AtomicReference<Object> lastStamp;
        private final ConfigSourceUpdates updates;

        private PollingStrategyListener(BuilderImpl.ConfigContextImpl configContext,
                                        List<BiConsumer<String, ConfigNode>> listeners,
                                        Supplier<Optional<ObjectNode>> reloader,
                                        ConfigSource source,
                                        PollableSource<Object> pollable,
                                        AtomicReference<Object> lastStamp,
                                        ConfigSourceUpdates updates) {

            this.configContext = configContext;
            this.listeners = listeners;
            this.reloader = reloader;
            this.source = source;
            this.pollable = pollable;
            this.lastStamp = lastStamp;
            this.updates = updates;
        }

        @Override
        public ChangeEventType poll(Instant when) {
            Object lastStampValue = lastStamp.get();
            if ((null == lastStampValue) || updates.modified(() -> pollable.isModified(lastStampValue))) {
                Optional<ObjectNode> objectNode = reloader.get();
                if (objectNode.isEmpty()) {
                    if (source.optional()) {
                        // this is a valid change
                        triggerChanges(configContext, listeners, objectNode);
                    } else {
                        LOGGER.log(Level.INFO, "Mandatory config source is not available, ignoring change.");
                    }
                    return ChangeEventType.DELETED;
                } else {
                    triggerChanges(configContext, listeners, objectNode);
                    return ChangeEventType.CHANGED;
                }
            }
            return ChangeEventType.UNCHANGED;
        }
    }

    private static final class WatchableChangesStarter implements ChangeSupport {
        private final WatchableSource<Object> watchable;
        private final WatchableListener listener;
        private final ChangeWatcher<Object> changeWatcher;

        private WatchableChangesStarter(BuilderImpl.ConfigContextImpl configContext,
                                        List<BiConsumer<String, ConfigNode>> listeners,
                                        Supplier<Optional<ObjectNode>> reloader,
                                        ConfigSource configSource,
                                        WatchableSource<Object> watchable,
                                        ChangeWatcher<Object> changeWatcher) {
            this.watchable = watchable;
            this.changeWatcher = changeWatcher;
            this.listener = new WatchableListener(configContext, listeners, reloader, configSource);
        }

        @Override
        public void start() {
            Object target = watchable.target();
            changeWatcher.start(target, listener);
        }

        @Override
        public void stop() {
            changeWatcher.stop();
        }
    }

    private static final class WatchableListener implements Consumer<ChangeWatcher.ChangeEvent<Object>> {
        private final BuilderImpl.ConfigContextImpl configContext;
        private final List<BiConsumer<String, ConfigNode>> listeners;
        private final Supplier<Optional<ObjectNode>> reloader;
        private final ConfigSource configSource;

        private WatchableListener(BuilderImpl.ConfigContextImpl configContext,
                                  List<BiConsumer<String, ConfigNode>> listeners,
                                  Supplier<Optional<ObjectNode>> reloader,
                                  ConfigSource configSource) {

            this.configContext = configContext;
            this.listeners = listeners;
            this.reloader = reloader;
            this.configSource = configSource;
        }

        @Override
        public void accept(ChangeWatcher.ChangeEvent<Object> change) {
            try {
                Optional<ObjectNode> objectNode = reloader.get();
                if (objectNode.isEmpty()) {
                    if (configSource.optional()) {
                        // this is a valid change
                        triggerChanges(configContext, listeners, objectNode);
                    } else {
                        LOGGER.log(Level.INFO, "Mandatory config source is not available, ignoring change.");
                    }
                } else {
                    triggerChanges(configContext, listeners, objectNode);
                }
            } catch (Exception e) {
                LOGGER.log(Level.INFO, "Failed to reload config source "
                                    + configSource
                                    + ", exception available in finest log level. "
                                    + "Change that triggered this event: "
                                    + change);
                LOGGER.log(Level.TRACE, "Failed to reload config source", e);
            }
        }
    }

    private static final class NodeConfigSourceReloader implements Supplier<Optional<ObjectNode>> {
        private final NodeConfigSource configSource;
        private final AtomicReference<Object> lastStamp;

        private NodeConfigSourceReloader(NodeConfigSource configSource,
                                         AtomicReference<Object> lastStamp) {
            this.configSource = configSource;
            this.lastStamp = lastStamp;
        }

        @Override
        public Optional<ObjectNode> get() {
            return configSource.load()
                    .map(content -> {
                        ObjectNode node = content.data();
                        lastStamp.set(content.stamp().orElse(null));
                        return node;
                    });
        }
    }

    private static final class ParsableConfigSourceReloader implements Supplier<Optional<ObjectNode>> {
        private final BuilderImpl.ConfigContextImpl configContext;
        private final ParsableSource configSource;
        private final AtomicReference<Object> lastStamp;

        private ParsableConfigSourceReloader(BuilderImpl.ConfigContextImpl configContext,
                                             ParsableSource configSource,
                                             AtomicReference<Object> lastStamp) {

            this.configContext = configContext;
            this.configSource = configSource;
            this.lastStamp = lastStamp;
        }

        @Override
        public Optional<ObjectNode> get() {
            return configSource.load()
                    .map(content -> {
                        Throwable failure = null;
                        ObjectNode node;
                        Object stamp;
                        try {
                            node = parse(content);
                            stamp = content.stamp().orElse(null);
                        } catch (RuntimeException | Error e) {
                            failure = e;
                            throw e;
                        } finally {
                            if (failure == null) {
                                content.close();
                            } else {
                                try {
                                    content.close();
                                } catch (RuntimeException | Error e) {
                                    failure.addSuppressed(e);
                                }
                            }
                        }
                        lastStamp.set(stamp);
                        return node;
                    });
        }

        private ObjectNode parse(ConfigParser.Content content) {
            Optional<ConfigParser> parser = configSource.parser();

            if (parser.isPresent()) {
                return parser.get().parse(content, configSource.relativeResolver());
            }

            // media type should either be configured on config source, or in content
            Optional<MediaType> mediaType = configSource.mediaType().or(content::mediaType);
            if (mediaType.isPresent()) {
                parser = configContext.findParser(mediaType.get());
                if (parser.isEmpty()) {
                    throw new ConfigException("Cannot find suitable parser for '" + mediaType
                            .get() + "' media type for config source " + configSource.description());
                }
                return parser.get().parse(content, configSource.relativeResolver());
            }

            throw new ConfigException("Could not find media type of config source " + configSource.description());
        }
    }
}
