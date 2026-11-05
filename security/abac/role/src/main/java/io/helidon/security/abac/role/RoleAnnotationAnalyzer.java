/*
 * Copyright (c) 2019, 2026 Oracle and/or its affiliates.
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
package io.helidon.security.abac.role;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import io.helidon.common.Prioritized;
import io.helidon.security.providers.common.spi.AnnotationAnalyzer;

import jakarta.annotation.Priority;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;

/**
 * Implementation of {@link AnnotationAnalyzer} which checks for {@link PermitAll} annotation if
 * authentication is needed or not.
 */
@Priority(Prioritized.DEFAULT_PRIORITY)
public class RoleAnnotationAnalyzer implements AnnotationAnalyzer {

    @Override
    public boolean supportsExpandedEndpointAnalysis() {
        return true;
    }

    @Override
    public boolean supportsFilteredClassAnalysis() {
        return true;
    }

    @Override
    public AnalyzerResponse analyze(Class<?> maybeAnnotated) {
        return analyze(Arrays.asList(maybeAnnotated.getAnnotations()), AnalyzerResponse.builder());
    }

    @Override
    public AnalyzerResponse analyze(Class<?> maybeAnnotated, AnalyzerResponse previousResponse) {
        return analyze(Arrays.asList(maybeAnnotated.getAnnotations()), AnalyzerResponse.builder(previousResponse));
    }

    @Override
    public AnalyzerResponse analyze(Method maybeAnnotated, AnalyzerResponse previousResponse) {
        return analyze(Arrays.asList(maybeAnnotated.getAnnotations()), AnalyzerResponse.builder(previousResponse));
    }

    @Override
    public AnalyzerResponse analyze(Class<?> maybeAnnotated,
                                    List<Annotation> annotations,
                                    AnalyzerResponse previousResponse) {
        Objects.requireNonNull(maybeAnnotated);
        Objects.requireNonNull(annotations);
        Objects.requireNonNull(previousResponse);
        return analyze(annotations, AnalyzerResponse.builder(previousResponse));
    }

    @Override
    public AnalyzerResponse analyze(Method maybeAnnotated,
                                    List<Annotation> annotations,
                                    AnalyzerResponse previousResponse) {
        Objects.requireNonNull(maybeAnnotated);
        Objects.requireNonNull(annotations);
        Objects.requireNonNull(previousResponse);
        return analyze(annotations, AnalyzerResponse.builder(previousResponse));
    }

    private static AnalyzerResponse analyze(List<Annotation> annotations, AnalyzerResponse.Builder response) {
        if (hasAnnotation(annotations, PermitAll.class)) {
            return response
                    .authenticationResponse(Flag.OPTIONAL)
                    .authorizeResponse(Flag.OPTIONAL)
                    .build();
        }

        if (hasAnnotation(annotations, RolesAllowed.class)
                || hasAnnotation(annotations, RoleValidator.Roles.class)
                || hasAnnotation(annotations, RoleValidator.RolesContainer.class)) {
            return response
                    .authenticationResponse(Flag.REQUIRED)
                    .build();
        }

        // Only annotations at this scope contribute flags; the builder retains any parent.
        return response.build();
    }

    private static boolean hasAnnotation(List<Annotation> annotations, Class<? extends Annotation> type) {
        return annotations.stream().anyMatch(type::isInstance);
    }
}
