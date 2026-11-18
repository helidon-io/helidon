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

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Exception;

/**
 * Bounds post-reset stream retention until local and remote completion.
 */
final class Http2LocallyResetStreams implements Http2ServerStream.LocallyResetStreamTracker {
    private static final SecureRandom RESET_PING_RANDOM = new SecureRandom();

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<Integer, StreamState> streams = new HashMap<>();
    private final Map<Integer, Boolean> completedStreams = new LinkedHashMap<>();
    private final Map<Long, Integer> pingStreamIds = new HashMap<>();
    private final Map<Integer, Long> streamPingIds = new HashMap<>();
    private final int maxTracked;
    private volatile boolean empty = true;
    private volatile boolean overflow;

    Http2LocallyResetStreams(int maxTracked) {
        this.maxTracked = maxTracked;
    }

    @Override
    public void add(int streamId, Http2ServerStream.LocallyResetStreamState streamState) {
        lock.lock();
        try {
            if (streams.containsKey(streamId)) {
                return;
            }
            if (streams.size() >= maxTracked) {
                overflow = true;
                return;
            }
            completedStreams.remove(streamId);
            streams.put(streamId, new StreamState(streamId, false, false, streamState));
            empty = false;
            trim();
        } finally {
            lock.unlock();
        }
    }

    long registerPing(int streamId) {
        lock.lock();
        try {
            if (!streams.containsKey(streamId) || streamPingIds.containsKey(streamId)) {
                return 0;
            }
            long pingId;
            do {
                pingId = RESET_PING_RANDOM.nextLong();
            } while (pingId == 0 || pingStreamIds.containsKey(pingId));
            streamPingIds.put(streamId, pingId);
            pingStreamIds.put(pingId, streamId);
            return pingId;
        } finally {
            lock.unlock();
        }
    }

    int acknowledge(long pingId) {
        lock.lock();
        try {
            Integer streamId = pingStreamIds.remove(pingId);
            if (streamId == null) {
                return 0;
            }
            streamPingIds.remove(streamId);
            return streamId;
        } finally {
            lock.unlock();
        }
    }

    boolean contains(int streamId) {
        if (empty) {
            return false;
        }
        lock.lock();
        try {
            return streams.containsKey(streamId);
        } finally {
            lock.unlock();
        }
    }

    void checkOverflow() {
        if (overflow) {
            throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM,
                                     "Too many locally reset streams.");
        }
    }

    @Override
    public void remoteComplete(int streamId) {
        complete(streamId, false);
    }

    @Override
    public void localComplete(int streamId) {
        complete(streamId, true);
    }

    boolean remoteReset(int streamId) {
        lock.lock();
        try {
            if (streams.containsKey(streamId)) {
                completeLocked(streamId, false);
                return true;
            }
            return completedStreams.containsKey(streamId);
        } finally {
            lock.unlock();
        }
    }

    boolean discardData(int streamId, int length) {
        lock.lock();
        try {
            StreamState current = streams.get(streamId);
            if (current == null) {
                return true;
            }
            return current.discardState.discardData(length);
        } finally {
            lock.unlock();
        }
    }

    boolean discardHeaders(int streamId, long length) {
        lock.lock();
        try {
            StreamState current = streams.get(streamId);
            if (current == null) {
                return true;
            }
            return current.discardState.discardHeaders(length);
        } finally {
            lock.unlock();
        }
    }

    private boolean complete(int streamId, boolean local) {
        lock.lock();
        try {
            return completeLocked(streamId, local);
        } finally {
            lock.unlock();
        }
    }

    private boolean completeLocked(int streamId, boolean local) {
        StreamState current = streams.get(streamId);
        if (current == null) {
            return false;
        }
        StreamState updated = local ? current.withLocalComplete() : current.withRemoteComplete();
        if (updated.complete()) {
            streams.remove(streamId);
            Long pingId = streamPingIds.remove(streamId);
            if (pingId != null) {
                pingStreamIds.remove(pingId);
            }
            completedStreams.put(streamId, Boolean.TRUE);
            while (completedStreams.size() > maxTracked) {
                Integer oldest = completedStreams.keySet().iterator().next();
                completedStreams.remove(oldest);
            }
        } else {
            streams.put(streamId, updated);
        }
        trim();
        return true;
    }

    private void trim() {
        if (streams.size() > maxTracked) {
            overflow = true;
        }
        empty = streams.isEmpty();
    }

    private record StreamState(int streamId,
                               boolean localComplete,
                               boolean remoteComplete,
                               Http2ServerStream.LocallyResetStreamState discardState) {
        private StreamState withLocalComplete() {
            return new StreamState(streamId, true, remoteComplete, discardState);
        }

        private StreamState withRemoteComplete() {
            return new StreamState(streamId, localComplete, true, discardState);
        }

        private boolean complete() {
            return localComplete && remoteComplete;
        }
    }
}
