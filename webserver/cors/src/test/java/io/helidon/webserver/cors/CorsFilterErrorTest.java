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

package io.helidon.webserver.cors;

import io.helidon.http.HeaderNames;
import io.helidon.http.Method;
import io.helidon.http.NotFoundException;
import io.helidon.http.Status;
import io.helidon.webclient.http1.Http1Client;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpRouting;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

class CorsFilterErrorTest {
    @Test
    void downstreamFilterNotFoundPreservesStatusAndCorsOrigin() {
        var config = CorsConfig.builder().addDefaults(false)
                .addPath(path -> path.pathPattern("/*").clearAllowOrigins().addAllowOrigin("https://example.com")
                        .addAllowMethod(Method.GET))
                .buildPrototype();
        var routing = HttpRouting.builder();
        routing.addFilter(new CorsHttpFilter(CorsValidator.create(config, WebServer.DEFAULT_SOCKET_NAME),
                                             WebServer.DEFAULT_SOCKET_NAME));
        routing.addFilter((_, _, _) -> {
            throw new NotFoundException("No endpoint");
        });
        routing.options("/*", (_, response) -> response.send());
        var server = WebServer.builder().port(-1).routing(routing).build().start();
        try {
            var client = Http1Client.builder().baseUri("http://localhost:" + server.port()).build();
            try (var response = client.method(Method.OPTIONS)
                    .header(HeaderNames.ORIGIN, "https://example.com")
                    .header(HeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                    .request()) {
                assertThat(response.status(), is(Status.NOT_FOUND_404));
                assertThat(response.headers().first(HeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN).orElseThrow(),
                           is("https://example.com"));
                response.entity().consume();
            }
        } finally {
            server.stop();
        }
    }
}
