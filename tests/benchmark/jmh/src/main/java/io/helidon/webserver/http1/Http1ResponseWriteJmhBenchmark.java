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

package io.helidon.webserver.http1;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.LimitAlgorithm;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.WritableHeaders;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpSecurity;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

/**
 * Measures the successful HTTP/1 response write path with an in-memory consuming writer.
 * The count includes the accepted status line, headers, payload, and data-chunk framing.
 * It excludes the terminating chunk and separately written trailers.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
public class Http1ResponseWriteJmhBenchmark {
    private static final Http1ConnectionListener SEND_LISTENER = new Http1ConnectionListener() { };

    private final Http1BenchmarkContext ctx = new Http1BenchmarkContext(WebServer.builder().buildPrototype());
    private final ConsumingWriter writer = new ConsumingWriter();

    @Param({"direct", "buffered", "chunked"})
    public String writeMode;

    @Param({"32", "16384"})
    public int payloadSize;

    private Http1ServerRequest request;
    private Http1ServerResponse response;
    private byte[] payload;

    @Setup
    public void setup() throws IOException {
        payload = new byte[payloadSize];
        Arrays.fill(payload, (byte) 'x');
        var outcome = LimitAlgorithm.Outcome.immediateAcceptance("benchmark", "unlimited", new LimitAlgorithm.Token() {
            @Override
            public void dropped() {
            }

            @Override
            public void ignore() {
            }

            @Override
            public void success() {
            }
        });
        request = Http1ServerRequest.create(ctx,
                                            HttpSecurity.create(),
                                            HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.GET, "/", true),
                                            WritableHeaders.create(),
                                            1,
                                            outcome);
        verifyResponseWrite();
    }

    /**
     * Run one response write and check the reported byte count against the wire output of that write.
     *
     * @return the verified response byte count
     * @throws IOException if writing the response fails
     */
    public long verifyResponseWrite() throws IOException {
        var recording = new ByteArrayOutputStream();
        writer.recording = recording;
        try {
            long countedBytes = responseWrite();
            verifyResponse(countedBytes, recording.toString(StandardCharsets.US_ASCII));
            return countedBytes;
        } finally {
            writer.recording = null;
        }
    }

    @Benchmark
    public long responseWrite() throws IOException {
        response = new Http1ServerResponse(ctx, SEND_LISTENER, writer, request, true, true);
        switch (writeMode) {
        case "direct" -> response.send(payload);
        case "buffered" -> {
            try (OutputStream output = response.outputStream()) {
                output.write(payload);
            }
            response.commit();
        }
        case "chunked" -> {
            try (OutputStream output = response.outputStream()) {
                output.write(payload);
                output.flush();
                output.write(payload);
            }
            response.commit();
        }
        default -> throw new IllegalArgumentException("Unknown response write mode");
        }
        return response.bytesWritten();
    }

    private void verifyResponse(long countedBytes, String wire) {
        int boundary = wire.indexOf("\r\n\r\n");
        if (!wire.startsWith("HTTP/1.1 200 OK\r\n") || boundary < 0 || !response.isSent()) {
            throw new IllegalStateException("Expected a completed HTTP/1 200 response");
        }
        String headers = wire.substring(0, boundary).toLowerCase(Locale.ROOT);
        String entity = wire.substring(boundary + 4);
        String terminator = "0\r\n\r\n";
        boolean chunked = headers.contains("\r\ntransfer-encoding: chunked");
        boolean flushed = writeMode.equals("chunked");
        if (chunked) {
            long expectedPayloadBytes = (flushed ? 2L : 1L) * payloadSize;
            if (!entity.endsWith(terminator) || entity.chars().filter(value -> value == 'x').count() != expectedPayloadBytes) {
                throw new IllegalStateException("Expected a complete chunked entity matching the payload");
            }
        } else if (flushed || !entity.equals("x".repeat(payloadSize))) {
            throw new IllegalStateException("Expected one fixed-length entity matching the payload");
        }
        // HTTP/1 accounts for the status, headers, and data chunks. The terminating chunk is sent separately.
        long expected = wire.length() - (chunked ? terminator.length() : 0);
        if (countedBytes != expected) {
            throw new IllegalStateException("Expected HTTP/1 response byte count " + expected + ", got " + countedBytes);
        }
    }

    private static final class ConsumingWriter implements DataWriter {
        private ByteArrayOutputStream recording;

        @Override
        public void write(BufferData... buffers) {
            for (BufferData buffer : buffers) {
                write(buffer);
            }
        }

        @Override
        public void write(BufferData buffer) {
            if (recording == null) {
                buffer.skip(buffer.available());
            } else {
                buffer.writeTo(recording);
            }
        }

        @Override
        public void writeNow(BufferData... buffers) {
            write(buffers);
        }

        @Override
        public void writeNow(BufferData buffer) {
            write(buffer);
        }
    }
}
