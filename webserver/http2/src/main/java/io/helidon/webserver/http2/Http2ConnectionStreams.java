/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import io.helidon.webserver.ConnectionActivity;

/**
 * HTTP/2 streams bound to single connection.
 * Only methods implemented from {@link io.helidon.webserver.http2.Http2ConcurrentConnectionStreams}
 * are thread safe, rest needs to be called from connection dispatch thread only!
 */
final class Http2ConnectionStreams implements Http2ConcurrentConnectionStreams {
    private final Map<Integer, Http2Connection.StreamContext> streams = new HashMap<>(1000);
    private final Queue<Integer> forRemoval = new ConcurrentLinkedQueue<>();
    private final AtomicInteger activeStreams = new AtomicInteger();
    private final ConnectionActivity activity = ConnectionActivity.create();
    private volatile boolean closed;

    @Override
    public void remove(Http2ServerStream stream) {
        if (closed) {
            return;
        }
        deactivate(stream);
        forRemoval.add(stream.streamId());
    }

    void remove(int streamId) {
        Http2Connection.StreamContext ctx = streams.get(streamId);
        if (ctx != null) {
            remove(ctx.stream());
        }
    }

    void put(Http2Connection.StreamContext ctx) {
        streams.put(ctx.stream().streamId(), ctx);
    }

    void activate(int streamId) {
        Http2Connection.StreamContext ctx = streams.get(streamId);
        if (!closed && ctx != null && ctx.stream().activateCount()) {
            activity.start();
            activeStreams.incrementAndGet();
        }
    }

    @Override
    public void deactivate(Http2ServerStream stream) {
        if (stream.deactivateCount()) {
            activeStreams.decrementAndGet();
            activity.finish();
        }
    }

    boolean isActive(int streamId) {
        Http2Connection.StreamContext ctx = streams.get(streamId);
        return !closed && ctx != null && ctx.stream().countedActive();
    }

    ConnectionActivity activity() {
        return activity;
    }

    void submit(ExecutorService executor, Runnable handler) {
        // A reset or a completed response can release the stream while its application task still runs.
        activity.start();
        try {
            executor.submit(() -> {
                try {
                    handler.run();
                } finally {
                    activity.finish();
                }
            });
        } catch (RuntimeException | Error e) {
            activity.finish();
            throw e;
        }
    }

    Http2Connection.StreamContext get(int streamId) {
        return streams.get(streamId);
    }

    Collection<Http2Connection.StreamContext> contexts() {
        return streams.values();
    }

    boolean isEmpty() {
        return closed || activeStreams.get() == 0;
    }

    int size() {
        return closed ? 0 : activeStreams.get();
    }

    void doMaintenance() {
        for (Integer streamId = forRemoval.poll();
                streamId != null;
                streamId = forRemoval.poll()) {
            streams.remove(streamId);
        }
    }

    void abortAll() {
        if (closed) {
            return;
        }
        closed = true;
        streams.values().forEach(ctx -> {
            deactivate(ctx.stream());
            ctx.stream().abortConnection();
        });
        streams.clear();
        forRemoval.clear();
    }
}
