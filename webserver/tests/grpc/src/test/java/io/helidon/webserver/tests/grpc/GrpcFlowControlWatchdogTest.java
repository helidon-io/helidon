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

package io.helidon.webserver.tests.grpc;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import io.helidon.common.buffers.BufferData;
import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.http.HeaderNames;
import io.helidon.http.Method;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HuffmanDecoder;
import io.helidon.http.http2.Http2HuffmanEncoder;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Setting;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2StreamWriter;
import io.helidon.http.http2.Http2Util;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.grpc.GrpcConfig;
import io.helidon.webserver.grpc.GrpcProtocolSelector;
import io.helidon.webserver.grpc.GrpcRouting;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.http2.Http2ConnectionSelector;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;
import io.helidon.webserver.http2.spi.SubProtocolResult;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.lessThan;

@Timeout(15)
class GrpcFlowControlWatchdogTest {
    private static final int INITIAL_CREDIT = 64;
    private static final String LARGE_RESPONSE = "x".repeat(64 * 1024);
    private static final String SMALL_RESPONSE = "sibling response";
    private static final Duration FLOW_TIMEOUT = Duration.ofSeconds(1);
    private static final Duration READ_BUDGET = Duration.ofSeconds(5);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void wrappedOutboundCreditMakesProgress(boolean metricsEnabled) throws Exception {
        // The core writer test covers deadline retention; this test checks real transport credit propagation.
        var server = server(Duration.ofDays(1), metricsEnabled);
        try (var client = new RawClient()) {
            server.start();
            client.connect(server.port());
            client.startCall(1, "Large", "30S");
            client.readInitialCredit(readDeadline());
            client.credit(1, 16);
            client.readProgress(INITIAL_CREDIT + 16, readDeadline());
            client.credit(1, 16);
            client.readProgress(INITIAL_CREDIT + 32, readDeadline());
        } finally {
            server.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void wrappedOutboundWithoutCreditClosesTransportBeforeGrpcDeadline(boolean metricsEnabled) throws Exception {
        assertWatchdogClosesTransport(metricsEnabled);
    }

    @Test
    void inheritedGrpcDeadlineCancelsStalledWriteWithoutClosingSiblingConnection() throws Exception {
        try (var controlled = new ControlledDeadline(); var client = new RawClient()) {
            var server = server(Duration.ofDays(1), false, controlled::decorate, controlled.serviceContext::complete);
            try {
                server.start();
                client.connect(server.port());
                // Inherit the custom-ticker deadline without comparing it to a wire timeout's system ticker.
                client.startCall(1, "Large");
                client.readInitialCredit(readDeadline());
                assertThat("no GOAWAY while arranging the stalled response", client.goAway, is(false));
                Context serviceContext = controlled.serviceContext.get(5, TimeUnit.SECONDS);
                assertThat("Large inherits the controlled deadline", serviceContext.getDeadline(),
                           sameInstance(controlled.context.getDeadline()));
                assertThat("the deadline cannot cancel before the stall is observed", serviceContext.isCancelled(), is(false));
                client.startCall(3, "Small", "30S");
                Thread worker = controlled.worker.get();
                assertThat("the Large stream runner was captured", worker, notNullValue());
                awaitNativeCreditWait(worker);
                controlled.expire();
                assertThat("the inherited deadline expired", serviceContext.getDeadline().isExpired(), is(true));
                assertThat("parent expiry cancels the handler context", serviceContext.isCancelled(), is(true));
                assertThat("the actual deadline task supplies the cancellation cause",
                           serviceContext.cancellationCause(), instanceOf(TimeoutException.class));
                long deadline = readDeadline();
                while (!client.statuses.containsKey(1) || !client.statuses.containsKey(3)) {
                    client.readFrame(deadline);
                    assertThat("ordinary cancellation preserves the connection", client.goAway, is(false));
                }
                assertThat("the inherited deadline supplies terminal status", client.statuses.get(1), is(4));
                assertThat("the cancelled message remains partial", client.body(1).size(), is(INITIAL_CREDIT));
                client.assertSuccessfulResponse(3);
                assertThat("the Large stream runner finishes", worker.join(READ_BUDGET), is(true));

                // Runner completion and reuse are observable here; F03 core tests explicitly exercise late expiry.
                client.startCall(5, "Small", "30S");
                deadline = readDeadline();
                while (!client.statuses.containsKey(5)) {
                    client.readFrame(deadline);
                    assertThat("a completed cancelled stream leaves the connection usable", client.goAway, is(false));
                }
                client.assertSuccessfulResponse(5);
                assertThat("the cancelled stream sends no further DATA", client.body(1).size(), is(INITIAL_CREDIT));
            } finally {
                controlled.context.close();
                server.stop();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void synchronousDeadlineSendsTrailersWithoutReset(boolean initialReady) throws Exception {
        int initialCredit = Math.toIntExact(Http2Setting.INITIAL_WINDOW_SIZE.defaultValue());
        try (var controlled = new ControlledDeadline(); var client = new RawClient(initialCredit)) {
            var service = ServerServiceDefinition.builder("test.Watchdog")
                    .addMethod(descriptor("Large"), (call, _) -> {
                        controlled.serviceContext.complete(Context.current());
                        Runnable send = () -> {
                            call.sendHeaders(new Metadata());
                            call.sendMessage(LARGE_RESPONSE);
                        };
                        if (initialReady) {
                            return new ServerCall.Listener<String>() {
                                private final AtomicBoolean sent = new AtomicBoolean();

                                @Override
                                public void onReady() {
                                    if (sent.compareAndSet(false, true)) {
                                        send.run();
                                    }
                                }
                            };
                        }
                        send.run();
                        return new ServerCall.Listener<String>() { };
                    })
                    .addMethod(descriptor("Small"), (call, _) -> response(call, SMALL_RESPONSE))
                    .build();
            var grpc = GrpcProtocolSelector.create(GrpcConfig.builder().enableMetrics(false).build());
            var http2 = Http2ConnectionSelector.builder()
                    .http2Config(Http2Config.builder().flowControlTimeout(Duration.ofDays(1)).build())
                    .addSubProtocolSelector(controlled.decorate(grpc, initialCredit))
                    .build();
            // An optional security interceptor can catch startCall exceptions and mask an incorrect transport reset.
            var routingConfig = Config.just(ConfigSources.create(Map.of("grpc.grpc-services-discover-services", "false")));
            var server = WebServer.builder()
                    .host("127.0.0.1")
                    .port(0)
                    .shutdownHook(false)
                    .shutdownGracePeriod(Duration.ofSeconds(1))
                    .addConnectionSelector(http2)
                    .addRouting(GrpcRouting.builder().config(routingConfig).service(service))
                    .build();
            try {
                server.start();
                client.connect(server.port());
                // Only stream credit is exhausted, so a sibling can still use the connection.
                client.credit(0, 1024 * 1024);
                client.startCall(1, "Large");
                client.readInitialCredit(readDeadline());
                Context serviceContext = controlled.serviceContext.get(5, TimeUnit.SECONDS);
                assertThat(serviceContext.cancellationCause(), instanceOf(TimeoutException.class));
                Thread worker = controlled.worker.get();
                assertThat(worker, notNullValue());
                assertThat("the cancelled stream runner finishes", worker.join(READ_BUDGET), is(true));

                client.startCall(3, "Small", "30S");
                long deadline = readDeadline();
                while (!client.statuses.containsKey(3)) {
                    // RawClient rejects RST_STREAM, including a reset following the deadline trailers.
                    client.readFrame(deadline);
                }
                assertThat("the inherited deadline supplies terminal status", client.statuses.get(1), is(4));
                assertThat("the cancelled message remains partial", client.body(1).size(), is(initialCredit));
                client.assertSuccessfulResponse(3);
                assertThat("deadline cancellation preserves the connection", client.goAway, is(false));
            } finally {
                controlled.context.close();
                server.stop();
            }
        }
    }

    @Test
    void expiredWireDeadlineSendsNoDataAndPreservesSiblingConnection() throws Exception {
        var server = server(Duration.ofDays(1), false);
        try (var client = new RawClient()) {
            server.start();
            client.connect(server.port());
            client.startCall(1, "Large", "0n");
            long deadline = readDeadline();
            while (!client.statuses.containsKey(1)) {
                client.readFrame(deadline);
                assertThat("early deadline preserves the connection", client.goAway, is(false));
            }
            assertThat("an already expired wire deadline supplies terminal status", client.statuses.get(1), is(4));
            assertThat("expiry before service invocation sends no DATA", client.body(1).size(), is(0));
            client.startCall(3, "Small", "30S");
            deadline = readDeadline();
            while (!client.statuses.containsKey(3)) {
                client.readFrame(deadline);
                assertThat("the connection remains usable after early expiry", client.goAway, is(false));
            }
            client.assertSuccessfulResponse(3);
            assertThat("the expired stream never sends DATA", client.body(1).size(), is(0));
            assertThat("even an empty DATA frame is absent after early expiry", client.dataFrames.getOrDefault(1, 0), is(0));
        } finally {
            server.stop();
        }
    }

    private static void assertWatchdogClosesTransport(boolean metricsEnabled) throws Exception {
        var server = server(FLOW_TIMEOUT, metricsEnabled);
        try (var client = new RawClient()) {
            server.start();
            client.connect(server.port());
            long started = System.nanoTime();
            long deadline = started + READ_BUDGET.toNanos();
            // 30 seconds cannot expire within the five-second transport-close observation window.
            client.startCall(1, "Large", "30S");
            client.readInitialCredit(deadline);
            boolean closed = false;
            while (System.nanoTime() < deadline) {
                try {
                    client.readFrame(deadline);
                } catch (EOFException | SocketException _) {
                    closed = true;
                    break;
                }
                assertThat("flow-control expiry must not become ordinary gRPC terminal trailers",
                           client.statuses.containsKey(1), is(false));
            }
            assertThat("transport closes within the bounded observation window", closed, is(true));
            assertThat("transport does not fail before the configured flow-control budget",
                       System.nanoTime() - started, greaterThanOrEqualTo(FLOW_TIMEOUT.toNanos()));
            assertThat("transport closes well before the 30-second gRPC deadline",
                       System.nanoTime() - started, lessThan(READ_BUDGET.toNanos()));
            assertThat("no normal gRPC terminal trailers", client.statuses.containsKey(1), is(false));
            assertThat("no DATA END_STREAM", client.largeDataEnded, is(false));
            assertThat("without further credit only the initial response is sent", client.body(1).size(), is(INITIAL_CREDIT));
            assertThat("the response fragment is still incomplete at transport close",
                       client.body(1).size(), lessThan(16 * 1024));
        } finally {
            server.stop();
        }
    }

    private static void awaitNativeCreditWait(Thread worker) throws InterruptedException {
        long deadline = System.nanoTime() + READ_BUDGET.toNanos();
        boolean waitingForCredit = false;
        do {
            StackTraceElement[] stack = worker.getStackTrace();
            waitingForCredit = worker.getState() == Thread.State.TIMED_WAITING
                    && Arrays.stream(stack).anyMatch(frame -> frame.getClassName()
                            .equals("io.helidon.webserver.grpc.GrpcProtocolHandler$CancellableOutbound")
                            && frame.getMethodName().equals("blockTillUpdate"))
                    && Arrays.stream(stack).anyMatch(frame -> frame.getClassName()
                            .equals("io.helidon.http.http2.WindowSizeImpl$Outbound")
                            && frame.getMethodName().equals("blockTillUpdate"))
                    && Arrays.stream(stack).anyMatch(frame -> frame.getClassName()
                            .equals("java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject")
                            && (frame.getMethodName().equals("await") || frame.getMethodName().equals("awaitNanos")));
            if (waitingForCredit) {
                return;
            }
            // Polling only paces observation; the state and native wait stack establish waiter registration.
            Thread.sleep(1);
        } while (worker.isAlive() && System.nanoTime() < deadline);
        assertThat("Large stream runner did not enter the native credit wait: " + worker.getState()
                           + " " + Arrays.toString(worker.getStackTrace()), waitingForCredit, is(true));
    }

    private static long readDeadline() {
        return System.nanoTime() + READ_BUDGET.toNanos();
    }

    private static WebServer server(Duration flowTimeout, boolean metricsEnabled) {
        return server(flowTimeout, metricsEnabled, UnaryOperator.identity(), _ -> { });
    }

    private static WebServer server(Duration flowTimeout,
                                    boolean metricsEnabled,
                                    UnaryOperator<Http2SubProtocolSelector> decorate,
                                    Consumer<Context> largeStarted) {
        var service = ServerServiceDefinition.builder("test.Watchdog")
                .addMethod(descriptor("Large"), (call, _) -> {
                    largeStarted.accept(Context.current());
                    return response(call, LARGE_RESPONSE);
                })
                .addMethod(descriptor("Small"), (call, _) -> response(call, SMALL_RESPONSE))
                .build();
        var grpc = GrpcProtocolSelector.create(GrpcConfig.builder().enableMetrics(metricsEnabled).build());
        var http2 = Http2ConnectionSelector.builder()
                .http2Config(Http2Config.builder().flowControlTimeout(flowTimeout).build())
                .addSubProtocolSelector(decorate.apply(grpc))
                .build();
        return WebServer.builder()
                .host("127.0.0.1")
                .port(0)
                .shutdownHook(false)
                .shutdownGracePeriod(Duration.ofSeconds(1))
                .idleConnectionTimeout(Duration.ofSeconds(30))
                .addConnectionSelector(http2)
                .addRouting(GrpcRouting.builder().config(Config.empty()).service(service))
                .build();
    }

    private static ServerCall.Listener<String> response(ServerCall<String, String> call, String value) {
        return new ServerCall.Listener<>() {
            @Override
            public void onHalfClose() {
                call.sendHeaders(new Metadata());
                call.sendMessage(value);
                call.close(Status.OK, new Metadata());
            }
        };
    }

    private static MethodDescriptor<String, String> descriptor(String method) {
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
                .setFullMethodName("test.Watchdog/" + method)
                .setRequestMarshaller(marshaller)
                .setResponseMarshaller(marshaller)
                .build();
    }

    private static final class ExpiringWriter implements Http2StreamWriter {
        private final Http2StreamWriter delegate;
        private final ControlledDeadline controlled;
        private final int expireAfterBytes;
        private final AtomicBoolean expired = new AtomicBoolean();
        private final AtomicLong sent = new AtomicLong();

        private ExpiringWriter(Http2StreamWriter delegate, ControlledDeadline controlled, int expireAfterBytes) {
            this.delegate = delegate;
            this.controlled = controlled;
            this.expireAfterBytes = expireAfterBytes;
        }

        @Override
        public void write(Http2FrameData frame) {
            delegate.write(frame);
        }

        @Override
        public void writeData(Http2FrameData frame, FlowControl.Outbound flow) {
            delegate.writeData(frame, new FlowControl.Outbound() {
                @Override
                public void decrementWindowSize(int amount) {
                    flow.decrementWindowSize(amount);
                    if (sent.addAndGet(amount) == expireAfterBytes && expired.compareAndSet(false, true)) {
                        // Expire after partial credit is reserved, before the writer's next cancellation check.
                        controlled.expire();
                    }
                }

                @Override
                public void resetStreamWindowSize(int size) {
                    flow.resetStreamWindowSize(size);
                }

                @Override
                public int getRemainingWindowSize() {
                    return flow.getRemainingWindowSize();
                }

                @Override
                public long incrementStreamWindowSize(int increment) {
                    return flow.incrementStreamWindowSize(increment);
                }

                @Override
                public Http2FrameData[] cut(Http2FrameData data) {
                    return flow.cut(data);
                }

                @Override
                public void blockTillUpdate() {
                    flow.blockTillUpdate();
                }

                @Override
                public int maxFrameSize() {
                    return flow.maxFrameSize();
                }

                @Override
                public void streamClosed() {
                    flow.streamClosed();
                }

                @Override
                public void connectionClosed() {
                    flow.connectionClosed();
                }
            });
        }

        @Override
        public int writeHeaders(Http2Headers headers, int streamId, Http2Flag.HeaderFlags flags, FlowControl.Outbound flow) {
            return delegate.writeHeaders(headers, streamId, flags, flow);
        }

        @Override
        public int writeHeaders(Http2Headers headers,
                                int streamId,
                                Http2Flag.HeaderFlags flags,
                                Http2FrameData frame,
                                FlowControl.Outbound flow) {
            return delegate.writeHeaders(headers, streamId, flags, frame, flow);
        }
    }

    private static final class ControlledDeadline extends Deadline.Ticker implements AutoCloseable {
        private final AtomicLong nanos = new AtomicLong();
        private final DeadlineScheduler scheduler = new DeadlineScheduler();
        private final Context.CancellableContext context =
                Context.ROOT.withDeadline(Deadline.after(1, TimeUnit.SECONDS, this), scheduler);
        private final CompletableFuture<Context> serviceContext = new CompletableFuture<>();
        private final AtomicReference<Thread> worker = new AtomicReference<>();

        @Override
        public long nanoTime() {
            return nanos.get();
        }

        @Override
        public void close() throws InterruptedException {
            try {
                context.close();
                Thread thread = worker.get();
                if (thread != null) {
                    assertThat("the owned stream runner terminates", thread.join(READ_BUDGET), is(true));
                }
            } finally {
                scheduler.shutdownNow();
                assertThat("the deadline scheduler terminates", scheduler.awaitTermination(5, TimeUnit.SECONDS), is(true));
            }
        }

        private Http2SubProtocolSelector decorate(Http2SubProtocolSelector delegate) {
            return decorate(delegate, 0);
        }

        private Http2SubProtocolSelector decorate(Http2SubProtocolSelector delegate, int expireAfterBytes) {
            return (ctx, prologue, headers, writer, streamId, serverSettings, clientSettings, flow, state, router) -> {
                var actualWriter = streamId == 1 && expireAfterBytes > 0
                        ? new ExpiringWriter(writer, this, expireAfterBytes)
                        : writer;
                var result = delegate.subProtocol(ctx, prologue, headers, actualWriter, streamId,
                                                  serverSettings, clientSettings, flow, state, router);
                if (!result.supported() || streamId != 1) {
                    return result;
                }
                return new SubProtocolResult(true, new DeadlineHandler(result.subProtocol(), this));
            };
        }

        private void expire() {
            nanos.set(TimeUnit.SECONDS.toNanos(2));
            Runnable task = scheduler.expiration.get();
            assertThat("gRPC scheduled its actual expiration task", task, notNullValue());
            task.run();
        }
    }

    private static final class DeadlineScheduler extends ScheduledThreadPoolExecutor {
        private final AtomicReference<Runnable> expiration = new AtomicReference<>();

        private DeadlineScheduler() {
            super(1, Thread.ofVirtual().factory());
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            assertThat("only the parent deadline is scheduled", expiration.compareAndSet(null, command), is(true));
            // Logical time is advanced by the test; real time cannot race the bounded arrangement.
            return super.schedule(command, 1, TimeUnit.DAYS);
        }
    }

    private static final class DeadlineHandler implements Http2SubProtocolSelector.SubProtocolHandler {
        private final Http2SubProtocolSelector.SubProtocolHandler delegate;
        private final ControlledDeadline controlled;

        private DeadlineHandler(Http2SubProtocolSelector.SubProtocolHandler delegate, ControlledDeadline controlled) {
            this.delegate = delegate;
            this.controlled = controlled;
        }

        @Override
        public void init() {
            controlled.worker.set(Thread.currentThread());
            controlled.context.run(delegate::init);
        }

        @Override
        public void close() {
            delegate.close();
        }

        @Override
        public void streamFinished() {
            delegate.streamFinished();
        }

        @Override
        public Http2StreamState streamState() {
            return delegate.streamState();
        }

        @Override
        public void onStreamClosed(Runnable listener) {
            delegate.onStreamClosed(listener);
        }

        @Override
        public void onStreamEvent(Runnable notifier) {
            delegate.onStreamEvent(notifier);
        }

        @Override
        public void streamEvent() {
            delegate.streamEvent();
        }

        @Override
        public void rstStream(Http2RstStream reset) {
            delegate.rstStream(reset);
        }

        @Override
        public void windowUpdate(Http2WindowUpdate update) {
            delegate.windowUpdate(update);
        }

        @Override
        public void data(Http2FrameHeader header, BufferData data) {
            delegate.data(header, data);
        }
    }

    private static final class RawClient implements AutoCloseable {
        private final int initialCredit;
        private final Socket socket = new Socket();
        private final Http2Headers.DynamicTable requestTable =
                Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
        private final Http2Headers.DynamicTable responseTable =
                Http2Headers.DynamicTable.create(Http2Setting.HEADER_TABLE_SIZE.defaultValue());
        private final Http2HuffmanDecoder decoder = Http2HuffmanDecoder.create();
        private final Map<Integer, Integer> statuses = new HashMap<>();
        private final Map<Integer, Integer> dataFrames = new HashMap<>();
        private final Map<Integer, ByteArrayOutputStream> bodies = new HashMap<>();

        private boolean goAway;
        private boolean largeDataEnded;

        private RawClient() {
            this(INITIAL_CREDIT);
        }

        private RawClient(int initialCredit) {
            this.initialCredit = initialCredit;
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }

        private void connect(int port) throws IOException {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            socket.setTcpNoDelay(true);
            socket.getOutputStream().write(Http2Util.prefaceData().readBytes());
            var settings = Http2Settings.builder().add(Http2Setting.INITIAL_WINDOW_SIZE, (long) initialCredit).build();
            writeFrame(settings.toFrameData(Http2Settings.create(), 0, Http2Flag.SettingsFlags.create(0)));
            long deadline = readDeadline();
            while (true) {
                var header = readFrame(deadline).header();
                if (header.type() == Http2FrameType.SETTINGS && header.flags(Http2FrameTypes.SETTINGS).ack()) {
                    return;
                }
            }
        }

        private void startCall(int streamId, String method, String timeout) throws IOException {
            startCall(streamId, method, WritableHeaders.create().set(HeaderNames.create("grpc-timeout"), timeout));
        }

        private void startCall(int streamId, String method) throws IOException {
            startCall(streamId, method, WritableHeaders.create());
        }

        private void startCall(int streamId, String method, WritableHeaders<?> requestHeaders) throws IOException {
            var headers = Http2Headers.create(requestHeaders
                    .set(HeaderNames.CONTENT_TYPE, "application/grpc")
                    .set(HeaderNames.TE, "trailers"));
            headers.method(Method.POST);
            headers.path("/test.Watchdog/" + method);
            headers.scheme("http");
            headers.authority("localhost");
            var encoded = BufferData.growing(512);
            headers.write(requestTable, Http2HuffmanEncoder.create(), encoded);
            writeFrame(new Http2FrameData(Http2FrameHeader.create(encoded.available(), Http2FrameTypes.HEADERS,
                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM), streamId),
                                         encoded));
        }

        private void credit(int streamId, int bytes) throws IOException {
            writeFrame(new Http2WindowUpdate(bytes).toFrameData(Http2Settings.create(), streamId,
                                                               Http2Flag.NoFlags.create()));
        }

        private void writeFrame(Http2FrameData frame) throws IOException {
            var output = socket.getOutputStream();
            output.write(frame.header().write().readBytes());
            output.write(frame.data().readBytes());
            output.flush();
        }

        private Http2FrameData readFrame(long deadline) throws IOException {
            var header = Http2FrameHeader.create(BufferData.create(readBytes(Http2FrameHeader.LENGTH, deadline)));
            assertThat("peer respects the default maximum frame size", header.length(), lessThan(16 * 1024 + 1));
            var frame = new Http2FrameData(header, BufferData.create(readBytes(header.length(), deadline)));
            assertThat("stream reset is not transport close or a gRPC deadline",
                       header.type(), not(Http2FrameType.RST_STREAM));
            if (header.type() == Http2FrameType.SETTINGS && !header.flags(Http2FrameTypes.SETTINGS).ack()) {
                writeFrame(Http2Settings.create().toFrameData(Http2Settings.create(), 0,
                                                              Http2Flag.SettingsFlags.create(Http2Flag.ACK)));
            } else if (header.type() == Http2FrameType.HEADERS) {
                assertThat("small response headers fit one frame",
                           header.flags(Http2FrameTypes.HEADERS).endOfHeaders(), is(true));
                var headers = Http2Headers.create(null, responseTable, decoder, frame).httpHeaders();
                if (header.flags(Http2FrameTypes.HEADERS).endOfStream()) {
                    statuses.put(header.streamId(), headers.get(HeaderNames.create("grpc-status")).asInt().get());
                }
            } else if (header.type() == Http2FrameType.DATA) {
                assertThat("no DATA follows terminal trailers", statuses.containsKey(header.streamId()), is(false));
                if (header.streamId() == 1 && header.flags(Http2FrameTypes.DATA).endOfStream()) {
                    largeDataEnded = true;
                }
                dataFrames.merge(header.streamId(), 1, Integer::sum);
                body(header.streamId()).write(frame.data().readBytes());
            } else if (header.type() == Http2FrameType.GO_AWAY) {
                goAway = true;
            }
            return frame;
        }

        private byte[] readBytes(int length, long deadline) throws IOException {
            long remaining = deadline - System.nanoTime();
            assertThat("peer completes the expected operation within five seconds", remaining, greaterThan(0L));
            socket.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
            byte[] bytes = socket.getInputStream().readNBytes(length);
            if (bytes.length != length) {
                throw new EOFException("Peer closed after " + bytes.length + " of " + length + " frame bytes");
            }
            return bytes;
        }

        private ByteArrayOutputStream body(int streamId) {
            return bodies.computeIfAbsent(streamId, _ -> new ByteArrayOutputStream());
        }

        private void readInitialCredit(long deadline) throws IOException {
            while (body(1).size() < initialCredit) {
                readFrame(deadline);
                assertThat("the response stalls before terminal trailers", statuses.containsKey(1), is(false));
            }
            assertThat("the first write consumes exactly the advertised stream credit",
                       body(1).size(), is(initialCredit));
            var prefix = BufferData.create(body(1).toByteArray());
            assertThat("uncompressed gRPC response", prefix.read(), is(0));
            assertThat("gRPC response exceeds stream credit",
                       prefix.readUnsignedInt32(), is((long) LARGE_RESPONSE.length()));
        }

        private void readProgress(int expected, long deadline) throws IOException {
            while (body(1).size() < expected) {
                readFrame(deadline);
                assertThat("the connection stays open while credit is supplied", goAway, is(false));
                assertThat("a partial response has no terminal trailers", statuses.containsKey(1), is(false));
                assertThat("a partial response has no DATA END_STREAM", largeDataEnded, is(false));
            }
            assertThat("the server consumes exactly the granted stream credit", body(1).size(), is(expected));
            byte[] bytes = body(1).toByteArray();
            for (int i = 5; i < bytes.length; i++) {
                assertThat("response payload byte " + i, bytes[i], is((byte) 'x'));
            }
        }

        private void assertSuccessfulResponse(int streamId) {
            assertThat("sibling receives successful trailers", statuses.get(streamId), is(0));
            var message = BufferData.create(body(streamId).toByteArray());
            assertThat("uncompressed sibling response", message.read(), is(0));
            assertThat("sibling message length", message.readUnsignedInt32(), is((long) SMALL_RESPONSE.length()));
            assertThat("sibling receives its entire response",
                       new String(message.readBytes(), StandardCharsets.UTF_8), is(SMALL_RESPONSE));
        }
    }
}
