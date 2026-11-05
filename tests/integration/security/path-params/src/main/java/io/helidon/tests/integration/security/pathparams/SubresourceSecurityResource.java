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
import jakarta.enterprise.context.RequestScoped;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

/**
 * Subresources with a shared definition and distinct handling classes.
 */
@Path("/subresource-annotations")
@RequestScoped
public class SubresourceSecurityResource {

    /**
     * @return secured handler
     */
    @Path("secured")
    public Endpoint secured() {
        return new SecuredEndpoint();
    }

    /**
     * @return public handler
     */
    @Path("public")
    public Endpoint publicEndpoint() {
        return new PublicEndpoint();
    }

    /**
     * Resource definition shared by the two handlers.
     */
    public interface Endpoint {
        /**
         * @return endpoint response
         */
        @GET
        String get();
    }

    /**
     * Implementation whose access requires the admin role.
     */
    @RolesAllowed("admin")
    public static class SecuredEndpoint implements Endpoint {
        @Override
        public String get() {
            return "secured subresource";
        }
    }

    /**
     * Implementation without access restrictions.
     */
    public static class PublicEndpoint implements Endpoint {
        @Override
        public String get() {
            return "public subresource";
        }
    }
}
