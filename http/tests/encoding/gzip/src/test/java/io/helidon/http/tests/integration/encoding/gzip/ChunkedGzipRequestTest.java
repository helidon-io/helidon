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

package io.helidon.http.tests.integration.encoding.gzip;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import io.helidon.webserver.WebServer;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class ChunkedGzipRequestTest {
    @Test
    void readsConcatenatedMembersFromSeparateSlices() throws Exception {
        readsConcatenatedMembersFromSeparateSlices(false);
    }

    @Test
    void readsConcatenatedMembersFromSeparateSlicesWithNio() throws Exception {
        readsConcatenatedMembersFromSeparateSlices(true);
    }

    @Test
    void reusesConnectionAfterGzipRequestWithTrailers() throws Exception {
        reusesConnectionAfterGzipRequest(false, true);
    }

    @Test
    void reusesConnectionAfterGzipRequestWithTrailersUsingNio() throws Exception {
        reusesConnectionAfterGzipRequest(true, true);
    }

    @Test
    void reusesConnectionAfterGzipRequestWithoutTrailers() throws Exception {
        reusesConnectionAfterGzipRequest(false, false);
    }

    @Test
    void reusesConnectionAfterGzipRequestWithoutTrailersUsingNio() throws Exception {
        reusesConnectionAfterGzipRequest(true, false);
    }

    private static void reusesConnectionAfterGzipRequest(boolean useNio, boolean withTrailers) throws Exception {
        String entity = "A complete gzip request";
        byte[] member = gzip(entity);
        var decoded = new CompletableFuture<String>();
        var server = WebServer.builder()
                .port(0)
                .useNio(useNio)
                .routing(rules -> rules
                        .post("/", (req, res) -> {
                            decoded.complete(req.content().as(String.class));
                            res.send();
                        })
                        .get("/next", (req, res) -> res.send("next request")))
                .build()
                .start();
        try (var socket = new Socket("localhost", server.port())) {
            socket.setSoTimeout(5000);
            var output = socket.getOutputStream();
            output.write(("POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n"
                    + "Content-Encoding: gzip\r\nTrailer: X-Checksum, X-Description\r\n\r\n")
                                 .getBytes(StandardCharsets.US_ASCII));
            output.write((Integer.toHexString(member.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            output.write(member);
            String trailers = withTrailers ? "X-Checksum: checked\r\nX-Description: complete\r\n" : "";
            output.write(("\r\n0\r\n" + trailers + "\r\n").getBytes(StandardCharsets.US_ASCII));
            output.flush();
            var response = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            assertThat(response.readLine(), is("HTTP/1.1 200 OK"));
            readResponseHeaders(response);
            assertThat(decoded.get(5, TimeUnit.SECONDS), is(entity));

            output.write(("GET /next HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                                 .getBytes(StandardCharsets.US_ASCII));
            output.flush();
            assertThat(response.readLine(), is("HTTP/1.1 200 OK"));
            readResponseHeaders(response);
            assertThat(response.readLine(), is("next request"));
        } finally {
            server.stop();
        }
    }

    private static void readResponseHeaders(BufferedReader response) throws IOException {
        String line;
        while ((line = response.readLine()) != null && !line.isEmpty()) {
            // Read the complete header section before the next response or response body.
        }
        assertThat("The response header section must end with an empty line", line, is(""));
    }

    private static void readsConcatenatedMembersFromSeparateSlices(boolean useNio) throws Exception {
        String first = "first member";
        String second = "second member with sufficient content";
        byte[] firstMember = gzip(first);
        byte[] secondMember = gzip(second);
        var firstDelivered = new CountDownLatch(1);
        var remainderSent = new CountDownLatch(1);
        var decoded = new CompletableFuture<String>();
        var server = WebServer.builder()
                .port(0)
                .useNio(useNio)
                .routing(rules -> rules.post("/", (req, res) -> {
                    var content = req.content().inputStream();
                    byte[] prefix = content.readNBytes(first.length());
                    firstDelivered.countDown();
                    if (!remainderSent.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("The client did not send the remaining gzip member");
                    }
                    String body = new String(prefix, StandardCharsets.US_ASCII)
                            + new String(content.readAllBytes(), StandardCharsets.US_ASCII);
                    res.send();
                    decoded.complete(body);
                }))
                .build()
                .start();
        try (var socket = new Socket("localhost", server.port())) {
            var output = socket.getOutputStream();
            String headers = "POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n"
                    + "Content-Encoding: gzip\r\nConnection: close\r\n\r\n";
            output.write(headers.getBytes(StandardCharsets.US_ASCII));
            output.write((Integer.toHexString(firstMember.length + secondMember.length) + "\r\n")
                                 .getBytes(StandardCharsets.US_ASCII));
            output.write(firstMember);
            output.flush();
            // The decoder has acquired a slice containing only the first member before the next member arrives.
            assertThat("The first member must be delivered while the rest of the HTTP chunk is pending",
                       firstDelivered.await(5, TimeUnit.SECONDS), is(true));
            output.write(secondMember);
            output.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            output.flush();
            remainderSent.countDown();
            assertThat("The handler must receive all concatenated gzip members",
                       decoded.get(5, TimeUnit.SECONDS), is(first + second));
        } finally {
            server.stop();
        }
    }

    private static byte[] gzip(String content) throws IOException {
        var output = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(output)) {
            gzip.write(content.getBytes(StandardCharsets.US_ASCII));
        }
        return output.toByteArray();
    }
}
