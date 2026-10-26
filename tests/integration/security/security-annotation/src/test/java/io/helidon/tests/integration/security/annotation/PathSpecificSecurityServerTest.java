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

package io.helidon.tests.integration.security.annotation;

import java.util.List;

import io.helidon.microprofile.server.Server;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class PathSpecificSecurityServerTest {
    @Test
    void publicPathDoesNotExposePrivatePath() {
        Server server = Server.create().start();
        try (Client client = ClientBuilder.newClient()) {
            PathSpecificSecurityResource.resetSecretAccesses();
            WebTarget target = client.target("http://localhost:" + server.port());
            int unmatched = getStatus(target, "/path-specific/unmatched/prime");
            int publicPath = getStatus(target, "/path-specific/public/prime");
            int privatePath = getStatus(target, "/path-specific/private/secret");

            assertThat(List.of(unmatched, publicPath, privatePath, PathSpecificSecurityResource.secretAccesses()),
                       is(List.of(401, 200, 401, 0)));
        } finally {
            server.stop();
        }
    }

    private static int getStatus(WebTarget target, String path) {
        try (Response response = target.path(path).request().get()) {
            return response.getStatus();
        }
    }
}
