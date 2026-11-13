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

import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2WindowUpdate;

/**
 * Captures combined receive-credit returns and publishes single-window returns directly.
 * The caller retains any stream lifecycle lock through submission; the capture lock never covers publication or cleanup.
 */
final class Http2InboundFlowControl {
    private final ReentrantLock captureLock = new ReentrantLock();
    private final Publisher publisher;
    private final Consumer<Throwable> onFailure;
    private boolean capturing;
    private boolean failed;
    private int capturedStreamId;
    private Http2WindowUpdate capturedConnectionUpdate;
    private Http2WindowUpdate capturedStreamUpdate;

    Http2InboundFlowControl(Publisher publisher, Consumer<Throwable> onFailure) {
        this.publisher = Objects.requireNonNull(publisher);
        this.onFailure = Objects.requireNonNull(onFailure);
    }

    void incrementWindowSize(FlowControl.Inbound inbound, int increment) {
        Http2WindowUpdate connectionUpdate;
        Http2WindowUpdate streamUpdate;
        int streamId;
        Throwable failure = null;
        captureLock.lock();
        try {
            // Reject reentry before acquiring ownership of the slots, including ownership of their cleanup.
            if (capturing) {
                throw new IllegalStateException("Reentrant receive-credit return");
            }
            if (failed) {
                throw new IllegalStateException("Receive-credit capture has failed");
            }
            capturing = true;
            try {
                inbound.incrementWindowSize(increment);
                connectionUpdate = capturedConnectionUpdate;
                streamUpdate = capturedStreamUpdate;
                streamId = capturedStreamId;
            } catch (RuntimeException | Error e) {
                // A claim may already have succeeded. Never retry it or leave the connection usable after losing it.
                failed = true;
                failure = e;
                throw e;
            } finally {
                capturedConnectionUpdate = null;
                capturedStreamUpdate = null;
                capturedStreamId = 0;
                capturing = false;
            }
        } finally {
            captureLock.unlock();
            if (failure != null) {
                notifyFailure(failure);
            }
        }
        // Locals own the detached records. A blocked publisher cannot hold up another stream's accounting.
        // Publisher failures retain the writer's policy, including nonterminal guard/interruption failures.
        if (connectionUpdate != null || streamUpdate != null) {
            publisher.publish(streamId, connectionUpdate, streamUpdate);
        }
    }

    void record(int streamId, Http2WindowUpdate update) {
        if (!captureLock.isHeldByCurrentThread()) {
            // Single-window returns do not acquire the capture lock or access another thread's captured records.
            publisher.publish(streamId, streamId == 0 ? update : null, streamId == 0 ? null : update);
            return;
        }
        if (!capturing) {
            throw new IllegalStateException("Receive credit returned outside its capture operation");
        }
        if (streamId < 0 || update.windowSizeIncrement() <= 0) {
            throw new IllegalStateException("Invalid captured receive credit");
        }
        if (streamId == 0) {
            if (capturedConnectionUpdate != null) {
                throw new IllegalStateException("Duplicate connection update in one receive-credit return");
            }
            capturedConnectionUpdate = update;
        } else {
            if (capturedStreamUpdate != null) {
                throw new IllegalStateException("Multiple stream updates in one receive-credit return");
            }
            capturedStreamId = streamId;
            capturedStreamUpdate = update;
        }
    }

    private void notifyFailure(Throwable failure) {
        try {
            onFailure.accept(failure);
        } catch (RuntimeException | Error cleanupFailure) {
            if (cleanupFailure != failure) {
                failure.addSuppressed(cleanupFailure);
            }
        }
    }

    @FunctionalInterface
    interface Publisher {
        // Either update may be absent, but never both. Connection credit must precede stream credit on the wire.
        void publish(int streamId, Http2WindowUpdate connectionUpdate, Http2WindowUpdate streamUpdate);
    }
}
