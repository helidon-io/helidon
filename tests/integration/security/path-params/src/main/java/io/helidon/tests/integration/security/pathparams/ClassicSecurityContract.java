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

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

/**
 * Interface definition whose handler uses a non-opted-in annotation analyzer.
 */
@Path("/classic-annotations")
public interface ClassicSecurityContract {

    /**
     * @return first response
     */
    @GET
    @Path("first")
    String first();

    /**
     * @return second response
     */
    @GET
    @Path("second")
    String second();
}
