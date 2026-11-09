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

package io.helidon.webserver.staticcontent;

import java.io.File;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.common.configurable.AllowList;
import io.helidon.http.ForbiddenException;
import io.helidon.http.Method;
import io.helidon.webserver.http.HttpService;
import io.helidon.webserver.http.ServerRequest;
import io.helidon.webserver.http.ServerResponse;

/**
 * Serves files from the filesystem as a static WEB content.
 */
class FileSystemContentHandler extends FileBasedContentHandler {
    private static final System.Logger LOGGER = System.getLogger(FileSystemContentHandler.class.getName());

    private final AtomicBoolean populatedInMemoryCache = new AtomicBoolean();
    private final Path root;
    private final AllowList hiddenPaths;
    // The configured location is pinned for the handler instance lifetime, including stop/start cycles.
    private final AtomicReference<Path> realRoot = new AtomicReference<>();
    private final Set<String> cacheInMemory;
    private final Map<String, InMemoryResource> inMemoryResources = new ConcurrentHashMap<>();

    FileSystemContentHandler(FileSystemHandlerConfig config) {
        super(config);

        this.root = config.location().toAbsolutePath().normalize();
        this.hiddenPaths = config.hiddenPaths();
        this.cacheInMemory = config.cachedFiles();
    }

    static HttpService create(FileSystemHandlerConfig config) {
        return create(config, false);
    }

    static HttpService create(FileSystemHandlerConfig config, boolean preCompressedEnabledDefault) {
        Path location = config.location();
        boolean directory = Files.isDirectory(location);
        if (config.preCompressedEnabled().isEmpty()) {
            config = FileSystemHandlerConfig.builder()
                    .from(config)
                    .preCompressedEnabled(directory && preCompressedEnabledDefault)
                    .build();
        }
        return directory ? new FileSystemContentHandler(config) : new SingleFileContentHandler(config);
    }

    @Override
    void populateCacheOnStart() {
        realRoot();
        if (populatedInMemoryCache.compareAndSet(false, true)) {
            for (String resource : cacheInMemory) {
                try {
                    addToInMemoryCache(resource);
                } catch (Exception e) {
                    LOGGER.log(Level.WARNING, "Failed to add file to in-memory cache", e);
                }
            }
        }
        super.populateCacheOnStart();
    }

    @Override
    void releaseCache() {
        populatedInMemoryCache.set(false);
        inMemoryResources.clear();
        super.releaseCache();
    }

    @Override
    boolean doHandle(Method method, String requestedPath, ServerRequest req, ServerResponse res, boolean mapped)
            throws IOException {
        Path path = requestedPath(requestedPath);
        if (LOGGER.isLoggable(Level.DEBUG)) {
            LOGGER.log(Level.DEBUG, "Requested file: " + path.toAbsolutePath());
        }
        if (!path.startsWith(root)) {
            return false;
        }

        String rawPath = req.prologue().uriPath().rawPath();

        String relativePath = root.relativize(path).toString().replace(File.separator, "/");
        String requestedResource;
        if (mapped) {
            requestedResource = relativePath;
        } else {
            requestedResource = rawPath.endsWith("/") ? relativePath + "/" : relativePath;
        }

        // we have a resource that we support, let's try to use one from the cache
        InMemoryResource inMemoryResource = inMemoryResources.get(requestedResource);
        if (inMemoryResource != null) {
            CachedHandler handler = selectFileSystemHandler(inMemoryResource.handler(), req, inMemoryResource.path());
            return handler.handle(handlerCache(), method, req, res, requestedResource);
        }

        Optional<CachedHandler> cached = handlerCache().get(requestedResource);

        if (cached.isPresent()) {
            CachedHandler cachedHandler = cached.get();
            if (cachedHandler instanceof CachedHandlerRedirect) {
                return cachedHandler.handle(handlerCache(), method, req, res, requestedResource);
            }
            Path logicalPath = cachedHandler instanceof CachedHandlerPath pathHandler
                    ? pathHandler.sourcePath()
                    : path;
            CachedHandler handler = selectFileSystemHandler(cachedHandler, req, logicalPath);
            // this requested resource is cached and can be safely returned
            return handler.handle(handlerCache(), method, req, res, requestedResource);
        }

        // if it is not cached, find the resource and cache it (or return 404 and do not cache)
        return doHandle(method, requestedResource, req, res, rawPath, path);
    }

    boolean doHandle(Method method,
                     String requestedResource,
                     ServerRequest req,
                     ServerResponse res,
                     String rawPath,
                     Path path) throws IOException {

        Optional<Path> maybeResolvedPath = contentPath(path);
        if (maybeResolvedPath.isEmpty()) {
            // not caching misses or paths outside of the configured root
            return false;
        }
        Path resolvedPath = maybeResolvedPath.get();

        // we know the path is confined to the configured root, though it may be a directory
        // First doHandle a directory case
        String welcomeFileName = welcomePageName();
        if (welcomeFileName != null) {
            if (Files.isDirectory(resolvedPath)) {
                String welcomeFileResource = requestedResource
                        + (requestedResource.endsWith("/") ? "" : "/")
                        + welcomeFileName;

                if (rawPath.endsWith("/")) {
                    InMemoryResource inMemoryResource = inMemoryResources.get(welcomeFileResource);
                    if (inMemoryResource != null) {
                        // reference to the same definition, never times out
                        inMemoryResources.put(requestedResource, inMemoryResource);
                        CachedHandler handler = selectFileSystemHandler(
                                inMemoryResource.handler(),
                                req,
                                inMemoryResource.path());
                        return handler.handle(handlerCache(), method, req, res, requestedResource);
                    }

                    // Try to find welcome file
                    path = resolveWelcomeFile(path, welcomePageName());
                    maybeResolvedPath = contentPath(path);
                    if (maybeResolvedPath.isEmpty()) {
                        return false;
                    }
                    resolvedPath = maybeResolvedPath.get();
                } else {
                    // Or redirect to slash ended
                    String redirectLocation = rawPath + "/";
                    CachedHandlerRedirect handler = new CachedHandlerRedirect(redirectLocation);
                    return handler.handle(handlerCache(), method, req, res, requestedResource);
                }
            }
        }

        CachedHandler handler = CachedHandlerPath.create(path,
                                                         resolvedPath,
                                                         detectType(fileName(path)),
                                                         false,
                                                         realRoot.get(),
                                                         root,
                                                         hiddenPaths);
        cacheHandler(requestedResource, handler);
        CachedHandler selected = selectFileSystemHandler(handler, req, path);
        return selected.handle(handlerCache(), method, req, res, requestedResource);
    }

    private void addToInMemoryCache(String resource) throws IOException {
        /*
          we need to know:
          - content size
          - media type
          - last modified timestamp
          - content
         */
        Path path = requestedPath(resource);
        Optional<Path> realPath = contentPath(path);
        if (realPath.isEmpty()) {
            LOGGER.log(Level.WARNING, "File " + resource + " cannot be added to in memory cache, as it does not exist"
                    + " or is not within the root directory.");
            return;
        }

        if (Files.isDirectory(path)) {
            try (var paths = Files.newDirectoryStream(path)) {
                paths.forEach(child -> {
                    if (!Files.isDirectory(child)) {
                        // we need to use forward slash even on Windows
                        String childResource = root.relativize(child).toString().replace('\\', '/');
                        try {
                            addToInMemoryCache(childResource);
                        } catch (IOException | ForbiddenException e) {
                            LOGGER.log(Level.WARNING, "File " + child + " cannot be added to in memory cache", e);
                        }
                    }
                });
            }
        } else {
            Path resolvedPath = realPath.get();
            Path currentRealRoot = realRoot.get();
            if (currentRealRoot == null
                    || Files.isSymbolicLink(root)
                    || !root.relativize(path).equals(currentRealRoot.relativize(resolvedPath))) {
                LOGGER.log(Level.WARNING, "File " + resource + " cannot be added to in memory cache, as it uses a"
                        + " symbolic link.");
                return;
            }
            byte[] fileBytes = FileBasedContentHandler.readAllBytes(resolvedPath, false, currentRealRoot);
            var contentType = detectType(fileName(path));
            var lastModified = lastModified(resolvedPath, false, currentRealRoot);
            CachedHandlerInMemory handler;
            if (lastModified.isPresent()) {
                handler = cacheInMemory(resource, contentType, fileBytes, lastModified.get());
            } else {
                handler = cacheInMemory(resource, contentType, fileBytes);
            }
            inMemoryResources.put(resource, new InMemoryResource(handler, path));
        }
    }

    private Path requestedPath(String requestedPath) {
        if (requestedPath.isEmpty()) {
            return root;
        }
        return root.resolve(requestedPath).toAbsolutePath().normalize();
    }

    private CachedHandler selectFileSystemHandler(CachedHandler identityHandler,
                                                  ServerRequest request,
                                                  Path path) throws IOException {
        String logicalFileName = fileName(path);
        try {
            return selectHandler(identityHandler, request, (coding, suffix) -> {
                Path sidecar = path.resolveSibling(logicalFileName + "." + suffix);
                if (!sidecar.startsWith(root)) {
                    return Optional.empty();
                }
                Optional<Path> resolvedSidecar = contentPath(sidecar);
                if (resolvedSidecar.isEmpty()) {
                    return Optional.empty();
                }
                return Optional.of(CachedHandlerPath.create(sidecar,
                                                            resolvedSidecar.get(),
                                                            detectType(logicalFileName),
                                                            false,
                                                            realRoot.get(),
                                                            root,
                                                            hiddenPaths));
            });
        } catch (URISyntaxException e) {
            throw new IOException(e);
        }
    }

    private Optional<Path> contentPath(Path path) {
        if (!path.startsWith(root) || !Files.exists(path)) {
            return Optional.empty();
        }

        try {
            Optional<Path> maybeRealRoot = realRoot();
            if (maybeRealRoot.isEmpty()) {
                return Optional.empty();
            }
            Path currentRealRoot = maybeRealRoot.get();
            Path expectedPath = currentRealRoot.resolve(root.relativize(path)).normalize();
            Path expectedRealPath = expectedPath.toRealPath();
            Path realPath = path.toRealPath();
            if (expectedRealPath.startsWith(currentRealRoot) && realPath.equals(expectedRealPath)) {
                if (isHiddenPathDenied(root, path, currentRealRoot, realPath, hiddenPaths)) {
                    throw new ForbiddenException("File is not accessible");
                }
                return Optional.of(realPath);
            }
            return Optional.empty();
        } catch (IOException | SecurityException e) {
            return Optional.empty();
        }
    }

    private Optional<Path> realRoot() {
        Path currentRealRoot = realRoot.get();
        if (currentRealRoot != null) {
            return Optional.of(currentRealRoot);
        }
        try {
            Path resolvedRoot = root.toRealPath();
            if (realRoot.compareAndSet(null, resolvedRoot)) {
                return Optional.of(resolvedRoot);
            }
            return Optional.ofNullable(realRoot.get());
        } catch (IOException | SecurityException e) {
            return Optional.empty();
        }
    }

    private record InMemoryResource(CachedHandlerInMemory handler, Path path) {
    }
}
