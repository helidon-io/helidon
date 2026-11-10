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

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

import io.helidon.common.Api;
import io.helidon.common.LazyValue;
import io.helidon.common.media.type.MediaType;
import io.helidon.common.media.type.MediaTypes;
import io.helidon.config.spi.ConfigParser;
import io.helidon.config.spi.ConfigParser.Content;
import io.helidon.config.spi.ConfigSource;
import io.helidon.config.spi.ParsableSource;

/**
 * {@link io.helidon.config.spi.ConfigSource} implementation that loads configuration content from a resource on a classpath.
 * Classpath config source does not support changes (neither through polling nor through change notifications).
 */
@Api.Stable
public class ClasspathConfigSource extends AbstractConfigSource implements ConfigSource,
                                                                           ParsableSource {
    private final ClassLoader classLoader;
    private final String resource;
    private final URL resourceUrl;
    private final LazyValue<Optional<MediaType>> mediaType;
    private final ResourceLookup sharedResources;

    ClasspathConfigSource(Builder builder) {
        super(builder);

        this.classLoader = builder.classLoader;
        this.resource = builder.resource;
        this.resourceUrl = builder.url;
        this.sharedResources = builder.sharedResources;

        mediaType = LazyValue.create(() -> {
            if (resourceUrl == null) {
                return MediaTypes.detectType(resource);
            } else {
                return MediaTypes.detectType(resourceUrl);
            }
        });
    }

    /**
     * Initializes config source instance from configuration properties.
     * <p>
     * Mandatory {@code properties}, see {@link io.helidon.config.ConfigSources#classpath(String)}:
     * <ul>
     * <li>{@code resource} - type {@code String}</li>
     * </ul>
     * Optional {@code properties}: see {@link AbstractConfigSourceBuilder#config(io.helidon.config.Config)}.
     *
     * @param metaConfig meta-configuration used to initialize returned config source instance from.
     * @return new instance of config source described by {@code metaConfig}
     * @throws MissingValueException  in case the configuration tree does not contain all expected sub-nodes
     *                                required by the mapper implementation to provide instance of Java type.
     * @throws ConfigMappingException in case the mapper fails to map the (existing) configuration tree represented by the
     *                                supplied configuration node to an instance of a given Java type.
     * @see io.helidon.config.ConfigSources#classpath(String)
     * @see AbstractConfigSourceBuilder#config(Config)
     */
    public static ClasspathConfigSource create(Config metaConfig) throws ConfigMappingException, MissingValueException {
        return builder()
                .config(metaConfig)
                .build();
    }

    /**
     * Create a config source for the first resource on the classpath.
     *
     * @param resource resource to find
     * @return a config source based on the classpath resource
     */
    public static ClasspathConfigSource create(String resource) {
        return builder().resource(resource).build();
    }

    /**
     * Create config source for each resource on the classpath.
     *
     * @param resource resource to find
     * @return a collection of sources for each resource present on the classpath, always at least one
     */
    public static Collection<? super ClasspathConfigSource> createAll(String resource) {
        ClassLoader classLoader = contextClassLoader();
        List<URL> resources = Collections.list(findAllResources(classLoader, resource));

        if (!resources.isEmpty()) {
            var sharedResources = resources.size() > 1 ? new ResourceLookup(classLoader) : null;
            List<? super ClasspathConfigSource> sources = new LinkedList<>();
            for (URL url : resources) {
                sources.add(builder().resource(resource).url(url).sharedResources(sharedResources).build());
            }
            return sources;
        } else {
            // there is none - let the default source handle it, to manage optional vs. mandatory
            // with configuration and not an empty list
            return List.of(create(resource));
        }
    }

    /**
     * Create config source for each resource on the classpath.
     *
     * @param metaConfig meta configuration of the config source
     * @return a collection of sources for each resource present on the classpath
     */
    public static List<ConfigSource> createAll(Config metaConfig) {
        // this must fail if the resource is not defined
        String resource = metaConfig.get("resource").asString().get();
        ClassLoader classLoader = contextClassLoader();
        List<URL> resources = Collections.list(findAllResources(classLoader, resource));

        if (!resources.isEmpty()) {
            var sharedResources = resources.size() > 1 ? new ResourceLookup(classLoader) : null;
            List<ConfigSource> sources = new LinkedList<>();
            for (URL url : resources) {
                sources.add(builder()
                                    .config(metaConfig)
                                    // url must be configured after meta config, to override the default
                                    .url(url)
                                    .sharedResources(sharedResources)
                                    .build());
            }
            return sources;
        } else {
            // there is none - let the default source handle it, to manage optional vs. mandatory
            // with configuration and not an empty list
            return List.of(create(metaConfig));
        }
    }

    /**
     * Create a new fluent API builder for classpath config source.
     *
     * @return a new builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    protected String uid() {
        return (null == resourceUrl) ? resource : resourceUrl.toString();
    }

    @Override
    public Optional<Content> load() throws ConfigException {
        if (resourceUrl == null) {
            return Optional.empty();
        }

        InputStream inputStream;
        try {
            inputStream = resourceUrl.openStream();
        } catch (IOException e) {
            throw new ConfigException("Failed to read configuration from classpath, resource: " + resource, e);
        }

        Content.Builder builder = Content.builder()
                .data(inputStream);

        mediaType.get().ifPresent(builder::mediaType);

        return Optional.of(builder.build());
    }

    @Override
    public Function<String, Optional<InputStream>> relativeResolver() {
        return it -> {
            if (resourceUrl == null) {
                return Optional.empty();
            }
            String resourceToFind = resource.substring(0, resource.lastIndexOf('/') + 1) + it;
            String normalized;
            try {
                // Anchor the logical name so a colon or leading slashes cannot become a scheme or authority.
                normalized = new URI(null, null, "/./" + resourceToFind, null).normalize().getPath();
            } catch (URISyntaxException e) {
                throw new ConfigException("Failed to read configuration from classpath, resource: " + resourceToFind, e);
            }
            if (normalized.startsWith("/../") || normalized.equals("/..")) {
                return Optional.empty();
            }
            String cleaned = normalized.substring(1);
            try {
                var connection = relativeConnection(it, cleaned);
                connection.setUseCaches(false);
                return Optional.of(connection.getInputStream());
            } catch (IOException | UncheckedIOException e) {
                IOException cause = e instanceof UncheckedIOException unchecked ? unchecked.getCause() : (IOException) e;
                if (!(cause instanceof FileNotFoundException)) {
                    throw new ConfigException("Failed to read configuration from classpath, resource: " + resourceToFind, cause);
                }
                URL fallbackUrl = sharedResources == null ? classLoader.getResource(cleaned) : sharedResources.fallback(cleaned);
                if (fallbackUrl == null) {
                    return Optional.empty();
                }
                try {
                    var connection = fallbackUrl.openConnection();
                    connection.setUseCaches(false);
                    return Optional.of(connection.getInputStream());
                } catch (IOException fallbackException) {
                    throw new ConfigException("Failed to read configuration from classpath, resource: " + resourceToFind,
                                              fallbackException);
                }
            }
        };
    }

    @Override
    public String toString() {
        return "classpath: " + resource;
    }

    @Override
    public Optional<MediaType> mediaType() {
        return super.mediaType();
    }

    @Override
    public Optional<ConfigParser> parser() {
        return super.parser();
    }

    private static Enumeration<URL> findAllResources(ClassLoader classLoader, String resource) {
        String cleaned = resource.startsWith("/") ? resource.substring(1) : resource;
        try {
            return classLoader.getResources(cleaned);
        } catch (IOException e) {
            throw new ConfigException("Could not access config resource " + resource, e);
        }
    }

    private static ClassLoader contextClassLoader() {
        ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
        return classLoader == null ? ClasspathConfigSource.class.getClassLoader() : classLoader;
    }

    private static OriginKey originKey(URL url, boolean archive) {
        String external = url.toExternalForm();
        // Preserve existing archive identity and unusual custom URL syntax.
        if (archive || !StandardCharsets.UTF_8.newEncoder().canEncode(external)) {
            return new OriginKey(archive, null, external, 0);
        }
        StringBuilder ascii = new StringBuilder(external.length());
        for (byte octet : external.getBytes(StandardCharsets.UTF_8)) {
            int value = octet & 0xff;
            if (value < 0x80) {
                ascii.append((char) value);
            } else {
                ascii.append('%')
                        .append(Character.forDigit(value >>> 4, 16))
                        .append(Character.forDigit(value & 0xf, 16));
            }
        }
        try {
            URI uri = new URI(ascii.toString());
            int leadingSlashes = 0;
            if ("file".equals(uri.getScheme()) && !uri.isOpaque()) {
                // URI normalization collapses leading slashes, which can distinguish UNC paths.
                String path = uri.getRawPath();
                while (leadingSlashes < path.length() && path.charAt(leadingSlashes) == '/') {
                    leadingSlashes++;
                }
                uri = uri.normalize();
            }
            return new OriginKey(false, uri, null, leadingSlashes);
        } catch (URISyntaxException _) {
            return new OriginKey(false, null, external, 0);
        }
    }

    @SuppressWarnings("deprecation") // URL context resolution also supports opaque jar URLs.
    private URLConnection relativeConnection(String relativeResource, String cleaned) {
        try {
            var connection = resourceUrl.openConnection();
            // Resolve the logical resource name through the original loader for multi-release JAR selection,
            // but keep the sibling in the same JAR when createAll() finds resources in several classpath roots.
            OriginKey origin = connection instanceof JarURLConnection jar
                    ? originKey(jar.getJarFileURL(), true)
                    : originKey(new URL(resourceUrl,
                                        new URI(null, null, "./" + relativeResource, null).normalize().getRawPath()), false);
            URLConnection sibling = findInOrigin(cleaned, origin);
            if (sibling == null && !(connection instanceof JarURLConnection)) {
                int colon = cleaned.indexOf(':');
                int slash = cleaned.indexOf('/');
                if (colon >= 0 && (slash < 0 || colon < slash)) {
                    // URLClassLoader needs a path anchor for a literal colon in the first directory-root segment.
                    sibling = findInOrigin("./" + cleaned, origin);
                }
            }
            if (sibling != null) {
                return sibling;
            }
            if (connection instanceof JarURLConnection) {
                // A literal colon at the JAR root is not discoverable through URLClassLoader lookup.
                // Retain the archive-relative fallback, after the logical classpath-root check.
                String relativePath = new URI(null, null, "./" + relativeResource, null).getRawPath();
                return new URL(resourceUrl, relativePath).openConnection();
            }
            // A synthesized file URL can escape its classpath root or bypass the original loader's policy.
            throw new FileNotFoundException(cleaned);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (URISyntaxException e) {
            String resourceToFind = resource.substring(0, resource.lastIndexOf('/') + 1) + relativeResource;
            throw new ConfigException("Failed to read configuration from classpath, resource: " + resourceToFind, e);
        }
    }

    private URLConnection findInOrigin(String resource, OriginKey origin) throws IOException {
        if (sharedResources != null) {
            URL sibling = sharedResources.inOrigin(resource, origin);
            return sibling == null ? null : sibling.openConnection();
        }
        Enumeration<URL> resources = classLoader.getResources(resource);
        while (resources.hasMoreElements()) {
            var candidate = resources.nextElement().openConnection();
            OriginKey candidateOrigin = candidate instanceof JarURLConnection jar
                    ? originKey(jar.getJarFileURL(), true) : originKey(candidate.getURL(), false);
            if (origin.equals(candidateOrigin)) {
                return candidate;
            }
        }
        return null;
    }

    private record OriginKey(boolean archive, URI uri, String raw, int leadingSlashes) {
    }

    // Classpath sources do not watch for changes. Share resource selection only within one createAll source group.
    private static final class ResourceLookup {
        private final ClassLoader classLoader;
        private final Map<String, Map<OriginKey, URL>> originResources = new HashMap<>();
        private final Map<String, Optional<URL>> fallbackResources = new HashMap<>();
        private final ReentrantLock lock = new ReentrantLock();

        private ResourceLookup(ClassLoader classLoader) {
            this.classLoader = classLoader;
        }

        private URL inOrigin(String resource, OriginKey origin) {
            lock.lock();
            try {
                Map<OriginKey, URL> byOrigin = originResources.get(resource);
                if (byOrigin == null) {
                    byOrigin = new HashMap<>();
                    Enumeration<URL> resources = classLoader.getResources(resource);
                    while (resources.hasMoreElements()) {
                        URL candidate = resources.nextElement();
                        var connection = candidate.openConnection();
                        OriginKey candidateOrigin = connection instanceof JarURLConnection jar
                                ? originKey(jar.getJarFileURL(), true) : originKey(candidate, false);
                        byOrigin.putIfAbsent(candidateOrigin, candidate);
                    }
                    originResources.put(resource, byOrigin);
                }
                return byOrigin.get(origin);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                lock.unlock();
            }
        }

        private URL fallback(String resource) {
            lock.lock();
            try {
                Optional<URL> fallback = fallbackResources.get(resource);
                if (fallback == null) {
                    // getResource can express a different preference from getResources in a custom classloader.
                    fallback = Optional.ofNullable(classLoader.getResource(resource));
                    fallbackResources.put(resource, fallback);
                }
                return fallback.orElse(null);
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Classpath ConfigSource Builder.
     * <p>
     * It allows to configure following properties:
     * <ul>
     * <li>{@code resource} - configuration resource name;</li>
     * <li>{@code optional} - is existence of configuration resource mandatory (by default) or is {@code optional}?</li>
     * <li>{@code media-type} - configuration content media type to be used to look for appropriate {@link ConfigParser};</li>
     * <li>{@code parser} - or directly set {@link ConfigParser} instance to be used to parse the source;</li>
     * </ul>
     * <p>
     * If the ConfigSource is {@code mandatory} and a {@code resource} does not exist
     * then {@link io.helidon.config.spi.ParsableSource#load} throws {@link ConfigException}.
     * <p>
     * If {@code media-type} not set it tries to guess it from resource extension.
     */
    public static final class Builder extends AbstractConfigSourceBuilder<Builder, Void>
            implements ParsableSource.Builder<Builder>,
                       io.helidon.common.Builder<Builder, ClasspathConfigSource> {

        private ClassLoader classLoader;
        private String resource;
        private URL url;
        private ResourceLookup sharedResources;

        /**
         * Initialize builder.
         */
        private Builder() {
        }

        /**
         * Builds new instance of Classpath ConfigSource.
         * <p>
         * If {@code media-type} not set it tries to guess it from resource extension before parsing.
         *
         * @return new instance of Classpath ConfigSource.
         */
        @Override
        public ClasspathConfigSource build() {
            return new ClasspathConfigSource(this);
        }

        /**
         * {@inheritDoc}
         * <ul>
         *     <li>{@code resource} - the classpath resource to load</li>
         * </ul>
         * @param metaConfig configuration properties used to configure a builder instance.
         * @return updated builder instance
         */
        @Override
        public Builder config(Config metaConfig) {
            metaConfig.get("resource").asString().ifPresent(this::resource);
            return super.config(metaConfig);
        }

        @Override
        public Builder parser(ConfigParser parser) {
            return super.parser(parser);
        }

        @Override
        public Builder mediaType(MediaType mediaType) {
            return super.mediaType(mediaType);
        }

        /**
         * Configure the classpath resource to load the configuration from.
         *
         * @param resource resource on classpath
         * @return updated builder instance
         */
        public Builder resource(String resource) {
            String cleaned = resource.startsWith("/") ? resource.substring(1) : resource;

            this.resource = resource;
            this.classLoader = contextClassLoader();

            // the URL may not exist, and that is fine - maybe we are an optional config source
            this.url = classLoader.getResource(cleaned);

            return this;
        }

        private Builder url(URL url) {
            this.url = url;
            return this;
        }

        private Builder sharedResources(ResourceLookup sharedResources) {
            this.sharedResources = sharedResources;
            if (sharedResources != null) {
                this.classLoader = sharedResources.classLoader;
            }
            return this;
        }
    }
}
