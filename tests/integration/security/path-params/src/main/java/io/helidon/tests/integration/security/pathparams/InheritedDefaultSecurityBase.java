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

package io.helidon.tests.integration.security.pathparams;

import io.helidon.security.annotations.Authenticated;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

/**
 * Resource with an inherited method that disables configured authentication.
 */
@Path("/inherited-default-security")
public abstract class InheritedDefaultSecurityBase {

    /**
     * @return public endpoint response
     */
    @GET
    @Path("public")
    @Authenticated(false)
    public String publicAccess() {
        return "public";
    }

    /**
     * @return authenticated endpoint response
     */
    @GET
    @Path("protected")
    public String protectedAccess() {
        return "protected";
    }
}
