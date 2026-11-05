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

import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

/**
 * Resource contract with JAX-RS routing on the interface and security on both the interface and its handler.
 */
@Path("/interface-annotations")
@RolesAllowed("admin")
public interface InterfaceSecurityContract {

    /**
     * @return endpoint response
     */
    @GET
    @Path("interface-authenticated")
    @Authenticated
    String interfaceAuthenticated();

    /**
     * @return public endpoint response
     */
    @GET
    @Path("interface-exempt")
    @Authenticated(false)
    String interfaceExempt();

    /**
     * @return endpoint response
     */
    @GET
    @Path("implementation-authenticated")
    String implementationAuthenticated();

    /**
     * @return endpoint response
     */
    @GET
    @Path("implementation-roles")
    String implementationRoles();

    /**
     * @return endpoint response
     */
    @GET
    @Path("interface-roles")
    @RolesAllowed("admin")
    String interfaceRoles();

    /**
     * @return endpoint response
     */
    @GET
    @Path("empty-roles")
    String emptyRoles();

    /**
     * @return endpoint response
     */
    @GET
    @Path("override-authentication")
    @Authenticated
    String overrideAuthentication();
}
