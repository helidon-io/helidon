/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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

package io.helidon.common.socket;

import java.io.IOException;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.security.Principal;
import java.security.cert.Certificate;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.function.Consumer;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import io.helidon.common.Api;

/**
 * TLS socket.
 */
@Api.Internal
public final class TlsSocket extends PlainSocket {
    private final SSLSocket sslSocket;
    private final TlsRecordInputStream records;
    private volatile PeerInfo localPeer;
    private volatile PeerInfo remotePeer;
    private volatile byte[] lastSslSessionId;

    private TlsSocket(SSLSocket socket, String channelId, String serverChannelId) {
        this(socket, channelId, serverChannelId, null, null);
    }

    private TlsSocket(SSLSocket socket, String channelId, String serverChannelId,
                      TlsRecordInputStream records, SocketReadTimeout timeout) {
        super(socket, channelId, serverChannelId, timeout);

        this.sslSocket = socket;
        this.records = records;
        this.lastSslSessionId = socket.getSession().getId();
    }

    /**
     * Create a server TLS socket.
     *
     * @param delegate underlying socket
     * @param channelId listener channel id
     * @param serverChannelId connection channel id
     * @return a new TLS socket
     */
    public static TlsSocket server(SSLSocket delegate,
                                   String channelId,
                                   String serverChannelId) {
        return new TlsSocket(delegate, channelId, serverChannelId);
    }

    /**
     * Configure and handshake a server TLS socket over an accepted TCP connection.
     * Between messages, the first encrypted byte starts a record and subsequent reads use the socket timeout.
     *
     * @param channel accepted TCP channel
     * @param factory TLS socket factory
     * @param configure listener TLS configuration to apply before the handshake
     * @param channelId connection channel id
     * @param serverChannelId listener channel id
     * @param timeout read timeout, or zero to wait indefinitely
     * @return the negotiated server TLS socket
     * @throws IOException if configuring the transport or negotiating TLS fails
     */
    public static TlsSocket server(SocketChannel channel,
                                   SSLSocketFactory factory,
                                   Consumer<SSLSocket> configure,
                                   String channelId,
                                   String serverChannelId,
                                   Duration timeout) throws IOException {
        Socket transport = channel.socket();
        SocketReadTimeout.configureNativeTimeout(transport, timeout);
        TlsRecordInputStream records = null;
        SocketReadTimeout readTimeout = null;
        if (!timeout.isZero()) {
            readTimeout = new SocketReadTimeout(channel, timeout);
            records = new TlsRecordInputStream(transport.getInputStream(), readTimeout);
            transport = new TlsTransportSocket(transport, records);
        }
        // The connection handler closes the negotiated socket, which owns the accepted transport.
        var socket = (SSLSocket) factory.createSocket(transport, null, true);
        configure.accept(socket);
        socket.startHandshake();
        return new TlsSocket(socket, channelId, serverChannelId, records, readTimeout);
    }

    /**
     * Create a client TLS socket.
     *
     * @param delegate underlying socket
     * @param channelId channel id
     * @return a new TLS socket
     */
    public static TlsSocket client(SSLSocket delegate,
                                   String channelId) {
        return new TlsSocket(delegate, channelId, "client");
    }

    @Override
    public byte[] readBytes(boolean idleWait) {
        if (!idleWait || records == null) {
            return super.readBytes(idleWait);
        }
        records.idleRead(true);
        try {
            // The raw stream applies the idle policy separately at each TLS record boundary.
            return super.readBytes(false);
        } finally {
            records.idleRead(false);
        }
    }

    @Override
    public PeerInfo remotePeer() {
        if (renegotiated()) {
            remotePeer = null;
            localPeer = null;
        }

        if (remotePeer == null) {
            this.remotePeer = PeerInfoImpl.createRemote(this);
        }
        return this.remotePeer;
    }

    @Override
    public PeerInfo localPeer() {
        if (renegotiated()) {
            remotePeer = null;
            localPeer = null;
        }

        if (localPeer == null) {
            this.localPeer = PeerInfoImpl.createLocal(this);
        }
        return this.localPeer;
    }

    @Override
    public boolean isSecure() {
        return true;
    }

    @Override
    public boolean protocolNegotiated() {
        String protocol = sslSocket.getApplicationProtocol();
        return protocol != null && !protocol.isBlank();
    }

    @Override
    public String protocol() {
        return sslSocket.getApplicationProtocol();
    }

    Optional<Principal> tlsPeerPrincipal() {
        try {
            return Optional.of(sslSocket.getSession().getPeerPrincipal());
        } catch (SSLPeerUnverifiedException e) {
            return Optional.empty();
        }
    }

    Optional<Certificate[]> tlsPeerCertificates() {
        try {
            return Optional.of(sslSocket.getSession().getPeerCertificates());
        } catch (SSLPeerUnverifiedException e) {
            return Optional.empty();
        }
    }

    Optional<Principal> tlsPrincipal() {
        return Optional.ofNullable(sslSocket.getSession().getLocalPrincipal());
    }

    Optional<Certificate[]> tlsCertificates() {
        return Optional.ofNullable(sslSocket.getSession().getLocalCertificates());
    }

    /**
     * Check if TLS renegotiation happened,
     * if so ssl session id would have changed.
     *
     * @return true if tls was renegotiated
     */
    boolean renegotiated() {
        byte[] currentSessionId = sslSocket.getSession().getId();

        // Intentionally avoiding locking and MessageDigest.isEqual
        if (Arrays.equals(currentSessionId, lastSslSessionId)) {
            return false;
        }

        lastSslSessionId = currentSessionId;
        return true;
    }
}
