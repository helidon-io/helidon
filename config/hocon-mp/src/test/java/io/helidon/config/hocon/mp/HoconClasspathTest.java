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

package io.helidon.config.hocon.mp;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import io.helidon.config.ConfigException;

import com.typesafe.config.ConfigException.Parse;
import com.typesafe.config.ConfigException.UnresolvedSubstitution;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HoconClasspathTest {
    @TempDir
    Path directory;

    @Test
    void wrapsMalformedClasspathContent() throws IOException {
        assertClasspathFailure("value = [", Parse.class);
    }

    @Test
    void wrapsUnresolvedClasspathContent() throws IOException {
        assertClasspathFailure("value = ${\"config-compatibility=missing\"}", UnresolvedSubstitution.class);
    }

    @Test
    void selectsVersionedSiblingForBaseApplication() throws IOException {
        URL jar = jar("one.jar", Map.of("conf/app.conf", "include \"sibling.conf\"",
                                       "conf/sibling.conf", "value=base",
                                       "META-INF/versions/9/conf/sibling.conf", "value=versioned"));
        withLoader(new URL[] {jar}, () -> {
            var sources = HoconMpConfigSource.classPath("conf/app.conf");
            assertThat(sources.size(), is(1));
            assertThat(sources.getFirst().getValue("value"), is("versioned"));
        });
    }

    @Test
    void selectsBaseSiblingForVersionedApplication() throws IOException {
        URL jar = jar("two.jar", Map.of("conf/app.conf", "value=unused",
                                       "META-INF/versions/9/conf/app.conf", "include \"sibling.conf\"",
                                       "conf/sibling.conf", "value=base"));
        withLoader(new URL[] {jar}, () ->
                assertThat(HoconMpConfigSource.classPath("conf/app.conf").getFirst().getValue("value"), is("base")));
    }

    @Test
    void keepsMultipleRootsAndProfilesAssociated() throws IOException {
        URL first = jar("first.jar", Map.of("conf/app.conf", "include \"sibling.conf\"",
                                           "conf/sibling.conf", "root=first",
                                           "META-INF/versions/9/conf/app-dev.conf", "include \"profile.conf\"",
                                           "conf/profile.conf", "profile=first"));
        URL second = jar("second.jar", Map.of("conf/app.conf", "include \"sibling.conf\"",
                                             "META-INF/versions/9/conf/sibling.conf", "root=second",
                                             "conf/app-dev.conf", "include \"profile.conf\"",
                                             "META-INF/versions/9/conf/profile.conf", "profile=second"));
        withLoader(new URL[] {first, second}, () -> {
            var sources = HoconMpConfigSource.classPath("conf/app.conf", "dev");
            assertThat(sources.size(), is(2));
            assertThat(sources.get(0).getValue("root"), is("first"));
            assertThat(sources.get(0).getValue("profile"), is("first"));
            assertThat(sources.get(1).getValue("root"), is("second"));
            assertThat(sources.get(1).getValue("profile"), is("second"));
        });
    }

    @Test
    void slashlessClasspathUrlsPreserveProfileValuesAndPrecedence() throws IOException {
        Map<String, List<URL>> resources = Map.of(
                "app.conf", List.of(memoryResource("memory:app.conf", "base=ok\nvalue=base")),
                "app-dev.conf", List.of(memoryResource("memory:app-dev.conf", "profile=dev\nvalue=profile")));
        withResources(resources, () -> {
            var sources = HoconMpConfigSource.classPath("app.conf", "dev");
            assertThat(sources.size(), is(1));
            assertThat(sources.get(0).getValue("base"), is("ok"));
            assertThat(sources.get(0).getValue("profile"), is("dev"));
            assertThat(sources.get(0).getValue("value"), is("profile"));
        });
    }

    @Test
    void slashlessClasspathUrlsLoadWithoutProfileResources() throws IOException {
        Map<String, List<URL>> resources = Map.of(
                "app.conf", List.of(memoryResource("memory:app.conf", "base=ok")));
        withResources(resources, () -> {
            var unprofiled = HoconMpConfigSource.classPath("app.conf");
            assertThat(unprofiled.size(), is(1));
            assertThat(unprofiled.get(0).getValue("base"), is("ok"));
            var missingProfile = HoconMpConfigSource.classPath("app.conf", "dev");
            assertThat(missingProfile.size(), is(1));
            assertThat(missingProfile.get(0).getValue("base"), is("ok"));
        });
    }

    @Test
    void slashlessClasspathUrlsKeepReversedProfilesAssociated() throws IOException {
        Map<String, List<URL>> resources = Map.of(
                "app.conf", List.of(memoryResource("memory:first!app.conf", "root=first\nvalue=base"),
                                     memoryResource("memory:second\\app.conf", "root=second\nvalue=base")),
                "app-dev.conf", List.of(memoryResource("memory:second\\app-dev.conf", "profile=second\nvalue=second"),
                                         memoryResource("memory:first!app-dev.conf", "profile=first\nvalue=first")));
        withResources(resources, () -> {
            var sources = HoconMpConfigSource.classPath("app.conf", "dev");
            assertThat(sources.size(), is(2));
            List<String> roots = List.of("first", "second");
            for (int i = 0; i < roots.size(); i++) {
                String root = roots.get(i);
                assertThat("Base from " + root, sources.get(i).getValue("root"), is(root));
                assertThat("Profile from " + root, sources.get(i).getValue("profile"), is(root));
                assertThat("Profile precedence for " + root, sources.get(i).getValue("value"), is(root));
            }
        });
    }

    @Test
    void classpathUrlsWithMixedSeparatorsKeepProfilesAssociated() throws IOException {
        for (String separator : List.of("!", "\\", ":")) {
            Map<String, List<URL>> resources = Map.of(
                    "app.conf", List.of(memoryResource("memory:/container/first" + separator + "app.conf",
                                                       "root=first\nvalue=base"),
                                         memoryResource("memory:/container/second" + separator + "app.conf",
                                                        "root=second\nvalue=base")),
                    "app-dev.conf", List.of(memoryResource("memory:/container/second" + separator + "app-dev.conf",
                                                           "profile=second\nvalue=profile")));
            withResources(resources, () -> {
                var sources = HoconMpConfigSource.classPath("app.conf", "dev");
                String description = "Origin separator " + separator;
                assertThat(description, sources.size(), is(2));
                assertThat(description, sources.get(0).getValue("root"), is("first"));
                assertThat(description, sources.get(0).getValue("profile"), nullValue());
                assertThat(description, sources.get(0).getValue("value"), is("base"));
                assertThat(description, sources.get(1).getValue("root"), is("second"));
                assertThat(description, sources.get(1).getValue("profile"), is("second"));
                assertThat(description, sources.get(1).getValue("value"), is("profile"));
            });
        }
    }

    @Test
    void fileClasspathUrlsKeepPunctuationInProfileFilenames() throws IOException {
        String resource = "app!+% ü.conf";
        List<String> profiles = List.of("prod!blue", "prod blue", "prod+blue", "prod%blue", "pröd");
        for (int i = 0; i < profiles.size(); i++) {
            String profile = profiles.get(i);
            Path root = Files.createDirectory(directory.resolve("root-" + i));
            Files.writeString(root.resolve(resource), "root=base\nvalue=base");
            Files.writeString(root.resolve("app!+% ü-" + profile + ".conf"), "profile=selected\nvalue=profile");
            withLoader(new URL[] {root.toUri().toURL()}, () -> {
                var sources = HoconMpConfigSource.classPath(resource, profile);
                assertThat(profile, sources.size(), is(1));
                assertThat(profile, sources.get(0).getValue("root"), is("base"));
                assertThat(profile, sources.get(0).getValue("profile"), is("selected"));
                assertThat(profile, sources.get(0).getValue("value"), is("profile"));
            });
        }
    }

    @Test
    void encodedClasspathFilenamesPreserveRawOrigins() throws IOException {
        for (String profile : List.of("prod!blue", "prod:blue", "prod😀")) {
            String encodedProfile = profile.replace("!", "%21").replace(":", "%3a").replace("😀", "%f0%9f%98%80");
            Map<String, List<URL>> resources = Map.of(
                    "app +% ü.conf", List.of(memoryResource("memory:/container/%25first!%61pp%20%2b%25%20%c3%bc.conf",
                                                           "root=first\nvalue=base"),
                                             memoryResource("memory:/container/%2525first!app%20+%25%20ü.conf",
                                                            "root=second\nvalue=base")),
                    "app +% ü-" + profile + ".conf",
                    List.of(memoryResource("memory:/container/%2525first!app%20%2B%25%20%C3%BC-" + encodedProfile + ".conf",
                                           "profile=second\nvalue=profile")));
            withResources(resources, () -> {
                var sources = HoconMpConfigSource.classPath("app +% ü.conf", profile);
                assertThat(profile, sources.size(), is(2));
                assertThat(profile, sources.get(0).getValue("root"), is("first"));
                assertThat(profile, sources.get(0).getValue("profile"), nullValue());
                assertThat(profile, sources.get(0).getValue("value"), is("base"));
                assertThat(profile, sources.get(1).getValue("root"), is("second"));
                assertThat(profile, sources.get(1).getValue("profile"), is("second"));
                assertThat(profile, sources.get(1).getValue("value"), is("profile"));
            });
        }
    }

    @Test
    void classpathUrlSuffixesKeepProfilesAssociated() throws IOException {
        for (String suffix : List.of("?revision=v1:2", "#section:a", "?revision=v1:2#section:a", "?", "#", "?#")) {
            Map<String, List<URL>> resources = Map.of(
                    "app.conf", List.of(memoryResource("memory:/container/first!app.conf" + suffix,
                                                       "root=first\nvalue=base"),
                                         memoryResource("memory:/container/second!app.conf" + suffix,
                                                        "root=second\nvalue=base")),
                    "app-dev.conf", List.of(memoryResource("memory:/container/second!app-dev.conf" + suffix,
                                                           "profile=second\nvalue=profile")));
            withResources(resources, () -> {
                var sources = HoconMpConfigSource.classPath("app.conf", "dev");
                assertThat(suffix, sources.size(), is(2));
                assertThat(suffix, sources.get(0).getValue("root"), is("first"));
                assertThat(suffix, sources.get(0).getValue("profile"), nullValue());
                assertThat(suffix, sources.get(0).getValue("value"), is("base"));
                assertThat(suffix, sources.get(1).getValue("root"), is("second"));
                assertThat(suffix, sources.get(1).getValue("profile"), is("second"));
                assertThat(suffix, sources.get(1).getValue("value"), is("profile"));
            });
        }
    }

    @Test
    void encodedLiteralQueryAndFragmentCharactersKeepProfilesAssociated() throws IOException {
        Map<String, List<URL>> resources = Map.of(
                "app?#.conf", List.of(memoryResource("memory:/container/first!app%3f%23.conf?revision=v1:2#section:a",
                                                     "root=first\nvalue=base"),
                                       memoryResource("memory:/container/second!app%3F%23.conf?revision=v1:2#section:a",
                                                      "root=second\nvalue=base")),
                "app?#-dev.conf", List.of(memoryResource("memory:/container/second!app%3f%23-dev.conf?revision=v1:2#section:a",
                                                         "profile=second\nvalue=profile")));
        withResources(resources, () -> {
            var sources = HoconMpConfigSource.classPath("app?#.conf", "dev");
            assertThat(sources.size(), is(2));
            assertThat(sources.get(0).getValue("root"), is("first"));
            assertThat(sources.get(0).getValue("profile"), nullValue());
            assertThat(sources.get(0).getValue("value"), is("base"));
            assertThat(sources.get(1).getValue("root"), is("second"));
            assertThat(sources.get(1).getValue("profile"), is("second"));
            assertThat(sources.get(1).getValue("value"), is("profile"));
        });
    }

    @Test
    void unmappedClasspathFilenamesRetainOriginFallback() throws IOException {
        for (String suffix : List.of("", "?revision=v1:2", "#section:a", "?revision=v1:2#section:a")) {
            Map<String, List<URL>> resources = Map.of(
                    "app.conf", List.of(memoryResource("memory:/container/first!base.data" + suffix,
                                                       "root=first\nvalue=base"),
                                         memoryResource("memory:/container/second!base.data" + suffix,
                                                        "root=second\nvalue=base")),
                    "app-dev.conf", List.of(memoryResource("memory:/container/second!profile.data" + suffix,
                                                           "profile=second\nvalue=profile")));
            withResources(resources, () -> {
                var sources = HoconMpConfigSource.classPath("app.conf", "dev");
                assertThat(suffix, sources.size(), is(2));
                assertThat(suffix, sources.get(0).getValue("root"), is("first"));
                assertThat(suffix, sources.get(0).getValue("profile"), nullValue());
                assertThat(suffix, sources.get(0).getValue("value"), is("base"));
                assertThat(suffix, sources.get(1).getValue("root"), is("second"));
                assertThat(suffix, sources.get(1).getValue("profile"), is("second"));
                assertThat(suffix, sources.get(1).getValue("value"), is("profile"));
            });
        }
    }

    @Test
    void arbitraryUrlRetainsPhysicalSiblingSelection() throws IOException {
        URL jar = jar("url.jar", Map.of("conf/app.conf", "include \"sibling.conf\"",
                                       "conf/sibling.conf", "value=base",
                                       "META-INF/versions/9/conf/sibling.conf", "value=versioned"));
        URL resource = new URL("jar:" + jar + "!/conf/app.conf");
        try (var jarFile = ((JarURLConnection) resource.openConnection()).getJarFile()) {
            assertThat(HoconMpConfigSource.create(resource).getValue("value"), is("base"));
        }
    }

    @Test
    void fallbackUsesOriginalLoaderAfterContextLoaderChanges() throws IOException {
        URL root = jar("root.jar", Map.of("conf/app.conf", "include \"sibling.conf\""));
        URL sibling = jar("sibling.jar", Map.of("conf/sibling.conf", "value=original-loader"));
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var unrelated = new URLClassLoader(new URL[0], null);
             var loader = new URLClassLoader(new URL[] {root, sibling}, null) {
                 @Override
                 public Enumeration<URL> getResources(String name) throws IOException {
                     Enumeration<URL> resources = super.getResources(name);
                     if (name.equals("conf/app.conf")) {
                         Thread.currentThread().setContextClassLoader(unrelated);
                     }
                     return resources;
                 }
             }) {
            Thread.currentThread().setContextClassLoader(loader);
            assertThat(HoconMpConfigSource.classPath("conf/app.conf").getFirst().getValue("value"),
                       is("original-loader"));
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    private static URL memoryResource(String location, String content) throws IOException {
        return new URL(null, location, new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL url) {
                return new URLConnection(url) {
                    @Override
                    public void connect() {
                    }

                    @Override
                    public InputStream getInputStream() {
                        return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
                    }
                };
            }
        });
    }

    private static void withResources(Map<String, List<URL>> resources, Runnable assertion) {
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try {
            Thread.currentThread().setContextClassLoader(new ClassLoader(null) {
                @Override
                public URL getResource(String name) {
                    List<URL> matches = resources.getOrDefault(name, List.of());
                    return matches.isEmpty() ? null : matches.getFirst();
                }

                @Override
                public Enumeration<URL> getResources(String name) {
                    return Collections.enumeration(resources.getOrDefault(name, List.of()));
                }
            });
            assertion.run();
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    private void assertClasspathFailure(String content, Class<? extends RuntimeException> cause) throws IOException {
        URL root = jar("failure.jar", Map.of("conf/app.conf", content, "conf/app-dev.conf", content));
        withLoader(new URL[] {root}, () -> {
            ConfigException base = assertThrows(ConfigException.class, () -> HoconMpConfigSource.classPath("conf/app.conf"));
            assertThat(base.getMessage(), is("Failed to configure HOCON/JSON config source"));
            assertThat(base.getCause(), instanceOf(cause));
            ConfigException profile = assertThrows(ConfigException.class,
                                                  () -> HoconMpConfigSource.classPath("conf/app.conf", "dev"));
            assertThat(profile.getMessage(), is("Failed to configure HOCON/JSON config source"));
            assertThat(profile.getCause(), instanceOf(cause));
        });
    }

    private URL jar(String name, Map<String, String> entries) throws IOException {
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MULTI_RELEASE, "true");
        Path file = directory.resolve(name);
        try (var output = new JarOutputStream(Files.newOutputStream(file), manifest)) {
            for (var entry : entries.entrySet()) {
                output.putNextEntry(new JarEntry(entry.getKey()));
                output.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
        return file.toUri().toURL();
    }

    private void withLoader(URL[] roots, Runnable assertion) throws IOException {
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(roots, null)) {
            Thread.currentThread().setContextClassLoader(loader);
            assertion.run();
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }
}
