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

package io.helidon.http.media;

import java.nio.file.Path;

import io.helidon.common.Api;

/**
 * An instance writer backed by a file path.
 * <p>
 * This is an internal capability that allows protocols to use direct file transfer where supported,
 * while falling back to regular entity output otherwise.
 */
@Api.Internal
public interface FileInstanceWriter extends InstanceWriter {
    /**
     * Path of the file to write.
     *
     * @return file path
     */
    Path path();
}
