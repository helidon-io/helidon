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

package io.helidon.http.benchmark.jmh;

import java.util.List;

import io.helidon.http.HeaderNames;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2HeadersJmhBenchmark;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

class Http2HeadersJmhFixtureTest {
    @Test
    void comparableFixtures() {
        Http2HeadersJmhBenchmark benchmark = new Http2HeadersJmhBenchmark();
        for (String scheme : new String[] {"http", "https", "Custom9+-.Scheme"}) {
            var request = new Http2HeadersJmhBenchmark.RequestState();
            request.scheme = scheme;
            request.setup();
            var schemeState = new Http2HeadersJmhBenchmark.SchemeState();
            schemeState.scheme = scheme;
            assertThat(benchmark.validateScheme(schemeState), is(scheme));
            for (int i = 0; i < 2; i++) {
                Http2Headers headers = benchmark.decodeRequest(request);
                assertThat(headers.scheme(), is(scheme));
                assertThat(headers.method().text(), is("GET"));
                assertThat(headers.path(), is("/"));
                assertThat(headers.authority(), is("example.com"));
            }
        }
        for (String status : new String[] {"200", "299"}) {
            var response = new Http2HeadersJmhBenchmark.ResponseState();
            response.status = status;
            response.setup();
            for (int i = 0; i < 2; i++) {
                assertThat(benchmark.decodeResponse(response).status().codeText(), is(status));
            }
        }
    }

    @Test
    void literalFixtures() {
        Http2HeadersJmhBenchmark benchmark = new Http2HeadersJmhBenchmark();
        for (String encoding : new String[] {"raw", "huffman"}) {
            var state = new Http2HeadersJmhBenchmark.LiteralState();
            state.nameEncoding = encoding;
            state.setup();
            for (int i = 0; i < 2; i++) {
                assertThat(benchmark.decodeLiteralRequest(state).scheme(), is("https"));
            }
        }
    }

    @Test
    void trailerFixtures() {
        Http2HeadersJmhBenchmark benchmark = new Http2HeadersJmhBenchmark();
        var request = new Http2HeadersJmhBenchmark.RequestTrailerState();
        request.setup();
        for (int i = 0; i < 10; i++) {
            var headers = benchmark.decodeRequestTrailers(request).httpHeaders();
            assertThat(headers.stream().count(), is(2L));
            assertThat(headers.values(HeaderNames.create("x-checksum")), is(List.of("abc")));
            assertThat(headers.values(HeaderNames.create("x-count")), is(List.of("2")));
        }
        for (String fields : new String[] {"status", "metadata"}) {
            var response = new Http2HeadersJmhBenchmark.ResponseTrailerState();
            response.fields = fields;
            response.setup();
            for (int i = 0; i < 10; i++) {
                var headers = benchmark.decodeResponseTrailers(response).httpHeaders();
                assertThat(headers.stream().count(), is(fields.equals("status") ? 1L : 3L));
                assertThat(headers.values(HeaderNames.create("grpc-status")), is(List.of("0")));
                if (fields.equals("metadata")) {
                    assertThat(headers.values(HeaderNames.create("grpc-message")), is(List.of("ok")));
                    assertThat(headers.values(HeaderNames.create("x-trace-id")), is(List.of("abc")));
                }
            }
        }
    }
}
