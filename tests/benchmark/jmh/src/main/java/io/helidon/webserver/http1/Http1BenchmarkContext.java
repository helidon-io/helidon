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

import java.util.concurrent.ExecutorService;

import io.helidon.common.buffers.DataReader;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.context.Context;
import io.helidon.common.socket.PeerInfo;
import io.helidon.http.encoding.ContentEncodingContext;
import io.helidon.http.media.MediaContext;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.ListenerContext;
import io.helidon.webserver.Router;
import io.helidon.webserver.http.DirectHandlers;

final class Http1BenchmarkContext implements ConnectionContext, ListenerContext {
    private final Context context = Context.create();
    private final ListenerConfig config;
    private final MediaContext mediaContext = MediaContext.builder()
            .mediaSupportsDiscoverServices(false)
            .build();
    private final ContentEncodingContext encodingContext = ContentEncodingContext.builder()
            .contentEncodingsDiscoverServices(false)
            .build();

    Http1BenchmarkContext(ListenerConfig config) {
        this.config = config;
    }

    @Override
    public ListenerContext listenerContext() {
        return this;
    }

    @Override
    public Context context() {
        return context;
    }

    @Override
    public MediaContext mediaContext() {
        return mediaContext;
    }

    @Override
    public ContentEncodingContext contentEncodingContext() {
        return encodingContext;
    }

    @Override
    public ListenerConfig config() {
        return config;
    }

    @Override
    public String socketId() {
        return "benchmark-listener";
    }

    @Override
    public String childSocketId() {
        return "benchmark-connection";
    }

    @Override
    public boolean isSecure() {
        return false;
    }

    @Override
    public ExecutorService executor() {
        throw new UnsupportedOperationException("Benchmark does not execute asynchronous tasks");
    }

    @Override
    public DataWriter dataWriter() {
        throw new UnsupportedOperationException("Benchmark supplies the response writer directly");
    }

    @Override
    public DataReader dataReader() {
        throw new UnsupportedOperationException("Benchmark does not read socket data");
    }

    @Override
    public Router router() {
        throw new UnsupportedOperationException("Benchmark does not route requests");
    }

    @Override
    public DirectHandlers directHandlers() {
        throw new UnsupportedOperationException("Benchmark does not handle connection failures");
    }

    @Override
    public PeerInfo remotePeer() {
        throw new UnsupportedOperationException("Benchmark does not access socket peers");
    }

    @Override
    public PeerInfo localPeer() {
        throw new UnsupportedOperationException("Benchmark does not access socket peers");
    }
}
