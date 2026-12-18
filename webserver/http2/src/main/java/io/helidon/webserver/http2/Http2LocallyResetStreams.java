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
 * Bounds outstanding resets and recent upload stops after complete application responses.
 */
final class Http2LocallyResetStreams implements Http2ServerStream.LocallyResetStreamTracker {
    private static final SecureRandom RESET_PING_RANDOM = new SecureRandom();

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<Integer, StreamState> streams = new HashMap<>();
    private final LinkedHashMap<Integer, Http2ServerStream.LocallyResetStreamState> recentUploadStops = new LinkedHashMap<>();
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
    public void add(int streamId,
                    Http2ServerStream.LocallyResetStreamState streamState,
                    Http2ServerStream.ResetReason reason) {
        lock.lock();
        try {
            if (streams.containsKey(streamId) || recentUploadStops.containsKey(streamId)) {
                return;
            }
            if (streams.size() >= maxTracked) {
                overflow = true;
                return;
            }
            completedStreams.remove(streamId);
            streams.put(streamId, new StreamState(reason, false, false, streamState));
            empty = false;
            trim();
        } finally {
            lock.unlock();
        }
    }

    long registerPing(int streamId) {
        lock.lock();
        try {
            if ((!streams.containsKey(streamId) && !recentUploadStops.containsKey(streamId))
                    || streamPingIds.containsKey(streamId)) {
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
            return streams.containsKey(streamId) || recentUploadStops.containsKey(streamId);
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
            return completeLocked(streamId, false) || completedStreams.containsKey(streamId);
        } finally {
            lock.unlock();
        }
    }

    boolean discardData(int streamId, int length) {
        lock.lock();
        try {
            var state = discardState(streamId);
            return state == null || state.discardData(length);
        } finally {
            lock.unlock();
        }
    }

    boolean discardHeaders(int streamId, long length) {
        lock.lock();
        try {
            var state = discardState(streamId);
            return state == null || state.discardHeaders(length);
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
            if (!local && recentUploadStops.remove(streamId) != null) {
                removePing(streamId);
                rememberCompleted(streamId);
                trim();
                return true;
            }
            return false;
        }
        StreamState updated = local ? current.withLocalComplete() : current.withRemoteComplete();
        if (updated.complete()) {
            streams.remove(streamId);
            removePing(streamId);
            rememberCompleted(streamId);
        } else if (local && current.reason == Http2ServerStream.ResetReason.APPLICATION_RESPONSE) {
            // A peer that stops uploading need not send another frame. Preserve recent late-frame budgets.
            streams.remove(streamId);
            recentUploadStops.put(streamId, current.discardState);
            if (recentUploadStops.size() > maxTracked) {
                int evicted = recentUploadStops.pollFirstEntry().getKey();
                removePing(evicted);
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
        empty = streams.isEmpty() && recentUploadStops.isEmpty();
    }

    private void removePing(int streamId) {
        Long pingId = streamPingIds.remove(streamId);
        if (pingId != null) {
            pingStreamIds.remove(pingId);
        }
    }

    private void rememberCompleted(int streamId) {
        completedStreams.put(streamId, Boolean.TRUE);
        if (completedStreams.size() > maxTracked) {
            completedStreams.remove(completedStreams.keySet().iterator().next());
        }
    }

    private Http2ServerStream.LocallyResetStreamState discardState(int streamId) {
        StreamState current = streams.get(streamId);
        return current == null ? recentUploadStops.get(streamId) : current.discardState;
    }

    private record StreamState(Http2ServerStream.ResetReason reason,
                               boolean localComplete,
                               boolean remoteComplete,
                               Http2ServerStream.LocallyResetStreamState discardState) {
        private StreamState withLocalComplete() {
            return new StreamState(reason, true, remoteComplete, discardState);
        }

        private StreamState withRemoteComplete() {
            return new StreamState(reason, localComplete, true, discardState);
        }

        private boolean complete() {
            return localComplete && remoteComplete;
        }
    }
}
