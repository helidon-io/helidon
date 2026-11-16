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

package io.helidon.webserver.benchmark.jmh;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.helidon.http.Method;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.ServerRequest;
import io.helidon.webserver.http.ServerResponse;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.http2.Http2ConnectionSelector;
import io.helidon.webserver.http2.Http2Route;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.IterationParams;

/**
 * Complete response batches on one persistent HTTP/2 connection through the real server writer.
 * One operation is a batch of {@code streams} responses, not a single response.
 */
@State(Scope.Benchmark)
@Threads(1)
public class Http2BoundServerJmhBenchmark {
    private static final String HOST = "127.0.0.1";
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final int CREDIT = 8192;
    private static final int CONNECTION_WINDOW = 16 * 1024 * 1024;
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    // Static-table GET/http/root plus literal authority, without Huffman or dynamic indexing.
    private static final byte[] REQUEST_HEADERS = {
            (byte) 0x82, (byte) 0x86, (byte) 0x84, 0x01, 0x09,
            'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'
    };

    private final AtomicReference<String> socketId = new AtomicReference<>();
    private final AtomicReference<Throwable> handlerFailure = new AtomicReference<>();
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();
    private final ConcurrentHashMap<Thread, Boolean> probeWriters = new ConcurrentHashMap<>();
    private final byte[] frameHeader = new byte[9];
    private final byte[] frameBody = new byte[1024 * 1024];
    private final byte[] controlBody = new byte[18];

    /**
     * Response size, peer frame limit, and peer stream-credit workload.
     */
    @Param({"creditedTiny", "credited16k", "stalled16k", "credited1m"})
    public String scenario;

    /**
     * Concurrent responses per batch on the single client connection.
     */
    @Param({"1", "4"})
    public int streams;

    private WebServer server;
    private Socket socket;
    private BufferedInputStream input;
    private BufferedOutputStream output;
    private CyclicBarrier barrier;
    private byte[] payload;
    private int[] received;
    private boolean[] ended;
    private boolean[] headersSeen;
    private int nextStreamId = 1;
    private int batchFirstStream;
    private int frameLength;
    private int frameType;
    private int frameFlags;
    private int frameStream;
    private int peerFrameSize;
    private boolean stalled;
    private volatile boolean probe;
    private long batches;
    private long dataFrames;
    private long streamUpdates;

    /**
     * Starts the server and client connection, then validates a complete response batch.
     *
     * @param params benchmark parameters, including the required single JMH worker
     * @throws Exception if setup, protocol validation, or native-wait verification fails
     */
    @Setup(Level.Trial)
    public void setup(BenchmarkParams params) throws Exception {
        if (params.getThreads() != 1 || (streams != 1 && streams != 4)) {
            throw new IllegalArgumentException("Use one JMH worker and one or four streams");
        }
        stalled = scenario.equals("stalled16k");
        boolean tiny = scenario.equals("creditedTiny");
        if (!stalled && !tiny && !scenario.equals("credited16k") && !scenario.equals("credited1m")) {
            throw new IllegalArgumentException("Unknown scenario: " + scenario);
        }
        boolean largeFrames = scenario.equals("credited1m");
        peerFrameSize = largeFrames ? 1024 * 1024 : 16384;
        payload = new byte[tiny ? 1 : largeFrames ? 32769 : 262144];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31 + 7);
        }
        received = new int[streams];
        ended = new boolean[streams];
        headersSeen = new boolean[streams];
        barrier = new CyclicBarrier(streams);
        Http2Config config = Http2Config.builder().maxConcurrentStreams(64).flowControlTimeout(TIMEOUT).build();
        server = WebServer.builder()
                .host(HOST).port(0)
                .connectionOptions(options -> options.tcpNoDelay(true))
                .addProtocol(config)
                .addConnectionSelector(Http2ConnectionSelector.builder().http2Config(config).build())
                .routing(router -> router.route(Http2Route.route(Method.GET, "/", this::send)))
                .build().start();
        try {
            socket = new Socket(HOST, server.port());
            socket.setTcpNoDelay(true);
            socket.setSoTimeout((int) TIMEOUT.toMillis());
            input = new BufferedInputStream(socket.getInputStream(), 65536);
            output = new BufferedOutputStream(socket.getOutputStream(), 4096);
            handshake();
            probe = true;
            downloadBatch();
            probe = false;
            System.out.println("BOUND_SETUP scenario=" + scenario + " streams=" + streams
                                       + " payload=" + payload.length + " peerFrame=" + peerFrameSize
                                       + " dataFrames=" + dataFrames + " streamUpdates=" + streamUpdates
                                       + " socket=" + socketId.get() + " peak=" + peak.get());
        } catch (Exception | Error e) {
            tearDown();
            throw e;
        }
    }

    /**
     * Resets per-iteration completion and framing counters.
     */
    @Setup(Level.Iteration)
    public void beforeIteration() {
        batches = 0;
        dataFrames = 0;
        streamUpdates = 0;
        peak.set(0);
    }

    /**
     * Checks completed work and emits counters tagged with the iteration type.
     *
     * @param params iteration parameters identifying warmup or measurement
     */
    @TearDown(Level.Iteration)
    public void afterIteration(IterationParams params) {
        if (handlerFailure.get() != null || batches == 0 || peak.get() < streams) {
            throw new IllegalStateException("Invalid batch execution; batches=" + batches + ", peak=" + peak.get(),
                                            handlerFailure.get());
        }
        long expectedUpdates = stalled ? batches * streams * ((payload.length - 1) / CREDIT) : 0;
        if (streamUpdates != expectedUpdates) {
            throw new IllegalStateException("Incorrect credit-update count: " + streamUpdates + " vs " + expectedUpdates);
        }
        System.out.println("BOUND_ITERATION type=" + params.getType() + " scenario=" + scenario
                                   + " streams=" + streams + " batches=" + batches
                                   + " dataFrames=" + dataFrames + " streamUpdates=" + streamUpdates
                                   + " socket=" + socketId.get() + " peak=" + peak.get());
    }

    /**
     * Closes the client connection and server.
     *
     * @throws IOException if closing the client socket fails
     */
    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        try {
            if (socket != null) {
                socket.close();
            }
        } finally {
            if (server != null) {
                server.stop();
            }
        }
    }

    /**
     * Sends one batch of requests and consumes every response on the same connection.
     *
     * @return total verified response-body bytes in this batch
     * @throws Exception if transport, response validation, or setup-only wait verification fails
     */
    @Benchmark
    public long downloadBatch() throws Exception {
        Arrays.fill(received, 0);
        Arrays.fill(ended, false);
        Arrays.fill(headersSeen, false);
        if (nextStreamId > Integer.MAX_VALUE - 2 * streams) {
            throw new IllegalStateException("HTTP/2 stream IDs exhausted");
        }
        batchFirstStream = nextStreamId;
        for (int i = 0; i < streams; i++) {
            writeFrame(1, 5, nextStreamId, REQUEST_HEADERS, REQUEST_HEADERS.length);
            nextStreamId += 2;
        }
        output.flush();
        int completed = 0;
        int creditTarget = CREDIT;
        while (completed < streams) {
            readFrame();
            if (frameStream == 0) {
                controlFrame();
                continue;
            }
            int index = (frameStream - batchFirstStream) / 2;
            if (index < 0 || index >= streams || frameStream != batchFirstStream + 2 * index || ended[index]) {
                throw new IOException("Unexpected response stream " + frameStream);
            }
            switch (frameType) {
                case 0 -> {
                    if (!headersSeen[index] || (frameFlags & 8) != 0 || frameLength > peerFrameSize
                            || received[index] + frameLength > payload.length
                            || Arrays.mismatch(frameBody, 0, frameLength,
                                               payload, received[index], received[index] + frameLength) != -1) {
                        throw new IOException("Invalid response DATA on stream " + frameStream);
                    }
                    received[index] += frameLength;
                    dataFrames++;
                }
                case 1 -> {
                    if (headersSeen[index] || (frameFlags & 4) == 0 || (frameFlags & (8 | 32)) != 0) {
                        throw new IOException("Unexpected response HEADERS flags " + frameFlags);
                    }
                    checkStatus();
                    headersSeen[index] = true;
                }
                case 8 -> { }
                default -> throw new IOException("Unexpected frame type " + frameType + " on stream " + frameStream);
            }
            if ((frameType == 0 || frameType == 1) && (frameFlags & 1) != 0) {
                if (received[index] != payload.length) {
                    throw new IOException("Incomplete response on stream " + frameStream);
                }
                ended[index] = true;
                completed++;
            }
            if (stalled && creditTarget < payload.length && allReceived(creditTarget)) {
                if (probe && creditTarget == CREDIT) {
                    proveNativeWaits();
                }
                for (int i = 0; i < streams; i++) {
                    windowUpdate(batchFirstStream + 2 * i, CREDIT);
                    streamUpdates++;
                }
                output.flush();
                creditTarget += CREDIT;
            }
        }
        windowUpdate(0, streams * payload.length);
        output.flush();
        batches++;
        return (long) streams * payload.length;
    }

    private static void integer(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) (value >>> 24);
        bytes[offset + 1] = (byte) (value >>> 16);
        bytes[offset + 2] = (byte) (value >>> 8);
        bytes[offset + 3] = (byte) value;
    }

    private void send(ServerRequest request, ServerResponse response) throws Exception {
        String actual = request.socketId();
        socketId.compareAndSet(null, actual);
        if (!actual.equals(socketId.get())) {
            throw new IllegalStateException("Connection identity changed");
        }
        boolean observing = probe;
        if (observing) {
            probeWriters.put(Thread.currentThread(), Boolean.TRUE);
        }
        peak.accumulateAndGet(active.incrementAndGet(), Math::max);
        try {
            // Establish actual handler overlap even for fully credited responses on the one socket.
            barrier.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            response.send(payload);
        } catch (Exception | Error e) {
            handlerFailure.compareAndSet(null, e);
            throw e;
        } finally {
            active.decrementAndGet();
            if (observing) {
                probeWriters.remove(Thread.currentThread());
            }
        }
    }

    private void handshake() throws IOException {
        output.write(PREFACE);
        setting(0, 1, 0);
        setting(6, 4, stalled ? CREDIT : 1024 * 1024);
        setting(12, 5, peerFrameSize);
        writeFrame(4, 0, 0, controlBody, 18);
        windowUpdate(0, CONNECTION_WINDOW - 65535);
        output.flush();
        boolean settingsReceived = false;
        boolean acknowledged = false;
        while (!settingsReceived || !acknowledged) {
            readFrame();
            if (frameType == 4 && frameStream == 0) {
                if ((frameFlags & 1) != 0) {
                    acknowledged = true;
                } else {
                    settingsReceived = true;
                }
            }
            controlFrame();
        }
    }

    private void setting(int offset, int id, int value) {
        controlBody[offset] = (byte) (id >>> 8);
        controlBody[offset + 1] = (byte) id;
        integer(controlBody, offset + 2, value);
    }

    private void windowUpdate(int stream, int increment) throws IOException {
        integer(controlBody, 0, increment);
        writeFrame(8, 0, stream, controlBody, 4);
    }

    private void controlFrame() throws IOException {
        if (frameStream != 0) {
            throw new IOException("Unexpected handshake stream " + frameStream);
        }
        switch (frameType) {
            case 4 -> {
                if ((frameFlags & 1) == 0) {
                    writeFrame(4, 1, 0, controlBody, 0);
                    output.flush();
                }
            }
            case 6 -> {
                if ((frameFlags & 1) == 0) {
                    writeFrame(6, 1, 0, frameBody, frameLength);
                    output.flush();
                }
            }
            case 8 -> { }
            default -> throw new IOException("Unexpected connection frame " + frameType);
        }
    }

    private void checkStatus() throws IOException {
        int index = 0;
        // With dynamic table disabled, allow only leading HPACK table-size updates before indexed :status 200.
        while (index < frameLength && (frameBody[index] & 0xe0) == 0x20) {
            int prefix = frameBody[index++] & 0x1f;
            if (prefix == 31) {
                while (index < frameLength && (frameBody[index++] & 0x80) != 0) {
                    // Consume the rest of the HPACK integer.
                }
            }
        }
        if (index >= frameLength || (frameBody[index] & 0xff) != 0x88) {
            throw new IOException("Expected indexed HTTP status 200");
        }
    }

    private void readFrame() throws IOException {
        if (input.readNBytes(frameHeader, 0, 9) != 9) {
            throw new EOFException("Missing HTTP/2 frame header");
        }
        frameLength = ((frameHeader[0] & 255) << 16) | ((frameHeader[1] & 255) << 8) | (frameHeader[2] & 255);
        frameType = frameHeader[3] & 255;
        frameFlags = frameHeader[4] & 255;
        frameStream = ((frameHeader[5] & 127) << 24) | ((frameHeader[6] & 255) << 16)
                | ((frameHeader[7] & 255) << 8) | (frameHeader[8] & 255);
        if (frameLength > frameBody.length || input.readNBytes(frameBody, 0, frameLength) != frameLength) {
            throw new EOFException("Missing or oversized HTTP/2 frame body");
        }
    }

    private void writeFrame(int type, int flags, int stream, byte[] body, int length) throws IOException {
        frameHeader[0] = (byte) (length >>> 16);
        frameHeader[1] = (byte) (length >>> 8);
        frameHeader[2] = (byte) length;
        frameHeader[3] = (byte) type;
        frameHeader[4] = (byte) flags;
        integer(frameHeader, 5, stream);
        output.write(frameHeader, 0, 9);
        output.write(body, 0, length);
    }

    private boolean allReceived(int target) {
        for (int count : received) {
            if (count < target) {
                return false;
            }
        }
        return true;
    }

    private void proveNativeWaits() throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            int waiting = 0;
            for (Thread writer : probeWriters.keySet()) {
                for (StackTraceElement frame : writer.getStackTrace()) {
                    if (frame.getClassName().startsWith("io.helidon.http.http2.WindowSize")
                            && frame.getMethodName().equals("blockTillUpdate")) {
                        waiting++;
                        break;
                    }
                }
            }
            if (waiting == streams) {
                System.out.println("BOUND_NATIVE_WAITS=" + waiting);
                return;
            }
            Thread.sleep(1);
        }
        throw new IllegalStateException("Setup did not establish native flow-control waits for all streams");
    }
}
