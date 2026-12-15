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

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.SSLException;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ClientSocketTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesDataAndDistinguishesTransportEof(boolean tls) throws Exception {
        var loopback = InetAddress.getLoopbackAddress();
        try (var listener = new ServerSocket(0, 1, loopback);
             var client = new ClientSocket()) {
            listener.setSoTimeout(5000);
            client.connect(new InetSocketAddress(loopback, listener.getLocalPort()), 5000);
            client.setSoTimeout(5000);
            try (var peer = listener.accept()) {
                var input = client.getInputStream();
                peer.getOutputStream().write('a');
                peer.getOutputStream().flush();
                assertThat(input.read(), is((int) 'a'));

                if (tls) {
                    client.startTls();
                    input = client.getInputStream();
                }
                peer.getOutputStream().write("bc".getBytes(StandardCharsets.US_ASCII));
                peer.shutdownOutput();

                byte[] bytes = new byte[4];
                assertThat(input.read(bytes, 1, 0), is(0));
                assertThat(input.readNBytes(bytes, 1, 2), is(2));
                assertThat(new String(bytes, 1, 2, StandardCharsets.US_ASCII), is("bc"));
                assertThat(input.read(bytes, 1, 0), is(0));
                if (tls) {
                    var tlsInput = input;
                    assertThrows(SSLException.class, tlsInput::read);
                    assertThrows(SSLException.class, () -> tlsInput.read(bytes, 1, 2));
                } else {
                    assertThat(input.read(), is(-1));
                    assertThat(input.read(bytes, 1, 2), is(-1));
                }
            }
        }
    }
}
