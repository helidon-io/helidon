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

package io.helidon.webserver.staticcontent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StaticContentPathsBenchmarkTest {
    @ParameterizedTest
    @CsvSource({"visible,disk", "visible,gzip", "visible,snapshot",
                "well-known,disk", "well-known,gzip", "well-known,snapshot"})
    void cleanupWaitsForHandlerCompletion(String pathKind, String storage, @TempDir Path tempDir) throws Exception {
        Path root = Files.createDirectory(tempDir.resolve("content"));
        CountDownLatch responseSent = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        CountDownLatch handlerFinished = new CountDownLatch(1);
        var benchmark = new StaticContentPathsBenchmark();
        benchmark.depth = 1;
        benchmark.storage = storage;
        benchmark.pathKind = pathKind;
        try {
            benchmark.setup(root, (chain, _, _) -> {
                try {
                    chain.proceed();
                    responseSent.countDown();
                    if (!releaseHandler.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Test did not release the response handler");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Response handler interrupted", e);
                } finally {
                    handlerFinished.countDown();
                }
            });
            assertThat("The response must arrive while its handler remains blocked",
                       responseSent.await(10, TimeUnit.SECONDS),
                       is(true));

            IOException failure = assertThrows(IOException.class, () -> benchmark.tearDown(0, TimeUnit.NANOSECONDS));
            assertThat("Cleanup must report the unfinished handler", failure.getCause(), instanceOf(TimeoutException.class));
            assertThat("Timed-out cleanup must preserve the fixture root", Files.exists(root), is(true));
            assertThat("Timed-out cleanup must preserve the response file",
                       Files.exists(root.resolve(pathKind.equals("well-known")
                                                         ? ".well-known/visible-0/resource.txt"
                                                         : "visible-0/resource.txt")),
                       is(true));
        } finally {
            releaseHandler.countDown();
            assertThat("The held response handler must finish", handlerFinished.await(10, TimeUnit.SECONDS), is(true));
            if (Files.exists(root)) {
                benchmark.tearDown();
            }
        }
        assertThat("Cleanup must remove fixtures after the handler finishes", Files.exists(root), is(false));
    }
}
