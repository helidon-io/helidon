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

package io.helidon.webclient.grpc;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.HelidonSocket;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.ClientUri;

import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.Deadline;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.CoreMatchers.hasItem;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(20)
class GrpcClientCallTest {
    @ParameterizedTest
    @CsvSource({"UNARY,200,,UNKNOWN",
                "BIDI_STREAMING,200,,UNKNOWN",
                "UNARY,400,,INTERNAL",
                "BIDI_STREAMING,401,,UNAUTHENTICATED",
                "UNARY,403,,PERMISSION_DENIED",
                "BIDI_STREAMING,404,,UNIMPLEMENTED",
                "UNARY,429,,UNAVAILABLE",
                "BIDI_STREAMING,500,,UNKNOWN",
                "UNARY,502,,UNAVAILABLE",
                "BIDI_STREAMING,503,,UNAVAILABLE",
                "UNARY,504,,UNAVAILABLE",
                "UNARY,401,x-marker,UNAUTHENTICATED",
                "BIDI_STREAMING,401,x-marker,UNAUTHENTICATED",
                "UNARY,503,grpc-status,PERMISSION_DENIED",
                "BIDI_STREAMING,503,grpc-status,PERMISSION_DENIED"})
    void responseStatusFallsBackToHttp(MethodDescriptor.MethodType type,
                                       int httpStatus,
                                       String trailerName,
                                       Status.Code expected) throws Exception {
        assertResponseStatus(type, httpStatus, trailerName, expected, "application/grpc");
    }

    @Test
    void grpcSubtypeOnHttpErrorStillDeliversMessage() throws Exception {
        assertResponseStatus(MethodDescriptor.MethodType.UNARY, 503, null, Status.Code.UNAVAILABLE,
                             "Application/Grpc+proto; charset=utf-8");
    }

    @ParameterizedTest
    @CsvSource({"UNARY,,UNAVAILABLE",
                "BIDI_STREAMING,,UNAVAILABLE",
                "UNARY,x-marker,UNAVAILABLE",
                "BIDI_STREAMING,x-marker,UNAVAILABLE",
                "UNARY,grpc-status,PERMISSION_DENIED",
                "BIDI_STREAMING,grpc-status,PERMISSION_DENIED"})
    void plainHttpErrorPreservesStatus(MethodDescriptor.MethodType type,
                                      String trailerName,
                                      Status.Code expected) throws Exception {
        assertResponseStatus(type, 503, trailerName, expected, "text/plain");
    }

    private static void assertResponseStatus(MethodDescriptor.MethodType type,
                                             int httpStatus,
                                             String trailerName,
                                             Status.Code expected,
                                             String contentType) throws Exception {
        boolean plainText = "text/plain".equals(contentType);
        var status = new CompletableFuture<Status>();
        var trailersReceived = new CompletableFuture<Metadata>();
        var received = new CompletableFuture<String>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var listening = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listening.setSoTimeout(5000);
            var peer = executor.submit(() -> {
                try (Socket socket = listening.accept()) {
                    socket.setSoTimeout(5000);
                    int streamId = sendResponseHeaders(socket, false, httpStatus, contentType);
                    readRequestEnd(socket, streamId);
                    if (plainText) {
                        byte[] body = "busy".getBytes(StandardCharsets.US_ASCII);
                        var output = socket.getOutputStream();
                        var flags = Http2Flag.DataFlags.create(trailerName == null ? Http2Flag.END_OF_STREAM : 0);
                        Http2FrameHeader.create(body.length, Http2FrameTypes.DATA, flags, streamId).write().writeTo(output);
                        output.write(body);
                        output.flush();
                    } else {
                        sendResponseMessage(socket, streamId, "response", trailerName == null);
                    }
                    if (trailerName != null) {
                        // HPACK literal without indexing with the value "7".
                        byte[] name = trailerName.getBytes(StandardCharsets.US_ASCII);
                        var output = socket.getOutputStream();
                        Http2FrameHeader.create(name.length + 4, Http2FrameTypes.HEADERS,
                                               Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                               streamId).write().writeTo(output);
                        output.write(new byte[] {0, (byte) name.length});
                        output.write(name);
                        output.write(new byte[] {1, '7'});
                        output.flush();
                    }
                    return readUntilEof(socket);
                }
            });
            var client = GrpcClient.builder()
                    .baseUri("http://127.0.0.1:" + listening.getLocalPort())
                    .tls(tls -> tls.enabled(false))
                    .readTimeout(Duration.ofSeconds(5))
                    .protocolConfig(GrpcClientProtocolConfig.builder().heartbeatPeriod(Duration.ZERO).build())
                    .build();
            var call = client.channel().newCall(descriptor().toBuilder().setType(type).build(), CallOptions.DEFAULT);
            try {
                call.start(new ClientCall.Listener<>() {
                    @Override
                    public void onMessage(String message) {
                        received.complete(message);
                    }

                    @Override
                    public void onClose(Status result, Metadata trailers) {
                        trailersReceived.complete(trailers);
                        status.complete(result);
                    }
                }, new Metadata());
                call.request(1);
                call.sendMessage("request");
                call.halfClose();
                Status result = status.get(5, TimeUnit.SECONDS);
                peer.get(5, TimeUnit.SECONDS);
                assertThat(result.toString(), result.getCode(), is(expected));
                assertThat(received.getNow(null), is(plainText ? null : "response"));
                if (!"grpc-status".equals(trailerName)) {
                    assertThat(result.getDescription(), is("Missing grpc-status in HTTP " + httpStatus + " response"));
                }
                if ("x-marker".equals(trailerName)) {
                    var marker = Metadata.Key.of("x-marker", Metadata.ASCII_STRING_MARSHALLER);
                    assertThat(trailersReceived.join().get(marker), is("7"));
                }
            } finally {
                call.cancel("test cleanup", null);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"UNARY,EMPTY", "UNARY,MESSAGE", "BIDI_STREAMING,MESSAGE",
                "BIDI_STREAMING,EMPTY", "BIDI_STREAMING,EMPTY_DATA", "BIDI_STREAMING,TRAILERS_ONLY"})
    void completedResponseStopsBlockedUploadAndPreservesGrpcStatus(MethodDescriptor.MethodType type,
                                                                  UploadResponse response) throws Exception {
        boolean unary = type == MethodDescriptor.MethodType.UNARY;
        boolean withMessage = response == UploadResponse.MESSAGE;
        var demandIssued = new AtomicBoolean();
        var deliveredBeforeDemand = new AtomicBoolean();
        var accepted = new CompletableFuture<Socket>();
        var resetSent = new CompletableFuture<Void>();
        var status = new CompletableFuture<Status>();
        var trailersReceived = new CompletableFuture<Metadata>();
        var received = new CompletableFuture<String>();
        var marker = Metadata.Key.of("x-upload-result", Metadata.ASCII_STRING_MARSHALLER);
        try (var peerExecutor = Executors.newVirtualThreadPerTaskExecutor();
             var writerExecutor = Executors.newSingleThreadExecutor();
             var listening = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listening.setSoTimeout(5000);
            var peer = peerExecutor.submit(() -> {
                try (Socket socket = listening.accept()) {
                    accepted.complete(socket);
                    socket.setSoTimeout(10000);
                    int streamId = response == UploadResponse.TRAILERS_ONLY
                            ? readRequestHeaders(socket, true)
                            : sendResponseHeaders(socket, true);
                    if (withMessage) {
                        // The response can span multiple queued DATA frames when the writer wakes up.
                        var out = socket.getOutputStream();
                        Http2FrameHeader.create(5, Http2FrameTypes.DATA, Http2Flag.DataFlags.create(0), streamId)
                                .write().writeTo(out);
                        out.write(new byte[] {0, 0, 0, 0, 8});
                        Http2FrameHeader.create(8, Http2FrameTypes.DATA, Http2Flag.DataFlags.create(0), streamId)
                                .write().writeTo(out);
                        out.write("response".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                    var input = socket.getInputStream();
                    while (true) {
                        byte[] bytes = input.readNBytes(Http2FrameHeader.LENGTH);
                        assertThat("complete HTTP/2 frame header", bytes.length, is(Http2FrameHeader.LENGTH));
                        Http2FrameHeader frame = Http2FrameHeader.create(BufferData.create(bytes));
                        byte[] payload = input.readNBytes(frame.length());
                        assertThat("complete HTTP/2 frame payload", payload.length, is(frame.length()));
                        if (frame.streamId() == streamId && frame.type() == Http2FrameType.DATA) {
                            assertThat("the upload exhausts its one-byte stream window", frame.length(), is(1));
                            assertThat(frame.flags(Http2FrameTypes.DATA).endOfStream(), is(false));
                            break;
                        }
                    }
                    // HPACK literals without indexing: grpc-status: 7 and x-upload-result: stopped.
                    byte[] trailers = {0, 11, 'g', 'r', 'p', 'c', '-', 's', 't', 'a', 't', 'u', 's', 1, '7',
                            0, 15, 'x', '-', 'u', 'p', 'l', 'o', 'a', 'd', '-', 'r', 'e', 's', 'u', 'l', 't',
                            7, 's', 't', 'o', 'p', 'p', 'e', 'd'};
                    var output = new BufferedOutputStream(socket.getOutputStream());
                    if (response == UploadResponse.EMPTY_DATA) {
                        Http2FrameHeader.create(0, Http2FrameTypes.DATA, Http2Flag.DataFlags.create(0), streamId)
                                .write().writeTo(output);
                    }
                    byte[] headers = response == UploadResponse.TRAILERS_ONLY
                            ? responseHeaders(200, "application/grpc") : new byte[0];
                    Http2FrameHeader.create(headers.length + trailers.length, Http2FrameTypes.HEADERS,
                                           Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                           streamId).write().writeTo(output);
                    output.write(headers);
                    output.write(trailers);
                    Http2FrameHeader.create(4, Http2FrameTypes.RST_STREAM, Http2Flag.NoFlags.create(), streamId)
                            .write().writeTo(output);
                    BufferData reset = BufferData.create(4);
                    reset.writeInt32(Http2ErrorCode.NO_ERROR.code());
                    reset.writeTo(output);
                    output.flush();
                    resetSent.complete(null);
                    return readUntilEof(socket);
                }
            });
            var client = GrpcClient.builder()
                    .baseUri("http://127.0.0.1:" + listening.getLocalPort())
                    .tls(tls -> tls.enabled(false))
                    .executor(writerExecutor)
                    .readTimeout(Duration.ofSeconds(10))
                    .protocolConfig(GrpcClientProtocolConfig.builder().heartbeatPeriod(Duration.ZERO).build())
                    .build();
            var method = descriptor().toBuilder().setType(type).build();
            var call = (GrpcBaseClientCall<String, String>) client.channel().newCall(method, CallOptions.DEFAULT);
            try {
                call.start(new ClientCall.Listener<>() {
                    @Override
                    public void onMessage(String message) {
                        // The reader can run between setting the test marker and issuing the request.
                        if (!unary && (call.awaitingFirstDemand() || !demandIssued.get())) {
                            deliveredBeforeDemand.set(true);
                        }
                        received.complete(message);
                    }

                    @Override
                    public void onClose(Status result, Metadata trailers) {
                        trailersReceived.complete(trailers);
                        status.complete(result);
                    }
                }, new Metadata());
                call.sendMessage("request");
                resetSent.get(5, TimeUnit.SECONDS);
                if (unary) {
                    call.halfClose();
                } else {
                    // This task can run only after the active upload writer returns.
                    writerExecutor.submit(() -> { }).get(5, TimeUnit.SECONDS);
                    assertThat("the completed response stops producer readiness", call.isReady(), is(false));
                    if (withMessage) {
                        assertThat("upload completion waits for response demand", status.isDone(), is(false));
                        demandIssued.set(true);
                        call.request(1);
                    }
                }
                assertThat(status.get(5, TimeUnit.SECONDS).getCode(), is(Status.Code.PERMISSION_DENIED));
                assertThat("No response message before the first positive demand", deliveredBeforeDemand.get(), is(false));
                assertThat(received.getNow(null), is(withMessage ? "response" : null));
                assertThat(trailersReceived.get(5, TimeUnit.SECONDS).get(marker), is("stopped"));
                assertThat("the reset prevents additional request DATA", peer.get(5, TimeUnit.SECONDS),
                           not(hasItem(Http2FrameType.DATA)));
            } finally {
                if (accepted.isDone()) {
                    accepted.join().close();
                }
                call.cancel("test cleanup", null);
            }
        }
    }

    @Test
    void zeroDemandDoesNotCloseCallOrDeliverMessages() throws Exception {
        nonPositiveDemandDoesNotCloseCall(0);
    }

    @Test
    void negativeDemandThrowsWithoutClosingCall() throws Exception {
        nonPositiveDemandDoesNotCloseCall(-1);
    }

    @Test
    void peerResetClosesConnectionWithoutInterruptingListener() throws Exception {
        peerResetClosesConnection(Http2ErrorCode.INTERNAL);
    }

    @Test
    void successfulCompletionClosesTransportWhenGoAwayWriteFails() throws Exception {
        var accepted = new CompletableFuture<Socket>();
        var requestEnded = new CompletableFuture<Void>();
        var sendTrailers = new CompletableFuture<Void>();
        var received = new CompletableFuture<String>();
        var status = new CompletableFuture<Status>();
        var closeCount = new AtomicInteger();
        var closeInterrupted = new AtomicBoolean();
        var failingConnection = new AtomicReference<FailingGoAwayConnection>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var listening = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listening.setSoTimeout(5000);
            var peer = executor.submit(() -> {
                try (Socket socket = listening.accept()) {
                    accepted.complete(socket);
                    socket.setSoTimeout(10000);
                    int streamId = sendStreamingResponse(socket);
                    readRequestEnd(socket, streamId);
                    requestEnded.complete(null);
                    sendTrailers.get(5, TimeUnit.SECONDS);
                    // HPACK literal without indexing: grpc-status: 0.
                    byte[] trailers = {0, 11, 'g', 'r', 'p', 'c', '-', 's', 't', 'a', 't', 'u', 's', 1, '0'};
                    var output = socket.getOutputStream();
                    Http2FrameHeader.create(trailers.length, Http2FrameTypes.HEADERS,
                                           Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                           streamId)
                            .write().writeTo(output);
                    output.write(trailers);
                    output.flush();
                    return readUntilEof(socket);
                }
            });
            var client = GrpcClient.builder()
                    .baseUri("http://127.0.0.1:" + listening.getLocalPort())
                    .tls(tls -> tls.enabled(false))
                    .readTimeout(Duration.ofSeconds(10))
                    .protocolConfig(GrpcClientProtocolConfig.builder().heartbeatPeriod(Duration.ZERO).build())
                    .build();
            var call = new GrpcClientCall<String, String>((GrpcChannel) client.channel(), descriptor(), CallOptions.DEFAULT) {
                @Override
                protected ClientConnection clientConnection(ClientUri uri, String authority) {
                    var connection = new FailingGoAwayConnection(super.clientConnection(uri, authority));
                    failingConnection.set(connection);
                    return connection;
                }
            };
            try {
                call.start(new ClientCall.Listener<>() {
                    @Override
                    public void onMessage(String message) {
                        received.complete(message);
                    }

                    @Override
                    public void onClose(Status result, Metadata trailers) {
                        closeCount.incrementAndGet();
                        closeInterrupted.set(Thread.currentThread().isInterrupted());
                        status.complete(result);
                    }
                }, new Metadata());
                call.request(1);
                assertThat(received.get(5, TimeUnit.SECONDS), is("response"));
                call.sendMessage("request");
                call.halfClose();
                requestEnded.get(5, TimeUnit.SECONDS);
                // END_STREAM can reach the peer before the writer publishes completion and releases its task.
                // With heartbeats disabled and no more requests, graceful readiness remains true once observed.
                long waitStarted = System.nanoTime();
                while (!call.canCloseGracefully() && System.nanoTime() - waitStarted < TimeUnit.SECONDS.toNanos(5)) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                }
                assertThat("request writes completed and no writer remains scheduled", call.canCloseGracefully(), is(true));
                sendTrailers.complete(null);

                assertThat(status.get(5, TimeUnit.SECONDS).getCode(), is(Status.Code.OK));
                assertThat("cleanup does not interrupt the listener thread", closeInterrupted.get(), is(false));
                List<Http2FrameType> frames = peer.get(5, TimeUnit.SECONDS);
                assertThat("the graceful close write failed", failingConnection.get().failedWrites.get(), is(1));
                assertThat(frames, not(hasItem(Http2FrameType.GO_AWAY)));
                call.cancel("repeated close", null);
                assertThat(closeCount.get(), is(1));
            } finally {
                sendTrailers.complete(null);
                if (accepted.isDone()) {
                    accepted.join().close();
                }
                call.cancel("test cleanup", null);
            }
        }
    }

    @Test
    void peerCancelAbortsConnectionWithoutInterruptingListener() throws Exception {
        peerResetClosesConnection(Http2ErrorCode.CANCEL);
    }

    @Test
    void peerCancelAfterDeadlineExpiryReportsDeadlineExceeded() throws Exception {
        peerResetClosesConnection(Http2ErrorCode.CANCEL, true, true);
    }

    @Test
    void peerCancelBeforeDeadlineExpiryReportsCancelled() throws Exception {
        peerResetClosesConnection(Http2ErrorCode.CANCEL, true, false);
    }

    @Test
    void peerInternalResetAfterDeadlineExpiryRetainsInternalStatus() throws Exception {
        peerResetClosesConnection(Http2ErrorCode.INTERNAL, true, true);
    }

    private static void nonPositiveDemandDoesNotCloseCall(int demand) throws Exception {
        var accepted = new CompletableFuture<Socket>();
        var sendSecond = new CompletableFuture<Void>();
        var secondSent = new CompletableFuture<Void>();
        var firstReceived = new CompletableFuture<String>();
        var secondReceived = new CompletableFuture<String>();
        var status = new CompletableFuture<Status>();
        var messageCount = new AtomicInteger();
        var closeCount = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var listening = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listening.setSoTimeout(5000);
            var peer = executor.submit(() -> {
                try (Socket socket = listening.accept()) {
                    accepted.complete(socket);
                    socket.setSoTimeout(10000);
                    int streamId = sendStreamingResponse(socket);
                    sendSecond.get(5, TimeUnit.SECONDS);
                    sendResponseMessage(socket, streamId, "second response");
                    secondSent.complete(null);
                    socket.getInputStream().readAllBytes();
                }
                return null;
            });
            var client = GrpcClient.builder()
                    .baseUri("http://127.0.0.1:" + listening.getLocalPort())
                    .tls(tls -> tls.enabled(false))
                    .readTimeout(Duration.ofSeconds(10))
                    .protocolConfig(GrpcClientProtocolConfig.builder()
                                            .nextRequestWaitTime(Duration.ofSeconds(10))
                                            .build())
                    .build();
            var call = client.channel().newCall(descriptor(), CallOptions.DEFAULT);
            try {
                call.start(new ClientCall.Listener<>() {
                    @Override
                    public void onMessage(String message) {
                        if (messageCount.incrementAndGet() == 1) {
                            firstReceived.complete(message);
                        } else {
                            secondReceived.complete(message);
                        }
                    }

                    @Override
                    public void onClose(Status result, Metadata trailers) {
                        closeCount.incrementAndGet();
                        status.complete(result);
                    }
                }, new Metadata());
                call.request(1);
                assertThat(firstReceived.get(5, TimeUnit.SECONDS), is("response"));

                if (demand < 0) {
                    assertThrows(IllegalArgumentException.class, () -> call.request(demand));
                } else {
                    call.request(demand);
                }
                assertThat("non-positive demand does not close the call", status.isDone(), is(false));
                sendSecond.complete(null);
                secondSent.get(5, TimeUnit.SECONDS);
                assertThrows(TimeoutException.class, () -> secondReceived.get(250, TimeUnit.MILLISECONDS));
                assertThat("the second message still needs positive demand", messageCount.get(), is(1));
                assertThat("the call remains open while awaiting demand", status.isDone(), is(false));

                call.request(1);
                assertThat(secondReceived.get(5, TimeUnit.SECONDS), is("second response"));
                assertThat(messageCount.get(), is(2));
                assertThat("positive demand resumes the same call", status.isDone(), is(false));
                call.cancel("test complete", null);
                assertThat(status.get(5, TimeUnit.SECONDS).getCode(), is(Status.Code.CANCELLED));
                assertThat(closeCount.get(), is(1));
                peer.get(5, TimeUnit.SECONDS);
            } finally {
                sendSecond.complete(null);
                if (accepted.isDone()) {
                    accepted.join().close();
                }
                call.cancel("test cleanup", null);
            }
        }
    }

    private static void peerResetClosesConnection(Http2ErrorCode resetCode) throws Exception {
        peerResetClosesConnection(resetCode, false, false);
    }

    private static void peerResetClosesConnection(Http2ErrorCode resetCode,
                                                boolean withDeadline,
                                                boolean expireDeadline) throws Exception {
        var accepted = new CompletableFuture<Socket>();
        var reset = new CompletableFuture<Void>();
        var received = new CompletableFuture<String>();
        var status = new CompletableFuture<Status>();
        var closeCount = new AtomicInteger();
        var closeInterrupted = new AtomicBoolean();
        var nanos = new AtomicLong();
        var deadline = Deadline.after(1, TimeUnit.MINUTES, new Deadline.Ticker() {
            @Override
            public long nanoTime() {
                return nanos.get();
            }
        });
        CallOptions options = withDeadline ? CallOptions.DEFAULT.withDeadline(deadline) : CallOptions.DEFAULT;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var listening = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listening.setSoTimeout(5000);
            var peer = executor.submit(() -> {
                try (Socket socket = listening.accept()) {
                    accepted.complete(socket);
                    socket.setSoTimeout(10000);
                    int streamId = sendStreamingResponse(socket);
                    reset.get(5, TimeUnit.SECONDS);
                    var output = socket.getOutputStream();
                    Http2FrameHeader.create(4, Http2FrameTypes.RST_STREAM, Http2Flag.NoFlags.create(), streamId)
                            .write().writeTo(output);
                    BufferData errorCode = BufferData.create(4);
                    errorCode.writeInt32(resetCode.code());
                    errorCode.writeTo(output);
                    output.flush();

                    return readUntilEof(socket);
                }
            });
            var client = GrpcClient.builder()
                    .baseUri("http://127.0.0.1:" + listening.getLocalPort())
                    .tls(tls -> tls.enabled(false))
                    .readTimeout(Duration.ofSeconds(10))
                    .build();
            var call = client.channel().newCall(descriptor(), options);
            try {
                call.start(new ClientCall.Listener<>() {
                    @Override
                    public void onMessage(String message) {
                        received.complete(message);
                    }

                    @Override
                    public void onClose(Status result, Metadata trailers) {
                        closeCount.incrementAndGet();
                        closeInterrupted.set(Thread.currentThread().isInterrupted());
                        status.complete(result);
                    }
                }, new Metadata());
                call.request(1);
                assertThat(received.get(5, TimeUnit.SECONDS), is("response"));
                if (withDeadline) {
                    // Startup schedules the timer for a real minute before the test advances the ticker.
                    if (expireDeadline) {
                        nanos.set(TimeUnit.MINUTES.toNanos(2));
                    }
                    assertThat("the reset selects terminal status before the deadline timer", status.isDone(), is(false));
                }
                reset.complete(null);

                assertThat(status.get(5, TimeUnit.SECONDS).getCode(),
                           is(resetCode == Http2ErrorCode.CANCEL
                                      ? expireDeadline ? Status.Code.DEADLINE_EXCEEDED : Status.Code.CANCELLED
                                      : Status.Code.INTERNAL));
                assertThat("cleanup does not interrupt the listener thread", closeInterrupted.get(), is(false));
                List<Http2FrameType> frames = peer.get(5, TimeUnit.SECONDS);
                assertThat("peer failure aborts before graceful GOAWAY", frames, not(hasItem(Http2FrameType.GO_AWAY)));
                call.cancel("repeated close", null);
                assertThat(closeCount.get(), is(1));
            } finally {
                reset.complete(null);
                if (accepted.isDone()) {
                    accepted.join().close();
                }
                call.cancel("test cleanup", null);
            }
        }
    }

    private static void readRequestEnd(Socket socket, int streamId) throws IOException {
        var input = socket.getInputStream();
        while (true) {
            byte[] bytes = input.readNBytes(Http2FrameHeader.LENGTH);
            assertThat("complete HTTP/2 frame header", bytes.length, is(Http2FrameHeader.LENGTH));
            Http2FrameHeader frame = Http2FrameHeader.create(BufferData.create(bytes));
            assertThat("complete HTTP/2 frame payload", input.readNBytes(frame.length()).length, is(frame.length()));
            if (frame.streamId() == streamId && frame.type() == Http2FrameType.DATA
                    && frame.flags(Http2FrameTypes.DATA).endOfStream()) {
                return;
            }
        }
    }

    private static List<Http2FrameType> readUntilEof(Socket socket) throws IOException {
        // Keep the peer open until the client closes its dedicated connection.
        List<Http2FrameType> frames = new ArrayList<>();
        var input = socket.getInputStream();
        while (true) {
            byte[] bytes = input.readNBytes(Http2FrameHeader.LENGTH);
            if (bytes.length == 0) {
                return frames;
            }
            assertThat("complete HTTP/2 frame header", bytes.length, is(Http2FrameHeader.LENGTH));
            Http2FrameHeader frame = Http2FrameHeader.create(BufferData.create(bytes));
            assertThat("complete HTTP/2 frame payload", input.readNBytes(frame.length()).length, is(frame.length()));
            frames.add(frame.type());
        }
    }

    private static int sendStreamingResponse(Socket socket) throws IOException {
        int streamId = sendResponseHeaders(socket, false);
        sendResponseMessage(socket, streamId, "response");
        return streamId;
    }

    private static int sendResponseHeaders(Socket socket, boolean stopUpload) throws IOException {
        return sendResponseHeaders(socket, stopUpload, 200, "application/grpc");
    }

    private static int sendResponseHeaders(Socket socket, boolean stopUpload, int httpStatus, String contentType)
            throws IOException {
        int streamId = readRequestHeaders(socket, stopUpload);
        var output = socket.getOutputStream();
        byte[] headers = responseHeaders(httpStatus, contentType);
        Http2FrameHeader.create(headers.length, Http2FrameTypes.HEADERS,
                               Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS), streamId)
                .write().writeTo(output);
        output.write(headers);
        output.flush();
        return streamId;
    }

    private static int readRequestHeaders(Socket socket, boolean stopUpload) throws IOException {
        var input = socket.getInputStream();
        var output = socket.getOutputStream();
        Http2FrameHeader.create(stopUpload ? 6 : 0, Http2FrameTypes.SETTINGS, Http2Flag.SettingsFlags.create(0), 0)
                .write().writeTo(output);
        if (stopUpload) {
            // SETTINGS_INITIAL_WINDOW_SIZE = 1 permits only the first byte of the request message.
            output.write(new byte[] {0, 4, 0, 0, 0, 1});
        }
        assertThat(new String(input.readNBytes(24), StandardCharsets.US_ASCII),
                   is("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"));
        while (true) {
            byte[] bytes = input.readNBytes(Http2FrameHeader.LENGTH);
            assertThat("complete HTTP/2 frame header", bytes.length, is(Http2FrameHeader.LENGTH));
            Http2FrameHeader frame = Http2FrameHeader.create(BufferData.create(bytes));
            assertThat("complete HTTP/2 frame payload", input.readNBytes(frame.length()).length, is(frame.length()));
            if (frame.type() == Http2FrameType.SETTINGS && !frame.flags(Http2FrameTypes.SETTINGS).ack()) {
                Http2FrameHeader.create(0, Http2FrameTypes.SETTINGS, Http2Flag.SettingsFlags.create(Http2Flag.ACK), 0)
                        .write().writeTo(output);
            } else if (frame.type() == Http2FrameType.HEADERS) {
                return frame.streamId();
            }
        }
    }

    private static byte[] responseHeaders(int httpStatus, String mediaType) {
        // HPACK literals without indexing using static name indices 8 (:status) and 31 (content-type).
        byte[] status = Integer.toString(httpStatus).getBytes(StandardCharsets.US_ASCII);
        byte[] contentType = mediaType.getBytes(StandardCharsets.US_ASCII);
        var headers = BufferData.create(5 + status.length + contentType.length);
        headers.write(new byte[] {0x08, (byte) status.length});
        headers.write(status);
        headers.write(new byte[] {0x0f, 0x10, (byte) contentType.length});
        headers.write(contentType);
        return headers.readBytes();
    }

    private static void sendResponseMessage(Socket socket, int streamId, String response) throws IOException {
        sendResponseMessage(socket, streamId, response, false);
    }

    private static void sendResponseMessage(Socket socket, int streamId, String response, boolean endStream) throws IOException {
        var output = socket.getOutputStream();
        byte[] message = response.getBytes(StandardCharsets.UTF_8);
        var flags = Http2Flag.DataFlags.create(endStream ? Http2Flag.END_OF_STREAM : 0);
        Http2FrameHeader.create(5 + message.length, Http2FrameTypes.DATA, flags, streamId)
                .write().writeTo(output);
        BufferData prefix = BufferData.create(5);
        prefix.writeInt8(0);
        prefix.writeUnsignedInt32(message.length);
        prefix.writeTo(output);
        output.write(message);
        output.flush();
    }

    private static MethodDescriptor<String, String> descriptor() {
        var marshaller = new MethodDescriptor.Marshaller<String>() {
            @Override
            public InputStream stream(String value) {
                return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
            }

            @Override
            public String parse(InputStream stream) {
                try {
                    return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        };
        return MethodDescriptor.<String, String>newBuilder()
                .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
                .setFullMethodName("test.Reset/Call")
                .setRequestMarshaller(marshaller)
                .setResponseMarshaller(marshaller)
                .build();
    }

    private enum UploadResponse {
        MESSAGE, EMPTY, EMPTY_DATA, TRAILERS_ONLY
    }

    private static final class FailingGoAwayConnection implements ClientConnection {
        private final ClientConnection delegate;
        private final DataWriter writer;
        private final AtomicInteger failedWrites = new AtomicInteger();

        private FailingGoAwayConnection(ClientConnection delegate) {
            this.delegate = delegate;
            DataWriter delegateWriter = delegate.writer();
            this.writer = new DataWriter() {
                @Override
                public void write(BufferData... buffers) {
                    delegateWriter.write(buffers);
                }

                @Override
                public void write(BufferData buffer) {
                    delegateWriter.write(buffer);
                }

                @Override
                public void writeNow(BufferData... buffers) {
                    if (buffers.length > 0) {
                        rejectGoAway(buffers[0]);
                    }
                    delegateWriter.writeNow(buffers);
                }

                @Override
                public void writeNow(BufferData buffer) {
                    rejectGoAway(buffer);
                    delegateWriter.writeNow(buffer);
                }

                @Override
                public void flush() {
                    delegateWriter.flush();
                }
            };
        }

        @Override
        public DataReader reader() {
            return delegate.reader();
        }

        @Override
        public DataWriter writer() {
            return writer;
        }

        @Override
        public String channelId() {
            return delegate.channelId();
        }

        @Override
        public HelidonSocket helidonSocket() {
            return delegate.helidonSocket();
        }

        @Override
        public void readTimeout(Duration readTimeout) {
            delegate.readTimeout(readTimeout);
        }

        @Override
        public void closeResource() {
            delegate.closeResource();
        }

        private void rejectGoAway(BufferData buffer) {
            if (buffer.available() >= Http2FrameHeader.LENGTH && buffer.get(3) == Http2FrameType.GO_AWAY.type()) {
                failedWrites.incrementAndGet();
                throw new UncheckedIOException(new IOException("Injected GOAWAY write failure"));
            }
        }
    }
}
