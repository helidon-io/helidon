/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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

package io.helidon.webserver;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import io.helidon.common.context.Context;
import io.helidon.common.http.Http;
import io.helidon.common.http.Parameters;
import io.helidon.common.reactive.Single;
import io.helidon.tracing.Span;
import io.helidon.tracing.SpanContext;
import io.helidon.tracing.Tag;
import io.helidon.tracing.Tracer;
import io.helidon.tracing.config.TracingConfig;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebTracingConfigTest {

    @Test
    void capabilityQueryIsNotIncludedInRequestSpanUrl() {
        assertTracedUrl("http://localhost/callback?helidon-lra-capability=v1.secret&other=value",
                        "http://localhost/callback", true);
        assertTracedUrl("http://localhost/callback?other=value",
                        "http://localhost/callback?other=value", false);
    }

    /**
     * Tests default exclusions for MP paths such as "/health", etc.
     */
    @Test
    void testDefaultPaths() {
        // Collect all path configs
        WebTracingConfig tracingConfig = WebTracingConfig.builder().build();
        List<PathTracingConfig> pathConfigs = new ArrayList<>();
        tracingConfig.pathConfigs().forEach(pathConfigs::add);

        // Check list of disabled paths
        List<String> paths = pathConfigs.stream().map(PathTracingConfig::path).collect(Collectors.toList());
        assertThat(paths.size(), is(5));
        assertThat(paths, contains("/metrics", "/metrics/{+}", "/health", "/health/{+}", "/openapi"));

        // Check they are all disabled
        long ignored = pathConfigs.stream()
                .map(PathTracingConfig::tracedConfig)
                .filter(tc -> tc.equals(TracingConfig.DISABLED))
                .count();
        assertThat(ignored, is(5L));
    }

    /**
     * Tests a default override where "/openapi" is enabled.
     */
    @Test
    void testEnableHealth() {
        // Collect all path configs
        WebTracingConfig tracingConfig = WebTracingConfig.builder()
                .addPathConfig(PathTracingConfig.builder()
                        .path("/openapi")
                        .tracingConfig(TracingConfig.ENABLED)
                        .build())
                .build();
        List<PathTracingConfig> pathConfigs = new ArrayList<>();
        tracingConfig.pathConfigs().forEach(pathConfigs::add);

        // Get list of /openapi paths
        List<PathTracingConfig> healthPathConfigs = pathConfigs
                .stream()
                .filter(p -> p.path().equals("/openapi"))
                .collect(Collectors.toList());
        assertThat(healthPathConfigs.size(), is(2));
        assertThat(healthPathConfigs.get(0).path(), is("/openapi"));
        assertThat(healthPathConfigs.get(0).tracedConfig(), is(TracingConfig.DISABLED));
        assertThat(healthPathConfigs.get(1).path(), is("/openapi"));
        assertThat(healthPathConfigs.get(1).tracedConfig(), is(TracingConfig.ENABLED));
    }

    @SuppressWarnings("unchecked")
    private void assertTracedUrl(String requestUrl, String expectedUrl, boolean hasCapability) {
        ServerRequest request = mock(ServerRequest.class);
        ServerResponse response = mock(ServerResponse.class);
        Tracer tracer = mock(Tracer.class);
        Span.Builder<?> spanBuilder = mock(Span.Builder.class, RETURNS_SELF);
        Span span = mock(Span.class);
        Parameters queryParams = mock(Parameters.class);
        RequestHeaders headers = mock(RequestHeaders.class);

        when(tracer.enabled()).thenReturn(true);
        when(tracer.extract(any())).thenReturn(Optional.empty());
        doReturn(spanBuilder).when(tracer).spanBuilder("HTTP Request");
        when(spanBuilder.start()).thenReturn(span);
        when(span.context()).thenReturn(mock(SpanContext.class));
        when(request.tracer()).thenReturn(tracer);
        when(request.context()).thenReturn(Context.create());
        when(request.method()).thenReturn(Http.Method.GET);
        when(request.uri()).thenReturn(URI.create(requestUrl));
        when(request.version()).thenReturn(Http.Version.V1_1);
        when(headers.toMap()).thenReturn(Map.of());
        when(request.headers()).thenReturn(headers);
        when(request.queryParams()).thenReturn(queryParams);
        when(queryParams.all("helidon-lra-capability"))
                .thenReturn(hasCapability ? List.of("v1.secret") : List.of());
        when(response.whenSent()).thenReturn(Single.just(response));

        new WebTracingConfig.RequestSpanHandler().accept(request, response);

        verify(spanBuilder).tag(Tag.HTTP_URL.create(expectedUrl));
    }
}
