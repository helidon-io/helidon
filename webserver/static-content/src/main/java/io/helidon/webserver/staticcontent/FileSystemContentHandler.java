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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.logging.Logger;

import io.helidon.common.configurable.AllowList;
import io.helidon.common.http.Http;
import io.helidon.webserver.HttpException;
import io.helidon.webserver.ServerRequest;
import io.helidon.webserver.ServerResponse;
/**
 * Serves files from the filesystem as a static WEB content.
 */
class FileSystemContentHandler extends FileBasedContentHandler {
    private static final Logger LOGGER = Logger.getLogger(FileSystemContentHandler.class.getName());

    private final Path root;
    private final Path realRoot;
    private final AllowList hiddenPaths;

    FileSystemContentHandler(StaticContentSupport.FileSystemBuilder builder) {
        super(builder);

        this.root = builder.root();
        this.hiddenPaths = builder.hiddenPaths();
        try {
            this.realRoot = this.root.toRealPath();
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot create file system static content, path "
                                                       + this.root
                                                       + " cannot be resolved", e);
        }
    }

    @Override
    boolean doHandle(Http.RequestMethod method, String requestedPath, ServerRequest request, ServerResponse response)
            throws IOException {
        Path resolved;
        if (requestedPath.isEmpty()) {
            resolved = root;
        } else {
            try {
                resolved = root.resolve(requestedPath).normalize();
                LOGGER.finest(() -> "Requested file: " + resolved.toAbsolutePath());
                if (!resolved.startsWith(root)) {
                    return false;
                }
            } catch (InvalidPathException ex) {
                return false;
            }
        }

        return doHandle(method, resolved, request, response);
    }

    @Override
    Path resolveFilePath(Path path) {
        try {
            Path realPath = path.toRealPath();
            if (realPath.startsWith(realRoot)) {
                checkHidden(root, path);
                checkHidden(realRoot, realPath);
                return realPath;
            }
        } catch (IOException | SecurityException e) {
            LOGGER.finest(() -> "Requested file cannot be resolved: " + path.toAbsolutePath());
        }
        throw new HttpException("File not found", Http.Status.NOT_FOUND_404);
    }

    @Override
    boolean isHidden(Path path) throws IOException {
        return Files.isHidden(path) && !hiddenPaths.test(hiddenPath(realRoot, path));
    }

    boolean doHandle(Http.RequestMethod method, Path path, ServerRequest request, ServerResponse response) throws IOException {
        // Check existence
        if (!Files.exists(path)) {
            return false;
        }

        sendFile(method, path, request, response, welcomePageName());

        return true;
    }

    private static String hiddenPath(Path root, Path path) {
        String relative = root.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
        return Files.isDirectory(path) ? relative + "/" : relative;
    }

    private void checkHidden(Path root, Path path) {
        Path current = path.toAbsolutePath().normalize();
        throwNotFoundIf(!current.startsWith(root));
        try {
            while (current != null && !current.equals(root)) {
                if (Files.isHidden(current) && !hiddenPaths.test(hiddenPath(root, current))) {
                    throw new HttpException("File is not accessible", Http.Status.FORBIDDEN_403);
                }
                current = current.getParent();
            }
            throwNotFoundIf(current == null);
        } catch (IOException e) {
            throw new HttpException("File is not accessible", Http.Status.FORBIDDEN_403, e);
        }
    }

}
