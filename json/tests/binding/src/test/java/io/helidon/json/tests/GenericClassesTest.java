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

package io.helidon.json.tests;

import java.io.Serializable;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;

import io.helidon.common.GenericType;
import io.helidon.json.JsonParser;
import io.helidon.json.binding.Json;
import io.helidon.json.binding.JsonBinding;
import io.helidon.json.binding.JsonBindingException;
import io.helidon.json.binding.JsonDeserializer;
import io.helidon.testing.junit5.Testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Testing.Test
public class GenericClassesTest {

    private final JsonBinding jsonBinding;

    GenericClassesTest(JsonBinding jsonBinding) {
        this.jsonBinding = jsonBinding;
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    public void testGenericContainerClassParameterized(BindingMethod bindingMethod) {
        Container<String> container = new Container<>();
        container.setValue("hello");

        String expected = "{\"value\":\"hello\"}";
        String json = bindingMethod.serialize(jsonBinding, container);
        assertThat(json, is(expected));

        GenericType<Container<String>> type = new GenericType<>() { };
        Container<String> deserialized = bindingMethod.deserialize(jsonBinding, json, type);
        assertThat(deserialized.getValue(), is("hello"));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    public void testGenericPairClassParameterized(BindingMethod bindingMethod) {
        assertThat("The discovered generated binding factory must remain package-private",
                   GenericClassesTest_Pair_BindingFactory.class.getModifiers()
                           & (Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE),
                   is(0));
        Pair<String, Integer> pair = new Pair<>();
        pair.setFirst("key");
        pair.setSecond(42);

        String expected = "{\"first\":\"key\",\"second\":42}";
        String json = bindingMethod.serialize(jsonBinding, pair);
        assertThat(json, is(expected));

        GenericType<Pair<String, Integer>> type = new GenericType<>() { };
        Pair<String, Integer> deserialized = bindingMethod.deserialize(jsonBinding, json, type);
        assertThat(deserialized.getFirst(), is("key"));
        assertThat(deserialized.getSecond(), is(42));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    public void testNestedGenericClassesParameterized(BindingMethod bindingMethod) {
        Container<Pair<String, Integer>> nested = new Container<>();
        Pair<String, Integer> innerPair = new Pair<>();
        innerPair.setFirst("nested");
        innerPair.setSecond(123);
        nested.setValue(innerPair);

        String expected = "{\"value\":{\"first\":\"nested\",\"second\":123}}";
        String json = bindingMethod.serialize(jsonBinding, nested);
        assertThat(json, is(expected));

        GenericType<Container<Pair<String, Integer>>> type = new GenericType<>() { };
        Container<Pair<String, Integer>> deserialized = bindingMethod.deserialize(jsonBinding, json, type);
        assertThat(deserialized.getValue().getFirst(), is("nested"));
        assertThat(deserialized.getValue().getSecond(), is(123));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    public void testGenericTripleClassParameterized(BindingMethod bindingMethod) {
        Triple<String, Integer, Boolean> triple = new Triple<>();
        triple.setFirst("test");
        triple.setSecond(100);
        triple.setThird(true);

        String expected = "{\"first\":\"test\",\"second\":100,\"third\":true}";
        String json = bindingMethod.serialize(jsonBinding, triple);
        assertThat(json, is(expected));

        GenericType<Triple<String, Integer, Boolean>> type = new GenericType<>() { };
        Triple<String, Integer, Boolean> deserialized = bindingMethod.deserialize(jsonBinding, json, type);
        assertThat(deserialized.getFirst(), is("test"));
        assertThat(deserialized.getSecond(), is(100));
        assertThat(deserialized.getThird(), is(true));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    public void testGenericClassWithMixedFieldsParameterized(BindingMethod bindingMethod) {
        GenericClassWithMixedFields<String> obj = new GenericClassWithMixedFields<>();
        obj.setId("item123");
        obj.setName("Test Item");
        obj.setValue("generic value");
        obj.setTags(List.of("important", "featured"));

        String expected = "{\"id\":\"item123\","
                + "\"name\":\"Test Item\","
                + "\"value\":\"generic value\","
                + "\"tags\":[\"important\",\"featured\"]}";
        String json = bindingMethod.serialize(jsonBinding, obj);
        assertThat(json, is(expected));

        GenericType<GenericClassWithMixedFields<String>> type = new GenericType<>() { };
        GenericClassWithMixedFields<String> deserialized = bindingMethod.deserialize(jsonBinding, json, type);
        assertThat(deserialized.getId(), is("item123"));
        assertThat(deserialized.getName(), is("Test Item"));
        assertThat(deserialized.getValue(), is("generic value"));
        assertThat(deserialized.getTags(), is(List.of("important", "featured")));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    public void testChildClassWithGenericInheritanceParameterized(BindingMethod bindingMethod) {
        ChildClass child = new ChildClass();
        child.superParentField(42);
        child.secondSuperParentField("inherited value");
        child.superParentList(List.of("item1", "item2"));
        child.parentField("parent value");
        child.childField(100);

        String expected = "{\"superParentField\":42,"
                + "\"secondSuperParentField\":\"inherited value\","
                + "\"superParentList\":[\"item1\",\"item2\"],"
                + "\"parentField\":\"parent value\","
                + "\"childField\":100}";
        String json = bindingMethod.serialize(jsonBinding, child);
        assertThat(json, is(expected));

        ChildClass deserialized = bindingMethod.deserialize(jsonBinding, json, ChildClass.class);
        assertThat(deserialized.superParentField(), is(42));
        assertThat(deserialized.secondSuperParentField(), is("inherited value"));
        assertThat(deserialized.superParentList(), is(List.of("item1", "item2")));
        assertThat(deserialized.parentField(), is("parent value"));
        assertThat(deserialized.childField(), is(100));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void bindsParameterizedRecordComponents(BindingMethod method) {
        var strings = new GenericType<Envelope<String>>() { };
        var integers = new GenericType<Envelope<Integer>>() { };
        var text = new Envelope<>("one");
        var number = new Envelope<>(1);
        assertThat(method.serialize(jsonBinding, text, strings), is("{\"value\":\"one\"}"));
        assertThat(method.deserialize(jsonBinding, "{\"value\":1}", integers), is(number));
        assertThat(method.deserialize(jsonBinding, "{\"value\":\"one\"}", strings), is(text));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void bindsNestedGenericComponentsWithConfiguredElementConverter(BindingMethod method) {
        var binding = JsonBinding.builder().addConverter(new CustomConverterTest.StringConverter()).build();
        var type = new GenericType<Nested<String>>() { };
        var value = new Nested<>(Map.of(7, List.of("item")));
        String json = method.serialize(binding, value, type);
        assertThat(json, is("{\"values\":{\"7\":[\"item_custom_converter\"]}}"));
        assertThat(method.deserialize(binding, json, type),
                   is(new Nested<>(Map.of(7, List.of("item_deserialized")))));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void bindsBoundedCreatorArgument(BindingMethod method) {
        var type = new GenericType<Quantity<Integer>>() { };
        assertThat(method.deserialize(jsonBinding, "{\"amount\":27}", type).getAmount(), is(27));
        assertThat(method.serialize(jsonBinding, new Quantity<>(27), type), is("{\"amount\":27}"));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void resolvesArgumentsOfTheSameCollectionIndependently(BindingMethod method) {
        var type = new GenericType<Lists<Integer, String>>() { };
        var value = new Lists<>(List.of(1), List.of("two"));
        String json = method.serialize(jsonBinding, value, type);
        assertThat(method.deserialize(jsonBinding, json, type), is(value));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void readsRawGenericRecord(BindingMethod method) {
        assertThat(method.deserialize(jsonBinding, "{\"value\":\"raw\"}", Envelope.class), is(new Envelope<>("raw")));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void bindsArrayOfTypeArgument(BindingMethod method) {
        var type = new GenericType<ArrayValue<String>>() { };
        String json = method.serialize(jsonBinding, new ArrayValue<>(new String[] {"one"}), type);
        assertThat(json, is("{\"values\":[\"one\"]}"));
        assertThat(method.deserialize(jsonBinding, json, type).values(), is(new String[] {"one"}));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void bindsArrayOfParameterizedComponents(BindingMethod method) {
        var binding = JsonBinding.builder().addConverter(new CustomConverterTest.StringConverter()).build();
        var type = new GenericType<ArrayValue<List<String>>>() { };
        var value = method.deserialize(binding, "{\"values\":[[\"one\"]]}", type);
        assertThat(value.values()[0], is(List.of("one_deserialized")));
        assertThat(method.serialize(binding, value, type), is("{\"values\":[[\"one_deserialized_custom_converter\"]]}"));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void bindsConcreteBuilderResult(BindingMethod method) {
        var type = new GenericType<Built<Object>>() { };
        var value = method.deserialize(jsonBinding, "{\"value\":23}", type);
        assertThat(value.value(), is(23));
        assertThat(method.serialize(jsonBinding, value, type), is("{\"value\":23}"));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void distinguishesCollidingPropertyNamesWithStringTypeParameter(BindingMethod method) {
        var type = new GenericType<Collision<Integer>>() { };
        var value = method.deserialize(jsonBinding, "{\"liquid\":2,\"costarring\":1}", type);
        assertThat(value, is(new Collision<>(1, 2)));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void bindsTypeParametersNamedAfterAClassAndItsPackage(BindingMethod method) {
        var type = new GenericType<Value<String, Integer>>() { };
        var value = new Value<>("one", 2);
        String json = method.serialize(jsonBinding, value, type);
        assertThat(method.deserialize(jsonBinding, json, type), is(value));
    }

    @ParameterizedTest
    @EnumSource(BindingMethod.class)
    void usesAnnotatedDeserializerForAssignableTypeArguments(BindingMethod method) {
        String json = "{\"value\":\"hello\"}";
        var strings = new GenericType<Annotated<String>>() { };
        var objects = new GenericType<Annotated<Object>>() { };
        var sequences = new GenericType<Annotated<CharSequence>>() { };

        assertThat(method.deserialize(jsonBinding, json, strings).value, is("custom-hello"));
        assertThat(method.deserialize(jsonBinding, json, objects).value, is("custom-hello"));
        assertThat(method.deserialize(jsonBinding, json, sequences).value, is("custom-hello"));
        assertThat(method.deserialize(jsonBinding, "{\"value\":null}", strings).value, is("custom-null"));
    }

    @Test
    void rejectsIncompatibleDeserializerDuringConfiguration() {
        var integers = new GenericType<Annotated<Integer>>() { };
        var binding = JsonBinding.create();

        for (int i = 0; i < 2; i++) {
            JsonBindingException error = assertThrows(JsonBindingException.class, () -> binding.deserialize("{}", integers));
            assertThat(error.getMessage(), containsString("value"));
            assertThat(error.getMessage(), containsString("java.lang.Integer"));
            assertThat(error.getMessage(), containsString("java.lang.String"));
        }
        Annotated<Integer> bean = new Annotated<>();
        bean.value = 42;
        assertThat(binding.serialize(bean, integers), is("{\"value\":42}"));
    }

    @Test
    void rejectsIncompatibleDeserializerInNestedBindingsOnEveryAttempt() {
        var binding = JsonBinding.create();
        var type = new GenericType<List<Annotated<Integer>>>() { };
        for (int i = 0; i < 2; i++) {
            assertThrows(JsonBindingException.class, () -> binding.deserialize("[]", type));
        }
    }

    @Test
    void checksParameterizedDeserializerArguments() {
        var strings = new GenericType<AnnotatedList<String>>() { };
        var integers = new GenericType<AnnotatedList<Integer>>() { };
        var json = "{\"values\":\"hello\"}";

        assertThat(jsonBinding.deserialize(json, strings).values(), is(List.of("hello")));
        JsonBindingException error = assertThrows(JsonBindingException.class, () -> jsonBinding.deserialize("{}", integers));
        assertThat(error.getMessage(), containsString("java.util.List<java.lang.Integer>"));
        assertThat(error.getMessage(), containsString("java.util.List<java.lang.String>"));
    }

    @Test
    void configuresOnlyTheRequestedDirectionForNestedGenericBindings() {
        var binding = JsonBinding.create();
        var input = new GenericType<List<Envelope<Annotated<CharSequence>>>>() { };
        var output = new GenericType<List<Envelope<Annotated<Integer>>>>() { };

        var values = binding.deserialize("[{\"value\":{\"value\":\"hello\"}}]", input);
        assertThat(values.getFirst().value().value, is("custom-hello"));
        Annotated<Integer> bean = new Annotated<>();
        bean.value = 42;
        assertThat(binding.serialize(List.of(new Envelope<>(bean)), output), is("[{\"value\":{\"value\":42}}]"));
    }

    @Test
    void checksWildcardBoundsOnAnnotatedProperties() {
        var compatible = new GenericType<AnnotatedWildcard<CharSequence>>() { };
        var incompatible = new GenericType<AnnotatedWildcard<Number>>() { };
        var bounded = new GenericType<AnnotatedNumber<?>>() { };
        var explicit = new GenericType<AnnotatedNumber<? extends Serializable>>() { };
        var boundedList = new GenericType<AnnotatedBoundedList<?>>() { };

        assertThat(jsonBinding.deserialize("{\"values\":\"hello\"}", compatible).values().getFirst(), is("hello"));
        assertThrows(JsonBindingException.class, () -> jsonBinding.deserialize("{}", incompatible));
        assertThrows(JsonBindingException.class, () -> jsonBinding.deserialize("{}", bounded));
        assertThrows(JsonBindingException.class, () -> jsonBinding.deserialize("{}", explicit));
        assertThrows(JsonBindingException.class, () -> jsonBinding.deserialize("{}", boundedList));
    }

    @Test
    void preservesLowerBoundAlongsideDeclaredUpperBound() {
        var compatible = new GenericType<AnnotatedSequence<? super String>>() { };
        var incompatible = new GenericType<AnnotatedSequence<? super StringBuilder>>() { };

        assertThat(jsonBinding.deserialize("{\"values\":\"hello\"}", compatible).values().getFirst(), is("hello"));
        assertThrows(JsonBindingException.class, () -> jsonBinding.deserialize("{}", incompatible));
    }

    @Json.Entity
    record AnnotatedSequence<T extends CharSequence>(@Json.Deserializer(StringListDeserializer.class) List<T> values) {
    }

    @Json.Entity
    record AnnotatedWildcard<T>(@Json.Deserializer(StringListDeserializer.class) List<? extends T> values) {
    }

    @Json.Entity
    static class AnnotatedNumber<T extends Number> {
        @Json.Deserializer(StringValueDeserializer.class)
        T number;
    }

    @Json.Entity
    static class AnnotatedBoundedList<T extends List<Integer>> {
        @Json.Deserializer(StringListDeserializer.class)
        T values;
    }

    @Json.Entity
    static class Annotated<T> {
        @Json.Deserializer(StringValueDeserializer.class)
        T value;
    }

    @Json.Entity
    record AnnotatedList<T>(@Json.Deserializer(StringListDeserializer.class) List<T> values) {
    }

    static class StringValueDeserializer implements JsonDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser) {
            return "custom-" + parser.readString();
        }

        @Override
        public String deserializeNull() {
            return "custom-null";
        }

        @Override
        public GenericType<String> type() {
            return GenericType.STRING;
        }
    }

    static class StringListDeserializer implements JsonDeserializer<List<String>> {
        @Override
        public List<String> deserialize(JsonParser parser) {
            return List.of(parser.readString());
        }

        @Override
        public GenericType<List<String>> type() {
            return new GenericType<>() { };
        }
    }

    @Json.Entity
    record Collision<String>(int costarring, int liquid) {
    }

    @Json.Entity
    record Value<Type, java>(Type first, java second) {
    }

    @Json.Entity
    record ArrayValue<T>(T[] values) {
    }

    @Json.Entity
    record Envelope<T>(T value) {
    }

    @Json.Entity
    record Nested<T>(Map<Integer, List<T>> values) {
    }

    // These parameter names also exercise imports used by the generated converter.
    @Json.Entity
    record Lists<Type, JsonParser>(List<Type> first, List<JsonParser> second) {
        @Json.Creator
        static <A, B> Lists<A, B> of(List<A> first, List<B> second) {
            return new Lists<>(first, second);
        }
    }

    @Json.Entity
    @Json.BuilderInfo(Built.Builder.class)
    static class Built<T> {
        private final int value;

        private Built(int value) {
            this.value = value;
        }

        int value() {
            return value;
        }

        static class Builder {
            private int value;

            Builder value(int value) {
                this.value = value;
                return this;
            }

            Built<Object> build() {
                return new Built<>(value);
            }
        }
    }

    @Json.Entity
    static class Quantity<N extends Number> {
        private final N amount;

        @Json.Creator
        Quantity(N amount) {
            this.amount = amount;
        }

        N getAmount() {
            return amount;
        }
    }

    static class SuperParentClass<T, U> {

        private T superParentField;
        private U secondSuperParentField;
        private List<U> superParentList;

        T superParentField() {
            return superParentField;
        }

        void superParentField(T superParentField) {
            this.superParentField = superParentField;
        }

        U secondSuperParentField() {
            return secondSuperParentField;
        }

        void secondSuperParentField(U secondSuperParentField) {
            this.secondSuperParentField = secondSuperParentField;
        }

        List<U> superParentList() {
            return superParentList;
        }

        void superParentList(List<U> superParentList) {
            this.superParentList = superParentList;
        }
    }

    static class ParentClass<T> extends SuperParentClass<Integer, T> {

        private T parentField;

        T parentField() {
            return parentField;
        }

        void parentField(T parentField) {
            this.parentField = parentField;
        }

    }

    @Json.Entity
    static class ChildClass extends ParentClass<String> {

        private int childField;

        int childField() {
            return childField;
        }

        void childField(int childField) {
            this.childField = childField;
        }
    }

    @Json.Entity
    static class Container<T> {
        private T value;

        T getValue() {
            return value;
        }

        void setValue(T value) {
            this.value = value;
        }
    }

    @Json.Entity
    static class Pair<A, B> {
        private A first;
        private B second;

        A getFirst() {
            return first;
        }

        void setFirst(A first) {
            this.first = first;
        }

        B getSecond() {
            return second;
        }

        void setSecond(B second) {
            this.second = second;
        }
    }

    @Json.Entity
    static class Triple<A, B, C> {
        private A first;
        private B second;
        private C third;

        A getFirst() {
            return first;
        }

        void setFirst(A first) {
            this.first = first;
        }

        B getSecond() {
            return second;
        }

        void setSecond(B second) {
            this.second = second;
        }

        C getThird() {
            return third;
        }

        void setThird(C third) {
            this.third = third;
        }
    }

    @Json.Entity
    static class GenericClassWithMixedFields<T> {
        private String id;
        private String name;
        private T value;
        private List<String> tags;

        String getId() {
            return id;
        }

        void setId(String id) {
            this.id = id;
        }

        String getName() {
            return name;
        }

        void setName(String name) {
            this.name = name;
        }

        T getValue() {
            return value;
        }

        void setValue(T value) {
            this.value = value;
        }

        List<String> getTags() {
            return tags;
        }

        void setTags(List<String> tags) {
            this.tags = tags;
        }
    }
}
