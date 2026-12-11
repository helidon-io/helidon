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

package io.helidon.webclient.tests.http2;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientProtocolConfig;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2Error;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

class CompletedResponseResetTest {
    @Test
    void noErrorResetAfterEndStreamPreservesUnreadResponseBody() throws Exception {
        var connectionHeader = HeaderNames.create("X-Test-Connection");
        var resetWritten = new CompletableFuture<Void>();
        var server = MockHttp2Server.builder()
                .onHeaders((ctx, streamId, headers, _, encoder) -> {
                    boolean result = headers.path().toString().equals("/result");
                    byte[] entity = (result ? "Mapped to not found" : "ready").getBytes(StandardCharsets.UTF_8);
                    var responseHeaders = new DefaultHttp2Headers()
                            .status(result ? "404" : "200")
                            .add("content-length", Integer.toString(entity.length))
                            .add("x-test-connection", ctx.channel().id().asLongText());
                    encoder.writeHeaders(ctx, streamId, responseHeaders, 0, false, ctx.newPromise());
                    var dataWritten = encoder.writeData(ctx, streamId, Unpooled.wrappedBuffer(entity), 0, true,
                                                        ctx.newPromise());
                    if (result) {
                        dataWritten.addListener(data -> {
                            if (!data.isSuccess()) {
                                resetWritten.completeExceptionally(data.cause());
                                return;
                            }
                            // The encoder has closed this GET stream after publishing its final DATA.
                            encoder.frameWriter()
                                    .writeRstStream(ctx, streamId, Http2Error.NO_ERROR.code(), ctx.newPromise())
                                    .addListener(reset -> {
                                        if (reset.isSuccess()) {
                                            resetWritten.complete(null);
                                        } else {
                                            resetWritten.completeExceptionally(reset.cause());
                                        }
                                    });
                            ctx.flush();
                        });
                    }
                    encoder.flowController().writePendingBytes();
                    ctx.flush();
                })
                .build();
        var client = WebClient.builder()
                .baseUri("http://localhost:" + server.port())
                .protocolPreference(List.of(Http2Client.PROTOCOL_ID))
                .addProtocolConfig(Http2ClientProtocolConfig.builder().priorKnowledge(true).build())
                .readTimeout(Duration.ofSeconds(5))
                .build();
        try (var response = client.get("/result").protocolId(Http2Client.PROTOCOL_ID).request()) {
            assertThat(response.status(), is(Status.NOT_FOUND_404));
            String connection = response.headers().first(connectionHeader).orElseThrow();
            resetWritten.get(5, TimeUnit.SECONDS);
            // The second response on this connection follows the first response's reset in receive order.
            try (var barrier = client.get("/barrier").protocolId(Http2Client.PROTOCOL_ID).request()) {
                assertThat(barrier.headers().first(connectionHeader).orElseThrow(), is(connection));
                assertThat(barrier.as(String.class), is("ready"));
            }
            assertThat(response.as(String.class), is("Mapped to not found"));
        } finally {
            client.closeResource();
            server.shutdown();
        }
    }
}
