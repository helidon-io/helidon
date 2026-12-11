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
import java.io.EOFException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import io.helidon.http.Status;
import io.helidon.webclient.http1.Http1Client;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CloseDelimitedGzipResponseTest {
    @Test
    void readsSingleGzipMemberUntilOrderlyConnectionClose() throws Exception {
        String entity = "A complete gzip response delimited by connection closure";
        assertThat(readResponse(entity, new byte[0]), is(entity));
    }

    @Test
    void rejectsConnectionCloseInSubsequentMemberFilename() {
        // The FNAME flag requires a zero-terminated filename after the fixed ten-byte header.
        byte[] partialHeader = {0x1f, (byte) 0x8b, 8, 8, 0, 0, 0, 0, 0, 0, 'a'};
        var exception = assertThrows(UncheckedIOException.class, () -> readResponse("first member", partialHeader));
        assertThat(exception.getCause(), instanceOf(EOFException.class));
    }

    private static String readResponse(String entity, byte[] suffix) throws Exception {
        var compressed = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(compressed)) {
            gzip.write(entity.getBytes(StandardCharsets.UTF_8));
        }

        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            var exchange = executor.submit(() -> {
                try (var socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    var request = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                                                                          StandardCharsets.US_ASCII));
                    String line;
                    while ((line = request.readLine()) != null && !line.isEmpty()) {
                        // Consume the request headers before closing the response connection.
                    }
                    var output = socket.getOutputStream();
                    output.write(("HTTP/1.1 200 OK\r\n"
                            + "Content-Encoding: gzip\r\n"
                            + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    output.write(compressed.toByteArray());
                    output.write(suffix);
                    output.flush();
                }
                return null;
            });
            var client = Http1Client.builder()
                    .baseUri("http://127.0.0.1:" + server.getLocalPort())
                    .connectTimeout(Duration.ofSeconds(5))
                    .readTimeout(Duration.ofSeconds(5))
                    .build();
            var response = client.get().request(String.class);
            exchange.get(5, TimeUnit.SECONDS);
            assertThat(response.status(), is(Status.OK_200));
            return response.entity();
        }
    }
}
