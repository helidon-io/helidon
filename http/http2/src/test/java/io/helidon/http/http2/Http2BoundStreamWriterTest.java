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

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.socket.SocketContext;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@Timeout(15)
class Http2BoundStreamWriterTest {
    @Test
    void validatesBindingAndDataBeforePublication() {
        Fixture fixture = new Fixture();
        assertThrows(IllegalArgumentException.class,
                     () -> fixture.writer.streamWriter(0, fixture.outbound, () -> { }));
        assertThrows(NullPointerException.class,
                     () -> fixture.writer.streamWriter(1, null, () -> { }));
        assertThrows(NullPointerException.class,
                     () -> fixture.writer.streamWriter(1, fixture.outbound, null));
        Publication publication = fixture.publication(() -> { });
        assertThrows(NullPointerException.class, () -> publication.writeHeaders(null, false));
        assertThrows(NullPointerException.class, () -> publication.writeData(null));
        assertThrows(NullPointerException.class, () -> publication.reset(null));
        assertThrows(NullPointerException.class, () -> publication.resetAsync(null, false));
        assertThrows(IllegalArgumentException.class, () -> publication.writeData(data(3, true)));
        assertThrows(IllegalArgumentException.class, () -> publication.writeData(reset(1)));
        verify(fixture.transport, never()).writeNow(any(BufferData.class));
    }

    @Test
    void decoratedOutboundIsUsedAndConditionalResetSkipsPublishedEnd() throws Exception {
        Fixture fixture = new Fixture();
        FlowControl.Outbound decorated = mock(FlowControl.Outbound.class, delegatesTo(fixture.outbound));
        AtomicInteger observed = new AtomicInteger();
        Publication publication = new Publication(fixture.writer, decorated, observed::incrementAndGet);
        publication.writeData(data(1, true));
        verify(decorated).cut(any(Http2FrameData.class));
        verify(decorated).decrementWindowSize(1);
        assertThat(observed.get(), is(1));
        assertThat(publication.resetAsync(Http2ErrorCode.CANCEL, true).toCompletableFuture().get(5, TimeUnit.SECONDS),
                   is(false));
        Http2Exception closed = assertThrows(Http2Exception.class, fixture.outbound::blockTillUpdate);
        assertThat(closed.code(), is(Http2ErrorCode.CANCEL));
        assertThat(assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize), sameInstance(closed));
        assertThat(fixture.types(), is(List.of(Http2FrameType.DATA)));
    }

    @Test
    void conditionalResetClaimsIntentBeforeItReturns() throws Exception {
        Fixture fixture = new Fixture();
        fixture.outbound.resetStreamWindowSize(0);
        Publication publication = fixture.publication(() -> { });
        CompletionStage<Boolean> result = publication.resetAsync(Http2ErrorCode.FLOW_CONTROL, true);
        Http2Exception closed = assertThrows(Http2Exception.class, fixture.outbound::blockTillUpdate);
        assertThat(closed.code(), is(Http2ErrorCode.CANCEL));
        assertThat(assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize), sameInstance(closed));
        assertThrows(Http2Exception.class, () -> publication.writeData(data(1, true)));
        assertThat(result.toCompletableFuture().get(5, TimeUnit.SECONDS), is(true));
        assertThat(fixture.types(), is(List.of(Http2FrameType.RST_STREAM)));
    }

    @Test
    void forcedResetUsesCallerThreadAfterPublishedEnd() throws Exception {
        Fixture fixture = new Fixture();
        Publication publication = fixture.publication(() -> { });
        publication.writeHeaders(headers(), true);
        assertThat(publication.resetAsync(Http2ErrorCode.CANCEL, true).toCompletableFuture().get(5, TimeUnit.SECONDS),
                   is(false));
        AtomicReference<Thread> resetThread = new AtomicReference<>();
        fixture.onWrite = header -> {
            if (header.type() == Http2FrameType.RST_STREAM) {
                resetThread.set(Thread.currentThread());
            }
        };
        assertThat(publication.reset(Http2ErrorCode.CANCEL), is(true));
        assertThat(resetThread.get(), sameInstance(Thread.currentThread()));
        assertThat(publication.reset(Http2ErrorCode.CANCEL), is(false));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void forcedResetSupersedesConditionalFinalWriteWait(boolean asynchronous) throws Exception {
        Fixture fixture = new Fixture();
        CountDownLatch finalEntered = new CountDownLatch(1);
        CountDownLatch releaseFinal = new CountDownLatch(1);
        CountDownLatch resetEntered = new CountDownLatch(1);
        CountDownLatch forceProgress = new CountDownLatch(1);
        AtomicReference<Thread> forcingThread = new AtomicReference<>();
        AtomicReference<Thread> resetThread = new AtomicReference<>();
        fixture.writer.beforeReset = () -> {
            resetEntered.countDown();
            forceProgress.countDown();
        };
        fixture.onWrite = header -> {
            if (header.type() == Http2FrameType.DATA) {
                finalEntered.countDown();
                await(releaseFinal);
            } else if (header.type() == Http2FrameType.RST_STREAM) {
                resetThread.set(Thread.currentThread());
            }
        };
        Publication publication = fixture.publication(() -> { });
        FutureTask<Void> upload = start(() -> {
            publication.writeData(data(1, true));
            return null;
        });
        Future<Boolean> forced = null;
        try {
            await(finalEntered);
            CompletionStage<Boolean> conditional = publication.resetAsync(Http2ErrorCode.PROTOCOL, true);
            if (asynchronous) {
                forcingThread.set(Thread.currentThread());
                forced = publication.resetAsync(Http2ErrorCode.CANCEL, false).toCompletableFuture();
                Http2Exception closed = assertThrows(Http2Exception.class, fixture.outbound::blockTillUpdate);
                assertThat(closed.code(), is(Http2ErrorCode.CANCEL));
                assertThat(assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize),
                           sameInstance(closed));
                await(resetEntered);
            } else {
                forced = start(() -> {
                    forcingThread.set(Thread.currentThread());
                    try {
                        return publication.reset(Http2ErrorCode.CANCEL);
                    } finally {
                        forceProgress.countDown();
                    }
                });
                await(forceProgress);
                assertThat(resetEntered.getCount(), is(0L));
            }
            assertThat(conditional.toCompletableFuture().get(5, TimeUnit.SECONDS), is(false));
            assertThat(releaseFinal.getCount(), is(1L));
            releaseFinal.countDown();
            upload.get(5, TimeUnit.SECONDS);
            assertThat(forced.get(5, TimeUnit.SECONDS), is(true));
            assertThat(fixture.types(), is(List.of(Http2FrameType.DATA, Http2FrameType.RST_STREAM)));
            assertThat(fixture.resetCodes, is(List.of(Http2ErrorCode.CANCEL.code())));
            assertThat(resetThread.get() == forcingThread.get(), is(!asynchronous));
        } finally {
            releaseFinal.countDown();
            publication.close();
            upload.get(5, TimeUnit.SECONDS);
            if (forced != null) {
                forced.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retiredConditionalResetReplacementRemainsAbortable(boolean connectionClose) throws Exception {
        Fixture fixture = new Fixture();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch firstReset = new CountDownLatch(1);
        CountDownLatch replacementReset = new CountDownLatch(1);
        AtomicInteger resetsEntered = new AtomicInteger();
        fixture.writer.beforeReset = () -> {
            if (resetsEntered.incrementAndGet() == 1) {
                firstReset.countDown();
            } else {
                replacementReset.countDown();
            }
        };
        fixture.onWrite = header -> {
            if (header.streamId() == 3) {
                held.countDown();
                await(release);
            }
        };
        FutureTask<Void> holder = start(() -> {
            fixture.writer.writeData(data(3, false), FlowControl.Outbound.NOOP);
            return null;
        });
        Publication publication = fixture.publication(() -> { });
        try {
            await(held);
            CompletionStage<Boolean> conditional = publication.resetAsync(Http2ErrorCode.PROTOCOL, true);
            await(firstReset);
            publication.retire();
            CompletionStage<Boolean> forced = publication.resetAsync(Http2ErrorCode.CANCEL, false);
            await(replacementReset);
            assertThat(conditional.toCompletableFuture().get(5, TimeUnit.SECONDS), is(false));
            if (connectionClose) {
                fixture.writer.connectionClosed();
            } else {
                publication.peerReset();
            }
            assertThat(forced.toCompletableFuture().get(5, TimeUnit.SECONDS), is(false));
            assertThat(release.getCount(), is(1L));
            assertThat(fixture.types(), is(List.of(Http2FrameType.DATA)));
        } finally {
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
            publication.close();
        }
    }

    @Test
    void retiredFailedConditionalResetCannotBeReactivated() throws Exception {
        Fixture fixture = new Fixture();
        AtomicBoolean firstClose = new AtomicBoolean(true);
        IllegalStateException failure = new IllegalStateException("native closure failed");
        FlowControl.Outbound decorated = mock(FlowControl.Outbound.class, delegatesTo(fixture.outbound));
        doAnswer(_ -> {
            if (firstClose.getAndSet(false)) {
                throw failure;
            }
            fixture.outbound.streamClosed();
            return null;
        }).when(decorated).streamClosed();
        Publication publication = new Publication(fixture.writer, decorated, () -> { });
        ExecutionException actual = assertThrows(ExecutionException.class,
                () -> publication.resetAsync(Http2ErrorCode.PROTOCOL, true).toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertThat(actual.getCause(), sameInstance(failure));
        publication.retire();
        assertThat(publication.reset(Http2ErrorCode.CANCEL), is(false));
        assertThat(fixture.types(), is(List.of()));
    }

    @Test
    void observationFailureLeavesFinalPublicationUnfinishedForConditionalReset() throws Exception {
        Fixture fixture = new Fixture();
        AtomicReference<Publication> owner = new AtomicReference<>();
        AtomicReference<CompletionStage<Boolean>> result = new AtomicReference<>();
        IllegalStateException observationFailure = new IllegalStateException("observation failed");
        Publication publication = fixture.publication(() -> {
            result.set(owner.get().resetAsync(Http2ErrorCode.CANCEL, true));
            throw observationFailure;
        });
        owner.set(publication);
        assertThat(assertThrows(IllegalStateException.class, () -> publication.writeData(data(1, true))),
                   sameInstance(observationFailure));
        assertThat(result.get().toCompletableFuture().get(5, TimeUnit.SECONDS), is(true));
        assertThat(fixture.types(), is(List.of(Http2FrameType.DATA, Http2FrameType.RST_STREAM)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closureSettlesConditionalResetWhileSelectedFinalIoRemainsBlocked(boolean peerReset) throws Exception {
        Fixture fixture = new Fixture();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger observed = new AtomicInteger();
        fixture.onWrite = header -> {
            if (header.type() == Http2FrameType.DATA) {
                entered.countDown();
                await(release);
            }
        };
        Publication publication = fixture.publication(observed::incrementAndGet);
        FutureTask<Void> write = start(() -> {
            publication.writeData(data(1, true));
            return null;
        });
        try {
            await(entered);
            CompletionStage<Boolean> reset = publication.resetAsync(Http2ErrorCode.CANCEL, true);
            // Mutating the exposed CompletableFuture copy must not change the core reset outcome.
            reset.toCompletableFuture().complete(true);
            if (peerReset) {
                publication.peerReset();
            } else {
                publication.close();
            }
            assertThat(reset.toCompletableFuture().get(5, TimeUnit.SECONDS), is(false));
            assertThat(observed.get(), is(0));
            release.countDown();
            write.get(5, TimeUnit.SECONDS);
            assertThat(observed.get(), is(1));
            assertThat(fixture.types(), is(List.of(Http2FrameType.DATA)));
        } finally {
            release.countDown();
            write.get(5, TimeUnit.SECONDS);
            publication.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void peerResetInterruptsOwnedUncommittedWorkerAndCompletesWithoutWriterLock(boolean connectionClose) throws Exception {
        Fixture fixture = new Fixture();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch resetEntered = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        fixture.writer.beforeReset = () -> {
            worker.set(Thread.currentThread());
            resetEntered.countDown();
        };
        fixture.onWrite = header -> {
            if (header.streamId() == 3) {
                held.countDown();
                await(release);
            }
        };
        FutureTask<Void> holder = start(() -> {
            fixture.writer.writeData(data(3, false), FlowControl.Outbound.NOOP);
            return null;
        });
        Publication publication = fixture.publication(() -> { });
        try {
            await(held);
            CompletionStage<Boolean> reset = publication.resetAsync(Http2ErrorCode.CANCEL, false);
            AtomicBoolean completionInterrupted = new AtomicBoolean();
            CompletionStage<Boolean> observed = reset.thenApply(published -> {
                completionInterrupted.set(Thread.currentThread().isInterrupted());
                return published;
            });
            await(resetEntered);
            awaitSerializationWait(worker.get());
            if (connectionClose) {
                fixture.writer.connectionClosed();
            } else {
                publication.peerReset();
            }
            assertThat(observed.toCompletableFuture().get(5, TimeUnit.SECONDS), is(false));
            assertThat(worker.get().join(Duration.ofSeconds(5)), is(true));
            assertThat(release.getCount(), is(1L));
            assertThat(fixture.writer.interruptedWait.get(), is(true));
            assertThat(completionInterrupted.get(), is(false));
        } finally {
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
            publication.close();
        }
        assertThat(fixture.types(), is(List.of(Http2FrameType.DATA)));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WindowSize.MAX_WIN_SIZE})
    void deferredResetWorkerBlocksWithoutPolling(int increment) throws Exception {
        Fixture fixture = new Fixture();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch resetEntered = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        AtomicInteger resetAttempts = new AtomicInteger();
        fixture.writer.beforeReset = () -> {
            resetAttempts.incrementAndGet();
            worker.set(Thread.currentThread());
            resetEntered.countDown();
        };
        fixture.onWrite = header -> {
            if (header.streamId() == 3) {
                held.countDown();
                await(release);
            }
        };
        FutureTask<Void> holder = start(() -> {
            fixture.writer.writeData(data(3, false), FlowControl.Outbound.NOOP);
            return null;
        });
        Publication publication = fixture.publication(() -> { });
        Http2ErrorCode code = increment == 0 ? Http2ErrorCode.PROTOCOL : Http2ErrorCode.FLOW_CONTROL;
        try {
            await(held);
            CompletionStage<Boolean> reset = publication.resetAsync(code, true);
            await(resetEntered);
            awaitSerializationWait(worker.get());
            assertThat(resetAttempts.get(), is(1));
            assertThat(release.getCount(), is(1L));
            assertThat(holder.isDone(), is(false));
            assertThat(fixture.types(), is(List.of(Http2FrameType.DATA)));
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
            assertThat(reset.toCompletableFuture().get(5, TimeUnit.SECONDS), is(true));
            assertThat(worker.get().join(Duration.ofSeconds(5)), is(true));
            assertThat(resetAttempts.get(), is(1));
            assertThat(fixture.types(), is(List.of(Http2FrameType.DATA, Http2FrameType.RST_STREAM)));
            assertThat(fixture.resetCodes, is(List.of(code.code())));
        } finally {
            release.countDown();
            publication.close();
            holder.get(5, TimeUnit.SECONDS);
            Thread resetWorker = worker.get();
            if (resetWorker != null) {
                assertThat(resetWorker.join(Duration.ofSeconds(5)), is(true));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void synchronousResetDoesNotBorrowOwnedWorkerInterruption(boolean externalInterrupt) throws Exception {
        Fixture fixture = new Fixture();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch resetEntered = new CountDownLatch(1);
        AtomicReference<Thread> caller = new AtomicReference<>();
        AtomicBoolean callerInterrupted = new AtomicBoolean();
        fixture.writer.beforeReset = () -> {
            caller.set(Thread.currentThread());
            resetEntered.countDown();
        };
        fixture.onWrite = header -> {
            if (header.streamId() == 3) {
                held.countDown();
                await(release);
            }
        };
        FutureTask<Void> holder = start(() -> {
            fixture.writer.writeData(data(3, false), FlowControl.Outbound.NOOP);
            return null;
        });
        Publication publication = fixture.publication(() -> { });
        FutureTask<Boolean> reset = null;
        try {
            await(held);
            reset = start(() -> {
                try {
                    return publication.reset(Http2ErrorCode.CANCEL);
                } finally {
                    callerInterrupted.set(Thread.currentThread().isInterrupted());
                }
            });
            await(resetEntered);
            if (externalInterrupt) {
                caller.get().interrupt();
                FutureTask<Boolean> pending = reset;
                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> pending.get(5, TimeUnit.SECONDS));
                assertThat(failure.getCause(), instanceOf(IllegalStateException.class));
                assertThat(failure.getCause().getCause(), instanceOf(InterruptedException.class));
                assertThat(callerInterrupted.get(), is(true));
            } else {
                publication.close();
                release.countDown();
                assertThat(reset.get(5, TimeUnit.SECONDS), is(false));
                assertThat(callerInterrupted.get(), is(false));
            }
        } finally {
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
            if (reset != null && !reset.isDone()) {
                reset.get(5, TimeUnit.SECONDS);
            }
            publication.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retirementPreservesClaimedResetBehindActiveWriter(boolean onlyIfUnfinished) throws Exception {
        Fixture fixture = new Fixture();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch resetEntered = new CountDownLatch(1);
        fixture.writer.beforeReset = resetEntered::countDown;
        fixture.onWrite = header -> {
            if (header.streamId() == 3) {
                held.countDown();
                await(release);
            }
        };
        FutureTask<Void> holder = start(() -> {
            fixture.writer.writeData(data(3, false), FlowControl.Outbound.NOOP);
            return null;
        });
        Publication publication = fixture.publication(() -> { });
        try {
            await(held);
            CompletionStage<Boolean> reset = publication.resetAsync(Http2ErrorCode.CANCEL, onlyIfUnfinished);
            await(resetEntered);
            publication.retire();
            assertThrows(Http2Exception.class, () -> publication.writeHeaders(headers(), false));
            assertThat(release.getCount(), is(1L));
            release.countDown();
            assertThat(reset.toCompletableFuture().get(5, TimeUnit.SECONDS), is(true));
            assertThat(fixture.types(), is(List.of(Http2FrameType.DATA, Http2FrameType.RST_STREAM)));
        } finally {
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
            publication.close();
        }
    }

    @Test
    void closeDoesNotInterruptCommittedResetIo() throws Exception {
        Fixture fixture = new Fixture();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        fixture.onWrite = header -> {
            if (header.type() == Http2FrameType.RST_STREAM) {
                entered.countDown();
                await(release);
            }
        };
        Publication publication = fixture.publication(() -> { });
        CompletionStage<Boolean> reset = publication.resetAsync(Http2ErrorCode.CANCEL, false);
        try {
            await(entered);
            publication.close();
            release.countDown();
            assertThat(reset.toCompletableFuture().get(5, TimeUnit.SECONDS), is(true));
        } finally {
            release.countDown();
            publication.close();
        }
    }

    @Test
    void reentrantTerminalObservationRunsAfterOutermostUnlock() throws Exception {
        AtomicReference<Publication> publication = new AtomicReference<>();
        AtomicInteger observed = new AtomicInteger();
        AtomicBoolean nested = new AtomicBoolean();
        AtomicBoolean outerWritten = new AtomicBoolean();
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext context, int streamId, Http2FrameHeader header) {
                if (streamId == 3 && nested.compareAndSet(false, true)) {
                    publication.get().writeData(data(1, true));
                    assertThat("observation cannot run inside the outer writer", observed.get(), is(0));
                }
            }
        };
        Fixture fixture = new Fixture(List.of(listener));
        fixture.onWrite = header -> {
            if (header.streamId() == 3) {
                outerWritten.set(true);
            }
        };
        publication.set(fixture.publication(() -> {
            assertThat(outerWritten.get(), is(true));
            // A different thread needs both the publication gate and writer lock; no reflection into either lock.
            awaitResult(start(() -> {
                publication.get().close();
                fixture.writer.writeData(data(5, false), FlowControl.Outbound.NOOP);
                return null;
            }));
            observed.incrementAndGet();
        }));
        fixture.writer.writeData(data(3, false), FlowControl.Outbound.NOOP);
        assertThat(observed.get(), is(1));
        assertThat(fixture.frames.stream().map(Http2FrameHeader::streamId).toList(), is(List.of(1, 3, 5)));
    }

    @Test
    void genuineResetFailureCompletesExceptionallyWithOriginalCause() throws Exception {
        Fixture fixture = new Fixture();
        IllegalStateException failure = new IllegalStateException("reset transport failed");
        fixture.onWrite = _ -> {
            throw failure;
        };
        Publication publication = fixture.publication(() -> { });
        CompletionStage<Boolean> reset = publication.resetAsync(Http2ErrorCode.CANCEL, false);
        ExecutionException thrown = assertThrows(ExecutionException.class,
                () -> reset.toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertThat(thrown.getCause(), sameInstance(failure));
    }

    @Test
    void retiredPendingResetRemainsReachableByConnectionClose() throws Exception {
        Fixture fixture = new Fixture();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch resetEntered = new CountDownLatch(1);
        fixture.writer.beforeReset = resetEntered::countDown;
        fixture.onWrite = _ -> {
            held.countDown();
            await(release);
        };
        FutureTask<Void> holder = start(() -> {
            fixture.writer.writeData(data(3, false), FlowControl.Outbound.NOOP);
            return null;
        });
        Publication publication = fixture.publication(() -> { });
        try {
            await(held);
            CompletionStage<Boolean> reset = publication.resetAsync(Http2ErrorCode.CANCEL, false);
            await(resetEntered);
            publication.retire();
            fixture.writer.connectionClosed();
            assertThat(reset.toCompletableFuture().get(5, TimeUnit.SECONDS), is(false));
            assertThat(fixture.writer.interruptedWait.get(), is(true));
        } finally {
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
        }
        assertThat(fixture.types(), is(List.of(Http2FrameType.DATA)));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 20000})
    void combinedWritePreservesByteCountEndAndControllerIdentity(int length) throws Exception {
        Fixture fixture = new Fixture();
        AtomicInteger observed = new AtomicInteger();
        Publication publication = fixture.publication(observed::incrementAndGet);
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(length, Http2FrameTypes.DATA,
                Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), 1), BufferData.create(new byte[length]));
        assertThrows(IllegalArgumentException.class, () -> publication.bound.writeData(frame, FlowControl.Outbound.NOOP));
        int written = publication.bound.writeHeaders(headers(), 1,
                Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS), frame, fixture.outbound);
        assertThat(written, is(fixture.frames.stream().mapToInt(header -> Http2FrameHeader.LENGTH + header.length()).sum()));
        assertThat(fixture.frames.getFirst().type(), is(Http2FrameType.HEADERS));
        assertThat(fixture.frames.getLast().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
        assertThat(observed.get(), is(1));
        assertThat(fixture.outbound.getRemainingWindowSize(), is(65535 - length));
        assertThat(publication.resetAsync(Http2ErrorCode.CANCEL, true).toCompletableFuture().get(5, TimeUnit.SECONDS),
                   is(false));
    }

    @Test
    void accountingFailureKeepsIdentityAndAllowsRequiredReset() throws Exception {
        Fixture fixture = new Fixture();
        FlowControl.Outbound decorated = mock(FlowControl.Outbound.class, delegatesTo(fixture.outbound));
        AtomicReference<CompletionStage<Boolean>> reset = new AtomicReference<>();
        IllegalStateException failure = new IllegalStateException("accounting failed");
        Publication publication = new Publication(fixture.writer, decorated, () -> { });
        doAnswer(_ -> {
            reset.set(fixture.writer.resetStream(1, Http2ErrorCode.CANCEL, true));
            throw failure;
        }).when(decorated).decrementWindowSize(1);
        assertThat(assertThrows(IllegalStateException.class, () -> publication.writeData(data(1, true))),
                   sameInstance(failure));
        assertThat(reset.get().toCompletableFuture().get(5, TimeUnit.SECONDS), is(true));
        assertThat(fixture.types(), is(List.of(Http2FrameType.RST_STREAM)));
    }

    @Test
    void nativeClosureFailureSettlesResetWithOriginalCause() throws Exception {
        Fixture fixture = new Fixture();
        FlowControl.Outbound decorated = mock(FlowControl.Outbound.class, delegatesTo(fixture.outbound));
        IllegalStateException failure = new IllegalStateException("native closure failed");
        Publication publication = new Publication(fixture.writer, decorated, () -> { });
        doAnswer(_ -> {
            fixture.outbound.streamClosed();
            throw failure;
        }).when(decorated).streamClosed();
        CompletionStage<Boolean> reset = publication.resetAsync(Http2ErrorCode.CANCEL, false);
        ExecutionException thrown = assertThrows(ExecutionException.class,
                () -> reset.toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertThat(thrown.getCause(), sameInstance(failure));
        assertThat(fixture.types(), is(List.of()));
    }

    @Test
    void synchronousSuppressionThrowsCancelAndPublishesNothing() {
        Fixture fixture = new Fixture();
        Publication publication = fixture.publication(() -> { });
        publication.peerReset();
        Http2Exception failure = assertThrows(Http2Exception.class, () -> publication.bound.write(reset(1)));
        assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
        assertThat(fixture.types(), is(List.of()));
    }

    @Test
    void reentrantRejectionDoesNotSettleOuterFinalAttempt() throws Exception {
        AtomicReference<Publication> publication = new AtomicReference<>();
        AtomicReference<CompletionStage<Boolean>> reset = new AtomicReference<>();
        AtomicInteger observed = new AtomicInteger();
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext context, int streamId, Http2FrameHeader header) {
                if (streamId == 1 && header.type() == Http2FrameType.DATA) {
                    assertThrows(Http2Exception.class, () -> publication.get().writeData(data(1, true)));
                    reset.set(publication.get().resetAsync(Http2ErrorCode.CANCEL, true));
                    assertThat(reset.get().toCompletableFuture().isDone(), is(false));
                }
            }
        };
        Fixture fixture = new Fixture(List.of(listener));
        publication.set(fixture.publication(observed::incrementAndGet));
        publication.get().writeData(data(1, true));
        assertThat(reset.get().toCompletableFuture().get(5, TimeUnit.SECONDS), is(false));
        assertThat(observed.get(), is(1));
        assertThat(fixture.types(), is(List.of(Http2FrameType.DATA)));
        Http2Exception closed = assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize);
        assertThat(closed.code(), is(Http2ErrorCode.CANCEL));
        assertThat(assertThrows(Http2Exception.class, fixture.outbound::blockTillUpdate), sameInstance(closed));
    }

    @Test
    void queuedObservationFailureDoesNotMaskOuterTransportFailure() {
        AtomicReference<Publication> publication = new AtomicReference<>();
        IllegalStateException transportFailure = new IllegalStateException("outer transport failed");
        IllegalArgumentException observationFailure = new IllegalArgumentException("nested observer failed");
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frameHeader(SocketContext context, int streamId, Http2FrameHeader header) {
                if (streamId == 3) {
                    publication.get().writeData(data(1, true));
                }
            }
        };
        Fixture fixture = new Fixture(List.of(listener));
        publication.set(fixture.publication(() -> {
            throw observationFailure;
        }));
        fixture.onWrite = header -> {
            if (header.streamId() == 3) {
                throw transportFailure;
            }
        };
        assertThat(assertThrows(IllegalStateException.class,
                () -> fixture.writer.writeData(data(3, false), FlowControl.Outbound.NOOP)), sameInstance(transportFailure));
        assertThat(List.of(transportFailure.getSuppressed()), is(List.of(observationFailure)));
    }

    @Test
    void nativeCreditWaitIsCancelledBeforeResetSerialization() throws Exception {
        Fixture fixture = new Fixture();
        fixture.outbound.resetStreamWindowSize(0);
        FlowControl.Outbound decorated = mock(FlowControl.Outbound.class, delegatesTo(fixture.outbound));
        CountDownLatch waiting = new CountDownLatch(1);
        doAnswer(_ -> {
            waiting.countDown();
            fixture.outbound.blockTillUpdate();
            return null;
        }).when(decorated).blockTillUpdate();
        Publication publication = new Publication(fixture.writer, decorated, () -> { });
        FutureTask<Void> write = start(() -> {
            publication.writeData(data(1, true));
            return null;
        });
        await(waiting);
        CompletionStage<Boolean> reset = publication.resetAsync(Http2ErrorCode.CANCEL, false);
        ExecutionException failure = assertThrows(ExecutionException.class, () -> write.get(5, TimeUnit.SECONDS));
        assertThat(failure.getCause(), instanceOf(Http2Exception.class));
        assertThat(((Http2Exception) failure.getCause()).code(), is(Http2ErrorCode.CANCEL));
        assertThat(assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize),
                   sameInstance(failure.getCause()));
        assertThat(reset.toCompletableFuture().get(5, TimeUnit.SECONDS), is(true));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeClosedControllerPreservesFailureIdentityThroughBoundWriter(boolean closeThroughWriter) {
        Fixture fixture = new Fixture();
        AtomicInteger observed = new AtomicInteger();
        Publication publication = fixture.publication(observed::incrementAndGet);
        if (closeThroughWriter) {
            publication.close();
        } else {
            fixture.outbound.streamClosed();
        }
        Http2Exception failure = assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize);
        assertThat(failure.code(), is(Http2ErrorCode.CANCEL));
        assertThat(assertThrows(Http2Exception.class, () -> publication.writeData(data(1, true))), sameInstance(failure));
        assertThat(assertThrows(Http2Exception.class, fixture.outbound::blockTillUpdate), sameInstance(failure));
        if (closeThroughWriter) {
            assertThat(assertThrows(Http2Exception.class, () -> publication.writeHeaders(headers(), true)),
                       sameInstance(failure));
        }
        assertThat(observed.get(), is(0));
        assertThat(fixture.types(), is(List.of()));
        publication.close();
    }

    @Test
    void nativePartialCreditPreservesRemainderAndFinalObservation() {
        List<byte[]> payloads = new CopyOnWriteArrayList<>();
        Http2FrameListener listener = new Http2FrameListener() {
            @Override
            public void frame(SocketContext context, int streamId, BufferData data) {
                payloads.add(data.copy().readBytes());
            }
        };
        Fixture fixture = new Fixture(List.of(listener));
        fixture.outbound.resetStreamWindowSize(1);
        AtomicInteger observed = new AtomicInteger();
        Publication publication = fixture.publication(observed::incrementAndGet);
        fixture.onWrite = header -> {
            if (fixture.frames.size() == 1) {
                assertThat(header.flags(Http2FrameTypes.DATA).endOfStream(), is(false));
                assertThat(observed.get(), is(0));
                fixture.outbound.incrementStreamWindowSize(2);
            }
        };
        Http2FrameData frame = new Http2FrameData(Http2FrameHeader.create(3, Http2FrameTypes.DATA,
                Http2Flag.DataFlags.create(Http2Flag.END_OF_STREAM), 1), BufferData.create(new byte[] {1, 2, 3}));
        publication.writeData(frame);
        assertThat(fixture.types(), is(List.of(Http2FrameType.DATA, Http2FrameType.DATA)));
        assertThat(fixture.frames.stream().map(Http2FrameHeader::length).toList(), is(List.of(1, 2)));
        assertThat(payloads.size(), is(2));
        assertThat(payloads.getFirst(), is(new byte[] {1}));
        assertThat(payloads.getLast(), is(new byte[] {2, 3}));
        assertThat(fixture.frames.getLast().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
        assertThat(observed.get(), is(1));
        assertThat(fixture.outbound.getRemainingWindowSize(), is(0));
        assertThat(fixture.connection.createStreamFlowControl(3, 65535, 16384).outbound().getRemainingWindowSize(),
                   is(65532));
        publication.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void genuineDataCancelKeepsIdentityAfterNativeClosure(boolean accountingFailure) {
        Fixture fixture = new Fixture();
        FlowControl.Outbound decorated = mock(FlowControl.Outbound.class, delegatesTo(fixture.outbound));
        AtomicInteger observed = new AtomicInteger();
        Publication publication = new Publication(fixture.writer, decorated, observed::incrementAndGet);
        Http2Exception failure = new Http2Exception(Http2ErrorCode.CANCEL, "genuine publication failure");
        if (accountingFailure) {
            doAnswer(_ -> {
                fixture.outbound.streamClosed();
                throw failure;
            }).when(decorated).decrementWindowSize(1);
        } else {
            fixture.onWrite = _ -> {
                fixture.outbound.streamClosed();
                throw failure;
            };
        }
        assertThat(assertThrows(Http2Exception.class, () -> publication.writeData(data(1, true))), sameInstance(failure));
        Http2Exception nativeFailure = assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize);
        assertThat(nativeFailure.code(), is(Http2ErrorCode.CANCEL));
        assertThat(nativeFailure == failure, is(false));
        assertThat(assertThrows(Http2Exception.class, fixture.outbound::blockTillUpdate), sameInstance(nativeFailure));
        assertThat(observed.get(), is(0));
        assertThat(fixture.types(), is(accountingFailure ? List.of() : List.of(Http2FrameType.DATA)));
        publication.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectedPublicationPreservesFailureDuringNativeClosure(boolean headers) throws Exception {
        Fixture fixture = new Fixture();
        FlowControl.Outbound decorated = mock(FlowControl.Outbound.class, delegatesTo(fixture.outbound));
        CountDownLatch closureEntered = new CountDownLatch(1);
        CountDownLatch releaseClosure = new CountDownLatch(1);
        AtomicBoolean firstClosure = new AtomicBoolean(true);
        doAnswer(_ -> {
            if (firstClosure.compareAndSet(true, false)) {
                closureEntered.countDown();
                await(releaseClosure);
            }
            fixture.outbound.streamClosed();
            return null;
        }).when(decorated).streamClosed();
        Publication publication = new Publication(fixture.writer, decorated, () -> { });
        FutureTask<Void> closure = start(() -> {
            publication.peerReset();
            return null;
        });
        try {
            await(closureEntered);
            Http2Exception rejection = assertThrows(Http2Exception.class, () -> {
                if (headers) {
                    publication.writeHeaders(headers(), true);
                } else {
                    publication.writeData(data(1, true));
                }
            });
            releaseClosure.countDown();
            closure.get(5, TimeUnit.SECONDS);
            Http2Exception nativeFailure = assertThrows(Http2Exception.class, fixture.outbound::getRemainingWindowSize);
            assertThat(rejection, sameInstance(nativeFailure));
            assertThat(fixture.types(), is(List.of()));
        } finally {
            releaseClosure.countDown();
            closure.get(5, TimeUnit.SECONDS);
        }
    }

    private static void awaitSerializationWait(Thread worker) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (worker.getState() != Thread.State.WAITING && worker.isAlive() && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(1);
        }
        assertThat("reset serialization must wait without a polling timeout", worker.getState(), is(Thread.State.WAITING));
    }

    private static Http2Headers headers() {
        return Http2Headers.create(WritableHeaders.create()).status(Status.OK_200);
    }

    private static Http2FrameData data(int streamId, boolean end) {
        return new Http2FrameData(Http2FrameHeader.create(1, Http2FrameTypes.DATA,
                Http2Flag.DataFlags.create(end ? Http2Flag.END_OF_STREAM : 0), streamId),
                                  BufferData.create(new byte[] {42}));
    }

    private static Http2FrameData reset(int streamId) {
        return new Http2RstStream(Http2ErrorCode.CANCEL)
                .toFrameData(Http2Settings.create(), streamId, Http2Flag.NoFlags.create());
    }

    private static <T> FutureTask<T> start(Callable<T> action) {
        FutureTask<T> task = new FutureTask<>(action);
        Thread.ofVirtual().start(task);
        return task;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS), is(true));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private static void awaitResult(Future<?> task) {
        try {
            task.get(5, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static final class Publication {
        private final ObservedWriter connection;
        private final FlowControl.Outbound outbound;
        private final Http2StreamWriter bound;

        private Publication(ObservedWriter connection, FlowControl.Outbound outbound, Runnable observer) {
            this.connection = connection;
            this.outbound = outbound;
            this.bound = connection.streamWriter(1, outbound, observer);
        }

        private void writeData(Http2FrameData frame) {
            bound.writeData(frame, outbound);
        }

        private void writeHeaders(Http2Headers headers, boolean end) {
            bound.writeHeaders(headers, 1, Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS
                    | (end ? Http2Flag.END_OF_STREAM : 0)), outbound);
        }

        private boolean reset(Http2ErrorCode code) {
            Objects.requireNonNull(code);
            try {
                bound.write(new Http2RstStream(code)
                        .toFrameData(Http2Settings.create(), 1, Http2Flag.NoFlags.create()));
                return true;
            } catch (Http2Exception failure) {
                if (failure.code() == Http2ErrorCode.CANCEL) {
                    return false;
                }
                throw failure;
            }
        }

        private CompletionStage<Boolean> resetAsync(Http2ErrorCode code, boolean onlyIfUnfinished) {
            return connection.resetStream(1, code, onlyIfUnfinished);
        }

        private void peerReset() {
            connection.closeStream(1, true);
        }

        private void close() {
            connection.closeStream(1, true);
        }

        private void retire() {
            connection.closeStream(1, false);
        }
    }

    private static final class Fixture {
        private final DataWriter transport = mock(DataWriter.class);
        private final ConnectionFlowControl connection = ConnectionFlowControl.clientBuilder((_, _) -> { })
                .blockTimeout(Duration.ofDays(1)).build();
        private final ObservedWriter writer;
        private final FlowControl.Outbound outbound;
        private final List<Http2FrameHeader> frames = new CopyOnWriteArrayList<>();
        private final List<Integer> resetCodes = new CopyOnWriteArrayList<>();
        private volatile Consumer<Http2FrameHeader> onWrite = _ -> { };

        private Fixture() {
            this(List.of());
        }

        private Fixture(List<Http2FrameListener> listeners) {
            writer = new ObservedWriter(transport, listeners);
            outbound = connection.createStreamFlowControl(1, 65535, 16384).outbound();
            doAnswer(invocation -> {
                BufferData bytes = invocation.getArgument(0);
                while (bytes.available() > 0) {
                    Http2FrameHeader header = Http2FrameHeader.create(bytes);
                    if (header.type() == Http2FrameType.RST_STREAM) {
                        resetCodes.add(bytes.readInt32());
                    } else {
                        bytes.skip(header.length());
                    }
                    frames.add(header);
                    onWrite.accept(header);
                }
                return null;
            }).when(transport).writeNow(any(BufferData.class));
        }

        private Publication publication(Runnable observation) {
            return new Publication(writer, outbound, observation);
        }

        private List<Http2FrameType> types() {
            return frames.stream().map(Http2FrameHeader::type).toList();
        }
    }

    private static final class ObservedWriter extends Http2ConnectionWriter {
        private final AtomicBoolean interruptedWait = new AtomicBoolean();
        private volatile Runnable beforeReset = () -> { };

        private ObservedWriter(DataWriter transport, List<Http2FrameListener> listeners) {
            super(mock(SocketContext.class), transport, listeners);
        }

        @Override
        void writeResetGuarded(Http2FrameData frame, Runnable beforeWrite) {
            beforeReset.run();
            try {
                super.writeResetGuarded(frame, beforeWrite);
            } catch (IllegalStateException failure) {
                if (failure.getCause() instanceof InterruptedException) {
                    interruptedWait.set(true);
                }
                throw failure;
            }
        }
    }
}
