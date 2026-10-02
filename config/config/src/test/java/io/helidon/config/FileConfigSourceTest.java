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

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.Provider;
import java.security.Security;
import java.util.Optional;

import io.helidon.common.media.type.MediaType;
import io.helidon.common.media.type.MediaTypes;
import io.helidon.config.spi.ConfigParser;
import io.helidon.config.spi.ConfigSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.helidon.common.testing.junit5.OptionalMatcher.optionalValue;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.typeCompatibleWith;
import static org.hamcrest.core.Is.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Tests {@link io.helidon.config.FileConfigSource}.
 */
public class FileConfigSourceTest {

    private static final MediaType TEST_MEDIA_TYPE = MediaTypes.create("my/media/type");
    private static final String RELATIVE_PATH_TO_RESOURCE = "/src/test/resources/";

    @Test
    void testBareRelativePathResolvesSibling() throws IOException {
        FileConfigSource source = ConfigSources.file("application.conf").build();

        try (var stream = source.relativeResolver().apply("pom.xml").orElseThrow()) {
            assertThat(new String(stream.readAllBytes(), StandardCharsets.UTF_8), is(Files.readString(Path.of("pom.xml"))));
        }
        assertThat(source.relativeResolver().apply("missing-configuration-include.conf"), is(Optional.empty()));
    }

    @Test
    void testRootPathResolvesInclude() throws IOException {
        Path include = Path.of("pom.xml").toAbsolutePath();
        FileConfigSource source = ConfigSources.file(include.getRoot()).build();

        try (var stream = source.relativeResolver().apply(include.toString()).orElseThrow()) {
            assertThat(new String(stream.readAllBytes(), StandardCharsets.UTF_8), is(Files.readString(include)));
        }
    }

    @Test
    public void testDescriptionMandatory() {
        ConfigSource configSource = ConfigSources.file("application.conf").build();

        assertThat(configSource.description(), is("FileConfig[application.conf]"));
    }

    @Test
    public void testDescriptionOptional() {
        ConfigSource configSource = ConfigSources.file("application.conf").optional().build();

        assertThat(configSource.description(), is("FileConfig[application.conf]?"));
    }

    @Test
    public void testGetMediaTypeSet() {
        FileConfigSource configSource = ConfigSources.file("application.conf")
                .optional()
                .mediaType(TEST_MEDIA_TYPE)
                .build();

        assertThat(configSource.mediaType(), is(Optional.of(TEST_MEDIA_TYPE)));
    }

    @Test
    public void testGetMediaTypeUnknown() {
        FileConfigSource configSource = ConfigSources.file("application.unknown")
                .optional()
                .build();

        assertThat(configSource.mediaType(), is(Optional.empty()));
    }

    @Test
    public void testLoadNotExists() {
        FileConfigSource configSource = ConfigSources.file("application.unknown")
                .build();

        assertThat(configSource.load(), is(Optional.empty()));
    }

    @Test
    public void testLoadExists() throws IOException {
        Path path = Paths.get(getDir() + "io/helidon/config/application.conf");
        FileConfigSource configSource = ConfigSources.file(path)
                .mediaType(MediaTypes.APPLICATION_HOCON)
                .build();

        assertThat(configSource.mediaType(), optionalValue(is(MediaTypes.APPLICATION_HOCON)));
        assertThat(configSource.target(), is(path));
        assertThat(configSource.targetType(), is(typeCompatibleWith(Path.class)));
        assertThat(configSource.exists(), is(true));

        Optional<ConfigParser.Content> maybeContent = configSource.load();
        assertThat(maybeContent, not(Optional.empty()));
        ConfigParser.Content content = maybeContent.get();

        try {
            InputStream data = content.data();
            char first = (char) new InputStreamReader(data).read();
            assertThat(first, is('#'));
        } catch (IOException e) {
            fail("Cannot read from source's reader");
        } finally {
            content.data().close();
        }

        Optional<Object> maybeStamp = content.stamp();
        assertThat(maybeStamp, not(Optional.empty()));
        Object stamp = maybeStamp.get();
        assertThat(configSource.isModified((byte[]) stamp), is(false));
    }

    @ParameterizedTest
    @CsvSource({
            "application.conf, src/test/resources/io/helidon/config/application.conf",
            "src/test/resources/io/helidon/config/application.conf, application.conf"
    })
    void testRelativeResolver(String configPath, String includePath) throws IOException {
        FileConfigSource configSource = ConfigSources.file(configPath).build();

        try (InputStream data = configSource.relativeResolver().apply(includePath).orElseThrow()) {
            assertThat(new String(data.readAllBytes(), StandardCharsets.UTF_8), containsString("greeting = \"Hello\""));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"application.conf", "src/test/resources/io/helidon/config/application.conf"})
    void testRelativeResolverAbsoluteInclude(String configPath) throws IOException {
        FileConfigSource configSource = ConfigSources.file(configPath).build();
        Path includePath = Path.of("src/test/resources/io/helidon/config/application.conf").toAbsolutePath();

        try (InputStream data = configSource.relativeResolver().apply(includePath.toString()).orElseThrow()) {
            assertThat(new String(data.readAllBytes(), StandardCharsets.UTF_8), containsString("greeting = \"Hello\""));
        }
    }

    @Test
    void testRelativeResolverMissingIncludeWithoutParent() {
        FileConfigSource configSource = ConfigSources.file("application.conf").build();

        assertThat(configSource.relativeResolver().apply("missing-application.conf"), is(Optional.empty()));
    }

    @Test
    public void testLoadWithoutMD5Digest() {
        Provider sunProvider = Security.getProvider("SUN");
        try {
            Security.removeProvider(sunProvider.getName());
            FileConfigSource configSource = ConfigSources.file("application.conf").build();
            Exception e = assertThrows(ConfigException.class, () -> configSource.load());
            assertThat(e.getMessage(), containsString(FileSourceHelper.ALGORITHM_SHA256));
        } finally {
            Security.addProvider(sunProvider);
        }
    }

    @Test
    public void testLoadWithSpecifiedDigestAlgorithm() {
        String dummyAlgorithm = "dummy-algorithm";
        System.setProperty(FileSourceHelper.PROPERTY_DIGEST_ALGORITHM, dummyAlgorithm);
        try {
            FileConfigSource configSource = ConfigSources.file("application.conf").build();
            Exception e = assertThrows(ConfigException.class, () -> configSource.load());
            assertThat(e.getMessage(), containsString(dummyAlgorithm));
        } finally {
            System.clearProperty(FileSourceHelper.PROPERTY_DIGEST_ALGORITHM);
        }

    }

    @Test
    public void testBuilder() {
        ConfigSource configSource = ConfigSources.file("application.conf").build();

        assertThat(configSource, notNullValue());
    }

    @Test
    public void testBuilderWithMediaType() {
        ConfigSource configSource = ConfigSources.file("application.conf")
                .mediaType(MediaTypes.APPLICATION_HOCON)
                .build();

        assertThat(configSource, notNullValue());
    }

    private static String getDir() {
        return Paths.get("").toAbsolutePath() + RELATIVE_PATH_TO_RESOURCE;
    }
}
