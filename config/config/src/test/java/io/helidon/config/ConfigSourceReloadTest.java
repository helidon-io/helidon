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

package io.helidon.config;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

import io.helidon.common.media.type.MediaType;
import io.helidon.common.media.type.MediaTypes;
import io.helidon.config.spi.ChangeEventType;
import io.helidon.config.spi.ConfigNode.ObjectNode;
import io.helidon.config.spi.ConfigParser;
import io.helidon.config.spi.ConfigSource;
import io.helidon.config.spi.ParsableSource;
import io.helidon.config.spi.PollableSource;
import io.helidon.config.spi.PollingStrategy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ConfigSourceReloadTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testClosesContentAfterInitialLoadAndReload(boolean explicitParser) {
        var source = new ReloadSource(explicitParser ? Optional.of(ConfigParsers.properties()) : Optional.empty(),
                                      Optional.of(MediaTypes.TEXT_PROPERTIES));
        Config config = createConfig(source);

        assertThat(source.closed, is(1));
        source.revision++;
        assertThat(source.polled.poll(Instant.EPOCH), is(ChangeEventType.CHANGED));
        assertThat(source.closed, is(2));
        assertThat(config.context().last().get("value").asInt().get(), is(2));
        assertThat(source.polled.poll(Instant.EPOCH), is(ChangeEventType.UNCHANGED));
        assertThat(source.closed, is(2));
    }

    @Test
    void testFailedParseIsRetriedWithUnchangedStamp() {
        var parser = new FailingParser();
        var source = new ReloadSource(Optional.of(parser), Optional.empty());
        Config config = createConfig(source);

        source.revision++;
        parser.failure = new ConfigException("Include is temporarily unavailable");
        assertThat(assertThrows(ConfigException.class, () -> source.polled.poll(Instant.EPOCH)),
                   sameInstance(parser.failure));
        assertThat(source.closed, is(2));
        assertThat(config.context().last().get("value").asInt().get(), is(1));

        parser.failure = null;
        assertThat(source.polled.poll(Instant.EPOCH), is(ChangeEventType.CHANGED));
        assertThat(source.closed, is(3));
        assertThat(config.context().last().get("value").asInt().get(), is(2));
        assertThat(source.polled.poll(Instant.EPOCH), is(ChangeEventType.UNCHANGED));
    }

    @Test
    void testCloseFailureIsRetriedWithUnchangedStamp() {
        var source = new ReloadSource(Optional.of(ConfigParsers.properties()), Optional.empty());
        Config config = createConfig(source);

        source.revision++;
        source.closeFailure = new IllegalStateException("Cannot close content");
        assertThat(assertThrows(IllegalStateException.class, () -> source.polled.poll(Instant.EPOCH)),
                   sameInstance(source.closeFailure));
        assertThat(source.closed, is(2));
        assertThat(config.context().last().get("value").asInt().get(), is(1));

        source.closeFailure = null;
        assertThat(source.polled.poll(Instant.EPOCH), is(ChangeEventType.CHANGED));
        assertThat(source.closed, is(3));
        assertThat(config.context().last().get("value").asInt().get(), is(2));
        assertThat(source.polled.poll(Instant.EPOCH), is(ChangeEventType.UNCHANGED));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testStampFailureIsRetriedWithUnchangedStamp(boolean failingClose) {
        var source = new ReloadSource(Optional.of(ConfigParsers.properties()), Optional.empty());
        Config config = createConfig(source);

        source.revision++;
        source.stampFailure = new ConfigException("Cannot read content stamp");
        if (failingClose) {
            source.closeFailure = new IllegalStateException("Cannot close content");
        }
        var failure = assertThrows(ConfigException.class, () -> source.polled.poll(Instant.EPOCH));
        assertThat(failure, sameInstance(source.stampFailure));
        assertThat(failure.getSuppressed().length, is(failingClose ? 1 : 0));
        if (failingClose) {
            assertThat(failure.getSuppressed()[0], sameInstance(source.closeFailure));
        }
        assertThat(source.closed, is(2));
        assertThat(config.context().last().get("value").asInt().get(), is(1));

        source.stampFailure = null;
        source.closeFailure = null;
        assertThat(source.polled.poll(Instant.EPOCH), is(ChangeEventType.CHANGED));
        assertThat(source.closed, is(3));
        assertThat(config.context().last().get("value").asInt().get(), is(2));
        assertThat(source.polled.poll(Instant.EPOCH), is(ChangeEventType.UNCHANGED));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testClosesContentWhenParserCannotBeSelected(boolean missingMediaType) {
        var source = new ReloadSource(Optional.empty(),
                                      missingMediaType ? Optional.empty() : Optional.of(MediaTypes.create("test/unknown")));

        assertThrows(ConfigException.class, () -> createConfig(source));
        assertThat(source.closed, is(1));
    }

    @Test
    void testCloseFailureDoesNotReplaceParseFailure() {
        var parser = new FailingParser();
        parser.failure = new ConfigException("Invalid content");
        var source = new ReloadSource(Optional.of(parser), Optional.empty());
        source.closeFailure = new IllegalStateException("Cannot close content");

        var failure = assertThrows(ConfigException.class, () -> createConfig(source));

        assertThat(failure, sameInstance(parser.failure));
        assertThat(failure.getSuppressed().length, is(1));
        assertThat(failure.getSuppressed()[0], sameInstance(source.closeFailure));
        assertThat(source.closed, is(1));
    }

    @Test
    void testContentClosesAfterParserError() {
        var error = new AssertionError("Parser failed");
        var parser = new FailingParser();
        parser.error = error;
        var source = new ReloadSource(Optional.of(parser), Optional.empty());
        source.closeFailure = new IllegalStateException("Cannot close content");

        assertThat(assertThrows(AssertionError.class, () -> createConfig(source)), sameInstance(error));
        assertThat(error.getSuppressed(), is(new Throwable[] {source.closeFailure}));
        assertThat(source.closed, is(1));
    }

    private static Config createConfig(ConfigSource source) {
        return Config.builder()
                .sources(source)
                .disableEnvironmentVariablesSource()
                .disableSystemPropertiesSource()
                .changesExecutor(Runnable::run)
                .build();
    }

    private static final class ReloadSource implements ConfigSource, ParsableSource, PollableSource<Integer> {
        private final Optional<ConfigParser> parser;
        private final Optional<MediaType> mediaType;
        private int revision = 1;
        private int closed;
        private PollingStrategy.Polled polled;
        private RuntimeException closeFailure;
        private RuntimeException stampFailure;

        private ReloadSource(Optional<ConfigParser> parser, Optional<MediaType> mediaType) {
            this.parser = parser;
            this.mediaType = mediaType;
        }

        @Override
        public Optional<ConfigParser.Content> load() {
            var stream = new ByteArrayInputStream(("value=" + revision).getBytes(StandardCharsets.UTF_8)) {
                @Override
                public void close() {
                    closed++;
                    if (closeFailure != null) {
                        throw closeFailure;
                    }
                }
            };
            int loadedRevision = revision;
            return Optional.of(new ConfigParser.Content() {
                private boolean contentClosed;

                @Override
                public InputStream data() {
                    return stream;
                }

                @Override
                public Charset charset() {
                    return StandardCharsets.UTF_8;
                }

                @Override
                public Optional<MediaType> mediaType() {
                    return mediaType;
                }

                @Override
                public Optional<Object> stamp() {
                    if (contentClosed) {
                        throw new IllegalStateException("Stamp accessed after content closed");
                    }
                    if (stampFailure != null) {
                        throw stampFailure;
                    }
                    return Optional.of(loadedRevision);
                }

                @Override
                public void close() {
                    contentClosed = true;
                    stream.close();
                }
            });
        }

        @Override
        public Optional<ConfigParser> parser() {
            return parser;
        }

        @Override
        public Optional<MediaType> mediaType() {
            return mediaType;
        }

        @Override
        public boolean isModified(Integer stamp) {
            return stamp != revision;
        }

        @Override
        public Optional<PollingStrategy> pollingStrategy() {
            return Optional.of(callback -> polled = callback);
        }
    }

    private static final class FailingParser implements ConfigParser {
        private ConfigException failure;
        private Error error;

        @Override
        public Set<MediaType> supportedMediaTypes() {
            return Set.of(MediaTypes.TEXT_PROPERTIES);
        }

        @Override
        public ObjectNode parse(Content content) {
            if (error != null) {
                throw error;
            }
            if (failure != null) {
                throw failure;
            }
            return ConfigParsers.properties().parse(content, ignored -> Optional.empty());
        }
    }
}
