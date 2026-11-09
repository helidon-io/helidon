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

package io.helidon.webserver.staticcontent;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.configurable.AllowList;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.http.HeaderNames;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.webclient.http1.Http1ClientResponse;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.testing.junit5.DirectClient;
import io.helidon.webserver.testing.junit5.RoutingTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static io.helidon.common.testing.http.junit5.HttpHeaderMatcher.hasHeader;
import static io.helidon.webserver.staticcontent.StaticContentFeature.createService;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@RoutingTest
@Timeout(30)
class StaticContentPathTest {
    private static final String PUBLIC_CONTENT = "Public content";
    private static final String HIDDEN_CONTENT = "Hidden content must not be served";
    private static final AtomicInteger BACKSLASH_LOOKUPS = new AtomicInteger();

    @TempDir
    static Path tempDir;

    private static Path root;
    private static Path hidden;
    private static Path rootLink;
    private static Path wellKnown;
    private static Path customHidden;
    private static Path singleAlias;

    private final DirectClient client;

    StaticContentPathTest(DirectClient client) {
        this.client = client;
    }

    @SetUpRoute
    static void setupRouting(HttpRouting.Builder routing) throws IOException {
        root = Files.createDirectory(tempDir.resolve("root")).toRealPath();
        hidden = Files.createDirectory(root.resolve(".hidden"));
        makeHidden(hidden);
        Files.writeString(hidden.resolve("resource.txt"), HIDDEN_CONTENT);
        Files.writeString(hidden.resolve("index.html"), HIDDEN_CONTENT);
        Files.writeString(root.resolve("resource.txt"), PUBLIC_CONTENT);
        Files.writeString(root.resolve("snapshot.txt"), "Original snapshot");
        Files.writeString(root.resolve("file with space.txt"), PUBLIC_CONTENT);
        Files.writeString(root.resolve("percent%name.txt"), PUBLIC_CONTENT);
        Files.createDirectory(root.resolve("welcome"));
        Files.createDirectory(root.resolve("visible-directory"));
        Files.writeString(root.resolve("visible-directory/resource.txt"), PUBLIC_CONTENT);

        routing.register("/files", createService(FileSystemHandlerConfig.builder()
                .location(root)
                .welcome("index.html")
                .preCompressedEnabled(true)
                .build()));
        routing.register("/memory", createService(FileSystemHandlerConfig.builder()
                .location(root)
                .cachedFiles(Set.of(".hidden/resource.txt", ".hidden", "snapshot.txt"))
                .build()));
        routing.register("/hidden-root", createService(FileSystemHandlerConfig.create(hidden)));

        rootLink = tempDir.resolve("root-link");
        if (createSymbolicLink(rootLink, hidden)) {
            routing.register("/linked-root", createService(FileSystemHandlerConfig.create(rootLink)));
        } else {
            rootLink = null;
        }

        var loader = new ClassLoader(null) {
            @Override
            public URL getResource(String name) {
                if (name.indexOf('\\') >= 0) {
                    BACKSLASH_LOOKUPS.incrementAndGet();
                    return resourceUrl(root.resolve("resource.txt"));
                }
                if (name.equals("path-fixture")) {
                    return resourceUrl(root);
                }
                if (name.startsWith("path-fixture/")) {
                    Path resource = root.resolve(name.substring("path-fixture/".length()));
                    return Files.exists(resource) ? resourceUrl(resource) : null;
                }
                return null;
            }
        };
        routing.register("/classpath", createService(ClasspathHandlerConfig.builder()
                .location("path-fixture")
                .classLoader(loader)
                .build()));
        routing.register("/mapped-classpath", createService(ClasspathHandlerConfig.builder()
                .location("path-fixture")
                .classLoader(loader)
                .pathMapper(_ -> "nested\\resource.txt")
                .build()));
        setupHiddenPaths(routing);
    }

    @Test
    void hiddenRequestedAncestorIsRejectedForGetAndHead() throws IOException {
        assumeTrue(Files.isHidden(hidden), "Fixture directory must be hidden on this filesystem");
        assertStatus("/files/.hidden/resource.txt", Status.FORBIDDEN_403);
    }

    @Test
    void visibleSymlinkIntoHiddenAncestorIsRejectedForGetAndHead() throws IOException {
        assumeTrue(Files.isHidden(hidden), "Fixture directory must be hidden on this filesystem");
        Path alias = root.resolve("visible-alias.txt");
        assumeTrue(createSymbolicLink(alias, hidden.resolve("resource.txt")), "Symbolic links unavailable");
        assertStatus("/files/visible-alias.txt", Status.FORBIDDEN_403);
    }

    @Test
    void hiddenRequestedAliasToVisibleFileIsRejectedForGetAndHead() throws IOException {
        Path alias = root.resolve(".hidden-alias.txt");
        assumeTrue(createSymbolicLink(alias, root.resolve("resource.txt")), "Symbolic links unavailable");
        makeHidden(alias);
        assumeTrue(Files.isHidden(alias), "Fixture alias must be hidden on this filesystem");
        assertStatus("/files/.hidden-alias.txt", Status.FORBIDDEN_403);
    }

    @Test
    void hiddenRequestedDirectoryAliasIsRejected() throws IOException {
        Path alias = root.resolve(".hidden-directory-alias");
        assumeTrue(createSymbolicLink(alias, root.resolve("visible-directory")), "Symbolic links unavailable");
        makeHidden(alias);
        assumeTrue(Files.isHidden(alias), "Fixture alias must be hidden on this filesystem");
        assertStatus("/files/.hidden-directory-alias/resource.txt", Status.FORBIDDEN_403);
        assertStatus("/files/.hidden-directory-alias", Status.FORBIDDEN_403);
    }

    @Test
    void hiddenDirectoryDoesNotRedirectOrServeWelcomeFile() throws IOException {
        assumeTrue(Files.isHidden(hidden), "Fixture directory must be hidden on this filesystem");
        assertStatus("/files/.hidden", Status.FORBIDDEN_403);
        assertStatus("/files/.hidden/", Status.FORBIDDEN_403);
    }

    @Test
    void visibleDirectoryAliasIntoHiddenDirectoryDoesNotRedirectOrServeWelcomeFile() throws IOException {
        assumeTrue(Files.isHidden(hidden), "Fixture directory must be hidden on this filesystem");
        assumeTrue(createSymbolicLink(root.resolve("directory-alias"), hidden), "Symbolic links unavailable");
        assertStatus("/files/directory-alias", Status.FORBIDDEN_403);
        assertStatus("/files/directory-alias/", Status.FORBIDDEN_403);
    }

    @Test
    void welcomeAliasIntoHiddenContentIsRejected() throws IOException {
        assumeTrue(Files.isHidden(hidden), "Fixture directory must be hidden on this filesystem");
        assumeTrue(createSymbolicLink(root.resolve("welcome/index.html"), hidden.resolve("resource.txt")),
                   "Symbolic links unavailable");
        assertStatus("/files/welcome/", Status.FORBIDDEN_403);
    }

    @Test
    void explicitlyConfiguredHiddenRootIsAllowed() throws IOException {
        assumeTrue(Files.isHidden(hidden), "Fixture directory must be hidden on this filesystem");
        assertContent("/hidden-root/resource.txt", HIDDEN_CONTENT);
    }

    @Test
    void explicitlyConfiguredSymlinkRootIntoHiddenDirectoryIsAllowed() throws IOException {
        assumeTrue(Files.isHidden(hidden), "Fixture directory must be hidden on this filesystem");
        assumeTrue(rootLink != null, "Symbolic links unavailable");
        assertContent("/linked-root/resource.txt", HIDDEN_CONTENT);
    }

    @Test
    void hiddenConfiguredMemoryFilesAreNotAdmitted() throws IOException {
        assumeTrue(Files.isHidden(hidden), "Fixture directory must be hidden on this filesystem");
        assertStatus("/memory/.hidden/resource.txt", Status.FORBIDDEN_403);
        assertStatus("/memory/.hidden/index.html", Status.FORBIDDEN_403);
    }

    @Test
    void configuredMemoryContentRemainsASnapshot() throws IOException {
        assertContent("/memory/snapshot.txt", "Original snapshot");
        Files.writeString(root.resolve("snapshot.txt"), "Changed source");
        assertContent("/memory/snapshot.txt", "Original snapshot");
        Files.delete(root.resolve("snapshot.txt"));
        assertContent("/memory/snapshot.txt", "Original snapshot");
    }

    @Test
    void diskCacheRechecksHiddenAncestor() throws IOException {
        Path directory = Files.createDirectory(root.resolve("cached-directory"));
        Files.writeString(directory.resolve("resource.txt"), PUBLIC_CONTENT);
        assertContent("/files/cached-directory/resource.txt", PUBLIC_CONTENT);
        assertContent("/files/cached-directory/resource.txt", PUBLIC_CONTENT);
        makeHidden(directory);
        assumeTrue(Files.isHidden(directory), "Filesystem cannot hide an existing visible directory");
        assertStatus("/files/cached-directory/resource.txt", Status.FORBIDDEN_403);
    }

    @Test
    void hiddenSidecarTargetIsNeverServed() throws IOException {
        assumeTrue(Files.isHidden(hidden), "Fixture directory must be hidden on this filesystem");
        Files.writeString(root.resolve("sidecar.txt"), PUBLIC_CONTENT);
        assumeTrue(createSymbolicLink(root.resolve("sidecar.txt.gz"), hidden.resolve("resource.txt")),
                   "Symbolic links unavailable");
        for (int attempt = 0; attempt < 2; attempt++) {
            try (Http1ClientResponse response = client.get("/files/sidecar.txt")
                    .header(HeaderNames.ACCEPT_ENCODING, "gzip")
                    .request()) {
                if (response.status().equals(Status.OK_200)) {
                    assertThat("Hidden sidecar must fall back to identity",
                               response.as(String.class), is(PUBLIC_CONTENT));
                    assertThat(response.headers().contains(HeaderNames.CONTENT_ENCODING), is(false));
                } else if (!response.status().equals(Status.FORBIDDEN_403)) {
                    assertThat("Hidden sidecar response", response.status(), is(Status.NOT_FOUND_404));
                }
            }
        }
    }

    @Test
    void backslashFromMapperNeverReachesClassLoader() {
        assertStatus("/mapped-classpath/resource.txt", Status.NOT_FOUND_404);
        assertThat("Classloader must not receive backslash-bearing names", BACKSLASH_LOOKUPS.get(), is(0));
    }

    @Test
    void ordinaryEncodedFileNamesRemainAccessible() {
        for (String prefix : List.of("/files", "/classpath")) {
            assertContent(prefix + "/file%20with%20space.txt", PUBLIC_CONTENT);
            assertContent(prefix + "/percent%25name.txt", PUBLIC_CONTENT);
        }
    }

    @Test
    void defaultAllowsOnlyTopLevelWellKnownDirectoryAndVisibleDescendants() throws IOException {
        assumeTrue(Files.isHidden(wellKnown), "Fixture directory must be hidden on this filesystem");
        assertContent("/files/.well-known/assetlinks.json", PUBLIC_CONTENT);
        assertContent("/files/.well-known/", PUBLIC_CONTENT);
        try (Http1ClientResponse response = client.get("/files/.well-known").followRedirects(false).request()) {
            assertThat(response.status(), is(Status.MOVED_PERMANENTLY_301));
        }
        assumeTrue(Files.isHidden(wellKnown.resolve(".private.txt")), "Fixture file must be hidden");
        assertStatus("/files/.well-known/.private.txt", Status.FORBIDDEN_403);
        assumeTrue(Files.isHidden(root.resolve("nested/.well-known")), "Nested fixture must be hidden");
        assertStatus("/files/nested/.well-known/resource.txt", Status.FORBIDDEN_403);
        assertStatus("/well-known-file/.well-known", Status.FORBIDDEN_403);
    }

    @Test
    void exactHiddenDirectoryAndFileRulesCheckEachComponent() throws IOException {
        assumeTrue(Files.isHidden(customHidden), "Fixture directory must be hidden");
        assertContent("/custom/.custom/resource.txt", PUBLIC_CONTENT);
        assumeTrue(Files.isHidden(customHidden.resolve(".allowed.txt")), "Fixture file must be hidden");
        assertContent("/custom/.custom/.allowed.txt", PUBLIC_CONTENT);
        assertContent("/custom/.explicit.txt", PUBLIC_CONTENT);
        assumeTrue(Files.isHidden(customHidden.resolve(".nested")), "Nested fixture must be hidden");
        assertStatus("/custom/.custom/.nested/resource.txt", Status.FORBIDDEN_403);
        assertStatus("/custom/.custom/.denied.txt", Status.FORBIDDEN_403);
        assertStatus("/custom/.well-known/assetlinks.json", Status.FORBIDDEN_403);
    }

    @Test
    void prefixAllowsHiddenDescendantsAndDenyTakesPrecedence() throws IOException {
        assumeTrue(Files.isHidden(customHidden) && Files.isHidden(customHidden.resolve(".nested")),
                   "Fixture directories must be hidden");
        assertContent("/prefix/.custom/.nested/resource.txt", PUBLIC_CONTENT);
        assertContent("/prefix/.custom/.allowed.txt", PUBLIC_CONTENT);
        assumeTrue(Files.isHidden(customHidden.resolve(".denied.txt")), "Fixture file must be hidden");
        assertStatus("/prefix/.custom/.denied.txt", Status.FORBIDDEN_403);
        assertStatus("/deny-ancestor/.custom/.allowed.txt", Status.FORBIDDEN_403);
        assertContent("/deny-ancestor/.well-known/assetlinks.json", PUBLIC_CONTENT);
    }

    @Test
    void emptyPolicyDeniesHiddenPathsAndDoesNotFilterVisiblePaths() throws IOException {
        assertContent("/none/resource.txt", PUBLIC_CONTENT);
        assumeTrue(Files.isHidden(wellKnown), "Fixture directory must be hidden");
        assertStatus("/none/.well-known/assetlinks.json", Status.FORBIDDEN_403);
        assertContent("/hidden-root/resource.txt", HIDDEN_CONTENT);
    }

    @Test
    void yamlHiddenPathsReplacesDefaultAndAppliesDenyRules() throws IOException {
        assumeTrue(Files.isHidden(customHidden), "Fixture directory must be hidden");
        assertContent("/configured/.custom/.allowed.txt", PUBLIC_CONTENT);
        assertStatus("/configured/.custom/.denied.txt", Status.FORBIDDEN_403);
        assumeTrue(Files.isHidden(wellKnown), "Fixture directory must be hidden");
        assertStatus("/configured/.well-known/assetlinks.json", Status.FORBIDDEN_403);
        assertContent("/configured/resource.txt", PUBLIC_CONTENT);
    }

    @Test
    void configuredMemoryAdmitsAllowedHiddenDirectoryAndPreservesSnapshot() throws IOException {
        assumeTrue(Files.isHidden(customHidden), "Fixture directory must be hidden");
        Files.writeString(customHidden.resolve("snapshot.txt"), "Changed allowed source");
        assertContent("/allowed-memory/.custom/snapshot.txt", "Allowed snapshot");
        Files.delete(customHidden.resolve("snapshot.txt"));
        assertContent("/allowed-memory/.custom/snapshot.txt", "Allowed snapshot");
        assumeTrue(Files.isHidden(customHidden.resolve(".denied.txt")), "Fixture file must be hidden");
        assertStatus("/allowed-memory/.custom/.denied.txt", Status.FORBIDDEN_403);
    }

    @Test
    void allowedRequestedAliasCannotBypassDeniedResolvedHiddenPath() throws IOException {
        assumeTrue(Files.isHidden(customHidden), "Fixture directory must be hidden");
        Path alias = root.resolve(".custom/visible-alias.txt");
        assumeTrue(createSymbolicLink(alias, hidden.resolve("resource.txt")), "Symbolic links unavailable");
        assumeTrue(Files.isHidden(hidden), "Target directory must be hidden");
        assertStatus("/custom/.custom/visible-alias.txt", Status.FORBIDDEN_403);
        Path allowedAlias = root.resolve("allowed-alias.txt");
        assumeTrue(createSymbolicLink(allowedAlias, wellKnown.resolve("assetlinks.json")),
                   "Symbolic links unavailable");
        assertContent("/files/allowed-alias.txt", PUBLIC_CONTENT);
    }

    @Test
    void deniedRequestedHiddenAliasCannotBorrowResolvedAllowance() throws IOException {
        Path alias = root.resolve(".denied-alias.txt");
        assumeTrue(createSymbolicLink(alias, wellKnown.resolve("assetlinks.json")), "Symbolic links unavailable");
        makeHidden(alias);
        assumeTrue(Files.isHidden(alias), "Fixture alias must be hidden on this filesystem");
        assertStatus("/files/.denied-alias.txt", Status.FORBIDDEN_403);
    }

    @Test
    void allowedHiddenSidecarIsServedThroughWarmedCache() throws IOException {
        assumeTrue(Files.isHidden(customHidden) && Files.isHidden(customHidden.resolve(".sidecar.br")),
                   "Sidecar target and its ancestor must be hidden");
        Files.writeString(root.resolve("allowed-sidecar.txt"), PUBLIC_CONTENT);
        assumeTrue(createSymbolicLink(root.resolve("allowed-sidecar.txt.br"), customHidden.resolve(".sidecar.br")),
                   "Symbolic links unavailable");
        for (int attempt = 0; attempt < 2; attempt++) {
            try (Http1ClientResponse response = client.get("/prefix/allowed-sidecar.txt")
                    .header(HeaderNames.ACCEPT_ENCODING, "br")
                    .request()) {
                assertThat(response.status(), is(Status.OK_200));
                assertThat(response.headers(), hasHeader(HeaderNames.CONTENT_ENCODING, "br"));
                assertThat(response.as(String.class), is("Precompressed content"));
            }
        }
    }

    @Test
    void singleFilePolicyUsesLeafNamesAndExemptsConfiguredParents() throws IOException {
        assumeTrue(Files.isHidden(root.resolve(".single.txt")), "Fixture file must be hidden");
        assertStatus("/single-denied", Status.FORBIDDEN_403);
        assertContent("/single-allowed", PUBLIC_CONTENT);
        assertContent("/single-allowed", PUBLIC_CONTENT);
        assertContent("/single-hidden-parent", HIDDEN_CONTENT);
    }

    @Test
    void singleFileHiddenSidecarUsesSameExplicitPolicyThroughWarmedCache() throws IOException {
        assumeTrue(Files.isHidden(root.resolve(".single.txt")) && Files.isHidden(root.resolve(".single.txt.br")),
                   "Identity and sidecar fixture files must be hidden");
        for (int attempt = 0; attempt < 2; attempt++) {
            try (Http1ClientResponse response = client.get("/single-allowed")
                    .header(HeaderNames.ACCEPT_ENCODING, "br")
                    .request()) {
                assertThat(response.status(), is(Status.OK_200));
                assertThat(response.headers(), hasHeader(HeaderNames.CONTENT_ENCODING, "br"));
                assertThat(response.as(String.class), is("Single-file precompressed content"));
            }
        }
    }

    @Test
    void singleFileHiddenSnapshotIsAdmittedByExplicitRule() throws IOException {
        Path snapshot = root.resolve(".single-snapshot.txt");
        assumeTrue(Files.isHidden(snapshot), "Fixture file must be hidden");
        Files.writeString(snapshot, "Changed single-file source");
        assertContent("/single-memory", "Single-file snapshot");
        Files.delete(snapshot);
        assertContent("/single-memory", "Single-file snapshot");
    }

    @Test
    void singleFileAliasChecksRequestedAndResolvedLeafNames() throws IOException {
        assumeTrue(singleAlias != null, "Symbolic links unavailable");
        assumeTrue(Files.isHidden(singleAlias) && Files.isHidden(root.resolve(".single-target.txt")),
                   "Requested and resolved fixture files must be hidden");
        assertStatus("/single-alias-request", Status.FORBIDDEN_403);
        assertContent("/single-alias-both", PUBLIC_CONTENT);
        assertContent("/single-alias-both", PUBLIC_CONTENT);
    }

    @Test
    void warmedCacheAppliesPolicyWhenDosDirectoryBecomesHidden() throws IOException {
        Path directory = root.resolve("dos-directory");
        assertContent("/files/dos-directory/resource.txt", PUBLIC_CONTENT);
        assertContent("/dos-allowed/dos-directory/resource.txt", PUBLIC_CONTENT);
        makeHidden(directory);
        assumeTrue(Files.isHidden(directory), "Filesystem cannot hide an existing visible directory");
        assertStatus("/files/dos-directory/resource.txt", Status.FORBIDDEN_403);
        assertContent("/dos-allowed/dos-directory/resource.txt", PUBLIC_CONTENT);
    }

    @Test
    void warmedSingleFileCacheRechecksDosHiddenPolicy() throws IOException {
        Path file = root.resolve("dos-single.txt");
        assertContent("/dos-single-denied", PUBLIC_CONTENT);
        assertContent("/dos-single-allowed", PUBLIC_CONTENT);
        makeHidden(file);
        assumeTrue(Files.isHidden(file), "Filesystem cannot hide an existing visible file");
        assertStatus("/dos-single-denied", Status.FORBIDDEN_403);
        assertContent("/dos-single-allowed", PUBLIC_CONTENT);
    }

    private static void setupHiddenPaths(HttpRouting.Builder routing) throws IOException {
        wellKnown = hiddenDirectory(root.resolve(".well-known"));
        Files.writeString(wellKnown.resolve("assetlinks.json"), PUBLIC_CONTENT);
        Files.writeString(wellKnown.resolve("index.html"), PUBLIC_CONTENT);
        hiddenFile(wellKnown.resolve(".private.txt"), HIDDEN_CONTENT);
        Path nestedWellKnown = hiddenDirectory(Files.createDirectory(root.resolve("nested")).resolve(".well-known"));
        Files.writeString(nestedWellKnown.resolve("resource.txt"), HIDDEN_CONTENT);

        customHidden = hiddenDirectory(root.resolve(".custom"));
        Files.writeString(customHidden.resolve("resource.txt"), PUBLIC_CONTENT);
        Files.writeString(customHidden.resolve("snapshot.txt"), "Allowed snapshot");
        hiddenFile(customHidden.resolve(".allowed.txt"), PUBLIC_CONTENT);
        hiddenFile(customHidden.resolve(".denied.txt"), HIDDEN_CONTENT);
        hiddenFile(customHidden.resolve(".sidecar.br"), "Precompressed content");
        Path nestedHidden = hiddenDirectory(customHidden.resolve(".nested"));
        Files.writeString(nestedHidden.resolve("resource.txt"), PUBLIC_CONTENT);
        hiddenFile(root.resolve(".explicit.txt"), PUBLIC_CONTENT);

        routing.register("/custom", createService(FileSystemHandlerConfig.builder()
                .location(root)
                .hiddenPaths(it -> it.addAllowed(".custom/")
                        .addAllowed(".custom/.allowed.txt")
                        .addAllowed(".explicit.txt"))
                .build()));
        routing.register("/prefix", createService(FileSystemHandlerConfig.builder()
                .location(root)
                .preCompressedEnabled(true)
                .hiddenPaths(it -> it.addAllowedPrefix(".custom/")
                        .addAllowed("allowed-sidecar.txt.br")
                        .addDenied(".custom/.denied.txt"))
                .build()));
        routing.register("/none", createService(FileSystemHandlerConfig.builder()
                .location(root)
                .hiddenPaths(AllowList.builder().build())
                .build()));
        routing.register("/deny-ancestor", createService(FileSystemHandlerConfig.builder()
                .location(root)
                .hiddenPaths(it -> it.allowAll(true).addDenied(".custom/"))
                .build()));
        routing.register("/configured", createService(FileSystemHandlerConfig.builder()
                .config(Config.just(ConfigSources.classpath("/hidden-paths.yaml")))
                .location(root)
                .build()));
        routing.register("/allowed-memory", createService(FileSystemHandlerConfig.builder()
                .location(root)
                .hiddenPaths(it -> it.addAllowed(".custom/"))
                .cachedFiles(Set.of(".custom/snapshot.txt", ".custom/.denied.txt"))
                .build()));

        Path fileRoot = Files.createDirectory(tempDir.resolve("file-root"));
        hiddenFile(fileRoot.resolve(".well-known"), HIDDEN_CONTENT);
        routing.register("/well-known-file", createService(FileSystemHandlerConfig.create(fileRoot)));

        Path single = hiddenFile(root.resolve(".single.txt"), PUBLIC_CONTENT);
        hiddenFile(root.resolve(".single.txt.br"), "Single-file precompressed content");
        routing.register("/single-denied", createService(FileSystemHandlerConfig.builder()
                .location(single)
                .cachedFiles(Set.of("."))
                .build()));
        routing.register("/single-allowed", createService(FileSystemHandlerConfig.builder()
                .location(single)
                .preCompressedEnabled(true)
                .hiddenPaths(it -> it.addAllowed(".single.txt").addAllowed(".single.txt.br"))
                .build()));
        Path singleSnapshot = hiddenFile(root.resolve(".single-snapshot.txt"), "Single-file snapshot");
        routing.register("/single-memory", createService(FileSystemHandlerConfig.builder()
                .location(singleSnapshot)
                .hiddenPaths(it -> it.addAllowed(".single-snapshot.txt"))
                .cachedFiles(Set.of("."))
                .build()));
        routing.register("/single-hidden-parent",
                         createService(FileSystemHandlerConfig.create(hidden.resolve("resource.txt"))));
        Path singleTarget = hiddenFile(root.resolve(".single-target.txt"), PUBLIC_CONTENT);
        singleAlias = root.resolve(".single-alias.txt");
        if (createSymbolicLink(singleAlias, singleTarget)) {
            makeHidden(singleAlias);
            routing.register("/single-alias-request", createService(FileSystemHandlerConfig.builder()
                    .location(singleAlias)
                    .hiddenPaths(it -> it.addAllowed(".single-alias.txt"))
                    .build()));
            routing.register("/single-alias-both", createService(FileSystemHandlerConfig.builder()
                    .location(singleAlias)
                    .hiddenPaths(it -> it.addAllowed(".single-alias.txt").addAllowed(".single-target.txt"))
                    .build()));
        } else {
            singleAlias = null;
        }
        Path dosDirectory = Files.createDirectory(root.resolve("dos-directory"));
        Files.writeString(dosDirectory.resolve("resource.txt"), PUBLIC_CONTENT);
        routing.register("/dos-allowed", createService(FileSystemHandlerConfig.builder()
                .location(root)
                .hiddenPaths(it -> it.addAllowed("dos-directory/"))
                .build()));
        Path dosSingle = Files.writeString(root.resolve("dos-single.txt"), PUBLIC_CONTENT);
        routing.register("/dos-single-denied", createService(FileSystemHandlerConfig.create(dosSingle)));
        routing.register("/dos-single-allowed", createService(FileSystemHandlerConfig.builder()
                .location(dosSingle)
                .hiddenPaths(it -> it.addAllowed("dos-single.txt"))
                .build()));
    }

    private static Path hiddenDirectory(Path directory) throws IOException {
        Files.createDirectory(directory);
        makeHidden(directory);
        return directory;
    }

    private static Path hiddenFile(Path file, String content) throws IOException {
        Files.writeString(file, content);
        makeHidden(file);
        return file;
    }

    private static void makeHidden(Path path) throws IOException {
        if (!Files.isHidden(path)) {
            DosFileAttributeView attributes = Files.getFileAttributeView(path,
                                                                        DosFileAttributeView.class,
                                                                        LinkOption.NOFOLLOW_LINKS);
            if (attributes != null) {
                try {
                    attributes.setHidden(true);
                } catch (UnsupportedOperationException | IOException _) {
                    // Each hidden-path test verifies Files.isHidden before relying on this fixture.
                }
            }
        }
    }

    private static boolean createSymbolicLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (UnsupportedOperationException | IOException | SecurityException _) {
            return false;
        }
    }

    private static URL resourceUrl(Path resource) {
        try {
            return resource.toUri().toURL();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private void assertStatus(String path, Status status) {
        for (Method method : List.of(Method.GET, Method.HEAD)) {
            try (Http1ClientResponse response = client.method(method)
                    .uri(path)
                    .followRedirects(false)
                    .request()) {
                assertThat(method + " " + path, response.status(), is(status));
                assertThat(method + " " + path + " must not redirect",
                           response.headers().contains(HeaderNames.LOCATION), is(false));
            }
        }
    }

    private void assertContent(String path, String expected) {
        try (Http1ClientResponse response = client.get()
                .uri(URI.create(path))
                .request()) {
            assertThat(path, response.status(), is(Status.OK_200));
            assertThat(path, response.as(String.class), is(expected));
        }
    }
}
