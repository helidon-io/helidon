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

package io.helidon.webserver.http;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import io.helidon.http.HttpException;
import io.helidon.http.Status;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RequestContentDecoderTest {
    static Stream<Arguments> runtimeTransportFailures() {
        return Stream.of(Operation.values()).flatMap(operation -> Stream.of(
                Arguments.of(operation, new UncheckedIOException(new IOException("Transport read failed"))),
                Arguments.of(operation, new IllegalStateException("Transport failed")),
                Arguments.of(operation, new HttpException("Transport payload limit",
                        Status.REQUEST_ENTITY_TOO_LARGE_413, false))));
    }

    @Test
    void malformedDecoderConstructionIsBadRequest() {
        var cause = new IOException("Private decoder implementation detail");
        var failure = new UncheckedIOException(cause);

        HttpException rejected = assertThrows(HttpException.class,
                () -> RequestContentDecoder.decode(InputStream.nullInputStream(), ignored -> {
                    throw failure;
                }));

        assertBadRequest(rejected, failure);
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void malformedDecodedReadsAreBadRequests(Operation operation) throws IOException {
        var failure = new IOException("Private decoder implementation detail");
        try (var decoded = RequestContentDecoder.decode(InputStream.nullInputStream(),
                ignored -> new FailingInputStream(failure))) {
            HttpException rejected = assertThrows(HttpException.class, () -> operation.read(decoded));
            assertBadRequest(rejected, failure);
        }
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void uncheckedDecoderIoIsAlsoBadRequest(Operation operation) throws IOException {
        var failure = new UncheckedIOException(new IOException("Private decoder implementation detail"));
        try (var decoded = RequestContentDecoder.decode(InputStream.nullInputStream(),
                ignored -> new FailingInputStream(failure))) {
            HttpException rejected = assertThrows(HttpException.class, () -> operation.read(decoded));
            assertBadRequest(rejected, failure);
        }
    }

    @Test
    void transportFailureDuringConstructionPreservesCause() {
        var failure = new IOException("Transport read failed");
        var source = new FailingInputStream(failure);

        UncheckedIOException rejected = assertThrows(UncheckedIOException.class,
                () -> RequestContentDecoder.decode(source, network -> {
                    try {
                        network.read();
                        return network;
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }));

        assertThat(rejected.getCause(), sameInstance(failure));
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void checkedTransportFailureIsNotAContentError(Operation operation) throws IOException {
        var failure = new IOException("Transport read failed");
        try (var decoded = RequestContentDecoder.decode(new FailingInputStream(failure),
                network -> new FilterInputStream(network) { })) {
            IOException rejected = assertThrows(IOException.class, () -> operation.read(decoded));
            assertThat(rejected, sameInstance(failure));
        }
    }

    @ParameterizedTest
    @MethodSource("runtimeTransportFailures")
    void runtimeTransportFailuresRetainTheirClassification(Operation operation, RuntimeException failure) throws IOException {
        try (var decoded = RequestContentDecoder.decode(new FailingInputStream(failure),
                network -> new FilterInputStream(network) { })) {
            RuntimeException rejected = assertThrows(failure.getClass(), () -> operation.read(decoded));
            assertThat(rejected, sameInstance(failure));
        }
    }

    @Test
    void decoderImplementationFailureIsNotAContentError() throws IOException {
        var failure = new IllegalStateException("Decoder implementation failure");
        try (var decoded = RequestContentDecoder.decode(InputStream.nullInputStream(),
                ignored -> new FailingInputStream(failure))) {
            assertThat(assertThrows(IllegalStateException.class, decoded::read), sameInstance(failure));
        }

        assertThat(assertThrows(IllegalStateException.class,
                () -> RequestContentDecoder.decode(InputStream.nullInputStream(), ignored -> {
                    throw failure;
                })), sameInstance(failure));
    }

    @Test
    void malformedBulkReadReleasesDecoderWithoutCallerClose() throws IOException {
        var transportReads = new AtomicInteger();
        var transportCloses = new AtomicInteger();
        var decoderCloses = new AtomicInteger();
        var source = new InputStream() {
            @Override
            public int read() {
                transportReads.incrementAndGet();
                return 'A';
            }

            @Override
            public void close() {
                transportCloses.incrementAndGet();
            }
        };
        InputStream decoded = RequestContentDecoder.decode(source, network -> new InputStream() {
            @Override
            public int read() throws IOException {
                network.read();
                throw new IOException("Malformed encoded body");
            }

            @Override
            public void close() throws IOException {
                decoderCloses.incrementAndGet();
                network.close();
            }
        });

        HttpException rejected = assertThrows(HttpException.class, decoded::readAllBytes);

        assertThat(rejected.status(), is(Status.BAD_REQUEST_400));
        assertThat("A terminal decode failure releases the decoder", decoderCloses.get(), is(1));
        assertThat("Failure cleanup does not consume additional transport bytes", transportReads.get(), is(1));
        assertThat("The transport retains raw-stream ownership", transportCloses.get(), is(0));
        decoded.close();
        assertThat("A later caller close does not release twice", decoderCloses.get(), is(1));
    }

    @Test
    void closingDecoderDoesNotReadOrCloseTransport() throws IOException {
        var transportReads = new AtomicInteger();
        var transportCloses = new AtomicInteger();
        var decoderCloses = new AtomicInteger();
        var source = new InputStream() {
            @Override
            public int read() {
                transportReads.incrementAndGet();
                return -1;
            }

            @Override
            public void close() {
                transportCloses.incrementAndGet();
            }
        };
        InputStream decoded = RequestContentDecoder.decode(source, network -> new FilterInputStream(network) {
            @Override
            public void close() throws IOException {
                decoderCloses.incrementAndGet();
                super.close();
            }
        });

        decoded.close();
        decoded.close();

        assertThat(decoderCloses.get(), is(1));
        assertThat(transportReads.get(), is(0));
        assertThat(transportCloses.get(), is(0));
        assertThrows(IOException.class, decoded::read);
        assertThat(transportReads.get(), is(0));
    }

    @Test
    void closeFailureIsNotAContentError() {
        var failure = new IOException("Decoder resource cleanup failed");
        InputStream decoded = RequestContentDecoder.decode(InputStream.nullInputStream(),
                network -> new FilterInputStream(network) {
                    @Override
                    public void close() throws IOException {
                        throw failure;
                    }
                });

        assertThat(assertThrows(IOException.class, decoded::close), sameInstance(failure));
        assertThrows(IOException.class, decoded::read);
    }

    @Test
    void markAndResetArePreserved() throws IOException {
        var source = new ByteArrayInputStream("abc".getBytes(StandardCharsets.US_ASCII));
        try (var decoded = RequestContentDecoder.decode(source, network -> new FilterInputStream(network) { })) {
            assertThat(decoded.markSupported(), is(true));
            assertThat(decoded.read(), is((int) 'a'));
            decoded.mark(2);
            assertThat(decoded.read(), is((int) 'b'));
            decoded.reset();
            assertThat(decoded.read(), is((int) 'b'));
        }
    }

    @Test
    void trailingDataRejectionRetainsCleanup() throws IOException {
        var decoderCloses = new AtomicInteger();
        for (String payload : new String[] {"A", "A!"}) {
            var source = new ByteArrayInputStream(payload.getBytes(StandardCharsets.US_ASCII));
            try (var decoded = RequestContentDecoder.decode(source, network -> new InputStream() {
                private boolean contentRead;

                @Override
                public int read() throws IOException {
                    if (!contentRead) {
                        contentRead = true;
                        return network.read();
                    }
                    if (network.read() != -1) {
                        throw new IOException("Trailing encoded data");
                    }
                    return -1;
                }

                @Override
                public void close() throws IOException {
                    decoderCloses.incrementAndGet();
                    network.close();
                }
            })) {
                assertThat(decoded.read(), is((int) 'A'));
                if (payload.equals("A")) {
                    assertThat(decoded.read(), is(-1));
                } else {
                    HttpException rejected = assertThrows(HttpException.class, decoded::read);
                    assertThat(rejected.status(), is(Status.BAD_REQUEST_400));
                    assertThat(rejected.getMessage(), is("Invalid request content encoding"));
                }
            }
        }
        assertThat("Both the successful and rejected decoders are closed", decoderCloses.get(), is(2));
    }

    private static void assertBadRequest(HttpException rejected, Exception cause) {
        assertThat(rejected.status(), is(Status.BAD_REQUEST_400));
        assertThat(rejected.keepAlive(), is(false));
        assertThat(rejected.getMessage(), is("Invalid request content encoding"));
        assertThat(rejected.getCause(), sameInstance(cause));
    }

    private enum Operation {
        SINGLE,
        BULK,
        ALL_BYTES,
        N_BYTES,
        TRANSFER,
        SKIP,
        AVAILABLE;

        void read(InputStream stream) throws IOException {
            switch (this) {
                case SINGLE -> stream.read();
                case BULK -> stream.read(new byte[8], 1, 4);
                case ALL_BYTES -> stream.readAllBytes();
                case N_BYTES -> stream.readNBytes(8);
                case TRANSFER -> stream.transferTo(OutputStream.nullOutputStream());
                case SKIP -> stream.skip(1);
                case AVAILABLE -> stream.available();
            }
        }
    }

    private static final class FailingInputStream extends InputStream {
        private final Exception failure;

        private FailingInputStream(Exception failure) {
            this.failure = failure;
        }

        @Override
        public int read() throws IOException {
            return fail();
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            return fail();
        }

        @Override
        public long skip(long length) throws IOException {
            return fail();
        }

        @Override
        public int available() throws IOException {
            return fail();
        }

        private int fail() throws IOException {
            if (failure instanceof IOException e) {
                throw e;
            }
            throw (RuntimeException) failure;
        }
    }
}
