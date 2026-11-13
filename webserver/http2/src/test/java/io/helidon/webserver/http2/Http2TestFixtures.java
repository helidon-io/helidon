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

import java.util.Objects;

import io.helidon.webserver.ListenerConfig;
import io.helidon.webserver.ListenerContext;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class Http2TestFixtures {
    private Http2TestFixtures() {
    }

    static ListenerContext listenerContext() {
        return listenerContext(ListenerConfig.create());
    }

    static ListenerContext listenerContext(ListenerConfig config) {
        Objects.requireNonNull(config);
        ListenerContext context = mock(ListenerContext.class);
        when(context.config()).thenReturn(config);
        return context;
    }
}
