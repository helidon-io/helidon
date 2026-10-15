/*
 * Copyright (c) 2024, 2026 Oracle and/or its affiliates.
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

package io.helidon.webserver.http2;

import java.io.UncheckedIOException;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.concurrency.limits.FixedLimit;
import io.helidon.common.socket.PeerInfo;
import io.helidon.http.HeaderValues;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2GoAway;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2Util;
import io.helidon.webserver.CloseConnectionException;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.Router;
import io.helidon.webserver.ServerConnectionException;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;
import io.helidon.webserver.http2.spi.SubProtocolResult;

import org.junit.jupiter.api.Test;

import static io.helidon.http.http2.Http2Setting.ENABLE_PUSH;
import static io.helidon.http.http2.Http2Setting.HEADER_TABLE_SIZE;
import static io.helidon.http.http2.Http2Setting.INITIAL_WINDOW_SIZE;
import static io.helidon.http.http2.Http2Setting.MAX_CONCURRENT_STREAMS;
import static io.helidon.http.http2.Http2Setting.MAX_FRAME_SIZE;
import static io.helidon.http.http2.Http2Setting.MAX_HEADER_LIST_SIZE;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UpgradeSettingsTest {

    static final long MAX_UNSIGNED_INT = 0xFFFFFFFFL;

    private final ConnectionContext ctx;
    private final HttpPrologue prologue;

    public UpgradeSettingsTest() {
        ctx = mock(ConnectionContext.class);
        prologue = HttpPrologue.create("http/1.1",
                                       "http",
                                       "1.1",
                                       Method.GET,
                                       "/resource.txt",
                                       false);
        DataWriter dataWriter = mock(DataWriter.class);
        when(ctx.router()).thenReturn(Router.empty());
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        when(ctx.listenerContext()).thenReturn(listenerContext);
        when(ctx.dataWriter()).thenReturn(dataWriter);
        when(ctx.dataReader()).thenReturn(mock(DataReader.class));
    }

    @Test
    void urlEncodedSettingsGH8399() {
        Http2Settings s = upgrade("AAEAABAAAAIAAAABAAN_____AAQAAP__AAUAAEAAAAYAACAA");
        assertThat(s.presentValue(HEADER_TABLE_SIZE).orElseThrow(), is(4096L));
        assertThat(s.presentValue(ENABLE_PUSH).orElseThrow(), is(true));
        assertThat(s.presentValue(MAX_CONCURRENT_STREAMS).orElseThrow(), is(MAX_UNSIGNED_INT / 2));
        assertThat(s.presentValue(INITIAL_WINDOW_SIZE).orElseThrow(), is(65_535L));
        assertThat(s.presentValue(MAX_FRAME_SIZE).orElseThrow(), is(16_384L));
        assertThat(s.presentValue(MAX_HEADER_LIST_SIZE).orElseThrow(), is(8192L));
    }

    @Test
    void urlEncodedSettings() {
        Http2Settings settings2 = Http2Settings.builder()
                .add(HEADER_TABLE_SIZE, 4096L)
                .add(ENABLE_PUSH, false)
                .add(MAX_CONCURRENT_STREAMS, MAX_UNSIGNED_INT - 5)
                .add(INITIAL_WINDOW_SIZE, 65535L)
                .add(MAX_FRAME_SIZE, 16384L)
                .add(MAX_HEADER_LIST_SIZE, 256L)
                .build();
        String encSett = Base64.getUrlEncoder().encodeToString(settingsToBytes(settings2));
        Http2Settings s = upgrade(encSett);
        assertThat(s.presentValue(MAX_CONCURRENT_STREAMS).orElseThrow(), is(MAX_UNSIGNED_INT - 5));
        assertThat(s.presentValue(MAX_HEADER_LIST_SIZE).orElseThrow(), is(256L));
    }

    @Test
    void h2cDuplicateHeaderTableSettingsPreserveMinimumAndFinal() throws InterruptedException {
        List<BufferData> writtenFrames = new ArrayList<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            writtenFrames.add(data.copy());
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));
        ConnectionContext connectionContext = mock(ConnectionContext.class);
        when(connectionContext.router()).thenReturn(Router.empty());
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        when(connectionContext.listenerContext()).thenReturn(listenerContext);
        when(connectionContext.dataWriter()).thenReturn(dataWriter);
        when(connectionContext.dataReader()).thenReturn(settingsReader(Http2Settings.builder().build()));
        ExecutorService executor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(0);
            runnable.run();
            return mock(Future.class);
        }).when(executor).submit(any(Runnable.class));
        when(connectionContext.executor()).thenReturn(executor);
        PeerInfo peerInfo = mock(PeerInfo.class);
        when(peerInfo.tlsCertificates()).thenReturn(Optional.empty());
        when(connectionContext.remotePeer()).thenReturn(peerInfo);
        when(connectionContext.proxyProtocolData()).thenReturn(Optional.empty());
        Http2SubProtocolSelector selector = (_, _, _, streamWriter, streamId, _, _, streamFlowControl, _, _) -> {
            var handler = mock(Http2SubProtocolSelector.SubProtocolHandler.class);
            when(handler.streamState()).thenReturn(Http2StreamState.CLOSED);
            doAnswer(_ -> {
                Http2Headers responseHeaders = Http2Headers.create(WritableHeaders.create())
                        .status(Status.OK_200);
                streamWriter.writeHeaders(responseHeaders,
                                          streamId,
                                          Http2Flag.HeaderFlags.create(
                                                  Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                                          streamFlowControl.outbound());
                return null;
            }).when(handler).init();
            return new SubProtocolResult(true, handler);
        };
        BufferData settingsData = settingsData(HEADER_TABLE_SIZE.identifier(), 4096,
                                               HEADER_TABLE_SIZE.identifier(), 0,
                                               HEADER_TABLE_SIZE.identifier(), 2048);
        String encodedSettings = Base64.getUrlEncoder().encodeToString(settingsData.readBytes());
        WritableHeaders<?> headers = WritableHeaders.create()
                .add(HeaderValues.create("HTTP2-Settings", encodedSettings));
        Http2Upgrader http2Upgrader = new Http2Upgrader(Http2Config.create(), List.of(selector));

        Http2Connection connection = (Http2Connection) http2Upgrader.upgrade(connectionContext, prologue, headers);

        writtenFrames.clear();
        assertThrows(CloseConnectionException.class, () -> connection.handle(FixedLimit.create()));

        List<Http2FrameHeader> frameHeaders = new ArrayList<>();
        BufferData responseHeaderBlock = null;
        for (BufferData writtenFrame : writtenFrames) {
            BufferData frame = writtenFrame.copy();
            Http2FrameHeader frameHeader = Http2FrameHeader.create(frame);
            frameHeaders.add(frameHeader);
            if (frameHeader.type() == Http2FrameType.HEADERS) {
                responseHeaderBlock = frame;
            }
        }
        BufferData capturedHeaderBlock = responseHeaderBlock;
        assertThat(capturedHeaderBlock, notNullValue());
        int minimumTableSizeByte = capturedHeaderBlock.read();
        int minimumTableSize = capturedHeaderBlock.readHpackInt(minimumTableSizeByte, 5);
        int finalTableSizeByte = capturedHeaderBlock.read();
        int finalTableSize = capturedHeaderBlock.readHpackInt(finalTableSizeByte, 5);
        List<Http2FrameHeader> settingsAndHeaders = frameHeaders.stream()
                .filter(it -> it.type() == Http2FrameType.SETTINGS || it.type() == Http2FrameType.HEADERS)
                .toList();
        List<Http2FrameType> frameTypes = settingsAndHeaders.stream()
                .map(Http2FrameHeader::type)
                .toList();

        assertAll(
                () -> assertThat(frameTypes,
                                 contains(Http2FrameType.SETTINGS, Http2FrameType.SETTINGS, Http2FrameType.HEADERS)),
                () -> assertThat(settingsAndHeaders.get(1).flags(Http2FrameTypes.SETTINGS).ack(), is(true)),
                () -> assertThat(minimumTableSizeByte & 0b11100000, is(0b00100000)),
                () -> assertThat(minimumTableSize, is(0)),
                () -> assertThat(finalTableSizeByte & 0b11100000, is(0b00100000)),
                () -> assertThat(finalTableSize, is(2048))
        );
    }

    @Test
    void upgradePreservesEmptyQueryDelimiter() {
        HttpPrologue emptyQueryPrologue = HttpPrologue.create("http/1.1",
                                                              "http",
                                                              "1.1",
                                                              Method.GET,
                                                              "/resource.txt?",
                                                              false);
        WritableHeaders<?> headers = WritableHeaders.create()
                .add(HeaderValues.create("HTTP2-Settings", "AAEAABAAAAIAAAAB"));
        Http2Upgrader http2Upgrader = Http2Upgrader.create(Http2Config.create());
        Http2Connection connection = (Http2Connection) http2Upgrader.upgrade(ctx, emptyQueryPrologue, headers);

        assertThat(connection.upgradePrologue().hasQuery(), is(true));
        assertThat(connection.upgradePrologue().query().rawValue(), is(""));
    }

    @Test
    void invalidMaxFrameSizeDoesNotReplaceLastValidSettings() {
        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());

        Http2Settings validSettings = Http2Settings.builder()
                .add(MAX_FRAME_SIZE, 16384L)
                .build();
        connection.clientSettings(validSettings);

        Http2Settings invalidSettings = Http2Settings.builder()
                .add(MAX_FRAME_SIZE, 0L)
                .build();

        Http2Exception exception = assertThrows(Http2Exception.class,
                                                () -> connection.clientSettings(invalidSettings));

        assertThat(exception.code(), is(io.helidon.http.http2.Http2ErrorCode.PROTOCOL));
        assertThat(connection.clientSettings().value(MAX_FRAME_SIZE), is(16384L));
    }

    @Test
    void oversizedInitialWindowSizeDoesNotReplaceLastValidSettings() {
        Http2Connection connection = new Http2Connection(ctx, Http2Config.create(), List.of());

        Http2Settings validSettings = Http2Settings.builder()
                .add(INITIAL_WINDOW_SIZE, 65_535L)
                .build();
        connection.clientSettings(validSettings);

        Http2Settings invalidSettings = Http2Settings.builder()
                .add(INITIAL_WINDOW_SIZE, MAX_UNSIGNED_INT)
                .build();

        Http2Exception exception = assertThrows(Http2Exception.class,
                                                () -> connection.clientSettings(invalidSettings));

        assertThat(exception.code(), is(Http2ErrorCode.FLOW_CONTROL));
        assertThat(connection.clientSettings().value(INITIAL_WINDOW_SIZE), is(65_535L));
    }

    @Test
    void oversizedInitialWindowSizeRejectsUpgrade() {
        List<BufferData> writtenFrames = new ArrayList<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            writtenFrames.add(data.copy());
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));

        ConnectionContext connectionContext = mock(ConnectionContext.class);
        when(connectionContext.router()).thenReturn(Router.empty());
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        when(connectionContext.listenerContext()).thenReturn(listenerContext);
        when(connectionContext.dataWriter()).thenReturn(dataWriter);
        when(connectionContext.dataReader()).thenReturn(mock(DataReader.class));

        Http2Settings settings = Http2Settings.builder()
                .add(INITIAL_WINDOW_SIZE, MAX_UNSIGNED_INT)
                .build();
        String encodedSettings = Base64.getUrlEncoder().encodeToString(settingsToBytes(settings));
        WritableHeaders<?> headers = WritableHeaders.create()
                .add(HeaderValues.create("HTTP2-Settings", encodedSettings));
        Http2Upgrader upgrader = Http2Upgrader.create(Http2Config.create());

        Http2Exception exception = assertThrows(Http2Exception.class,
                                                () -> upgrader.upgrade(connectionContext, prologue, headers));

        assertThat(exception.code(), is(Http2ErrorCode.FLOW_CONTROL));
        assertThat(writtenFrames.size(), is(0));
    }

    @Test
    void invalidMaxFrameSizeHandledWithProtocolGoAway() throws InterruptedException {
        List<BufferData> writtenFrames = new ArrayList<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            writtenFrames.add(data.copy());
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));

        ConnectionContext connectionContext = mock(ConnectionContext.class);
        when(connectionContext.router()).thenReturn(Router.empty());
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        when(connectionContext.listenerContext()).thenReturn(listenerContext);
        when(connectionContext.dataWriter()).thenReturn(dataWriter);
        when(connectionContext.dataReader()).thenReturn(settingsReader(Http2Settings.builder()
                                                                  .add(MAX_FRAME_SIZE, 0L)
                                                                  .build()));

        Http2Connection connection = new Http2Connection(connectionContext,
                                                         Http2Config.builder().sendErrorDetails(true).build(),
                                                         List.of());
        connection.expectPreface();
        connection.handle(mock(io.helidon.common.concurrency.limits.Limit.class));

        assertThat(writtenFrames.size(), greaterThanOrEqualTo(2));

        BufferData goAwayData = writtenFrames.get(writtenFrames.size() - 1);
        byte[] headerBytes = new byte[Http2FrameHeader.LENGTH];
        goAwayData.read(headerBytes);
        Http2FrameHeader frameHeader = Http2FrameHeader.create(BufferData.create(headerBytes));
        assertThat(frameHeader.type(), is(Http2FrameType.GO_AWAY));

        byte[] payloadBytes = new byte[frameHeader.length()];
        goAwayData.read(payloadBytes);
        Http2GoAway goAway = Http2GoAway.create(BufferData.create(payloadBytes));
        assertThat(goAway, notNullValue());
        assertThat(goAway.errorCode(), is(Http2ErrorCode.PROTOCOL));
        assertThat(new String(payloadBytes, 8, payloadBytes.length - 8, StandardCharsets.UTF_8),
                   is("Frame size must be between 2^14 and 2^24-1, but is: 0"));
    }

    @Test
    void oversizedInitialWindowSizeHandledWithFlowControlGoAway() throws InterruptedException {
        List<BufferData> writtenFrames = new ArrayList<>();
        DataWriter dataWriter = mock(DataWriter.class);
        doAnswer(invocation -> {
            BufferData data = invocation.getArgument(0);
            writtenFrames.add(data.copy());
            return null;
        }).when(dataWriter).writeNow(any(BufferData.class));

        ConnectionContext connectionContext = mock(ConnectionContext.class);
        when(connectionContext.router()).thenReturn(Router.empty());
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        when(connectionContext.listenerContext()).thenReturn(listenerContext);
        when(connectionContext.dataWriter()).thenReturn(dataWriter);
        when(connectionContext.dataReader()).thenReturn(settingsReader(Http2Settings.builder()
                                                                  .add(INITIAL_WINDOW_SIZE, MAX_UNSIGNED_INT)
                                                                  .build()));

        Http2Connection connection = new Http2Connection(connectionContext,
                                                         Http2Config.builder().sendErrorDetails(true).build(),
                                                         List.of());
        connection.expectPreface();
        connection.handle(mock(io.helidon.common.concurrency.limits.Limit.class));

        assertThat(writtenFrames.size(), greaterThanOrEqualTo(1));

        BufferData goAwayData = writtenFrames.get(writtenFrames.size() - 1);
        byte[] headerBytes = new byte[Http2FrameHeader.LENGTH];
        goAwayData.read(headerBytes);
        Http2FrameHeader frameHeader = Http2FrameHeader.create(BufferData.create(headerBytes));
        assertThat(frameHeader.type(), is(Http2FrameType.GO_AWAY));

        byte[] payloadBytes = new byte[frameHeader.length()];
        goAwayData.read(payloadBytes);
        Http2GoAway goAway = Http2GoAway.create(BufferData.create(payloadBytes));
        assertThat(goAway.errorCode(), is(Http2ErrorCode.FLOW_CONTROL));
        assertThat(new String(payloadBytes, 8, payloadBytes.length - 8, StandardCharsets.UTF_8),
                   is("Window 4294967295 size too large"));
    }

    @Test
    void upgradeWriteWrapsUncheckedIOException() {
        DataWriter dataWriter = mock(DataWriter.class);
        doThrow(new UncheckedIOException(new SocketException("Broken pipe")))
                .when(dataWriter)
                .writeNow(any(BufferData.class));

        ConnectionContext connectionContext = mock(ConnectionContext.class);
        when(connectionContext.router()).thenReturn(Router.empty());
        ListenerContext listenerContext = Http2TestFixtures.listenerContext();
        when(connectionContext.listenerContext()).thenReturn(listenerContext);
        when(connectionContext.dataWriter()).thenReturn(dataWriter);
        when(connectionContext.dataReader()).thenReturn(mock(DataReader.class));

        WritableHeaders<?> headers = WritableHeaders.create().add(HeaderValues.create("HTTP2-Settings", "AAEAABAAAAIAAAAB"));
        Http2Upgrader http2Upgrader = Http2Upgrader.create(Http2Config.create());

        ServerConnectionException exception = assertThrows(ServerConnectionException.class,
                                                           () -> http2Upgrader.upgrade(connectionContext, prologue, headers));

        assertAll(
                () -> assertThat(exception.getCause(), instanceOf(UncheckedIOException.class)),
                () -> assertThat(exception.getCause().getCause(), instanceOf(SocketException.class))
        );
    }

    Http2Settings upgrade(String http2Settings) {
        WritableHeaders<?> headers = WritableHeaders.create().add(HeaderValues.create("HTTP2-Settings", http2Settings));
        Http2Upgrader http2Upgrader = Http2Upgrader.create(Http2Config.create());
        Http2Connection connection = (Http2Connection) http2Upgrader.upgrade(ctx, prologue, headers);
        return connection.clientSettings();
    }

    byte[] settingsToBytes(Http2Settings settings) {
        BufferData settingsFrameData =
                settings.toFrameData(null, 0, Http2Flag.SettingsFlags.create(0)).data();
        byte[] b = new byte[settingsFrameData.available()];
        settingsFrameData.read(b);
        return b;
    }

    private static BufferData settingsData(long... identifierValues) {
        BufferData data = BufferData.create(identifierValues.length / 2 * 6);
        for (int i = 0; i < identifierValues.length; i += 2) {
            data.writeInt16((int) identifierValues[i]);
            data.writeUnsignedInt32(identifierValues[i + 1]);
        }
        return data;
    }

    private static DataReader settingsReader(Http2Settings settings) {
        Http2FrameData frameData = settings.toFrameData(null, 0, Http2Flag.SettingsFlags.create(0));
        BufferData input = BufferData.create(Http2Util.prefaceData(),
                                             BufferData.create(frameData.header().write(), frameData.data()));
        byte[] bytes = input.readBytes();
        AtomicBoolean delivered = new AtomicBoolean();
        return DataReader.create(() -> delivered.compareAndSet(false, true) ? bytes : null);
    }
}
