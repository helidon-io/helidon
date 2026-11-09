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

package io.helidon.webserver.staticcontent;

import java.nio.file.Path;

import io.helidon.builder.api.Option;
import io.helidon.builder.api.Prototype;
import io.helidon.common.Api;
import io.helidon.common.configurable.AllowList;

/**
 * File system based static content handler configuration.
 */
@Prototype.Configured
@Api.Stable
@Prototype.Blueprint
@Prototype.CustomMethods(StaticContentConfigSupport.FileSystemMethods.class)
interface FileSystemHandlerConfigBlueprint extends BaseHandlerConfigBlueprint {
    /**
     * The directory (or a single file) that contains the root of the static content.
     *
     * @return location to serve the static content, such as {@code "/home/user/static-content"}.
     */
    @Option.Configured
    Path location();

    /**
     * Hidden filesystem paths that may be served, defaulting to the exact {@code .well-known/} directory directly
     * under the configured root; custom configuration replaces this default, and deny rules override allow rules.
     * <p>
     * Each hidden file or directory in both the requested and resolved path must be allowed. Names are relative to
     * the configured or resolved root, use {@code /} separators, and end in {@code /} for directories. For a single
     * file location, names are relative to the configured or resolved file's parent. The configured root itself is
     * exempt. Hidden status is determined by the filesystem provider.
     * <p>
     * An exact directory allowance permits its visible descendants; hidden descendants require their own match.
     * A prefix allowance permits hidden descendants too. Deny rules take precedence over allow rules. This policy
     * only controls hidden paths and does not restrict visible resources or relax filesystem confinement.
     *
     * @return hidden path allow list
     */
    @Option.Configured("hidden-paths")
    @Option.DefaultMethod(type = StaticContentConfigSupport.class, value = "defaultHiddenPaths")
    AllowList hiddenPaths();
}
