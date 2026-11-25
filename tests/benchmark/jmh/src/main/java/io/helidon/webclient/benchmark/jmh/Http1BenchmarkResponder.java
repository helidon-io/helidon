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

package io.helidon.webclient.benchmark.jmh;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class Http1BenchmarkResponder implements AutoCloseable {
    private static final int SOCKET_TIMEOUT_MILLIS = 30_000;

    private final ServerSocket listener;
    private final String name;
    private final Duration shutdownTimeout;
    private final ConnectionHandler connectionHandler;
    private final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final Thread acceptor;
    private volatile boolean stopping;

    Http1BenchmarkResponder(ServerSocket listener,
                            String name,
                            Duration shutdownTimeout,
                            ConnectionHandler connectionHandler) {
        this.listener = listener;
        this.name = name;
        this.shutdownTimeout = shutdownTimeout;
        this.connectionHandler = connectionHandler;
        acceptor = Thread.ofPlatform().daemon(true).name(name).start(this::accept);
    }

    static void submitResponseHandler(Socket socket, ExecutorService handlers, Set<Socket> sockets, Runnable handler)
            throws IOException {
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(SOCKET_TIMEOUT_MILLIS);
            sockets.add(socket);
            handlers.submit(handler);
        } catch (IOException | RuntimeException | Error failure) {
            // The acceptor owns the socket until the handler has been submitted successfully.
            try {
                socket.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            } finally {
                sockets.remove(socket);
            }
            throw failure;
        }
    }

    @Override
    public void close() throws IOException {
        stopping = true;
        IOException closeFailure = null;
        try {
            try {
                listener.close();
            } catch (IOException e) {
                closeFailure = e;
            }
            for (Socket socket : sockets) {
                try {
                    socket.close();
                } catch (IOException e) {
                    if (closeFailure == null) {
                        closeFailure = e;
                    } else {
                        closeFailure.addSuppressed(e);
                    }
                }
            }
        } finally {
            handlers.shutdownNow();
            try {
                long timeoutMillis = shutdownTimeout.toMillis();
                acceptor.join(timeoutMillis);
                if (acceptor.isAlive() || !handlers.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS)) {
                    throw new IllegalStateException(name + " did not stop");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while closing " + name, e);
            }
        }
        if (closeFailure != null) {
            throw closeFailure;
        }
    }

    int port() {
        return listener.getLocalPort();
    }

    void checkHealthy() {
        Throwable cause = failure.get();
        if (cause != null) {
            throw new IllegalStateException(name + " failed", cause);
        }
    }

    private void accept() {
        long connections = 0;
        try {
            while (!stopping) {
                Socket socket = listener.accept();
                long connectionId = ++connections;
                submitResponseHandler(socket, handlers, sockets, () -> respond(socket, connectionId));
                if (stopping) {
                    // Shutdown may have already passed this socket in the tracked set.
                    socket.close();
                }
            }
        } catch (IOException | RuntimeException e) {
            recordFailure(e);
        }
    }

    private void respond(Socket socket, long connectionId) {
        try (socket) {
            connectionHandler.respond(socket, connectionId);
        } catch (IOException | RuntimeException e) {
            recordFailure(e);
        } finally {
            sockets.remove(socket);
        }
    }

    private void recordFailure(Exception cause) {
        if (!stopping) {
            failure.compareAndSet(null, cause);
        }
    }

    @FunctionalInterface
    interface ConnectionHandler {
        void respond(Socket socket, long connectionId) throws IOException;
    }
}
