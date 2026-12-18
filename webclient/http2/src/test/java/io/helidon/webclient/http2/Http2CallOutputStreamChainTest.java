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

package io.helidon.webclient.http2;

import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.common.buffers.BufferData;
import io.helidon.http.ClientRequestHeaders;
import io.helidon.http.ClientResponseHeaders;
import io.helidon.http.HeaderNames;
import io.helidon.http.HeaderValues;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.Http2Headers;
import io.helidon.webclient.api.ClientRequest;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.api.HttpClientResponse;
import io.helidon.webclient.api.RequestBodyStoppedException;
import io.helidon.webclient.api.WebClientServiceRequest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Http2CallOutputStreamChainTest {
    private static final String BLOCKED_REDIRECT_MESSAGE = "Cross-origin redirect with request entity is disabled.";

    @ParameterizedTest
    @CsvSource({"false,true", "false,false", "true,false"})
    void completedResponseStopsOutputStreamHandler(boolean expectContinue, boolean stoppedBeforeWrite) throws Exception {
        var client = (Http2ClientImpl) Http2Client.create(builder -> builder.baseUri("http://localhost"));
        var request = (Http2ClientRequestImpl) client.method(Method.POST).path("/");
        request.sendExpectContinue(expectContinue);
        var serviceRequest = mock(WebClientServiceRequest.class);
        when(serviceRequest.method()).thenReturn(Method.POST);
        when(serviceRequest.uri()).thenReturn(ClientUri.create(URI.create("http://localhost/")));
        var stream = mock(Http2ClientStream.class);
        if (expectContinue) {
            when(stream.waitFor100Continue(request.readContinueTimeout())).thenReturn(Status.NOT_FOUND_404);
        }
        var stopped = new AtomicBoolean(stoppedBeforeWrite);
        when(stream.requestStopped()).thenAnswer(_ -> stopped.get());
        doAnswer(_ -> {
            stopped.set(true);
            return null;
        }).when(stream).writeData(any(BufferData.class), anyBoolean());
        var headers = Http2Headers.create(WritableHeaders.create().add(HeaderNames.create("X-Mapped-Error"), "hidden"))
                .status(Status.NOT_FOUND_404);
        when(stream.readHeaders()).thenReturn(headers);
        when(stream.hasEntity()).thenReturn(true);
        byte[] responseBytes = "complete response".getBytes(StandardCharsets.UTF_8);
        when(stream.read(anyInt())).thenReturn(BufferData.create(responseBytes), BufferData.empty());
        var callbackFinished = new AtomicBoolean();
        ClientRequest.OutputStreamHandler handler = output -> {
            try (output) {
                throw assertThrows(RequestBodyStoppedException.class, () -> output.write(new byte[] {1}),
                                   "The first stopped write must unwind the handler");
            } finally {
                callbackFinished.set(true);
            }
        };
        var chain = new Http2CallOutputStreamChain(client, request, new CompletableFuture<>(),
                                                  new CompletableFuture<>(), handler);

        var response = chain.doProceed(serviceRequest, ClientRequestHeaders.create(WritableHeaders.create()), stream);

        assertThat(callbackFinished.get(), is(true));
        assertThat(response.status(), is(Status.NOT_FOUND_404));
        assertThat(response.headers().first(HeaderNames.create("X-Mapped-Error")).orElseThrow(), is("hidden"));
        try (var input = response.inputStream().orElseThrow()) {
            assertThat(input.readAllBytes(), is(responseBytes));
        }
    }

    @Test
    void unrelatedBodyStopFromHandlerPropagates() {
        var client = (Http2ClientImpl) Http2Client.create(builder -> builder.baseUri("http://localhost"));
        var request = (Http2ClientRequestImpl) client.method(Method.POST).path("/");
        var other = RequestBodyStoppedException.create();
        var chain = new Http2CallOutputStreamChain(client, request, new CompletableFuture<>(),
                                                  new CompletableFuture<>(), output -> {
            throw other;
        });

        var failure = assertThrows(RequestBodyStoppedException.class,
                                   () -> chain.doProceed(mock(WebClientServiceRequest.class),
                                                         ClientRequestHeaders.create(WritableHeaders.create()),
                                                         mock(Http2ClientStream.class)));
        assertThat(failure, is(other));
    }

    @Test
    void fragmentIsNotWrittenToPathPseudoHeader() {
        ClientUri uri = ClientUri.create(URI.create("https://example.com/resource?query=value#fragment"));

        Http2Headers headers = Http2CallChainBase.prepareHeaders(Method.GET,
                                                                 ClientRequestHeaders.create(WritableHeaders.create()),
                                                                 uri);

        assertThat(headers.path(), is("/resource?query=value"));
        assertThat(uri.fragment().value(), is("fragment"));
    }

    @Test
    void doesNotProbeOneShotHandlerAfterHttp1FallbackAlreadySentEntity() throws Exception {
        Http2ClientImpl client = (Http2ClientImpl) Http2Client.create(builder -> builder
                .baseUri("http://127.0.0.1:8080")
                .followRedirects(true)
                .followCrossOriginEntityRedirects(false));
        Http2ClientRequestImpl request = (Http2ClientRequestImpl) client.method(Method.PUT)
                .path("/token");

        AtomicInteger invocations = new AtomicInteger();
        ClientRequest.OutputStreamHandler oneShotHandler = stream -> {
            if (invocations.getAndIncrement() == 0) {
                stream.write("sensitive-body".getBytes(StandardCharsets.UTF_8));
            }
            stream.close();
        };
        Http2CallOutputStreamChain.EntityTrackingOutputStreamHandler fallbackHandler =
                new Http2CallOutputStreamChain.EntityTrackingOutputStreamHandler(oneShotHandler);
        fallbackHandler.handle(OutputStream.nullOutputStream());

        Http2CallOutputStreamChain chain = new Http2CallOutputStreamChain(client,
                                                                          request,
                                                                          new CompletableFuture<>(),
                                                                          new CompletableFuture<>(),
                                                                          oneShotHandler,
                                                                          fallbackHandler);

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                                                       () -> chain.doProceed(mock(WebClientServiceRequest.class),
                                                                             redirectResponse(Status.TEMPORARY_REDIRECT_307)));

        assertThat(exception.getMessage(), is(BLOCKED_REDIRECT_MESSAGE));
        assertThat(invocations.get(), is(1));
    }

    private static HttpClientResponse redirectResponse(Status status) {
        WritableHeaders<?> headers = WritableHeaders.create();
        headers.set(HeaderValues.create(HeaderNames.LOCATION, "http://localhost:8081/capture-body"));

        HttpClientResponse response = mock(HttpClientResponse.class);
        when(response.status()).thenReturn(status);
        when(response.headers()).thenReturn(ClientResponseHeaders.create(headers));
        return response;
    }
}
