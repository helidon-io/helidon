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

package io.helidon.webserver.tests.http2;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import io.helidon.webserver.WebServer;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http.ServerRequest;
import io.helidon.webserver.http.ServerResponse;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.testing.junit5.ServerTest;
import io.helidon.webserver.testing.junit5.SetUpRoute;
import io.helidon.webserver.testing.junit5.SetUpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

@ServerTest
class EarlyResponseTest {
    private static final String CLIENT_PORT_HEADER = "x-client-port";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    @SetUpServer
    static void setUpServer(WebServerConfig.Builder server) {
        server.host("127.0.0.1")
                .addProtocol(Http2Config.builder()
                                     .initialWindowSize(65_535)
                                     .flowControlTimeout(Duration.ofSeconds(5))
                                     .maxRapidResets(-1)
                                     .build());
    }

    @SetUpRoute
    static void setUpRoute(HttpRouting.Builder router) {
        router.get("/", EarlyResponseTest::earlyResponse)
                .post("/", EarlyResponseTest::earlyResponse);
    }

    @Test
    @Timeout(60)
    void concurrentJdkUploadsPreserveConnection(WebServer server) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + server.port() + "/");
        HttpRequest get = HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT).GET().build();
        HttpRequest post = HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[64 * 1024]))
                .build();

        try (HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .connectTimeout(REQUEST_TIMEOUT)
                .build();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                // Complete the h2c upgrade before sharing the connection between workers.
                HttpResponse<String> upgraded = client.send(get, HttpResponse.BodyHandlers.ofString());
                String clientPort = upgraded.headers().firstValue(CLIENT_PORT_HEADER).orElseThrow();
                assertResponse(upgraded, clientPort);

                List<Callable<Void>> workers = new ArrayList<>();
                for (int worker = 0; worker < 16; worker++) {
                    workers.add(() -> {
                        for (int request = 0; request < 100; request++) {
                            assertResponse(client.send(post, HttpResponse.BodyHandlers.ofString()), clientPort);
                        }
                        return null;
                    });
                }
                for (Future<Void> worker : executor.invokeAll(workers, 30, TimeUnit.SECONDS)) {
                    worker.get();
                }
                assertResponse(client.send(get, HttpResponse.BodyHandlers.ofString()), clientPort);
            } finally {
                executor.shutdownNow();
                client.shutdownNow();
            }
        }
    }

    private static void earlyResponse(ServerRequest request, ServerResponse response) {
        // Respond without consuming the upload, leaving the connection to drain its remaining body.
        response.header(CLIENT_PORT_HEADER, Integer.toString(request.remotePeer().port())).send("OK");
    }

    private static void assertResponse(HttpResponse<String> response, String clientPort) {
        assertThat(response.statusCode(), is(200));
        assertThat(response.version(), is(HttpClient.Version.HTTP_2));
        assertThat(response.body(), is("OK"));
        assertThat(response.headers().allValues(CLIENT_PORT_HEADER), is(List.of(clientPort)));
    }
}
