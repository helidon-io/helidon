/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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
/**
 * WebSocket support for Helidon webserver.
 *
 * <p>Incoming fragmented-message buffers default to 1,048,576 bytes for binary messages and
 * 1,048,576 Java characters for decoded text messages. Exceeding a buffer limit closes the connection
 * with status code 1009. These defaults also apply to Helidon MicroProfile WebSocket endpoints.
 * Applications that need larger buffers can call
 * {@link jakarta.websocket.Session#setMaxBinaryMessageBufferSize(int)} and
 * {@link jakarta.websocket.Session#setMaxTextMessageBufferSize(int)} when opening a session.
 * These buffer limits are separate from the frame-size limit and do not limit messages delivered to
 * {@link jakarta.websocket.MessageHandler.Partial} handlers without whole-message buffering.
 */
package io.helidon.webserver.websocket;
