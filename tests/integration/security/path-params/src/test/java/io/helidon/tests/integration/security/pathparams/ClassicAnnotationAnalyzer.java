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

package io.helidon.tests.integration.security.pathparams;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import io.helidon.security.providers.common.spi.AnnotationAnalyzer;

/**
 * Records the callbacks to a classic resource analyzer.
 */
public class ClassicAnnotationAnalyzer implements AnnotationAnalyzer {
    private static final List<String> EVENTS = new CopyOnWriteArrayList<>();

    static void reset() {
        EVENTS.clear();
    }

    static List<String> events() {
        return List.copyOf(EVENTS);
    }

    @Override
    public AnalyzerResponse analyze(Class<?> applicationClass) {
        return AnalyzerResponse.abstain();
    }

    @Override
    public AnalyzerResponse analyze(Class<?> resourceClass, AnalyzerResponse previousResponse) {
        if (resourceClass.equals(ClassicSecurityContract.class)
                || resourceClass.equals(ClassicSecurityResource.class)) {
            EVENTS.add("class:" + resourceClass.getSimpleName());
        }
        return AnalyzerResponse.abstain(previousResponse);
    }

    @Override
    public AnalyzerResponse analyze(Method method, AnalyzerResponse previousResponse) {
        Class<?> declaringClass = method.getDeclaringClass();
        if (declaringClass.equals(ClassicSecurityContract.class)
                || declaringClass.equals(ClassicSecurityResource.class)) {
            EVENTS.add("method:" + declaringClass.getSimpleName() + "." + method.getName());
        }
        return AnalyzerResponse.abstain(previousResponse);
    }

    /**
     * Records expanded analysis callbacks for endpoints sharing a definition class.
     */
    public static class ExpandedClassCacheAnalyzer implements AnnotationAnalyzer {
        private static final List<String> EVENTS = new CopyOnWriteArrayList<>();

        static void reset() {
            EVENTS.clear();
        }

        static List<String> events() {
            return List.copyOf(EVENTS);
        }

        @Override
        public boolean supportsExpandedEndpointAnalysis() {
            return true;
        }

        @Override
        public AnalyzerResponse analyze(Class<?> applicationClass) {
            return AnalyzerResponse.abstain();
        }

        @Override
        public AnalyzerResponse analyze(Class<?> resourceClass, List<Annotation> annotations,
                                        AnalyzerResponse previousResponse) {
            if (resourceClass.equals(ClassicSecurityContract.class)) {
                EVENTS.add("class:" + resourceClass.getSimpleName());
            }
            return AnalyzerResponse.abstain(previousResponse);
        }

        @Override
        public AnalyzerResponse analyze(Method method, List<Annotation> annotations,
                                        AnalyzerResponse previousResponse) {
            if (method.getDeclaringClass().equals(ClassicSecurityContract.class)) {
                EVENTS.add("method:" + method.getDeclaringClass().getSimpleName() + "." + method.getName());
            }
            return AnalyzerResponse.abstain(previousResponse);
        }
    }
}
