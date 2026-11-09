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

package io.helidon.security.integration.jersey;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import io.helidon.security.QueryParamMapping;
import io.helidon.security.util.TokenHandler;

import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QueryParamHandlerTest {
    @Test
    void incomingCustomHeaderWinsWithoutReadingQuery() {
        Map<String, List<String>> requestHeaders = Collections.singletonMap("x-identity",
                                                                           Collections.singletonList("header-user"));
        Map<String, List<String>> securityHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        securityHeaders.putAll(requestHeaders);
        UriInfo uriInfo = mock(UriInfo.class);

        mapping("user", "X-Identity").extract(uriInfo, requestHeaders, securityHeaders);

        assertThat(securityHeaders.get("X-Identity"), is(Collections.singletonList("header-user")));
        assertThat(requestHeaders.get("x-identity"), is(Collections.singletonList("header-user")));
        verify(uriInfo, never()).getQueryParameters();
    }

    @Test
    void incomingEmptyHeaderValuesStillTakePrecedence() {
        for (List<String> values : Arrays.asList(Collections.<String>emptyList(), Collections.singletonList(""))) {
            Map<String, List<String>> requestHeaders = Collections.singletonMap("X-Identity", values);
            Map<String, List<String>> securityHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            securityHeaders.putAll(requestHeaders);
            UriInfo uriInfo = mock(UriInfo.class);

            mapping("user", "x-identity").extract(uriInfo, requestHeaders, securityHeaders);

            assertThat(securityHeaders.get("x-identity"), is(values));
            verify(uriInfo, never()).getQueryParameters();
        }
    }

    @Test
    void mappedQueryUpdatesOnlySecurityHeaders() {
        Map<String, List<String>> requestHeaders = Collections.singletonMap("X-Other",
                                                                           Collections.singletonList("original"));
        Map<String, List<String>> securityHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        securityHeaders.putAll(requestHeaders);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("user", "query-user");

        mapping("user", "X-Identity").extract(uriInfo(query), requestHeaders, securityHeaders);

        assertThat(securityHeaders.get("X-Identity"), is(Collections.singletonList("query-user")));
        assertThat(requestHeaders, is(Collections.singletonMap("X-Other", Collections.singletonList("original"))));
    }

    @Test
    void queryOnlyMappingsRetainTheirOrder() {
        Map<String, List<String>> requestHeaders = Collections.emptyMap();
        Map<String, List<String>> securityHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("first", "first-user");
        query.add("first", "second-user");
        query.add("second", "third-user");
        UriInfo uriInfo = uriInfo(query);

        mapping("first", "X-Identity").extract(uriInfo, requestHeaders, securityHeaders);
        mapping("second", "x-identity").extract(uriInfo, requestHeaders, securityHeaders);

        assertThat(securityHeaders.get("X-Identity"), is(Arrays.asList("first-user", "second-user", "third-user")));
        assertThat(requestHeaders, is(Collections.emptyMap()));
    }

    @Test
    void missingQueryDoesNotAddHeader() {
        Map<String, List<String>> securityHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

        mapping("user", "X-Identity").extract(uriInfo(new MultivaluedHashMap<>()),
                                              Collections.emptyMap(),
                                              securityHeaders);

        assertThat(securityHeaders, is(Collections.emptyMap()));
    }

    private static QueryParamHandler mapping(String parameter, String header) {
        return QueryParamHandler.create(QueryParamMapping.create(parameter, TokenHandler.forHeader(header)));
    }

    private static UriInfo uriInfo(MultivaluedMap<String, String> query) {
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(query);
        return uriInfo;
    }
}
