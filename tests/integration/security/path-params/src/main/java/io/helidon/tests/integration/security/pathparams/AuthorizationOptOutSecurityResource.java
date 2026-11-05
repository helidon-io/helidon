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
import io.helidon.security.annotations.Authorized;

import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.RequestScoped;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

/**
 * Resource disabling authorization by default but requiring it on selected methods.
 */
@Path("/authorization-opt-out")
@RequestScoped
@Authorized(false)
public class AuthorizationOptOutSecurityResource {
    /**
     * @return public response
     */
    @GET
    @Path("/public")
    public String publicMethod() {
        return "public";
    }

    /**
     * @return denied response
     */
    @GET
    @Path("/denied")
    @Authenticated
    @DenyAll
    public String denied() {
        return "denied";
    }

    /**
     * @return restricted response
     */
    @GET
    @Path("/restricted")
    @Authenticated
    @RolesAllowed("admin")
    public String restricted() {
        return "restricted";
    }
}
