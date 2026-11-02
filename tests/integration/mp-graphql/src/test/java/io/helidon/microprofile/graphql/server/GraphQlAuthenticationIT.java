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

package io.helidon.microprofile.graphql.server;

import java.io.IOException;

import io.helidon.microprofile.config.ConfigCdiExtension;
import io.helidon.microprofile.graphql.server.test.queries.NoopQueriesAndMutations;
import io.helidon.microprofile.graphql.server.test.types.Person;
import io.helidon.microprofile.server.JaxRsCdiExtension;
import io.helidon.microprofile.server.ServerCdiExtension;
import io.helidon.microprofile.tests.junit5.AddBean;
import io.helidon.microprofile.tests.junit5.AddConfig;
import io.helidon.microprofile.tests.junit5.AddExtension;
import io.helidon.microprofile.tests.junit5.DisableDiscovery;
import io.helidon.microprofile.tests.junit5.HelidonTest;

import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.glassfish.jersey.ext.cdi1x.internal.CdiComponentProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@HelidonTest
@DisableDiscovery
@AddExtension(GraphQlCdiExtension.class)
@AddExtension(ServerCdiExtension.class)
@AddExtension(JaxRsCdiExtension.class)
@AddExtension(ConfigCdiExtension.class)
@AddExtension(CdiComponentProvider.class)
@AddBean(NoopQueriesAndMutations.class)
@AddConfig(key = "graphql.permit-all", value = "false")
class GraphQlAuthenticationIT extends AbstractGraphQLEndpointIT {
    @BeforeAll
    static void setup() throws IOException {
        _startupTest(Person.class);
    }

    @Test
    void anonymousRequestsAreRejected() {
        WebTarget target = getGraphQLWebTarget().path("graphql");
        try (Response response = target.queryParam("query", encode("{ __typename }")).request().get()) {
            assertThat(response.getStatus(), is(401));
        }
        try (Response response = target.request().post(Entity.entity("{\"query\":\"{ __typename }\"}",
                                                                    MediaType.APPLICATION_JSON_TYPE))) {
            assertThat(response.getStatus(), is(401));
        }
        try (Response response = target.path("schema.graphql").request().get()) {
            assertThat(response.getStatus(), is(401));
        }
    }
}
