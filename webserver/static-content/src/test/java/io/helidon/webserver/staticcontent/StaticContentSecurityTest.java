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
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import io.helidon.common.configurable.AllowList;
import io.helidon.common.http.Http;
import io.helidon.common.http.MediaType;
import io.helidon.webserver.Routing;
import io.helidon.webserver.testsupport.TestClient;
import io.helidon.webserver.testsupport.TestResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class StaticContentSecurityTest {
    @TempDir
    Path directory;

    private Path root;
    private Path outside;

    @BeforeEach
    void createContent() throws IOException {
        root = Files.createDirectory(directory.resolve("static"));
        outside = Files.createDirectory(directory.resolve("outside"));
        Files.write(root.resolve("public.txt"), "public content".getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("index.html"), "public index".getBytes(StandardCharsets.UTF_8));
        Files.write(outside.resolve("secret.txt"), "outside secret".getBytes(StandardCharsets.UTF_8));
        Files.write(outside.resolve("index.html"), "outside index".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void servesRegularFilesAndWelcomeFiles() throws Exception {
        Routing routing = routing(root);
        assertContent(routing, "/static/public.txt", "public content");
        assertContent(routing, "/static/", "public index");
        assertThat(TestClient.create(routing).path("/static/public.txt").head().status(), is(Http.Status.OK_200));
        assertThat(TestClient.create(routing).path("/static").get().status(), is(Http.Status.MOVED_PERMANENTLY_301));
        assertThat(TestClient.create(routing).path("/static/missing.txt").get().status(), is(Http.Status.NOT_FOUND_404));
        Files.writeString(root.resolve("file name.txt"), "encoded content");
        assertContent(routing, "/static/file%20name.txt", "encoded content");
    }

    @Test
    void rejectsFileSymlinksOutsideRoot() throws Exception {
        createSymlink(root.resolve("link.txt"), outside.resolve("secret.txt"));
        Routing routing = routing(root);
        assertRejected(routing, "/static/link.txt", Http.Status.NOT_FOUND_404);
        assertThat(TestClient.create(routing).path("/static/link.txt").head().status(), is(Http.Status.NOT_FOUND_404));
    }

    @Test
    void rejectsDirectorySymlinksOutsideRoot() throws Exception {
        createSymlink(root.resolve("linked"), outside);
        Routing routing = routing(root);
        assertRejected(routing, "/static/linked/secret.txt", Http.Status.NOT_FOUND_404);
        assertRejected(routing, "/static/linked/", Http.Status.NOT_FOUND_404);
        assertRejected(routing, "/static/linked", Http.Status.NOT_FOUND_404);
    }

    @Test
    void rejectsWelcomeFileSymlinksOutsideRoot() throws Exception {
        Path nested = Files.createDirectory(root.resolve("nested"));
        createSymlink(nested.resolve("index.html"), outside.resolve("secret.txt"));
        assertRejected(routing(root), "/static/nested/", Http.Status.NOT_FOUND_404);
    }

    @Test
    void permitsSymlinksWithinRootAndPreservesRequestedContentType() throws Exception {
        createSymlink(root.resolve("alias.css"), root.resolve("public.txt"));
        Path nested = Files.createDirectory(root.resolve("nested"));
        Files.write(nested.resolve("index.html"), "nested index".getBytes(StandardCharsets.UTF_8));
        createSymlink(root.resolve("linked"), nested);
        Routing routing = routing(root);
        TestResponse response = TestClient.create(routing).path("/static/alias.css").get();
        assertThat(response.status(), is(Http.Status.OK_200));
        assertThat(response.asString().get(10, TimeUnit.SECONDS), is("public content"));
        assertThat(response.headers().first(Http.Header.CONTENT_TYPE).get(), is("text/css"));
        assertContent(routing, "/static/linked/", "nested index");
    }

    @Test
    void permitsExplicitlyConfiguredSymlinkRoot() throws Exception {
        Path alias = directory.resolve("root-alias");
        createSymlink(alias, root);
        assertContent(routing(alias), "/static/public.txt", "public content");
        assertContent(routing(alias), "/static/", "public index");
    }

    @Test
    void rejectsFilesUnderHiddenDirectories() throws Exception {
        Path hidden = hiddenDirectory();
        Path nested = Files.createDirectory(hidden.resolve("nested"));
        Files.write(nested.resolve("public.txt"), "hidden content".getBytes(StandardCharsets.UTF_8));
        Files.write(hidden.resolve("index.html"), "hidden index".getBytes(StandardCharsets.UTF_8));
        Routing routing = routing(root);
        assertRejected(routing, "/static/.hidden/nested/public.txt", Http.Status.FORBIDDEN_403);
        assertRejected(routing, "/static/%2ehidden/nested/public.txt", Http.Status.FORBIDDEN_403);
        assertRejected(routing, "/static/.hidden/", Http.Status.FORBIDDEN_403);
        assertRejected(routing, "/static/.hidden", Http.Status.FORBIDDEN_403);
        assertThat(TestClient.create(routing).path("/static/.hidden/nested/public.txt").head().status(),
                   is(Http.Status.FORBIDDEN_403));
    }

    @Test
    void permitsDefaultWellKnownDirectory() throws Exception {
        Path wellKnown = Files.createDirectory(root.resolve(".well-known"));
        makeHidden(wellKnown);
        Files.writeString(wellKnown.resolve("public.txt"), "well-known content");
        Files.writeString(wellKnown.resolve("index.html"), "well-known index");
        Routing routing = routing(root);
        assertContent(routing, "/static/.well-known/public.txt", "well-known content");
        assertContent(routing, "/static/%2ewell-known/", "well-known index");
        assertThat(TestClient.create(routing).path("/static/.well-known/public.txt").head().status(),
                   is(Http.Status.OK_200));
        assertThat(TestClient.create(routing).path("/static/.well-known").get().status(),
                   is(Http.Status.MOVED_PERMANENTLY_301));
    }

    @Test
    void defaultDoesNotPermitNestedHiddenComponentsOrAnotherWellKnownDirectory() throws Exception {
        Path wellKnown = Files.createDirectory(root.resolve(".well-known"));
        makeHidden(wellKnown);
        Path hidden = Files.createDirectory(wellKnown.resolve(".hidden"));
        makeHidden(hidden);
        Files.writeString(hidden.resolve("public.txt"), "hidden content");
        Path nested = Files.createDirectories(root.resolve("nested/.well-known"));
        makeHidden(nested);
        Files.writeString(nested.resolve("public.txt"), "hidden content");
        assertRejected(routing(root), "/static/.well-known/.hidden/public.txt", Http.Status.FORBIDDEN_403);
        assertRejected(routing(root), "/static/nested/.well-known/public.txt", Http.Status.FORBIDDEN_403);
    }

    @Test
    void emptyPolicyReplacesDefaultAndNullPolicyIsRejected() throws Exception {
        Path wellKnown = Files.createDirectory(root.resolve(".well-known"));
        makeHidden(wellKnown);
        Files.writeString(wellKnown.resolve("public.txt"), "hidden content");
        Routing routing = routing(AllowList.builder().build());
        assertRejected(routing, "/static/.well-known/public.txt", Http.Status.FORBIDDEN_403);
        assertContent(routing, "/static/public.txt", "public content");
        assertThrows(NullPointerException.class, () -> StaticContentSupport.builder(root).hiddenPaths(null));
    }

    @Test
    void exactDirectoryPolicyDoesNotGrantHiddenDescendants() throws Exception {
        Path hidden = hiddenDirectory();
        Files.writeString(hidden.resolve("public.txt"), "allowed content");
        Path nested = Files.createDirectory(hidden.resolve(".nested"));
        makeHidden(nested);
        Files.writeString(nested.resolve("public.txt"), "hidden content");
        Path leaf = Files.writeString(hidden.resolve(".secret.txt"), "hidden content");
        makeHidden(leaf);
        Routing routing = routing(AllowList.builder().addAllowed(".hidden/").build());
        assertContent(routing, "/static/.hidden/public.txt", "allowed content");
        assertRejected(routing, "/static/.hidden/.nested/public.txt", Http.Status.FORBIDDEN_403);
        assertRejected(routing, "/static/.hidden/.secret.txt", Http.Status.FORBIDDEN_403);
    }

    @Test
    void prefixPolicyPermitsHiddenDescendantsAndDenyWins() throws Exception {
        Path hidden = hiddenDirectory();
        Path nested = Files.createDirectory(hidden.resolve(".nested"));
        makeHidden(nested);
        Path leaf = Files.writeString(nested.resolve(".public.txt"), "allowed content");
        makeHidden(leaf);
        Routing allowed = routing(AllowList.builder().addAllowedPrefix(".hidden/").build());
        assertContent(allowed, "/static/.hidden/.nested/.public.txt", "allowed content");
        assertThat(TestClient.create(allowed).path("/static/.hidden/.nested/.public.txt").head().status(),
                   is(Http.Status.OK_200));
        Routing denied = routing(AllowList.builder().addAllowedPrefix(".hidden/")
                                         .addDenied(".hidden/.nested/").build());
        assertRejected(denied, "/static/.hidden/.nested/.public.txt", Http.Status.FORBIDDEN_403);
    }

    @Test
    void hiddenRequestedAndResolvedPathsMustBothBeAllowed() throws Exception {
        Path hidden = hiddenDirectory();
        Path leaf = Files.writeString(hidden.resolve(".public.txt"), "allowed content");
        makeHidden(leaf);
        Path alias = root.resolve(".alias.txt");
        createSymlink(alias, leaf);
        makeHidden(alias);
        assertRejected(routing(AllowList.builder().addAllowed(".alias.txt").build()),
                       "/static/.alias.txt", Http.Status.FORBIDDEN_403);
        assertRejected(routing(AllowList.builder().addAllowedPrefix(".hidden/").build()),
                       "/static/.alias.txt", Http.Status.FORBIDDEN_403);
        assertContent(routing(AllowList.builder().addAllowed(".alias.txt").addAllowedPrefix(".hidden/").build()),
                      "/static/.alias.txt", "allowed content");
    }

    @Test
    void allowingHiddenPathsDoesNotPermitEscapeFromRoot() throws Exception {
        createSymlink(root.resolve(".alias"), outside);
        assertRejected(routing(AllowList.builder().allowAll(true).build()),
                       "/static/.alias/secret.txt", Http.Status.NOT_FOUND_404);
    }

    @Test
    void rejectsSymlinksToHiddenContentWithinRoot() throws Exception {
        Path hidden = hiddenDirectory();
        Path secret = Files.write(hidden.resolve("secret.txt"), "hidden content".getBytes(StandardCharsets.UTF_8));
        createSymlink(root.resolve("alias.txt"), secret);
        assertRejected(routing(root), "/static/alias.txt", Http.Status.FORBIDDEN_403);
        assertThat(TestClient.create(routing(root)).path("/static/alias.txt").head().status(),
                   is(Http.Status.FORBIDDEN_403));
        createSymlink(root.resolve("alias"), hidden);
        assertRejected(routing(root), "/static/alias", Http.Status.FORBIDDEN_403);
        assertRejected(routing(root), "/static/alias/", Http.Status.FORBIDDEN_403);
    }

    @Test
    void rejectsHiddenRequestedAliasesToVisibleContent() throws Exception {
        Path hidden = hiddenDirectory();
        createSymlink(hidden.resolve("alias.txt"), root.resolve("public.txt"));
        assertRejected(routing(root), "/static/.hidden/alias.txt", Http.Status.FORBIDDEN_403);
        assertThat(TestClient.create(routing(root)).path("/static/.hidden/alias.txt").head().status(),
                   is(Http.Status.FORBIDDEN_403));
        Path alias = root.resolve(".alias.txt");
        createSymlink(alias, root.resolve("public.txt"));
        makeHidden(alias);
        assertRejected(routing(root), "/static/.alias.txt", Http.Status.FORBIDDEN_403);
    }

    @Test
    void preservesClasspathFileUrlPolicy() throws Exception {
        Path hidden = hiddenDirectory();
        Files.writeString(hidden.resolve("public.txt"), "classpath content");
        try (URLClassLoader loader = new URLClassLoader(new URL[] {directory.toUri().toURL()}, null)) {
            Routing routing = Routing.builder()
                    .register("/static", StaticContentSupport.create("static", loader))
                    .build();
            assertContent(routing, "/static/.hidden/public.txt", "classpath content");
        }
    }

    @Test
    void rejectsHiddenWelcomeAliasAfterVisibleDirectoryAlias() throws Exception {
        Path nested = Files.createDirectory(root.resolve("nested"));
        Path welcome = nested.resolve(".welcome.html");
        createSymlink(welcome, root.resolve("public.txt"));
        makeHidden(welcome);
        createSymlink(root.resolve("alias"), nested);
        Routing routing = Routing.builder()
                .register("/static", StaticContentSupport.builder(root).welcomeFileName(".welcome.html"))
                .build();
        assertRejected(routing, "/static/alias/", Http.Status.FORBIDDEN_403);
    }

    @Test
    void permitsExplicitlyConfiguredHiddenRoot() throws Exception {
        Path hidden = hiddenDirectory();
        Files.write(hidden.resolve("public.txt"), "explicit content".getBytes(StandardCharsets.UTF_8));
        Files.write(hidden.resolve("index.html"), "explicit index".getBytes(StandardCharsets.UTF_8));
        assertContent(routing(hidden), "/static/public.txt", "explicit content");
        assertContent(routing(hidden), "/static/", "explicit index");
        Path alias = directory.resolve("hidden-root-alias");
        createSymlink(alias, hidden);
        assertContent(routing(alias), "/static/", "explicit index");
    }

    @Test
    void rejectsEncodedParentTraversal() throws Exception {
        assertRejected(routing(root), "/static/%2e%2e/outside/secret.txt", Http.Status.NOT_FOUND_404);
    }

    @Test
    void rejectsClasspathBackslashTraversalBeforeClassLoaderResolution() throws Exception {
        List<String> lookups = new ArrayList<>();
        // This loader models filesystem separator handling without requiring a Windows host.
        try (URLClassLoader loader = new URLClassLoader(new URL[] {directory.toUri().toURL()}, null) {
            @Override
            public URL getResource(String name) {
                lookups.add(name);
                return super.getResource(name.replace('\\', '/'));
            }
        }) {
            Routing routing = Routing.builder()
                    .register("/static", StaticContentSupport.create("static", loader))
                    .build();
            assertContent(routing, "/static/public.txt", "public content");
            lookups.clear();
            assertRejected(routing, "/static/..%5coutside%5csecret.txt", Http.Status.NOT_FOUND_404);
            assertRejected(routing, "/static/%2e%2e%5Coutside%5Csecret.txt", Http.Status.NOT_FOUND_404);
            assertRejected(routing, "/static/..%2foutside%2fsecret.txt", Http.Status.NOT_FOUND_404);
            assertThat("Rejected paths must not reach the classloader", lookups, is(empty()));
            assertThat(TestClient.create(routing).path("/static/..%5coutside%5csecret.txt").head().status(),
                       is(Http.Status.NOT_FOUND_404));
            assertThat("Rejected HEAD paths must not reach the classloader", lookups, is(empty()));
        }
    }

    @Test
    void servesEncodedClasspathNames() throws Exception {
        Files.write(root.resolve("file name.txt"), "encoded content".getBytes(StandardCharsets.UTF_8));
        try (URLClassLoader loader = new URLClassLoader(new URL[] {directory.toUri().toURL()}, null)) {
            Routing routing = Routing.builder()
                    .register("/static", StaticContentSupport.create("static", loader))
                    .build();
            assertContent(routing, "/static/file%20name.txt", "encoded content");
            assertContent(routing, "/static/unused/%2e%2e/public.txt", "public content");
        }
    }

    private static Routing routing(Path path) {
        return Routing.builder()
                .register("/static", StaticContentSupport.builder(path)
                        .welcomeFileName("index.html")
                        .contentType("txt", MediaType.TEXT_PLAIN))
                .build();
    }

    private static void assertContent(Routing routing, String path, String expected) throws Exception {
        TestResponse response = TestClient.create(routing).path(path).get();
        assertThat(response.status(), is(Http.Status.OK_200));
        assertThat(response.asString().get(10, TimeUnit.SECONDS), is(expected));
    }

    private static void assertRejected(Routing routing, String path, Http.Status status) throws Exception {
        TestResponse response = TestClient.create(routing).path(path).get();
        assertThat(path, response.status(), is(status));
        String body = response.asString().get(10, TimeUnit.SECONDS);
        assertThat(body, not(containsString("outside secret")));
        assertThat(body, not(containsString("hidden content")));
    }

    private static void createSymlink(Path link, Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException e) {
            assumeTrue(false, "The filesystem does not support symbolic links: " + e);
        } catch (IOException e) {
            assumeTrue(!System.getProperty("os.name").startsWith("Windows"),
                       "Windows symbolic-link privileges are unavailable: " + e);
            throw e;
        }
    }

    private Path hiddenDirectory() throws IOException {
        Path hidden = Files.createDirectory(root.resolve(".hidden"));
        makeHidden(hidden);
        return hidden;
    }

    private static void makeHidden(Path path) throws IOException {
        if (!Files.isHidden(path)) {
            assumeTrue(Files.getFileStore(path).supportsFileAttributeView("dos"),
                       "The filesystem does not support hidden-file fixtures");
            Files.setAttribute(path, "dos:hidden", true);
        }
        assertThat(Files.isHidden(path), is(true));
    }

    private Routing routing(AllowList hiddenPaths) {
        return Routing.builder()
                .register("/static", StaticContentSupport.builder(root).hiddenPaths(hiddenPaths).welcomeFileName("index.html"))
                .build();
    }
}
