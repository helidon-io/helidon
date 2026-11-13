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

package io.helidon.webserver.http1;

import io.helidon.http.HeaderNames;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Method;
import io.helidon.http.WritableHeaders;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

/**
 * HTTP/1.1 Host validation with prebuilt request metadata.
 */
public class Http1HostValidationBenchmark {
    /**
     * Validate a prebuilt HTTP/1.1 request without measuring its construction.
     *
     * @param state reusable request metadata for the selected Host shape
     * @return the validated headers
     */
    @Benchmark
    public WritableHeaders<?> validateHostHeader(HostState state) {
        Http1Connection.validateHostHeader(state.prologue, state.headers, true);
        return state.headers;
    }

    /**
     * Representative valid Host values prepared once per JMH thread.
     */
    @State(Scope.Thread)
    public static class HostState {
        @Param({"dns", "dnsPort", "ipv4Port", "ipv6Port"})
        private String hostShape;
        private HttpPrologue prologue;
        private WritableHeaders<?> headers;

        /**
         * Prepare reusable request metadata and confirm the selected Host validates.
         */
        @Setup
        public void setup() {
            String host = switch (hostShape) {
            case "dns" -> "example.org";
            case "dnsPort" -> "example.org:8080";
            case "ipv4Port" -> "192.0.2.1:8080";
            case "ipv6Port" -> "[2001:db8::1]:8443";
            default -> throw new IllegalArgumentException("Unknown Host shape: " + hostShape);
            };
            prologue = HttpPrologue.create("HTTP/1.1", "HTTP", "1.1", Method.GET, "/", true);
            headers = WritableHeaders.create();
            headers.set(HeaderNames.HOST, host);
            Http1Connection.validateHostHeader(prologue, headers, true);
        }
    }
}
