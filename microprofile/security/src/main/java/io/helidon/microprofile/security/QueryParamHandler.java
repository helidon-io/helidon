/*
 * Copyright (c) 2018, 2026 Oracle and/or its affiliates.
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

package io.helidon.microprofile.security;

import java.util.List;
import java.util.Map;

import io.helidon.config.Config;
import io.helidon.security.QueryParamMapping;
import io.helidon.security.util.TokenHandler;

import jakarta.ws.rs.core.UriInfo;

/**
 * Handler of query parameters - extracts them and stores
 * them in a security header, so security can access them.
 * An incoming request header takes precedence over a mapped query parameter,
 * using a case-insensitive header-name comparison. Query-derived values are
 * available only to security providers, not as application request headers.
 */
public final class QueryParamHandler {
    private final String paramName;
    private final TokenHandler tokenHandler;

    private QueryParamHandler(QueryParamMapping mapping) {
        this.paramName = mapping.queryParamName();
        this.tokenHandler = mapping.tokenHandler();
    }

    /**
     * Read a new instance from configuration.
     *
     * @param config configuration instance
     * @return new query parameter handler instance
     * @deprecated use {@link #create(io.helidon.config.Config)} instead
     */
    @SuppressWarnings("removal")
    @Deprecated(since = "4.4.0", forRemoval = true)
    public static QueryParamHandler create(io.helidon.common.config.Config config) {
        return create(Config.config(config));
    }

    /**
     * Read a new instance from configuration.
     *
     * @param config configuration instance
     * @return new query parameter handler instance
     */
    public static QueryParamHandler create(Config config) {
        return new QueryParamHandler(QueryParamMapping.create(config));
    }

    /**
     * Create instance from an existing mapping.
     *
     * @param mapping mapping to use
     * @return new query parameter handler instance
     */
    public static QueryParamHandler create(QueryParamMapping mapping) {
        return new QueryParamHandler(mapping);
    }

    void extract(UriInfo uriInfo,
                 Map<String, List<String>> requestHeaders,
                 Map<String, List<String>> securityHeaders) {
        if (requestHeaders.keySet().stream().anyMatch(tokenHandler.tokenHeader()::equalsIgnoreCase)) {
            return;
        }

        List<String> values = uriInfo.getQueryParameters().get(paramName);
        if (null == values) {
            return;
        }

        values.forEach(token -> {
            String tokenValue = tokenHandler.extractToken(token);
            tokenHandler.addHeader(securityHeaders, tokenValue);
        });
    }

}
