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
package io.helidon.microprofile.tests.testing.junit5;

import java.util.ArrayList;
import java.util.List;

import io.helidon.microprofile.testing.DisableDiscovery;
import io.helidon.microprofile.testing.junit5.HelidonTest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestInstancePostProcessor;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.platform.testkit.engine.EngineExecutionResults;
import org.junit.platform.testkit.engine.EngineTestKit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
import static org.junit.platform.testkit.engine.EventConditions.finishedWithFailure;
import static org.junit.platform.testkit.engine.TestExecutionResultConditions.instanceOf;
import static org.junit.platform.testkit.engine.TestExecutionResultConditions.message;

/**
 * Verifies that test proxies release their JUnit context at class teardown.
 */
@Execution(ExecutionMode.SAME_THREAD)
class TestContextRelease {
    // Keep every JUnit test instance reachable after the engine closes its stores.
    private static final List<BaseTest> INSTANCES = new ArrayList<>();

    @BeforeEach
    void reset() {
        INSTANCES.clear();
    }

    @Test
    void defaultLifecycleReleasesContext() {
        var result = runTestClass(DefaultLifecycleTest.class);
        result.testEvents().assertStatistics(stats -> stats.started(3).succeeded(3).failed(0));
        assertReleased(1);
    }

    @Test
    void perMethodLifecycleReleasesEveryContext() {
        var result = runTestClass(PerMethodLifecycleTest.class);
        result.testEvents().assertStatistics(stats -> stats.started(3).succeeded(3).failed(0));
        assertReleased(3);
    }

    @Test
    void setupFailureReleasesContext() {
        var result = runTestClass(SetupFailureTest.class);
        result.testEvents().assertStatistics(stats -> stats.started(1).succeeded(0).failed(1));
        result.testEvents().failed().assertEventsMatchExactly(
                finishedWithFailure(instanceOf(IllegalStateException.class), message("test setup failed")));
        assertReleased(1);
    }

    private static EngineExecutionResults runTestClass(Class<?> testClass) {
        var result = EngineTestKit.engine("junit-jupiter")
                .configurationParameter("ContextReleaseTest", "true")
                .configurationParameter("junit.jupiter.execution.parallel.enabled", "false")
                .selectors(selectClass(testClass))
                .execute();
        result.containerEvents().assertStatistics(stats -> stats.failed(0));
        return result;
    }

    private static void assertReleased(int expectedInstances) {
        assertThat("JUnit test instances", INSTANCES, hasSize(expectedInstances));
        for (var instance : INSTANCES) {
            var error = assertThrows(IllegalStateException.class, instance::invoke);
            assertThat(error.getMessage(), is("ExtensionContext is closed"));
        }
    }

    static class TestInstanceRecorder implements TestInstancePostProcessor {
        @Override
        public void postProcessTestInstance(Object testInstance, ExtensionContext context) {
            INSTANCES.add((BaseTest) testInstance);
        }
    }

    @HelidonTest
    @DisableDiscovery
    @ExtendWith(TestInstanceRecorder.class)
    static class BaseTest {
        void invoke() {
        }
    }

    // Final test methods run without resolving a CDI delegate.
    @EnabledIfParameter(key = "ContextReleaseTest", value = "true")
    static class DefaultLifecycleTest extends BaseTest {
        @Test
        final void testMethod() {
        }

        @ParameterizedTest
        @ValueSource(ints = {1, 2})
        final void parameterizedTestMethod(int ignored) {
        }
    }

    @EnabledIfParameter(key = "ContextReleaseTest", value = "true")
    @TestInstance(TestInstance.Lifecycle.PER_METHOD)
    static class PerMethodLifecycleTest extends DefaultLifecycleTest {
    }

    @EnabledIfParameter(key = "ContextReleaseTest", value = "true")
    static class SetupFailureTest extends BaseTest {
        @BeforeEach
        final void failSetup() {
            throw new IllegalStateException("test setup failed");
        }

        @Test
        final void notReached() {
            throw new AssertionError("setup should have failed");
        }
    }
}
