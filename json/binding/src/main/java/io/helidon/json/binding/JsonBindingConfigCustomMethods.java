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

package io.helidon.json.binding;

import io.helidon.builder.api.Prototype;
import io.helidon.common.Size;

class JsonBindingConfigCustomMethods {

    private JsonBindingConfigCustomMethods() {
    }

    /**
     * Add type converter.
     *
     * @param builder json binding configuration builder
     * @param converter registered converter
     */
    @Prototype.BuilderMethod
    static void addConverter(JsonBindingConfig.BuilderBase<?, ?> builder, JsonConverter<?> converter) {
        builder.addSerializer(converter)
                .addDeserializer(converter);
    }

    static int replayBufferBytes(Size size) {
        try {
            int bytes = Math.toIntExact(size.toBytes());
            if (bytes >= 0) {
                return bytes;
            }
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("max-replay-size must be between 0 and " + Integer.MAX_VALUE + " bytes", e);
        }
        throw new IllegalArgumentException("max-replay-size must be non-negative");
    }

    static final class ReplaySizeValidator implements Prototype.BuilderDecorator<JsonBindingConfig.BuilderBase<?, ?>> {
        @Override
        public void decorate(JsonBindingConfig.BuilderBase<?, ?> builder) {
            builder.maxReplaySize().ifPresent(JsonBindingConfigCustomMethods::replayBufferBytes);
        }
    }

}
