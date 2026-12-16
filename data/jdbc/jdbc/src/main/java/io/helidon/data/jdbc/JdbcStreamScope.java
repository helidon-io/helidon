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
package io.helidon.data.jdbc;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.BaseStream;

/**
 * Retains processing failures and confines a query stream to its callback thread.
 */
final class JdbcStreamScope {
    private final Thread thread = Thread.currentThread();
    private volatile boolean closed;
    private boolean mapping;
    private boolean explicitClose;
    private Throwable closeFailure;
    private Throwable failure;
    private Error firstError;
    private List<Throwable> laterFailures;

    void check() {
        checkThread();
        if (closed) {
            throw new IllegalStateException("The query stream is closed.");
        }
        if (failure != null) {
            throw new IllegalStateException("The query stream cannot be used after a processing failure.");
        }
    }

    void checkTraversal() {
        check();
        if (mapping) {
            throw new IllegalStateException("The query stream cannot advance while its row mapper is running.");
        }
    }

    void mapping(boolean active) {
        mapping = active;
    }

    void checkThread() {
        if (Thread.currentThread() != thread) {
            throw new IllegalStateException("The query stream can be used only on its callback thread.");
        }
    }

    boolean failed() {
        return failure != null;
    }

    Error firstError() {
        return firstError;
    }

    void close(BaseStream<?, ?> stream, boolean explicit) {
        checkThread();
        if (closed) {
            // Closing a derived stage runs the shared handlers but can leave the source holding its spliterator.
            stream.close();
            return;
        }
        // A handler may call close again while the JDK is still running the other handlers.
        closed = true;
        explicitClose = explicit;
        try {
            stream.close();
        } catch (RuntimeException | Error caught) {
            recordCloseFailure(caught);
        } finally {
            explicitClose = false;
        }
        Throwable observed = closeFailure;
        closeFailure = null;
        rethrow(observed);
    }

    RuntimeException fail(Throwable caught) {
        record(caught);
        if (caught instanceof Error error) {
            throw error;
        }
        return (RuntimeException) caught;
    }

    void record(Throwable caught) {
        if (firstError == null && caught instanceof Error error) {
            firstError = error;
        }
        if (failure == null) {
            failure = caught;
            return;
        }
        if (failure == caught) {
            return;
        }
        if (laterFailures == null) {
            laterFailures = new ArrayList<>();
        }
        for (Throwable recorded : laterFailures) {
            if (recorded == caught) {
                return;
            }
        }
        // The application may still attach close failures through try-with-resources.
        laterFailures.add(caught);
    }

    void onClose(BaseStream<?, ?> stream, Runnable handler) {
        stream.onClose(() -> {
            try {
                handler.run();
            } catch (RuntimeException | Error caught) {
                // Retain each failure so JDK suppression cannot hide a fatal error or link it back to itself.
                recordCloseFailure(caught);
            }
        });
    }

    void rethrow() {
        if (failure == null) {
            return;
        }
        Throwable primary = firstError == null ? failure : firstError;
        // Choose the primary before attaching failures. An explicit close may have already linked some of them.
        JdbcExceptionTranslator.suppressIfUnlinked(primary, failure);
        if (laterFailures != null) {
            for (Throwable caught : laterFailures) {
                JdbcExceptionTranslator.suppressIfUnlinked(primary, caught);
            }
        }
        rethrow(primary);
    }

    private static void rethrow(Throwable caught) {
        if (caught instanceof Error error) {
            throw error;
        }
        if (caught != null) {
            throw (RuntimeException) caught;
        }
    }

    private void recordCloseFailure(Throwable caught) {
        record(caught);
        if (explicitClose) {
            if (closeFailure == null) {
                closeFailure = caught;
            } else {
                JdbcExceptionTranslator.suppressIfUnlinked(closeFailure, caught);
            }
        }
    }

}
