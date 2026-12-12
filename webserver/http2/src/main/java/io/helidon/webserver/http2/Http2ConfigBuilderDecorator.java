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

package io.helidon.webserver.http2;

import io.helidon.builder.api.Prototype;
import io.helidon.http.RequestedUriDiscoveryContext;

class Http2ConfigBuilderDecorator implements Prototype.BuilderDecorator<Http2Config.BuilderBase<?, ?>> {
    @Override
    public void decorate(Http2Config.BuilderBase<?, ?> target) {
        if (target.maxHeaderFieldCount() <= 0) {
            throw new IllegalArgumentException("Max header field count must be greater than 0");
        }
        if (target.name().isEmpty()) {
            target.name("@default");
        }

        if (target.requestedUriDiscovery().isEmpty()) {
            target.requestedUriDiscovery(RequestedUriDiscoveryContext.builder()
                                                 .socketId(target.name().orElse("@default"))
                                                 .build());
        }
    }
}
