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

package io.helidon.config.mp;

import java.io.ByteArrayInputStream;
import java.util.Optional;
import java.util.Set;

import io.helidon.common.media.type.MediaType;
import io.helidon.common.media.type.MediaTypes;
import io.helidon.config.ConfigException;
import io.helidon.config.spi.ConfigNode;
import io.helidon.config.spi.ConfigParser;
import io.helidon.config.spi.ConfigSource;
import io.helidon.config.spi.ParsableSource;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MpHelidonSourceTest {
    @Test
    void closesContentAfterParsing() {
        var stream = new TrackedStream(false);
        var source = new TestSource(stream, false, true);
        assertThat(MpHelidonSource.create(source).getValue("key"), is("value"));
        assertThat(stream.closed, is(true));
    }

    @Test
    void closesContentWhenMediaTypeIsMissing() {
        var stream = new TrackedStream(false);
        assertThrows(ConfigException.class, () -> MpHelidonSource.create(new TestSource(stream, false, false)));
        assertThat(stream.closed, is(true));
    }

    @Test
    void closesContentWhenParserIsMissing() {
        var stream = new TrackedStream(false);
        assertThrows(ConfigException.class, () -> MpHelidonSource.create(new TestSource(stream, true, false)));
        assertThat(stream.closed, is(true));
    }

    @Test
    void preservesParseFailureAndSuppressesCloseFailure() {
        var stream = new TrackedStream(true);
        var failure = new ConfigException("parse failed");
        var source = new TestSource(stream, false, true) {
            @Override
            public Optional<ConfigParser> parser() {
                return Optional.of(new ConfigParser() {
                    @Override
                    public Set<MediaType> supportedMediaTypes() {
                        return Set.of();
                    }

                    @Override
                    public ConfigNode.ObjectNode parse(Content content) {
                        throw failure;
                    }
                });
            }
        };
        assertThat(assertThrows(ConfigException.class, () -> MpHelidonSource.create(source)), sameInstance(failure));
        assertThat(stream.closed, is(true));
        assertThat(failure.getSuppressed().length, is(1));
    }

    @Test
    void reportsCloseFailureAfterSuccessfulParsing() {
        var stream = new TrackedStream(true);
        assertThrows(RuntimeException.class, () -> MpHelidonSource.create(new TestSource(stream, false, true)));
        assertThat(stream.closed, is(true));
    }

    private static class TestSource implements ConfigSource, ParsableSource {
        private final TrackedStream stream;
        private final boolean mediaType;
        private final boolean parser;

        private TestSource(TrackedStream stream, boolean mediaType, boolean parser) {
            this.stream = stream;
            this.mediaType = mediaType;
            this.parser = parser;
        }

        @Override
        public Optional<ConfigParser.Content> load() {
            return Optional.of(ConfigParser.Content.builder().data(stream).build());
        }

        @Override
        public Optional<MediaType> mediaType() {
            return mediaType || parser ? Optional.of(MediaTypes.create("application/x-no-parser")) : Optional.empty();
        }

        @Override
        public Optional<ConfigParser> parser() {
            if (!parser) {
                return Optional.empty();
            }
            return Optional.of(new ConfigParser() {
                @Override
                public Set<MediaType> supportedMediaTypes() {
                    return Set.of();
                }

                @Override
                public ConfigNode.ObjectNode parse(Content content) {
                    return ConfigNode.ObjectNode.builder().addValue("key", "value").build();
                }
            });
        }
    }

    private static final class TrackedStream extends ByteArrayInputStream {
        private final boolean failClose;
        private boolean closed;

        private TrackedStream(boolean failClose) {
            super(new byte[0]);
            this.failClose = failClose;
        }

        @Override
        public void close() {
            closed = true;
            if (failClose) {
                throw new IllegalStateException("close failed");
            }
        }
    }
}
