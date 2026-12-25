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

package io.helidon.webserver.tests;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Status;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webclient.http1.Http1ClientResponse;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import static io.helidon.common.testing.http.junit5.HttpHeaderMatcher.hasHeader;
import static io.helidon.common.testing.http.junit5.HttpHeaderMatcher.noHeader;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

@ServerTest
class PathSendFileTest {
    private static final byte[] PAYLOAD = createPayload(256 * 1024);
    private static final Path FILE = writeTempFile("helidon-path-send-file-", ".bin", PAYLOAD);
    private static final byte[] SMALL_PAYLOAD = createPayload(1024);
    private static final Path SMALL_FILE = writeTempFile("helidon-path-send-file-small-", ".txt", SMALL_PAYLOAD);

    private final Http1Client client;

    PathSendFileTest(Http1Client client) {
        this.client = client;
    }

    @SetUpRoute
    static void routing(HttpRouting.Builder routing) {
        routing.get("/path", (req, res) -> res.send(FILE))
                .get("/path-small", (req, res) -> res.send(SMALL_FILE))
                .get("/path-filtered", (req, res) -> {
                    res.streamFilter(out -> out);
                    res.send(FILE);
                });
    }

    @AfterAll
    static void cleanup() throws IOException {
        Files.deleteIfExists(FILE);
        Files.deleteIfExists(SMALL_FILE);
    }

    @Test
    void sendsLargeFileWithContentLength() {
        try (Http1ClientResponse response = client.get("/path").request()) {
            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.headers(), hasHeader(HeaderValues.create(HeaderNames.CONTENT_LENGTH,
                                                                                Integer.toString(PAYLOAD.length))));
            assertThat(response.headers(), noHeader(HeaderNames.TRANSFER_ENCODING));
            assertThat(response.headers().get(HeaderNames.CONTENT_DISPOSITION).get(),
                       containsString(FILE.getFileName().toString()));
            assertThat(response.entity().as(byte[].class), is(PAYLOAD));
        }
    }

    @Test
    void sendsSmallFile() {
        try (Http1ClientResponse response = client.get("/path-small").request()) {
            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.headers(), hasHeader(HeaderValues.create(HeaderNames.CONTENT_LENGTH,
                                                                                Integer.toString(SMALL_PAYLOAD.length))));
            assertThat(response.headers().get(HeaderNames.CONTENT_TYPE).get(), containsString("text/plain"));
            assertThat(response.entity().as(byte[].class), is(SMALL_PAYLOAD));
        }
    }

    @Test
    void fallsBackToStreamingWhenResponseIsFiltered() {
        try (Http1ClientResponse response = client.get("/path-filtered").request()) {
            assertThat(response.status(), is(Status.OK_200));
            assertThat(response.headers(), hasHeader(HeaderValues.TRANSFER_ENCODING_CHUNKED));
            assertThat(response.entity().as(byte[].class), is(PAYLOAD));
        }
    }

    private static byte[] createPayload(int size) {
        byte[] payload = new byte[size];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31 + 7);
        }
        return payload;
    }

    private static Path writeTempFile(String prefix, String suffix, byte[] bytes) {
        try {
            Path path = Files.createTempFile(prefix, suffix);
            Files.write(path, bytes);
            return path;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
