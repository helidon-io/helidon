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

package io.helidon.webserver.http2.spi;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

import io.helidon.common.Api;

/**
 * Hold an initiated reset through transport completion, independently of local cleanup.
 */
@Api.Internal
public final class Http2ResetTask {
    private Http2ResetTask() {
    }

    /**
     * Execute local cleanup and await the already initiated transport reset even if cleanup fails.
     *
     * @param reset initiated reset
     * @param executor independent executor for cleanup
     * @param cleanup local cleanup task
     * @param onFailure nonblocking local cleanup failure signal
     * @return reset result after transport and cleanup have both settled
     */
    public static CompletionStage<Boolean> run(CompletionStage<Boolean> reset,
                                               Executor executor,
                                               Runnable cleanup,
                                               Consumer<Throwable> onFailure) {
        CompletableFuture<Throwable> local = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                try {
                    cleanup.run();
                    local.complete(null);
                } catch (RuntimeException | Error failure) {
                    fail(local, failure, onFailure);
                }
            });
        } catch (RuntimeException | Error failure) {
            fail(local, failure, onFailure);
        }
        return reset.handle(Result::new).thenCombine(local, (transport, localFailure) -> {
            if (localFailure == null && transport.failure == null) {
                return transport.sent;
            }
            if (localFailure != null) {
                suppress(localFailure, transport.failure);
                throw new CompletionException(localFailure);
            }
            throw new CompletionException(transport.failure);
        });
    }

    private static void fail(CompletableFuture<Throwable> local, Throwable failure, Consumer<Throwable> onFailure) {
        try {
            onFailure.accept(failure);
        } catch (RuntimeException | Error secondary) {
            suppress(failure, secondary);
        } finally {
            local.complete(failure);
        }
    }

    private static void suppress(Throwable failure, Throwable secondary) {
        if (secondary != null && secondary != failure) {
            failure.addSuppressed(secondary);
        }
    }

    private record Result(Boolean sent, Throwable failure) {}
}
