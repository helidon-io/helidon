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

package io.helidon.webserver;

import java.nio.ByteBuffer;

import io.helidon.common.Api;

/**
 * Provides a reusable connection-scoped buffer for bounded file transfer fallbacks.
 */
@Api.Internal
public interface TransferBufferProvider {
    /**
     * Reusable heap buffer owned by the current connection.
     *
     * @return buffer, or {@code null} if unavailable
     */
    ByteBuffer transferBuffer();
}
