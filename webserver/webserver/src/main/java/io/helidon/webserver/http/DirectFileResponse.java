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

package io.helidon.webserver.http;

import java.io.IOException;
import java.nio.channels.FileChannel;

import io.helidon.common.Api;

/**
 * Internal response capability for sending a file-backed entity without materializing it in memory.
 */
@Api.Internal
public interface DirectFileResponse {
    /**
     * Attempt to send the selected file range as the response entity.
     * <p>
     * If this method returns {@code false}, the response has not been modified and the caller must use the regular
     * entity output path. If it returns {@code true}, the response has been sent or fully delegated to the regular
     * response stream and must not be sent again.
     *
     * @param fileChannel file channel positioned independently of the requested offset
     * @param offset      starting byte offset in the file
     * @param length      number of bytes to send
     * @return whether the entity was handled
     * @throws IOException if reading the file or writing the response fails
     */
    boolean sendFile(FileChannel fileChannel, long offset, long length) throws IOException;
}
