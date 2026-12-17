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

package io.helidon.json.binding.converters;

import java.math.BigInteger;
import java.util.Objects;

import io.helidon.common.GenericType;
import io.helidon.common.Weight;
import io.helidon.common.Weighted;
import io.helidon.json.JsonGenerator;
import io.helidon.json.JsonParser;
import io.helidon.json.binding.JsonConverter;
import io.helidon.service.registry.Service;

@Service.Singleton
@Weight(Weighted.DEFAULT_WEIGHT - 10)
class BigIntegerConverter implements JsonConverter<BigInteger> {

    private static final GenericType<BigInteger> TYPE = GenericType.create(BigInteger.class);

    @Override
    public BigInteger deserialize(JsonParser parser) {
        return parser.readBigInteger();
    }

    @Override
    public BigInteger deserializeMapKey(JsonParser parser) {
        String key = Objects.requireNonNull(parser).readString();
        // BigInteger also accepts non-ASCII digits that would alias distinct JSON member names.
        for (int i = 0; i < key.length(); i++) {
            if (key.charAt(i) > 0x7F) {
                throw parser.createException("Expected an ASCII integer map key");
            }
        }
        try {
            return new BigInteger(key);
        } catch (NumberFormatException e) {
            throw parser.createException("Expected an integer map key", e);
        }
    }

    @Override
    public boolean isMapKeySerializer() {
        return true;
    }

    @Override
    public String serializeAsMapKey(BigInteger instance) {
        return instance.toString();
    }

    @Override
    public void serialize(JsonGenerator generator, BigInteger instance, boolean writeNulls) {
        generator.write(instance);
    }

    @Override
    public GenericType<BigInteger> type() {
        return TYPE;
    }
}
