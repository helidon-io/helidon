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

package io.helidon.webserver.tests.http2;

import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.Arrays;

import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.webclient.api.ClientRequest;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientResponse;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.ServerRequest;
import io.helidon.webserver.http.ServerResponse;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.http2.Http2ConnectionSelector;
import io.helidon.webserver.http2.Http2Route;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class UploadCancellationRaceTest {
    private static final String HOST = "127.0.0.1";
    private static final String SOCKET_HEADER = "x-test-socket";
    private static final HeaderName SOCKET_NAME = HeaderNames.create(SOCKET_HEADER);
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int EXCHANGES = 2_000;
    private static final int WINDOW = 4096;
    private static final int PAYLOAD_LIMIT = 1024;
    private static final int PAYLOAD_SIZE = 65_536;
    private static final byte[] RESPONSE_BODY = {'d', 'o', 'n', 'e'};
    private static final byte[] SIBLING_BODY = {'a', 'l', 'i', 'v', 'e'};

    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SAME_THREAD)
    void uploadResetPreservesCompletedResponseAndConnection() {
        byte[] payload = new byte[PAYLOAD_SIZE];
        Arrays.fill(payload, (byte) 7);
        Http2Config http2 = Http2Config.builder()
                .initialWindowSize(WINDOW)
                // Repeated server cleanup resets must not exhaust the connection-lifetime reset budget.
                .maxRapidResets(-1)
                .flowControlTimeout(TIMEOUT)
                .build();
        WebServer server = WebServer.builder()
                .host(HOST)
                .port(0)
                .maxPayloadSize(PAYLOAD_LIMIT)
                .shutdownGracePeriod(TIMEOUT)
                .connectionOptions(options -> options.tcpNoDelay(true).readTimeout(TIMEOUT))
                .addProtocol(http2)
                .addConnectionSelector(Http2ConnectionSelector.builder().http2Config(http2).build())
                .routing(router -> router
                        .route(Http2Route.route(Method.POST, "/cancel", UploadCancellationRaceTest::earlyResponse))
                        .route(Http2Route.route(Method.GET, "/alive", UploadCancellationRaceTest::siblingResponse)))
                .build();
        try {
            server.start();
            Http2Client client = Http2Client.builder()
                    .shareConnectionCache(false)
                    .socketOptions(options -> options.tcpNoDelay(true).connectTimeout(TIMEOUT).readTimeout(TIMEOUT))
                    .protocolConfig(protocol -> protocol.priorKnowledge(true).flowControlBlockTimeout(TIMEOUT))
                    .baseUri("http://" + HOST + ":" + server.port())
                    .build();
            try {
                String socketId;
                try (Http2ClientResponse response = client.get("/alive").readTimeout(TIMEOUT).request()) {
                    socketId = verifyResponse(response, SIBLING_BODY);
                }
                // Keep exchanges serial for the two-window inbound budget. The native connection reader
                // still races the uploading thread across DATA cuts. Repetition does not force that interleaving.
                for (int exchange = 0; exchange < EXCHANGES; exchange++) {
                    try {
                        cancelUpload(client, payload, socketId);
                    } catch (RuntimeException | AssertionError e) {
                        // Retain the original cause and its suppressed close failures for race diagnostics.
                        throw new AssertionError("Upload/sibling exchange " + exchange + " on " + socketId, e);
                    }
                }
            } finally {
                client.closeResource();
            }
        } finally {
            server.stop();
        }
    }

    private static void cancelUpload(Http2Client client, byte[] payload, String socketId) {
        Upload upload = new Upload(payload);
        try (Http2ClientResponse response = client.post("/cancel")
                .sendExpectContinue(false)
                .followRedirects(false)
                .readTimeout(TIMEOUT)
                .flowControlTimeout(TIMEOUT)
                .outputStream(upload)) {
            assertThat(verifyResponse(response, RESPONSE_BODY), is(socketId));
            assertThat("Reset observed during output.write", upload.resetCode, is(Http2ErrorCode.NO_ERROR));
            assertThat("Upload must stop before the finite payload is exhausted", upload.completed, is(false));
        }
        // Reconnection must not hide a broken connection or lost connection-level flow-control credit.
        try (Http2ClientResponse response = client.get("/alive").readTimeout(TIMEOUT).request()) {
            assertThat(verifyResponse(response, SIBLING_BODY), is(socketId));
        }
    }

    private static String verifyResponse(Http2ClientResponse response, byte[] expectedBody) {
        assertThat(response.status(), is(Status.OK_200));
        assertThat(response.entity().as(byte[].class), is(expectedBody));
        return response.headers().get(SOCKET_NAME).get();
    }

    private static void earlyResponse(ServerRequest request, ServerResponse response) throws IOException {
        // Prove upload DATA arrived; leave the entity open for normal server cleanup.
        assertThat(request.content().inputStream().read(), is(7));
        response.header(SOCKET_HEADER, request.socketId()).status(Status.OK_200).send(RESPONSE_BODY);
        // Cleanup drains only up to maxPayloadSize, then resets the still-open upload with NO_ERROR.
    }

    private static void siblingResponse(ServerRequest request, ServerResponse response) {
        response.header(SOCKET_HEADER, request.socketId()).status(Status.OK_200).send(SIBLING_BODY);
    }

    private static final class Upload implements ClientRequest.OutputStreamHandler {
        private final byte[] payload;
        private Http2ErrorCode resetCode;
        private boolean completed;

        private Upload(byte[] payload) {
            this.payload = payload;
        }

        @Override
        public void handle(OutputStream output) throws IOException {
            try (output) {
                try {
                    output.write(payload);
                    completed = true;
                } catch (Http2Exception e) {
                    resetCode = e.code();
                    // Only production's typed upload-reset recovery can return the completed response.
                    // Preserve the original exception, including an unexpected generic CANCEL.
                    throw e;
                }
            }
        }
    }
}
