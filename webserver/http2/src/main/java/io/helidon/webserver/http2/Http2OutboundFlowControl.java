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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.StampedLock;

import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;
import io.helidon.http.http2.StreamFlowControl;

/**
 * Tracks private outbound failures across stream and connection termination.
 */
final class Http2OutboundFlowControl {
    private final ConcurrentHashMap<Integer, StreamState> flowControlStreamStates = new ConcurrentHashMap<>();
    private final ReentrantLock flowControlLifecycleLock = new ReentrantLock();
    private boolean flowControlConnectionClosed;

    void registerStream(int streamId, StreamFlowControl flowControl) {
        StreamState streamState = new StreamState(streamId, flowControl);
        flowControlLifecycleLock.lock();
        try {
            if (flowControlConnectionClosed) {
                throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED,
                                         "Connection closed while creating stream " + streamState.streamId);
            }
            StreamState previous = flowControlStreamStates.putIfAbsent(streamState.streamId, streamState);
            if (previous != null) {
                throw new Http2Exception(Http2ErrorCode.INTERNAL,
                                         "Duplicate flow-control state for stream " + streamState.streamId);
            }
        } finally {
            flowControlLifecycleLock.unlock();
        }
    }

    void streamFinished(int streamId) {
        StreamState streamState = flowControlStreamStates.get(streamId);
        if (streamState != null) {
            streamState.streamFinished();
        }
    }

    void close() {
        List<StreamState> streamStates;
        flowControlLifecycleLock.lock();
        try {
            if (flowControlConnectionClosed) {
                return;
            }
            flowControlConnectionClosed = true;
            streamStates = List.copyOf(flowControlStreamStates.values());
        } finally {
            flowControlLifecycleLock.unlock();
        }
        for (StreamState streamState : streamStates) {
            streamState.connectionClosed();
        }
        flowControlStreamStates.clear();
    }

    WriteState startWrite(int streamId) {
        StreamState streamState = flowControlStreamStates.get(streamId);
        if (streamState == null) {
            throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED,
                                     "Flow-control state is closed for stream " + streamId);
        }
        return streamState.writerStarted();
    }

    void writeFinished(WriteState writeState) {
        writeState.streamState.writerFinished(writeState);
    }

    private enum StreamLifecycle {
        OPEN,
        STREAM_CLOSED,
        CONNECTION_CLOSED
    }

    private class StreamState {
        private final int streamId;
        private final StreamFlowControl streamFlowControl;
        private final StampedLock lock = new StampedLock();
        // Guarded by lock, including each writer's finished flag.
        private int activeWriters;
        private StreamLifecycle flowControlState = StreamLifecycle.OPEN;
        // Guarded by lock; only an actual failed writer needs the diagnostic exception.
        private Http2Exception failure;

        private StreamState(int streamId, StreamFlowControl streamFlowControl) {
            this.streamId = streamId;
            this.streamFlowControl = streamFlowControl;
        }

        private WriteState writerStarted() {
            long stamp = lock.writeLock();
            try {
                if (flowControlState != StreamLifecycle.OPEN) {
                    throw new Http2Exception(Http2ErrorCode.STREAM_CLOSED,
                                             "Flow-control state is closed for stream " + streamId);
                }
                WriteState writeState = new WriteState(this);
                activeWriters++;
                return writeState;
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        private void writerFinished(WriteState writeState) {
            boolean removeState = false;
            long stamp = lock.writeLock();
            try {
                if (writeState.finished) {
                    return;
                }
                writeState.finished = true;
                activeWriters--;
                if (flowControlState == StreamLifecycle.STREAM_CLOSED && activeWriters == 0) {
                    removeState = true;
                } else if (flowControlState == StreamLifecycle.CONNECTION_CLOSED && activeWriters == 0) {
                    removeState = true;
                }
            } finally {
                lock.unlockWrite(stamp);
            }
            if (removeState) {
                flowControlStreamStates.remove(streamId, this);
            }
        }

        private void streamFinished() {
            boolean removeState = false;
            long stamp = lock.writeLock();
            try {
                if (flowControlState != StreamLifecycle.OPEN) {
                    return;
                }
                flowControlState = StreamLifecycle.STREAM_CLOSED;
                if (activeWriters == 0) {
                    removeState = true;
                }
            } finally {
                lock.unlockWrite(stamp);
            }
            if (removeState) {
                flowControlStreamStates.remove(streamId, this);
            } else {
                streamFlowControl.outbound().streamClosed();
            }
        }

        private void connectionClosed() {
            long stamp = lock.writeLock();
            try {
                if (flowControlState != StreamLifecycle.CONNECTION_CLOSED) {
                    flowControlState = StreamLifecycle.CONNECTION_CLOSED;
                    // An explicit connection close replaces an earlier stream failure.
                    failure = null;
                }
            } finally {
                lock.unlockWrite(stamp);
            }
            streamFlowControl.outbound().streamClosed();
            flowControlStreamStates.remove(streamId, this);
        }

        private Http2Exception failure() {
            long stamp = lock.writeLock();
            try {
                if (flowControlState == StreamLifecycle.OPEN) {
                    return null;
                }
                if (failure == null) {
                    failure = new Http2Exception(Http2ErrorCode.STREAM_CLOSED,
                                                 flowControlState == StreamLifecycle.CONNECTION_CLOSED
                                                         ? "Connection is closed." : "Stream is closed.");
                }
                return failure;
            } finally {
                lock.unlockWrite(stamp);
            }
        }

    }

    final class WriteState {
        private final StreamState streamState;
        private boolean finished;

        private WriteState(StreamState streamState) {
            this.streamState = streamState;
        }

        Http2Exception translateFailure(Http2Exception failure) {
            try {
                streamState.streamFlowControl.outbound().getRemainingWindowSize();
            } catch (Http2Exception currentFailure) {
                // A matching error code alone could hide a listener or transport failure racing closure.
                if (currentFailure == failure) {
                    Http2Exception streamFailure = streamState.failure();
                    if (streamFailure != null) {
                        return streamFailure;
                    }
                }
            }
            return failure;
        }
    }
}
