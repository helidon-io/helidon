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

package io.helidon.webserver.http2;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.http.HttpTransportObserver.ConnectionOutcome;
import io.helidon.http.http2.ConnectionFlowControl;
import io.helidon.http.http2.Http2ConnectionWriter;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameListener;
import io.helidon.http.http2.Http2FrameType;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.HttpTransportObserverSupport;

/**
 * Binds the core flow-control watchdog to server connection teardown and transport outcomes.
 */
final class Http2ServerConnectionWriter extends Http2ConnectionWriter {
    private final AtomicReference<ConnectionOutcome> connectionOutcome = new AtomicReference<>();
    private final ReentrantLock outcomePublicationLock = new ReentrantLock();
    private final ConnectionContext context;
    private final Http2Connection connection;
    private volatile Http2Exception flowControlFailure;
    private boolean outcomePublished;

    Http2ServerConnectionWriter(ConnectionContext context,
                               List<Http2FrameListener> listeners,
                               ConnectionFlowControl flowControl,
                               Http2Connection connection) {
        super(context, new ConnectionDataWriter(context.dataWriter(), connection), listeners, flowControl);
        this.context = context;
        this.connection = connection;
    }

    @Override
    public void write(Http2FrameData frame) {
        super.write(frame);
        if (frame.header().type() == Http2FrameType.RST_STREAM) {
            try {
                connection.resetSent(frame.header().streamId());
            } catch (RuntimeException | Error failure) {
                try {
                    connection.close(true);
                } catch (RuntimeException | Error closeFailure) {
                    if (closeFailure != failure) {
                        failure.addSuppressed(closeFailure);
                    }
                }
                throw failure;
            }
        }
    }

    @Override
    protected void flowControlTimedOut(Http2Exception failure) {
        flowControlFailure = failure;
        // Arbitrate at the server boundary, preserving any genuine GOAWAY outcome already selected here.
        connectionOutcome.compareAndSet(null, ConnectionOutcome.TIMEOUT);
        // Neither GOAWAY publication nor observation callbacks may delay the physical abort.
        try {
            connection.closeAfterFlowControlTimeout();
        } finally {
            context.abortSocket();
        }
    }

    void throwIfTimedOut() {
        Http2Exception timeout = flowControlFailure;
        if (timeout != null && connectionOutcome.get() == ConnectionOutcome.TIMEOUT) {
            throw timeout;
        }
    }

    void connectionOutcome(ConnectionOutcome outcome) {
        connectionOutcome.compareAndSet(null, outcome);
        publishConnectionOutcome();
    }

    void closeFlowControl() {
        try {
            super.connectionClosed();
        } finally {
            publishConnectionOutcome();
        }
    }

    private void publishConnectionOutcome() {
        ConnectionOutcome outcome = connectionOutcome.get();
        if (outcome != null) {
            outcomePublicationLock.lock();
            try {
                if (!outcomePublished) {
                    // Guard reentrant setters, but hold the lock through publication so teardown cannot pass
                    // an in-flight setter and let the outer handler classify a secondary failure first.
                    outcomePublished = true;
                    HttpTransportObserverSupport.connectionOutcome(context, outcome);
                }
            } finally {
                outcomePublicationLock.unlock();
            }
        }
    }

    private static final class ConnectionDataWriter implements DataWriter {
        private final DataWriter delegate;
        private final Http2Connection connection;

        private ConnectionDataWriter(DataWriter delegate, Http2Connection connection) {
            this.delegate = delegate;
            this.connection = connection;
        }

        @Override
        public void write(BufferData... buffers) {
            delegate.write(buffers);
        }

        @Override
        public void write(BufferData buffer) {
            delegate.write(buffer);
        }

        @Override
        public void writeNow(BufferData... buffers) {
            delegate.writeNow(buffers);
        }

        @Override
        public void writeNow(BufferData buffer) {
            delegate.writeNow(buffer);
        }

        @Override
        public void flush() {
            delegate.flush();
        }

        @Override
        public void close() {
            connection.close(true);
        }
    }
}
