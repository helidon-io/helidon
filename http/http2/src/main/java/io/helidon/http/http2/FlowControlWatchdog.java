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

package io.helidon.http.http2;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

// Connection-owned native lifetime registry. No wrapper operations or transport callbacks run under its lock.
final class FlowControlWatchdog {
    private final ReentrantLock lock = new ReentrantLock();
    private final ConnectionFlowControl connection;
    private final Set<Fragment> expiries = new HashSet<>();
    private final long timeoutNanos;
    private Map<Integer, FlowControlImpl.Outbound> streams;
    private FlowControlImpl.Outbound first;
    private FlowControlImpl.Outbound last;
    private int highWater = -1;
    private boolean closed;
    private volatile boolean indexedFallback;

    FlowControlWatchdog(ConnectionFlowControl connection, long timeoutNanos) {
        this.connection = connection;
        this.timeoutNanos = Math.max(0, timeoutNanos);
    }

    void streamOpened(int streamId, FlowControlImpl.Outbound outbound) {
        lock.lock();
        try {
            if (!closed) {
                if (streams == null && streamId > highWater) {
                    highWater = streamId;
                    append(outbound);
                } else {
                    indexStreams();
                    FlowControlImpl.Outbound previous = streams.put(streamId, outbound);
                    if (previous != outbound) {
                        if (previous != null) {
                            unlink(previous);
                        }
                        append(outbound);
                    }
                }
                outbound.markWatchdogRegistered();
                return;
            }
        } finally {
            lock.unlock();
        }
        outbound.closeStreamWindow();
    }

    void streamClosed(FlowControlImpl.Outbound nativeOutbound) {
        // Read completed retirement before the monotonic fallback flag to preserve indexed ID-reuse semantics.
        if (nativeOutbound.belongsTo(connection) && nativeOutbound.watchdogRetired() && !indexedFallback) {
            return;
        }
        lock.lock();
        try {
            FlowControlImpl.Outbound outbound;
            if (streams == null && nativeOutbound.belongsTo(connection) && nativeOutbound.watchdogRegistered()) {
                // A repeated close cannot hide an ID replacement: reuse would already have built the index.
                outbound = linked(nativeOutbound) ? nativeOutbound : null;
            } else {
                indexStreams();
                outbound = streams.remove(nativeOutbound.streamId());
            }
            if (outbound != null) {
                unlink(outbound);
                outbound.publishClosure();
                outbound.cancelWatchdogStream();
                outbound.markWatchdogRetired();
            }
        } finally {
            lock.unlock();
        }
    }

    // Retire deadlines without waiting for callbacks; safe for timeout-driven shutdown requests.
    void connectionClosed() {
        List<FlowControlImpl.Outbound> wake = new ArrayList<>();
        lock.lock();
        try {
            closed = true;
            while (first != null) {
                FlowControlImpl.Outbound outbound = first;
                unlink(outbound);
                wake.add(outbound);
            }
            for (FlowControlImpl.Outbound outbound : wake) {
                outbound.publishClosure();
                outbound.cancelWatchdogStream();
                outbound.markWatchdogRetired();
            }
            if (streams != null) {
                streams.clear();
            }
        } finally {
            lock.unlock();
        }
        wake.forEach(FlowControlImpl.Outbound::closeStreamWindow);
    }

    void awaitExpired() {
        // Only the connection owner waits for completion, never a timeout callback.
        List<Fragment> pending;
        lock.lock();
        try {
            pending = List.copyOf(expiries);
        } finally {
            lock.unlock();
        }
        boolean interrupted = false;
        for (Fragment fragment : pending) {
            while (true) {
                try {
                    fragment.notified.await();
                    break;
                } catch (InterruptedException _) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    Fragment start(int streamId, long started, AtomicReference<Throwable> terminalFailure,
                   Consumer<Http2Exception> onTimeout) {
        return start(streamId, started, null, terminalFailure, onTimeout);
    }

    Fragment start(int streamId,
                   long started,
                   FlowControl.Outbound flowControl,
                   AtomicReference<Throwable> terminalFailure,
                   Consumer<Http2Exception> onTimeout) {
        lock.lock();
        try {
            FlowControlImpl.Outbound outbound;
            if (streams == null
                    && flowControl instanceof FlowControlImpl.Outbound nativeOutbound
                    && nativeOutbound.belongsTo(connection)
                    && nativeOutbound.watchdogRegistered()
                    && nativeOutbound.streamId() == streamId) {
                outbound = linked(nativeOutbound) ? nativeOutbound : null;
            } else {
                indexStreams();
                outbound = streams.get(streamId);
            }
            if (closed || outbound == null) {
                // The caller rechecks its outbound controller outside this lock for canonical cancellation.
                return null;
            }
            Stream stream = outbound.watchdogStream(this);
            Fragment fragment = new Fragment(this, stream, started, terminalFailure, onTimeout);
            stream.fragments.add(fragment);
            try {
                stream.startWorker();
            } catch (RuntimeException | Error e) {
                fragment.cancel();
                throw e;
            }
            LockSupport.unpark(stream.worker);
            return fragment;
        } finally {
            lock.unlock();
        }
    }

    private boolean linked(FlowControlImpl.Outbound outbound) {
        return first == outbound || outbound.watchdogPrevious() != null || outbound.watchdogNext() != null;
    }

    private void append(FlowControlImpl.Outbound outbound) {
        outbound.watchdogPrevious(last);
        outbound.watchdogNext(null);
        if (last == null) {
            first = outbound;
        } else {
            last.watchdogNext(outbound);
        }
        last = outbound;
    }

    private void unlink(FlowControlImpl.Outbound outbound) {
        if (outbound.watchdogPrevious() == null) {
            first = outbound.watchdogNext();
        } else {
            outbound.watchdogPrevious().watchdogNext(outbound.watchdogNext());
        }
        if (outbound.watchdogNext() == null) {
            last = outbound.watchdogPrevious();
        } else {
            outbound.watchdogNext().watchdogPrevious(outbound.watchdogPrevious());
        }
        outbound.watchdogPrevious(null);
        outbound.watchdogNext(null);
    }

    private void indexStreams() {
        indexedFallback = true;
        if (streams == null) {
            Map<Integer, FlowControlImpl.Outbound> indexed = new HashMap<>();
            for (FlowControlImpl.Outbound outbound = first; outbound != null; outbound = outbound.watchdogNext()) {
                indexed.put(outbound.streamId(), outbound);
            }
            streams = indexed;
        }
    }

    private enum State {
        ACTIVE, COMPLETED, CANCELLED, EXPIRED
    }

    static final class Fragment {
        private final FlowControlWatchdog owner;
        private final Stream stream;
        private final Consumer<Http2Exception> onTimeout;
        private final AtomicReference<Throwable> terminalFailure;
        private final long started;
        private final CountDownLatch notified = new CountDownLatch(1);
        // All transitions and lazy failure initialization share the native lifecycle gate.
        private State state = State.ACTIVE;
        private Http2Exception failure;

        private Fragment(FlowControlWatchdog owner,
                         Stream stream,
                         long started,
                         AtomicReference<Throwable> terminalFailure,
                         Consumer<Http2Exception> onTimeout) {
            this.owner = owner;
            this.stream = stream;
            this.started = started;
            this.onTimeout = onTimeout;
            this.terminalFailure = terminalFailure;
        }

        void check() {
            finish(false, false);
        }

        void complete() {
            finish(true, false);
        }

        void timedOut() {
            finish(false, true);
        }

        Http2Exception failure() {
            owner.lock.lock();
            try {
                return state == State.EXPIRED ? failure : null;
            } finally {
                owner.lock.unlock();
            }
        }

        void cancel() {
            owner.lock.lock();
            try {
                if (state == State.ACTIVE) {
                    state = State.CANCELLED;
                    stream.fragments.remove(this);
                    LockSupport.unpark(stream.worker);
                }
            } finally {
                owner.lock.unlock();
            }
        }

        private void finish(boolean complete, boolean timedOut) {
            owner.lock.lock();
            try {
                if (state == State.ACTIVE) {
                    if (timedOut || System.nanoTime() - started >= owner.timeoutNanos) {
                        expire();
                    } else if (complete) {
                        state = State.COMPLETED;
                    }
                    if (state != State.ACTIVE) {
                        stream.fragments.remove(this);
                        LockSupport.unpark(stream.worker);
                    }
                }
                if (state == State.EXPIRED) {
                    throw failure;
                }
                if (state == State.CANCELLED) {
                    return;
                }
            } finally {
                owner.lock.unlock();
            }
        }

        private void expire() {
            // Called only while ACTIVE, with owner.lock held. Publish the complete failure before exposing expiry.
            failure = new Http2Exception(Http2ErrorCode.FLOW_CONTROL,
                                         "Flow-control fragment timed out",
                                         new TimeoutException("Flow-control fragment timed out"));
            state = State.EXPIRED;
            terminalFailure.compareAndSet(null, failure);
            owner.expiries.add(this);
            if (stream.pending == null) {
                stream.pending = new ArrayDeque<>();
            }
            stream.pending.addLast(this);
        }

        private void notifyTimeout() {
            // Only the stream worker executes obligations, including expiry won by a synchronous check.
            try {
                onTimeout.accept(failure);
            } catch (Throwable hookFailure) {
                if (hookFailure != failure) {
                    failure.addSuppressed(hookFailure);
                }
            } finally {
                owner.lock.lock();
                try {
                    owner.expiries.remove(this);
                    notified.countDown();
                } finally {
                    owner.lock.unlock();
                }
            }
        }
    }

    static final class Stream {
        private final FlowControlWatchdog owner;
        // A retained native start can precede registration; insertion order does not imply deadline order.
        private final Set<Fragment> fragments = new LinkedHashSet<>();
        private Deque<Fragment> pending;
        private Thread worker;
        private boolean closed;

        Stream(FlowControlWatchdog owner) {
            this.owner = owner;
        }

        void cancel() {
            closed = true;
            for (Fragment fragment : fragments) {
                fragment.state = State.CANCELLED;
            }
            fragments.clear();
            // Won expiries, including the currently executing callback, survive cancellation.
            LockSupport.unpark(worker);
        }

        private void startWorker() {
            // Registration, startup, and rollback are serialized with close and concurrent registrations.
            if (worker == null) {
                Thread candidate = Thread.ofVirtual()
                        .inheritInheritableThreadLocals(false)
                        .name("helidon-http2-flow-control")
                        .unstarted(this::run);
                worker = candidate;
                try {
                    candidate.start();
                } catch (RuntimeException | Error e) {
                    worker = null;
                    throw e;
                }
            }
        }

        private void run() {
            while (true) {
                Fragment notification;
                long remaining = 0;
                owner.lock.lock();
                try {
                    notification = pending == null ? null : pending.pollFirst();
                    if (notification == null && !fragments.isEmpty()) {
                        Fragment fragment = null;
                        long now = System.nanoTime();
                        remaining = Long.MAX_VALUE;
                        for (Fragment candidate : fragments) {
                            long candidateRemaining = owner.timeoutNanos - (now - candidate.started);
                            if (fragment == null || candidateRemaining < remaining) {
                                fragment = candidate;
                                remaining = candidateRemaining;
                            }
                        }
                        if (remaining <= 0) {
                            // Dispatch the first abort promptly instead of allocating every due failure under the lock.
                            fragment.expire();
                            fragments.remove(fragment);
                            notification = pending.pollFirst();
                        }
                    }
                    if (notification == null && closed) {
                        return;
                    }
                } finally {
                    owner.lock.unlock();
                }
                if (notification != null) {
                    notification.notifyTimeout();
                } else {
                    // Unpark permits bridge the unlock/park gap. Close never interrupts an abort hook.
                    Thread.interrupted();
                    if (remaining > 0) {
                        LockSupport.parkNanos(this, remaining);
                    } else {
                        LockSupport.park(this);
                    }
                }
            }
        }
    }
}
