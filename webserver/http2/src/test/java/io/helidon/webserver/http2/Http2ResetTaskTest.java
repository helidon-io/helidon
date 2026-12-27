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

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;

import io.helidon.http.http2.Http2StreamState;
import io.helidon.webserver.http2.spi.Http2ResetTask;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Http2ResetTaskTest {
    @Test
    void resetOwnershipContinuesWhenCleanupExecutorRejects() throws Exception {
        var nativeReset = new CompletableFuture<Boolean>();
        var rejection = new RejectedExecutionException("retirement helper rejected task");
        var failureSignal = new CompletableFuture<Throwable>();
        var combined = Http2ResetTask.run(nativeReset,
                                          ignored -> { throw rejection; },
                                          () -> { throw new AssertionError("rejected cleanup ran"); },
                                          failureSignal::complete).toCompletableFuture();

        assertThat(failureSignal.get(), sameInstance(rejection));
        assertThat(combined.isDone(), is(false));
        nativeReset.complete(true);
        ExecutionException failure = assertThrows(ExecutionException.class, combined::get);
        assertThat(failure.getCause(), sameInstance(rejection));
    }

    @Test
    void resetOwnershipContinuesUntilNativeResetSettlesWhenCleanupThrows() throws Exception {
        var nativeReset = new CompletableFuture<Boolean>();
        var cleanupFailure = new IllegalStateException("inbound credit cleanup failed");
        var resetFailure = new IllegalStateException("native reset failed");
        var failureSignal = new CompletableFuture<Throwable>();
        var combined = Http2ResetTask.run(nativeReset,
                                          Runnable::run,
                                          () -> { throw cleanupFailure; },
                                          failureSignal::complete).toCompletableFuture();

        assertThat(failureSignal.get(), sameInstance(cleanupFailure));
        assertThat(combined.isDone(), is(false));
        nativeReset.completeExceptionally(resetFailure);
        ExecutionException failure = assertThrows(ExecutionException.class, combined::get);
        assertThat(failure.getCause(), sameInstance(cleanupFailure));
        assertThat(cleanupFailure.getSuppressed()[0], sameInstance(resetFailure));
    }

    @Test
    void streamClosureAbsorbsLaterHalfCloseNotifications() {
        var open = Http2StreamState.OPEN;
        var local = Http2StreamState.HALF_CLOSED_LOCAL;
        var remote = Http2StreamState.HALF_CLOSED_REMOTE;
        var closed = Http2StreamState.CLOSED;

        assertThat(Http2ServerStream.mergeSubProtocolState(local, remote), is(closed));
        assertThat(Http2ServerStream.mergeSubProtocolState(remote, local), is(closed));
        assertThat(Http2ServerStream.mergeSubProtocolState(local, open), is(local));
        assertThat(Http2ServerStream.mergeSubProtocolState(remote, open), is(remote));
        assertThat(Http2ServerStream.mergeSubProtocolState(closed, open), is(closed));
    }
}
