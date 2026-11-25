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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Retains processing failures and confines a query stream to its callback thread.
 */
final class JdbcStreamScope {
    private final Thread thread = Thread.currentThread();
    private final List<Runnable> closeHandlers = new ArrayList<>();
    private volatile boolean closed;
    private Throwable failure;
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

    void checkThread() {
        if (Thread.currentThread() != thread) {
            throw new IllegalStateException("The query stream can be used only on its callback thread.");
        }
    }

    boolean failed() {
        return failure != null;
    }

    void close() {
        checkThread();
        closed = true;
    }

    RuntimeException fail(Throwable caught) {
        record(caught);
        if (caught instanceof Error error) {
            throw error;
        }
        return (RuntimeException) caught;
    }

    void record(Throwable caught) {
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

    void onClose(Runnable handler) {
        closeHandlers.add(handler);
    }

    void runCloseHandlers() {
        Throwable closingFailure = null;
        // One JDK handler preserves registration order while allowing fatal errors to remain primary.
        for (Runnable handler : closeHandlers) {
            try {
                handler.run();
            } catch (RuntimeException | Error caught) {
                closingFailure = merge(closingFailure, caught);
            }
        }
        closeHandlers.clear();
        if (closingFailure != null) {
            record(closingFailure);
            if (closingFailure instanceof Error error) {
                throw error;
            }
            throw (RuntimeException) closingFailure;
        }
    }

    void rethrow() {
        if (laterFailures != null) {
            for (Throwable caught : laterFailures) {
                failure = merge(failure, caught);
            }
        }
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure != null) {
            throw (RuntimeException) failure;
        }
    }
    private static Throwable merge(Throwable first, Throwable caught) {
        if (first == null) {
            return caught;
        }
        if (first == caught) {
            return first;
        }
        boolean linked = contains(first, caught) || contains(caught, first);
        if (caught instanceof Error && !(first instanceof Error)) {
            if (!linked) {
                caught.addSuppressed(first);
            }
            return caught;
        }
        if (!linked) {
            first.addSuppressed(caught);
        }
        return first;
    }

    private static boolean contains(Throwable graph, Throwable candidate) {
        var pending = new ArrayDeque<Throwable>();
        var visited = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        pending.add(graph);
        while (!pending.isEmpty()) {
            Throwable current = pending.removeFirst();
            if (current == candidate) {
                return true;
            }
            if (!visited.add(current)) {
                continue;
            }
            Throwable cause = current.getCause();
            if (cause != null) {
                pending.add(cause);
            }
            Collections.addAll(pending, current.getSuppressed());
        }
        return false;
    }

}
