/*
 * Copyright (c) 2024, 2026 Oracle and/or its affiliates.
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

package io.helidon.declarative.codegen.faulttolerance;

import java.util.List;

import io.helidon.service.codegen.RegistryCodegenContext;
import io.helidon.service.codegen.RegistryRoundContext;
import io.helidon.service.codegen.spi.RegistryCodegenExtension;

class FtExtension implements RegistryCodegenExtension {

    private final List<FtHandler> handlers;

    FtExtension(RegistryCodegenContext ctx) {
        this.handlers = List.of(new FallbackHandler(ctx),
                                new RetryHandler(ctx),
                                new CircuitBreakerHandler(ctx),
                                new BulkheadHandler(ctx),
                                new TimeoutHandler(ctx),
                                new AsyncHandler(ctx));
    }

    @Override
    public void process(RegistryRoundContext roundContext) {
        for (FtHandler handler : handlers) {
            handler.process(roundContext);
        }
    }

}
