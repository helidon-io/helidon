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
package io.helidon.telemetry.logging.log4j2;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.DefaultConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/** Tests the deadlock in an isolated JVM so a regression cannot strand registration locks in the test runner. */
class Log4jConcurrentStartTest {
    @TempDir
    Path directory;

    @Test
    void concurrentStartsOnOneContextComplete() throws Exception {
        Log4jTestProcess.run(directory, getClass(), List.of());
    }

    public static void main(String[] args) throws Exception {
        var attached = new CountDownLatch(2);
        var logging = (LoggerContext) LogManager.getContext(false);
        logging.setConfiguration(new DefaultConfiguration() {
            @Override
            public void addAppender(Appender appender) {
                super.addAppender(appender);
                if (appender.getName().startsWith("helidon-otel-logging-")) {
                    attached.countDown();
                    await(attached);
                }
            }
        });
        try (var first = new BridgeTestSupport(); var second = new BridgeTestSupport();
             var a = new Log4jLogBridgeProvider().create(first); var b = new Log4jLogBridgeProvider().create(second)) {
            var failure = new AtomicReference<Throwable>();
            var one = Thread.ofPlatform().daemon().name("first-start").start(() -> start(a::start, failure));
            var two = Thread.ofPlatform().daemon().name("second-start").start(() -> start(b::start, failure));
            if (!one.join(Duration.ofSeconds(5)) || !two.join(Duration.ofSeconds(5))) {
                System.err.println("Concurrent registration startup deadlocked");
                Thread.getAllStackTraces().forEach((thread, stack) -> {
                    if (thread.getName().endsWith("-start")) {
                        System.err.println(thread);
                        for (var frame : stack) {
                            System.err.println(frame);
                        }
                    }
                });
                throw new AssertionError("Concurrent registration startup did not finish");
            }
            if (failure.get() != null) {
                throw new AssertionError("Concurrent registration startup failed", failure.get());
            }
            logging.getLogger("shared-context").error("both-started");
            assertThat(first.records.size(), is(1));
            assertThat(second.records.size(), is(1));
        }
    }

    private static void start(Runnable operation, AtomicReference<Throwable> failure) {
        try {
            operation.run();
        } catch (Throwable e) {
            failure.compareAndSet(null, e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Both registrations did not reach attachment");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
