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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.helidon.webserver.ConnectionContext;

/**
 * Bounds terminal error GOAWAY publication without interrupting its writer.
 */
final class Http2GoAwayTimeout {
    private final CountDownLatch writeComplete = new CountDownLatch(1);

    Http2GoAwayTimeout(ConnectionContext ctx) {
        long graceNanos = TimeUnit.NANOSECONDS.convert(ctx.listenerContext().config().shutdownGracePeriod());
        Thread.ofVirtual()
                .name("helidon-http2-server-go-away-close-" + ctx.socketId())
                .inheritInheritableThreadLocals(false)
                .start(() -> {
                    try {
                        if (!writeComplete.await(graceNanos, TimeUnit.NANOSECONDS)) {
                            // Raw transport closure releases a writer blocked in socket I/O, including TLS.
                            // Observation completion and stream cleanup stay on their existing ordered paths.
                            ctx.abortSocket();
                        }
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                });
    }

    void complete() {
        // Do not interrupt a timeout worker that may already be aborting the transport.
        writeComplete.countDown();
    }
}
