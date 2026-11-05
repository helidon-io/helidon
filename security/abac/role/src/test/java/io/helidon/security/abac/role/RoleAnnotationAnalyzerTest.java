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

package io.helidon.security.abac.role;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import io.helidon.security.providers.common.spi.AnnotationAnalyzer.AnalyzerResponse;
import io.helidon.security.providers.common.spi.AnnotationAnalyzer.Flag;

import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class RoleAnnotationAnalyzerTest {
    private final RoleAnnotationAnalyzer analyzer = new RoleAnnotationAnalyzer();

    @Test
    void applicationResponsesHaveNoParent() {
        AnalyzerResponse unannotated = analyzer.analyze(UnannotatedResource.class);
        assertThat(unannotated.authenticationResponse(), is(Flag.ABSTAIN));
        assertThat(unannotated.authorizationResponse(), is(Flag.ABSTAIN));
        assertThat(unannotated.parent(), is(Optional.empty()));

        AnalyzerResponse permitAll = analyzer.analyze(PublicResource.class);
        assertThat(permitAll.authenticationResponse(), is(Flag.OPTIONAL));
        assertThat(permitAll.authorizationResponse(), is(Flag.OPTIONAL));
        assertThat(permitAll.parent(), is(Optional.empty()));
    }

    @Test
    void abstainsForClassesWithoutRoleAnnotations() {
        AnalyzerResponse parent = analyzer.analyze(PublicResource.class);

        for (AnalyzerResponse response : List.of(analyzer.analyze(UnannotatedResource.class, parent),
                                                analyzer.analyze(UnannotatedResource.class, List.of(), parent))) {
            assertThat(response.authenticationResponse(), is(Flag.ABSTAIN));
            assertThat(response.authorizationResponse(), is(Flag.ABSTAIN));
            assertThat(response.parent(), is(Optional.of(parent)));
        }
    }

    @Test
    void abstainsForMethodsWithoutRoleAnnotations() throws NoSuchMethodException {
        AnalyzerResponse parent = analyzer.analyze(PublicResource.class);
        Method method = PublicResource.class.getMethod("unannotated");

        for (AnalyzerResponse response : List.of(analyzer.analyze(method, parent),
                                                analyzer.analyze(method, List.of(), parent))) {
            assertThat(response.authenticationResponse(), is(Flag.ABSTAIN));
            assertThat(response.authorizationResponse(), is(Flag.ABSTAIN));
            assertThat(response.parent(), is(Optional.of(parent)));
        }
    }

    @Test
    void explicitPermitAllOverridesRequiredParent() throws NoSuchMethodException {
        AnalyzerResponse parent = AnalyzerResponse.builder()
                .authenticationResponse(Flag.REQUIRED)
                .authorizeResponse(Flag.REQUIRED)
                .build();
        Method method = PublicResource.class.getMethod("publicMethod");

        for (AnalyzerResponse response : List.of(analyzer.analyze(method, parent),
                                                analyzer.analyze(method, Arrays.asList(method.getAnnotations()), parent))) {
            assertThat(response.authenticationResponse(), is(Flag.OPTIONAL));
            assertThat(response.authorizationResponse(), is(Flag.OPTIONAL));
            assertThat(response.parent(), is(Optional.of(parent)));
        }
    }

    @Test
    void explicitRolesRequireAuthentication() throws NoSuchMethodException {
        AnalyzerResponse parent = analyzer.analyze(PublicResource.class);
        Method method = PublicResource.class.getMethod("restricted");

        for (AnalyzerResponse response : List.of(analyzer.analyze(method, parent),
                                                analyzer.analyze(method, Arrays.asList(method.getAnnotations()), parent))) {
            assertThat(response.authenticationResponse(), is(Flag.REQUIRED));
            assertThat(response.parent(), is(Optional.of(parent)));
        }
    }

    @PermitAll
    private static class PublicResource {
        public void unannotated() {
        }

        @PermitAll
        public void publicMethod() {
        }

        @RolesAllowed("admin")
        public void restricted() {
        }
    }

    private static class UnannotatedResource {
    }
}
