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

import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

/**
 * Base class which owns the resource methods and security annotations.
 */
@Path("/inherited-annotations")
public abstract class InheritedSecurityBase {

    /**
     * @return endpoint response
     */
    @GET
    @Path("secured")
    @RolesAllowed("admin")
    public String secured() {
        return "inherited roles";
    }

    /**
     * @return endpoint response
     */
    @GET
    @Path("overridden")
    @RolesAllowed("admin")
    public String overridden() {
        return "original roles";
    }
}
