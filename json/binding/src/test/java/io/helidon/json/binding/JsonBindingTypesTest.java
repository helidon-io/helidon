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

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import io.helidon.common.GenericType;
import io.helidon.json.JsonParser;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JsonBindingTypesTest {
    @Test
    void reusesListTypeForRepeatedCalls() {
        GenericType<List<String>> expected = JsonBindingTypes.listType(String.class);

        for (int i = 0; i < 100; i++) {
            assertThat(JsonBindingTypes.listType(String.class), sameInstance(expected));
        }
    }

    @Test
    void generatedArrayTypeMatchesReflectedType() {
        var component = new GenericType<List<String>>() { };
        var expected = new GenericType<List<String>[]>() { }.type();
        var actual = JsonBindingConfigurator.arrayType(component.type());

        assertThat(actual, is(expected));
        assertThat(expected, is(actual));
        assertThat(actual.hashCode(), is(expected.hashCode()));
        assertThat(actual.getTypeName(), is(expected.getTypeName()));
    }

    @Test
    void checksInheritedTypeArguments() {
        var actual = new TypedDeserializer<>(new GenericType<ArrayList<String>>() { });
        var expected = new GenericType<Collection<String>>() { };
        var wildcard = new GenericType<List<? extends CharSequence>>() { };
        var incompatible = new GenericType<Collection<CharSequence>>() { };

        assertThat(JsonBindingConfigurator.checkedDeserializer(expected, actual, "items"), sameInstance(actual));
        assertThat(JsonBindingConfigurator.checkedDeserializer(wildcard, actual, "items"), sameInstance(actual));
        assertThrows(JsonBindingException.class,
                     () -> JsonBindingConfigurator.checkedDeserializer(incompatible, actual, "items"));
    }

    @Test
    void checksGenericArrayComponents() {
        var actual = new TypedDeserializer<>(new GenericType<List<String>[]>() { });
        var expected = new GenericType<Collection<String>[]>() { };
        var incompatible = new GenericType<List<Integer>[]>() { };

        assertThat(JsonBindingConfigurator.checkedDeserializer(expected, actual, "items"), sameInstance(actual));
        assertThrows(JsonBindingException.class,
                     () -> JsonBindingConfigurator.checkedDeserializer(incompatible, actual, "items"));
    }

    @Test
    void checksOwnerTypeArguments() {
        var actual = new TypedDeserializer<>(new GenericType<Outer<String>.Inner>() { });
        var incompatible = new GenericType<Outer<Integer>.Inner>() { };

        assertThrows(JsonBindingException.class,
                     () -> JsonBindingConfigurator.checkedDeserializer(incompatible, actual, "value"));
    }

    @Test
    void matchesNestedTypeTokens() {
        var type = GenericType.<List<List<String>>>builder()
                .baseType(List.class)
                .addGenericParameter(item -> item.baseType(List.class).addGenericParameter(String.class))
                .build();
        var actual = new TypedDeserializer<>(type);
        var expected = new GenericType<List<List<String>>>() { };
        var incompatible = new GenericType<List<List<Integer>>>() { };

        assertThat(JsonBindingConfigurator.checkedDeserializer(expected, actual, "items"), sameInstance(actual));
        assertThrows(JsonBindingException.class,
                     () -> JsonBindingConfigurator.checkedDeserializer(incompatible, actual, "items"));
    }

    @Test
    void resolvesInheritedArrayArguments() {
        var actual = new TypedDeserializer<>(new GenericType<Rows<String>>() { });
        var expected = new GenericType<List<String[]>>() { };
        var wildcard = new GenericType<List<?>>() { };
        var incompatible = new GenericType<List<Integer[]>>() { };

        assertThat(JsonBindingConfigurator.checkedDeserializer(expected, actual, "rows"), sameInstance(actual));
        assertThat(JsonBindingConfigurator.checkedDeserializer(wildcard, actual, "rows"), sameInstance(actual));
        assertThrows(JsonBindingException.class,
                     () -> JsonBindingConfigurator.checkedDeserializer(incompatible, actual, "rows"));
    }

    private abstract static class Rows<T> extends ArrayList<T[]> {
    }

    private static class Outer<T> {
        class Inner {
            T value;
        }
    }

    private record TypedDeserializer<T>(GenericType<T> type) implements JsonDeserializer<T> {
        @Override
        public T deserialize(JsonParser parser) {
            throw new AssertionError("Checking a deserializer must not read a value");
        }
    }
}
