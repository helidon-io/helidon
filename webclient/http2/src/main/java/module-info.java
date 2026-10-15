/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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

import io.helidon.common.features.api.Features;
import io.helidon.common.features.api.HelidonFlavor;

/**
 * Helidon WebClient HTTP/2 Support.
 */
@Features.Name("HTTP/2")
@Features.Description("WebClient HTTP/2 support")
@Features.Flavor(HelidonFlavor.SE)
@Features.Path({"WebClient", "HTTP/2"})
module io.helidon.webclient.http2 {

    requires io.helidon.common;
    requires io.helidon.common.task;
    requires static io.helidon.common.features.api;
    requires static io.helidon.config.metadata;

    requires transitive io.helidon.builder.api;
    requires transitive io.helidon.common.pki;
    requires transitive io.helidon.http.http2;
    requires transitive io.helidon.webclient;

    exports io.helidon.webclient.http2;

    provides io.helidon.webclient.spi.HttpClientSpiProvider
            with io.helidon.webclient.http2.Http2ClientSpiProvider;
    provides io.helidon.webclient.spi.ProtocolConfigProvider
            with io.helidon.webclient.http2.Http2ProtocolConfigProvider;
}
