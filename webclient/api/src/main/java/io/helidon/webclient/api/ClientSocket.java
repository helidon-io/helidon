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

package io.helidon.webclient.api;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;

import javax.net.ssl.SSLException;

/**
 * TCP socket used directly or underneath the client's TLS socket.
 */
final class ClientSocket extends Socket {
    private boolean tls;

    ClientSocket() {
    }

    ClientSocket(java.net.Proxy proxy) {
        super(proxy);
    }

    @Override
    public InputStream getInputStream() throws IOException {
        InputStream input = super.getInputStream();
        if (!tls) {
            return input;
        }
        // A TLS provider can translate raw EOF into a successful application-stream EOF.
        // Only the TLS layer can terminate that stream after processing the peer's closure alert.
        return new FilterInputStream(input) {
            @Override
            public int read() throws IOException {
                return requireTlsData(super.read());
            }

            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                return requireTlsData(super.read(bytes, offset, length));
            }
        };
    }

    void startTls() {
        tls = true;
    }

    private static int requireTlsData(int result) throws SSLException {
        if (result == -1) {
            throw new SSLException("TCP connection ended while reading TLS records");
        }
        return result;
    }
}
