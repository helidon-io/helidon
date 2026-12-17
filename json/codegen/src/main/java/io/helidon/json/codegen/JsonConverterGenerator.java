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

package io.helidon.json.codegen;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import io.helidon.codegen.classmodel.Annotation;
import io.helidon.codegen.classmodel.ClassBase;
import io.helidon.codegen.classmodel.Executable;
import io.helidon.codegen.classmodel.Javadoc;
import io.helidon.codegen.classmodel.Method;
import io.helidon.codegen.classmodel.TypeArgument;
import io.helidon.common.types.AccessModifier;
import io.helidon.common.types.ElementKind;
import io.helidon.common.types.TypeName;
import io.helidon.common.types.TypeNames;

import static io.helidon.codegen.CodegenUtil.capitalize;
import static io.helidon.json.codegen.ConvertedTypeInfo.needsResolving;
import static io.helidon.json.codegen.JsonTypes.BYTES;
import static java.util.function.Predicate.not;

class JsonConverterGenerator {

    static final String CONFIGURE_PARAM = "jsonBindingConfigurator";
    private static final int FNV_OFFSET_BASIS = 0x811c9dc5;
    private static final int FNV_PRIME = 0x01000193;
    private static final String PROPERTY_NAME_SUFFIX = "_";
    private static final String MISSING_SUFFIX = "_missing";
    private static final Supplier<?> DEFAULT_TYPE_VALUE = () -> null;
    private static final Map<TypeName, Supplier<?>> DEFAULT_TYPE_VALUES;
    private static final String WRITE_NULLS = "writeNulls";

    static {
        Map<TypeName, Supplier<?>> tmp = new HashMap<>();

        tmp.put(TypeNames.PRIMITIVE_BOOLEAN, () -> false);
        tmp.put(TypeNames.PRIMITIVE_BYTE, () -> 0);
        tmp.put(TypeNames.PRIMITIVE_SHORT, () -> 0);
        tmp.put(TypeNames.PRIMITIVE_INT, () -> 0);
        tmp.put(TypeNames.PRIMITIVE_LONG, () -> 0);
        tmp.put(TypeNames.PRIMITIVE_FLOAT, () -> "0.0F");
        tmp.put(TypeNames.PRIMITIVE_DOUBLE, () -> "0.0");
        tmp.put(TypeNames.OPTIONAL, () -> "@java.util.Optional@.empty()");
        tmp.put(TypeNames.OPTIONAL_INT, () -> "@java.util.OptionalInt@.empty()");
        tmp.put(TypeNames.OPTIONAL_DOUBLE, () -> "@java.util.OptionalDouble@.empty()");
        tmp.put(TypeNames.OPTIONAL_LONG, () -> "@java.util.OptionalLong@.empty()");

        DEFAULT_TYPE_VALUES = Map.copyOf(tmp);
    }

    private JsonConverterGenerator() {
    }

    static void generateConverter(ClassBase.Builder<?, ?> classBuilder, ConvertedTypeInfo converterInfo, boolean factory) {
        Set<String> localNames = new HashSet<>();
        for (JsonProperty property : converterInfo.jsonProperties().values()) {
            localNames.add(property.identifier() + PROPERTY_NAME_SUFFIX);
            if (property.required()) {
                localNames.add(convertToMissingName(property));
            }
        }
        GeneratedNames fieldNames = new GeneratedNames(localNames);
        TypeName converterInterfaceType = TypeName.builder()
                .from(JsonTypes.JSON_CONVERTER_TYPE)
                .addTypeArgument(converterInfo.wildcardsGenerics())
                .build();

        Map<String, TypeToConfigure> toConfigure = new HashMap<>();
        classBuilder.name(converterInfo.converterType().className())
                .addInterface(converterInterfaceType)
                .javadoc(Javadoc.builder()
                                 .add("Json converter for {@link " + converterInfo.originalType().fqName() + "}.")
                                 .build());

        boolean hasPolymorphicInfo = converterInfo.polymorphicInfo().isPresent();
        boolean specialPolyConverter = converterInfo.polymorphicInfo().map(PolymorphicInfo::classConverterMethods).orElse(false);
        if (hasPolymorphicInfo) {
            classBuilder.addField(field -> field.name("configurator").type(JsonTypes.JSON_BINDING_CONFIGURATOR).isVolatile(true))
                    .addMethod(method -> generatePolySerializeMethod(classBuilder,
                                                                     method,
                                                                     converterInfo,
                                                                     converterInfo.polymorphicInfo().get(),
                                                                     toConfigure,
                                                                     fieldNames))
                    .addMethod(method -> generatePolyDeserializeMethod(classBuilder,
                                                                       method,
                                                                       converterInfo,
                                                                       converterInfo.polymorphicInfo().get(),
                                                                       toConfigure,
                                                                       fieldNames));
        }
        if (!hasPolymorphicInfo || specialPolyConverter) {
            classBuilder.addMethod(method -> generateSerializeMethod(classBuilder,
                                                                     method,
                                                                     converterInfo,
                                                                     toConfigure,
                                                                     specialPolyConverter,
                                                                     fieldNames))
                    .addMethod(method -> generateDeserializeMethod(classBuilder,
                                                                   method,
                                                                   converterInfo,
                                                                   toConfigure,
                                                                   specialPolyConverter,
                                                                   fieldNames));
        }

        if (factory) {
            classBuilder.addMethod(method -> addConfigurationFactory(method, toConfigure, converterInfo, hasPolymorphicInfo));
            classBuilder.addMethod(method -> addTypeMethodFactory(method, converterInfo));
        } else {
            classBuilder.addMethod(method -> addConfigurationMethod(method, toConfigure, hasPolymorphicInfo));
            classBuilder.addMethod(method -> addTypeMethod(method, converterInfo));
        }
    }

    private static void generatePolySerializeMethod(ClassBase.Builder<?, ?> classBuilder,
                                                    Method.Builder method,
                                                    ConvertedTypeInfo converterInfo,
                                                    PolymorphicInfo polymorphicInfo,
                                                    Map<String, TypeToConfigure> toConfigure,
                                                    GeneratedNames fieldNames) {
        method.name("serialize")
                .addParameter(JsonTypes.JSON_GENERATOR, "generator")
                .addParameter(converterInfo.wildcardsGenerics(), "instance")
                .addParameter(TypeNames.PRIMITIVE_BOOLEAN, WRITE_NULLS)
                .addAnnotation(Annotation.create(Override.class));

        Set<String> createdSerializers = new HashSet<>();
        Map<String, TypeName> aliases = polymorphicInfo.aliases();
        boolean first = true;
        for (TypeName typeName : aliases.values()) {
            TypeName resolved = typeName.boxed();
            String fieldName = fieldNames.serializer(typeName, "serializer" + ensureUpperStart(typeName));
            if (!createdSerializers.contains(fieldName)) {
                createdSerializers.add(fieldName);
                TypeName converterType = TypeName.builder()
                        .from(JsonTypes.JSON_SERIALIZER_TYPE)
                        .addTypeArgument(resolved)
                        .build();
                classBuilder.addField(fieldBuilder -> fieldBuilder.name(fieldName)
                        .isVolatile(true)
                        .type(converterType));
                toConfigure.putIfAbsent(fieldName,
                                        new TypeToConfigure(TypeConfigMode.SERIALIZATION,
                                                            fieldName,
                                                            resolved,
                                                            typeName));
            }
            if (first) {
                first = false;
                method.addContent("if (instance instanceof ");
            } else {
                method.addContent("}") //Automatic padding decrease
                        .addContent(" else if (instance instanceof ");
            }
            method.addContent(resolved)
                    .addContentLine(" _instance) {")
                    .addContentLine(fieldName + ".serialize(generator, _instance, writeNulls);");
        }
        if (polymorphicInfo.classConverterMethods()) {
            if (!first) {
                method.addContent("}") //Automatic padding decrease
                        .addContent(" else ");
            }
            first = false;
            method.addContent("if (instance.getClass() == ")
                    .addContent(converterInfo.originalType())
                    .addContentLine(".class) {")
                    .addContentLine("serializeSelf(generator, instance);");
        }
        TypeName serializerType = TypeName.builder()
                .from(JsonTypes.JSON_SERIALIZER_TYPE)
                .addTypeArgument(converterInfo.originalType())
                .build();
        if (!first) {
            method.addContent("}") //Automatic padding decrease
                    .addContentLine(" else {");
        }
        method.addContent(serializerType)
                .addContent(" defaultSerializer = (")
                .addContent(serializerType)
                .addContentLine(") configurator.serializer(instance.getClass());");
        method.addContentLine("if (defaultSerializer == this) {");
        method.addContent("throw new ")
                .addContent(JsonTypes.JSON_BINDING_EXCEPTION)
                .addContentLine("(\"Obtained the same serializer. "
                                        + "This would cause an infinite cycle. Type: \" + instance.getClass());");
        method.addContentLine("}");
        method.addContentLine("defaultSerializer.serialize(generator, instance, writeNulls);");
        if (!first) {
            method.addContent("}");
        }
    }

    private static void generatePolyDeserializeMethod(ClassBase.Builder<?, ?> classBuilder,
                                                      Method.Builder method,
                                                      ConvertedTypeInfo converterInfo,
                                                      PolymorphicInfo polymorphicInfo,
                                                      Map<String, TypeToConfigure> toConfigure,
                                                      GeneratedNames fieldNames) {
        Set<String> createdDeserializers = new HashSet<>();
        boolean hasDefault = polymorphicInfo.defaultSubtype().isPresent();

        method.name("deserialize")
                .returnType(converterInfo.wildcardsGenerics())
                .addParameter(JsonTypes.JSON_PARSER, "parser")
                .addAnnotation(Annotation.create(Override.class))
                .addContent(byte.class).addContentLine(" lastByte = parser.currentByte();")
                .addContent("if (lastByte != ")
                .addContent(BYTES)
                .addContentLine(".BRACE_OPEN_BYTE) {")
                .addContentLine("throw parser.createException(\"Expected '{' to start an object\", lastByte);")
                .addContentLine("}")
                .addContentLine("parser.mark();")
                .addContentLine("lastByte = parser.nextToken();")
                .addContent("if (lastByte == ")
                .addContent(BYTES)
                .addContentLine(".BRACE_CLOSE_BYTE) {");

        if (hasDefault) {
            addPolyDeserializerInvocation(classBuilder,
                                          method,
                                          toConfigure,
                                          polymorphicInfo.defaultSubtype().get(),
                                          createdDeserializers,
                                          true,
                                          fieldNames);
        } else {
            method.addContentLine("throw parser.createException(\"Missing property containing alias\", lastByte);");
        }
        method.addContent("}")
                .addContent(" else if (lastByte != ")
                .addContent(BYTES)
                .addContentLine(".DOUBLE_QUOTE_BYTE) {")
                .addContentLine("throw parser.createException(\"Expected '\\\"' as a key start\", lastByte);")
                .addContentLine("}");

        String polyPropertyName = polymorphicInfo.property();
        int polyPropertyHash = calculateNameHash(polyPropertyName);
        method.addContentLine("int hash = parser.readStringAsHash();")
                .addContentLine("if (hash != " + polyPropertyHash + ") { //Property name: " + polyPropertyName)
                .increaseContentPadding();
        if (hasDefault) {
            addPolyDeserializerInvocation(classBuilder,
                                          method,
                                          toConfigure,
                                          polymorphicInfo.defaultSubtype().get(),
                                          createdDeserializers,
                                          true,
                                          fieldNames);
        } else if (polymorphicInfo.classConverterMethods()) {
            method.addContentLine("parser.resetToMark();")
                    .addContentLine("return deserializeSelf(parser);");
        } else {
            method.addContentLine("throw parser.createException(\"Missing property containing alias\");");
        }
        method.addContentLine("}");
        method.addContentLine("lastByte = parser.nextToken();")
                .addContent("if (lastByte != ")
                .addContent(BYTES)
                .addContentLine(".COLON_BYTE) {")
                .addContentLine("throw parser.createException(\"Expected ':' to separate key and value\", lastByte);")
                .addContentLine("}")
                .addContentLine("lastByte = parser.nextToken();")
                .addContent("if (lastByte != ")
                .addContent(BYTES)
                .addContentLine(".DOUBLE_QUOTE_BYTE) {")
                .addContentLine("throw parser.createException(\"Expected '\\\"' as an alias value\", lastByte);")
                .addContentLine("}")
                .addContentLine("parser.clearMark();");
        Map<Integer, List<AliasInfo>> aliasHashes = polymorphicInfo.aliases()
                .entrySet()
                .stream()
                .map(it -> new AliasInfo(it.getKey(), it.getValue()))
                .collect(Collectors.groupingBy(it -> calculateNameHash(it.alias())));
        boolean collisionsDetected = aliasHashes.size() != polymorphicInfo.aliases().size(); //Hash collisions detected
        if (collisionsDetected) {
            method.addContentLine("parser.mark();");
        }
        method.addContentLine("hash = parser.readStringAsHash();")
                .addContentLine("lastByte = parser.nextToken();")
                .addContent("if (lastByte == ")
                .addContent(BYTES)
                .addContentLine(".COMMA_BYTE) {")
                .addContentLine("parser.nextToken();")
                .addContent("}")
                .addContent(" else if (lastByte != ")
                .addContent(BYTES)
                .addContentLine(".BRACE_CLOSE_BYTE) {")
                .addContentLine("throw parser.createException(\"Expected ',' or '}' as the next bytes\", lastByte);")
                .addContentLine("}");

        processAliasValues(classBuilder,
                           method,
                           polymorphicInfo,
                           toConfigure,
                           aliasHashes,
                           createdDeserializers,
                           collisionsDetected,
                           fieldNames);
    }

    @SuppressWarnings("checkstyle:ParameterNumber")
    private static void processAliasValues(ClassBase.Builder<?, ?> classBuilder,
                                           Method.Builder method,
                                           PolymorphicInfo polymorphicInfo,
                                           Map<String, TypeToConfigure> toConfigure,
                                           Map<Integer, List<AliasInfo>> aliasHashes,
                                           Set<String> createdDeserializers,
                                           boolean collisionsDetected,
                                           GeneratedNames fieldNames) {
        boolean switchUsed = polymorphicInfo.aliases().size() > 9;
        if (switchUsed) {
            method.addContentLine("switch (hash) { ");
        }
        boolean first = true;
        for (Map.Entry<Integer, List<AliasInfo>> entry : aliasHashes.entrySet()) {
            int aliasHash = entry.getKey();
            String alias = entry.getValue().getFirst().alias();
            String constantName = fieldNames.unique(constantName("alias_" + alias));
            classBuilder.addField(builder -> builder.isFinal(true)
                    .isStatic(true)
                    .type(int.class)
                    .name(constantName)
                    .defaultValue(String.valueOf(aliasHash)));
            if (switchUsed) {
                method.addContentLine("case " + constantName + ":");
                method.increaseContentPadding();
            } else if (first) {
                method.addContentLine("if (hash == " + constantName + ") {");
                first = false;
            } else {
                method.addContentLine(" else if (hash == " + constantName + ") {");
            }
            if (entry.getValue().size() > 1) {
                method.addContentLine("parser.resetToMark();");
                method.addContentLine("String name = parser.readString();");
                method.addContentLine("parser.nextToken(); // Token : was already checked before");
                method.addContentLine("parser.nextToken();");
                method.addContentLine("switch(name) {");
                for (AliasInfo aliasInfo : entry.getValue()) {
                    String deserializationName = aliasInfo.alias();
                    method.addContentLine("case \"" + deserializationName + "\":").padContent();
                    addPolyDeserializerInvocation(classBuilder,
                                                  method,
                                                  toConfigure,
                                                  aliasInfo.boundType(),
                                                  createdDeserializers,
                                                  false,
                                                  fieldNames);
                }
                method.addContentLine("default:").padContent();
                method.addContentLine("throw parser.createException(\"Unknown alias value: \" + name);");
                method.addContentLine("}");
            } else {
                if (collisionsDetected) {
                    method.addContentLine("parser.clearMark();");
                }
                addPolyDeserializerInvocation(classBuilder,
                                              method,
                                              toConfigure,
                                              entry.getValue().getFirst().boundType(),
                                              createdDeserializers,
                                              false,
                                              fieldNames);
            }
            if (!switchUsed) {
                method.addContent("}");
            } else {
                method.decreaseContentPadding();
            }
        }
        if (switchUsed) {
            method.addContentLine("default:").padContent();
        } else if (!first) {
            method.addContentLine();
        }
        if (collisionsDetected) {
            method.addContentLine("parser.clearMark();");
        }
        method.addContentLine("throw parser.createException(\"Unknown alias value\");");
        if (switchUsed) {
            method.addContentLine("}");
        }
    }

    private static void addPolyDeserializerInvocation(ClassBase.Builder<?, ?> classBuilder,
                                                      Method.Builder method,
                                                      Map<String, TypeToConfigure> toConfigure,
                                                      TypeName type,
                                                      Set<String> createdDeserializers,
                                                      boolean resetToMark,
                                                      GeneratedNames fieldNames) {
        String fieldName = fieldNames.deserializer(type, "deserializer" + ensureUpperStart(type));
        if (!createdDeserializers.contains(fieldName)) {
            createdDeserializers.add(fieldName);
            TypeName converterType = TypeName.builder()
                    .from(JsonTypes.JSON_DESERIALIZER_TYPE)
                    .addTypeArgument(type)
                    .build();
            classBuilder.addField(fieldBuilder -> fieldBuilder.name(fieldName)
                    .isVolatile(true)
                    .type(converterType));
            toConfigure.putIfAbsent(fieldName,
                                    new TypeToConfigure(TypeConfigMode.DESERIALIZATION,
                                                        fieldName,
                                                        type,
                                                        type));
        }
        if (resetToMark) {
            method.addContentLine("parser.resetToMark();");
            method.addContentLine("return " + fieldName + ".deserialize(parser);");
        } else {
            method.addContent("return " + fieldName + ".deserialize(")
                    .addContent(JsonTypes.OBJECT_START_PARSER)
                    .addContentLine(".create(parser));");
        }
    }

    private static void addConfigurationMethod(Method.Builder method,
                                               Map<String, TypeToConfigure> toConfigure,
                                               boolean saveConfigurator) {
        method.name("configure")
                .addAnnotation(Annotation.create(Override.class))
                .addParameter(JsonTypes.JSON_BINDING_CONFIGURATOR, CONFIGURE_PARAM);

        if (saveConfigurator) {
            method.addContentLine("this.configurator = " + CONFIGURE_PARAM + ";");
        }

        initializeNoRuntimeResolving(method, toConfigure.values());
    }

    private static void addConfigurationFactory(Method.Builder method,
                                                Map<String, TypeToConfigure> toConfigure,
                                                ConvertedTypeInfo convertedTypeInfo,
                                                boolean saveConfigurator) {
        method.name("configure")
                .addAnnotation(Annotation.create(Override.class))
                .addParameter(JsonTypes.JSON_BINDING_CONFIGURATOR, CONFIGURE_PARAM);

        if (saveConfigurator) {
            method.addContentLine("this.configurator = " + CONFIGURE_PARAM + ";");
        }

        // A nested property can support one direction without a codec for the other.
        var codecs = toConfigure.values().stream()
                .collect(Collectors.partitioningBy(entry -> entry.mode() == TypeConfigMode.DESERIALIZATION));
        method.addContentLine("if (deserializing) {");
        initializeFactory(method, codecs.get(true), convertedTypeInfo);
        method.addContent("}").addContentLine(" else {");
        initializeFactory(method, codecs.get(false), convertedTypeInfo);
        method.addContentLine("}");
    }

    private static void initializeFactory(Method.Builder method,
                                          Collection<TypeToConfigure> toConfigure,
                                          ConvertedTypeInfo convertedTypeInfo) {
        List<TypeToConfigure> needsRuntimeResolving = toConfigure.stream()
                .filter(it -> needsResolving(it.resolved))
                .toList();

        if (needsRuntimeResolving.isEmpty()) {
            initializeNoRuntimeResolving(method, toConfigure);
            return;
        }

        // Resolve the actual arguments (or the declared erasures for a raw class) once, during configuration.
        List<TypeName> parameters = convertedTypeInfo.originalType().typeArguments();
        method.addContent(Type.class).addContentLine("[] typeArguments;")
                .addContent("if (type instanceof ").addContent(ParameterizedType.class).addContentLine(" parameterizedType) {")
                .addContentLine("typeArguments = parameterizedType.getActualTypeArguments();")
                .addContent("}").addContentLine(" else {")
                .addContent("typeArguments = new ").addContent(Type.class).addContentLine("[" + parameters.size() + "];");
        Map<String, Consumer<Method.Builder>> resolved = new HashMap<>();
        for (int i = 0; i < parameters.size(); i++) {
            TypeName parameter = parameters.get(i);
            String variable = "typeArguments[" + i + "]";
            method.addContent(variable + " = ").addContent(rawBound(parameter)).addContentLine(".class;");
            resolved.put(parameter.className(), builder -> builder.addContent(variable));
        }
        method.addContentLine("}");

        if (needsRuntimeResolving.stream().anyMatch(entry -> entry.custom().isPresent())) {
            addDeclaredBounds(method, parameters, resolved);
        }

        // Check the annotations before looking up any other codecs, which may refer back to this converter.
        for (TypeToConfigure entry : needsRuntimeResolving) {
            if (entry.custom().isPresent()) {
                var custom = entry.custom().get();
                var argument = runtimeType(method, entry.resolved(), resolved, true);
                method.addContent(entry.fieldName() + " = ")
                        .addContent(JsonTypes.JSON_BINDING_CONFIGURATOR).addContent(".checkedDeserializer(");
                argument.accept(method);
                method.addContent(", " + custom.reference() + ", ").addContentLiteral(custom.property()).addContentLine(");");
            }
        }
        initializeNoRuntimeResolving(method, toConfigure);
        for (TypeToConfigure entry : needsRuntimeResolving) {
            if (entry.custom().isEmpty()) {
                var argument = runtimeType(method, entry.resolved(), resolved, false);
                method.addContent(entry.fieldName() + " = " + CONFIGURE_PARAM + "." + entry.mode().method + "(");
                argument.accept(method);
                method.addContentLine(");");
            }
        }
    }

    private static void addDeclaredBounds(Method.Builder method,
                                           List<TypeName> parameters,
                                           Map<String, Consumer<Method.Builder>> resolved) {
        for (int i = 0; i < parameters.size(); i++) {
            List<TypeName> bounds = parameters.get(i).upperBounds();
            if (bounds.isEmpty() || bounds.equals(List.of(TypeNames.OBJECT))) {
                continue;
            }
            // The requested wildcard and the entity's declared bounds must all hold.
            String variable = "typeArguments[" + i + "]";
            method.addContent("if (" + variable + " instanceof ").addContent(WildcardType.class)
                    .addContentLine(" wildcard) {");
            // Resolved variables declared within this block cannot be reused outside it.
            var scoped = new HashMap<>(resolved);
            var arguments = bounds.stream().map(bound -> runtimeType(method, bound, scoped, true)).toList();
            method.addContentLine("typeArguments = typeArguments.clone();")
                    .addContent(variable + " = ").addContent(JsonTypes.JSON_BINDING_CONFIGURATOR)
                    .addContent(".wildcardType(").addContent(List.class).addContent(".of(wildcard.getUpperBounds()[0]");
            for (var argument : arguments) {
                method.addContent(", ");
                argument.accept(method);
            }
            method.addContent("), ").addContent(List.class).addContentLine(".of(wildcard.getLowerBounds()));")
                    .addContentLine("}");
        }
    }

    private static TypeName rawBound(TypeName type) {
        if (type.generic()) {
            return type.upperBounds().isEmpty() ? TypeNames.OBJECT : rawBound(type.upperBounds().getFirst());
        }
        return type.genericTypeName();
    }

    private static Consumer<Method.Builder> runtimeType(Method.Builder method,
                                                        TypeName type,
                                                        Map<String, Consumer<Method.Builder>> resolved,
                                                        boolean preserveWildcards) {
        if (type.wildcard()) {
            TypeName upper = type.upperBounds().isEmpty() ? TypeNames.OBJECT : type.upperBounds().getFirst();
            if (!preserveWildcards) {
                return runtimeType(method, upper, resolved, false);
            }
            boolean lower = !type.lowerBounds().isEmpty();
            var bound = runtimeType(method, lower ? type.lowerBounds().getFirst() : upper, resolved, true);
            return builder -> {
                builder.addContent(JsonTypes.JSON_BINDING_CONFIGURATOR).addContent(".wildcardType(")
                        .addContent(List.class).addContent(".of(");
                if (lower) {
                    builder.addContent(Object.class).addContent(".class), ").addContent(List.class).addContent(".of(");
                    bound.accept(builder);
                } else {
                    bound.accept(builder);
                    builder.addContent("), ").addContent(List.class).addContent(".of(");
                }
                builder.addContent("))");
            };
        }
        String key = type.generic() && !type.array() ? type.className() : type.resolvedName();
        if (preserveWildcards && key.contains("?")) {
            key = "declared:" + key;
        }
        var existing = resolved.get(key);
        if (existing != null) {
            return existing;
        }
        if (type.array() && needsResolving(type)) {
            var component = runtimeType(method, type.componentType().orElseThrow(), resolved, preserveWildcards);
            String variable = "arrayType" + resolved.size();
            method.addContent(Type.class).addContent(" " + variable + " = ")
                    .addContent(JsonTypes.JSON_BINDING_CONFIGURATOR).addContent(".arrayType(");
            component.accept(method);
            method.addContentLine(");");
            Consumer<Method.Builder> reference = builder -> builder.addContent(variable);
            resolved.put(key, reference);
            return reference;
        }
        if (type.typeArguments().isEmpty()) {
            return builder -> builder.addContent(type).addContent(".class");
        }
        var arguments = type.typeArguments().stream()
                .map(arg -> runtimeType(method, arg, resolved, preserveWildcards))
                .toList();
        String variable = "genericType" + resolved.size();
        method.addContent("var " + variable + " = ").addContent(TypeNames.GENERIC_TYPE).addContentLine(".builder()")
                .increaseContentPadding()
                .increaseContentPadding()
                .addContent(".baseType(").addContent(type.genericTypeName()).addContentLine(".class)");
        for (var argument : arguments) {
            method.addContent(".addGenericParameter(");
            argument.accept(method);
            method.addContentLine(")");
        }
        method.addContentLine(".build().type();").decreaseContentPadding().decreaseContentPadding();
        Consumer<Method.Builder> reference = builder -> builder.addContent(variable);
        resolved.put(key, reference);
        return reference;
    }

    private static void initializeNoRuntimeResolving(Executable.Builder<?, ?> method, Collection<TypeToConfigure> toConfigure) {
        List<TypeToConfigure> doNotNeedRuntimeResolving = toConfigure
                .stream()
                .filter(not(it -> needsResolving(it.resolved)))
                .toList();

        for (TypeToConfigure typeToConfigure : doNotNeedRuntimeResolving) {
            TypeName typeName = typeToConfigure.original;
            String fieldName = typeToConfigure.fieldName();
            String obtainMethod = typeToConfigure.mode.method;
            if (typeName.typeArguments().isEmpty()) {
                method.addContent(fieldName + " = " + CONFIGURE_PARAM + "." + obtainMethod + "(")
                        .addContent(typeName)
                        .addContentLine(".class);");
            } else {
                method.addContent(fieldName + " = " + CONFIGURE_PARAM + "." + obtainMethod + "(new ")
                        .addContent(TypeNames.GENERIC_TYPE)
                        .addContent("<")
                        .addContent(typeName)
                        .addContentLine(">() {});");
            }
        }
    }

    private static void generateSerializeMethod(ClassBase.Builder<?, ?> classBuilder,
                                                Method.Builder method,
                                                ConvertedTypeInfo converterInfo,
                                                Map<String, TypeToConfigure> toConfigure,
                                                boolean specialPolyConverter,
                                                GeneratedNames fieldNames) {
        if (specialPolyConverter) {
            method.name("serializeSelf")
                    .addParameter(JsonTypes.JSON_GENERATOR, "generator")
                    .addParameter(converterInfo.wildcardsGenerics(), "instance")
                    .accessModifier(AccessModifier.PRIVATE);
        } else {
            method.name("serialize")
                    .addParameter(JsonTypes.JSON_GENERATOR, "generator")
                    .addParameter(converterInfo.wildcardsGenerics(), "instance")
                    .addParameter(TypeNames.PRIMITIVE_BOOLEAN, WRITE_NULLS)
                    .addAnnotation(Annotation.create(Override.class));
        }
        method.addContentLine("generator.writeObjectStart();");

        addExtraProperties(method, converterInfo);

        List<JsonProperty> jsonProperties = converterInfo.jsonProperties()
                .values()
                .stream()
                .filter(JsonConverterGenerator::usableForSerialization)
                .sorted((o1, o2) -> converterInfo.orderedProperties()
                        .compare(o1.serializationName().orElseThrow(),
                                 o2.serializationName().orElseThrow()))
                .toList();

        Set<String> createdSerializers = new HashSet<>();
        for (JsonProperty jsonProperty : jsonProperties) {
            String key = jsonProperty.serializationName().orElseThrow();
            String keyFieldName = fieldNames.unique(constantName(key) + "_KEY");
            classBuilder.addField(field -> field.name(keyFieldName)
                    .type(JsonTypes.JSON_KEY)
                    .isStatic(true)
                    .isFinal(true)
                    .addContent(JsonTypes.JSON_KEY)
                    .addContent(".create(")
                    .addContentLiteral(key)
                    .addContent(")"));

            String fieldName = jsonProperty.serializer()
                    .map(serializer -> {
                        String constantName = fieldNames.unique(constantName(key) + "_SERIALIZER");
                        classBuilder.addField(field -> field.name(constantName)
                                .type(serializer)
                                .isStatic(true)
                                .isFinal(true)
                                .addContent("new ").addContent(serializer).addContent("()"));
                        return constantName;
                    })
                    .orElseGet(() -> {
                        TypeName type = jsonProperty.serializationType().orElseThrow();
                        TypeName resolved = type.boxed();
                        String fn;
                        if (!resolved.typeArguments().isEmpty()) {
                            fn = fieldNames.unique("serializer" + capitalize(key));
                        } else {
                            fn = fieldNames.serializer(type, "serializer" + ensureUpperStart(type));
                        }
                        if (!createdSerializers.contains(fn)) {
                            TypeName serializerArgument = serializerValueType(resolved);
                            createdSerializers.add(fn);
                            TypeName converterType = TypeName.builder()
                                    .from(JsonTypes.JSON_SERIALIZER_TYPE)
                                    .addTypeArgument(serializerArgument)
                                    .build();
                            classBuilder.addField(fieldBuilder -> fieldBuilder.name(fn)
                                    .isVolatile(true)
                                    .type(converterType));
                            toConfigure.putIfAbsent(fn,
                                                    new TypeToConfigure(TypeConfigMode.SERIALIZATION,
                                                                        fn,
                                                                        resolved,
                                                                        type));
                        }
                        return fn;
                    });

            String accessor = jsonProperty.getterName()
                    .filter(getterName -> !jsonProperty.getterIgnored().orElse(false))
                    .map(getterName -> getterName + "()")
                    .or(jsonProperty::fieldName)
                    .orElseThrow();

            method.addContent(JsonTypes.JSON_SERIALIZERS)
                    .addContentLine(".serialize(generator, " + fieldName + ", "
                                            + "instance." + accessor + ", "
                                            + keyFieldName + ", "
                                            + jsonProperty.nullable() + ");");
        }
        method.addContentLine("generator.writeObjectEnd();");
    }

    private static TypeName serializerValueType(TypeName type) {
        if (!needsResolving(type)) {
            return type;
        }
        if (type.generic()) {
            return TypeNames.OBJECT;
        }
        // The serialized instance has wildcard type arguments, even when its configured codec is more specific.
        return TypeName.builder(type)
                .typeArguments(type.typeArguments().stream()
                                       .map(arg -> needsResolving(arg) ? TypeArgument.create("?") : arg)
                                       .toList())
                .build();
    }

    private static void addExtraProperties(Method.Builder method, ConvertedTypeInfo converterInfo) {
        for (Map.Entry<String, String> entry : converterInfo.extraProperties().entrySet()) {
            method.addContentLine("generator.write(\"" + entry.getKey() + "\", \"" + entry.getValue() + "\");");
        }
    }

    private static boolean usableForSerialization(JsonProperty property) {
        if ((property.getterIgnored().isPresent() && property.getterIgnored().get()) || property.getterName().isEmpty()) {
            return !property.fieldIgnored() && property.directFieldRead();
        } else if (property.fieldIgnored()) {
            return false; //Field is ignored
        }
        return property.getterName().isPresent();
    }

    /**
     * Generates the deserialize method that parses JSON object into the target type.
     * Handles different creation patterns: constructors, factory methods, builders.
     */
    private static void generateDeserializeMethod(ClassBase.Builder<?, ?> classBuilder,
                                                  Method.Builder method,
                                                  ConvertedTypeInfo converterInfo,
                                                  Map<String, TypeToConfigure> toConfigure,
                                                  boolean specialPolyConverter,
                                                  GeneratedNames fieldNames) {
        CreatorInfo creatorInfo = converterInfo.creatorInfo();
        ElementKind creatorKind = creatorInfo.creatorKind();
        boolean hasCreator = creatorKind != null && !creatorInfo.parameters().isEmpty();
        boolean hasBuilder = converterInfo.builderInfo().isPresent();
        List<JsonProperty> jsonProperties = converterInfo.jsonProperties()
                .values()
                .stream()
                .filter(JsonConverterGenerator::usableForDeserialization)
                .toList();

        if (specialPolyConverter) {
            method.name("deserializeSelf")
                    .returnType(converterInfo.wildcardsGenerics())
                    .addParameter(JsonTypes.JSON_PARSER, "parser")
                    .accessModifier(AccessModifier.PRIVATE);
        } else {
            method.name("deserialize")
                    .returnType(converterInfo.wildcardsGenerics())
                    .addParameter(JsonTypes.JSON_PARSER, "parser")
                    .addAnnotation(Annotation.create(Override.class));
        }
        method.addContent(byte.class).addContentLine(" lastByte = parser.currentByte();")
                .addContent("if (lastByte != ")
                .addContent(BYTES)
                .addContentLine(".BRACE_OPEN_BYTE) {")
                .addContentLine("throw parser.createException(\"Expected '{' to start an object\", lastByte);")
                .addContentLine("}")
                .addContentLine("lastByte = parser.nextToken();");
        createPreProcessingVariables(method, converterInfo, jsonProperties, hasCreator, creatorKind, creatorInfo, hasBuilder);
        earlyReturnForEmptyObjects(method, converterInfo, jsonProperties, hasCreator, creatorKind, creatorInfo, hasBuilder);
        propertyProcessing(classBuilder, method, converterInfo, toConfigure, jsonProperties, hasCreator, hasBuilder, fieldNames);
        createFinalInstanceCreation(method, converterInfo, jsonProperties, hasCreator, creatorKind, creatorInfo, hasBuilder);
    }

    private static boolean usableForDeserialization(JsonProperty property) {
        if ((property.setterIgnored().isPresent() && property.setterIgnored().get()) || property.setterName().isEmpty()) {
            if (property.fieldIgnored()) {
                return false; //Field is ignored
            }
            if (property.usedInBuilder() || property.usedInCreator()) {
                return true;
            }
            return property.directFieldWrite();
        } else if (property.fieldIgnored()) {
            return false; //Field is ignored
        }
        return property.setterName().isPresent();
    }

    private static void createFinalInstanceCreation(Method.Builder method,
                                                    ConvertedTypeInfo converterInfo,
                                                    List<JsonProperty> jsonProperties,
                                                    boolean hasCreator,
                                                    ElementKind creatorKind,
                                                    CreatorInfo creatorInfo,
                                                    boolean hasBuilder) {
        jsonProperties.stream()
                .filter(JsonProperty::required)
                .forEach(property -> {
                    String name = JsonConverterGenerator.convertToMissingName(property);
                    method.addContentLine("if (" + name + ") {")
                            .addContent("throw parser.createException(\"Property \\\"")
                            .addContent(property.deserializationName().orElseThrow())
                            .addContentLine("\\\" was required to be present in the JSON, but was missing.\");")
                            .addContentLine("}");
                });
        if (hasCreator) {
            TypeName originalType = converterInfo.instanceType();
            if (creatorKind == ElementKind.METHOD) {
                method.addContent(originalType).addContent(" instance = ")
                        .addContent(originalType.genericTypeName()).addContent("." + creatorInfo.method() + "(");
            } else {
                method.addContent(originalType).addContent(" instance = new ")
                        .addContent(originalType).addContent("(");
            }
            method.addContent(creatorArguments(converterInfo, creatorInfo)).addContentLine(");");
            for (JsonProperty property : jsonProperties) {
                if (!property.usedInCreator()) {
                    if (property.directFieldWrite()) {
                        method.addContentLine("instance." + property.fieldName().orElseThrow() + " = "
                                                      + property.identifier() + PROPERTY_NAME_SUFFIX + ";");
                    } else {
                        method.addContentLine("instance." + property.setterName().orElseThrow() + "("
                                                      + property.identifier() + PROPERTY_NAME_SUFFIX + ");");
                    }
                }
            }
        } else if (hasBuilder) {
            BuilderInfo builderInfo = converterInfo.builderInfo().get();
            method.addContent("var instance = builder.")
                    .addContent(builderInfo.buildMethodName())
                    .addContentLine("();");
            for (JsonProperty property : jsonProperties) {
                if (property.usedInBuilder()) {
                    //This property is handled by the builder
                    continue;
                }
                if (property.directFieldWrite()) {
                    method.addContentLine("instance." + property.fieldName().orElseThrow() + " = "
                                                  + property.identifier() + PROPERTY_NAME_SUFFIX + ";");
                } else {
                    method.addContentLine("instance." + property.setterName().orElseThrow() + "("
                                                  + property.identifier() + PROPERTY_NAME_SUFFIX + ");");
                }
            }
        }
        method.addContentLine("return instance;");
    }

    @SuppressWarnings("checkstyle:ParameterNumber")
    private static void propertyProcessing(ClassBase.Builder<?, ?> classBuilder,
                                           Method.Builder method,
                                           ConvertedTypeInfo converterInfo,
                                           Map<String, TypeToConfigure> toConfigure,
                                           List<JsonProperty> jsonProperties,
                                           boolean hasCreator,
                                           boolean hasBuilder,
                                           GeneratedNames fieldNames) {
        boolean hasProperties = !jsonProperties.isEmpty();

        method.addContentLine("while(true) {")
                .addContent("if (lastByte != ")
                .addContent(BYTES)
                .addContentLine(".DOUBLE_QUOTE_BYTE) {")
                .addContentLine("throw parser.createException(\"Expected '\\\"' as a key start\", lastByte);")
                .addContentLine("}");
        Map<Integer, List<JsonProperty>> hashes = jsonProperties.stream()
                .collect(Collectors.groupingBy(jsonProperty ->
                                                       calculateNameHash(jsonProperty.deserializationName().orElseThrow())));
        boolean collisionsDetected = hashes.size() != jsonProperties.size(); //Hash collisions detected
        if (collisionsDetected) {
            method.addContentLine("parser.mark();");
        }
        if (hasProperties) {
            method.addContent(int.class).addContentLine(" hash = parser.readStringAsHash();");
        } else {
            method.addContentLine("parser.skip();");
        }
        method.addContentLine("lastByte = parser.nextToken();")
                .addContent("if (lastByte != ")
                .addContent(BYTES)
                .addContentLine(".COLON_BYTE) {")
                .addContentLine("throw parser.createException(\"Expected ':' to separate key and value\", lastByte);")
                .addContentLine("}")
                .addContentLine("parser.nextToken();");
        if (hasProperties) {
            boolean switchUsed = jsonProperties.size() > 9;
            if (switchUsed) {
                method.addContentLine("switch(hash) {");
            }
            boolean first = true;
            for (Map.Entry<Integer, List<JsonProperty>> entry : hashes.entrySet()) {
                    JsonProperty jsonProperty = entry.getValue().getFirst();
                    String constantName = fieldNames.unique(constantName(jsonProperty.deserializationName().orElseThrow()));
                    classBuilder.addField(builder -> builder.isFinal(true)
                            .isStatic(true)
                            .type(int.class)
                            .name(constantName)
                            .defaultValue(String.valueOf(entry.getKey())));
                    if (switchUsed) {
                        method.addContentLine("case " + constantName + ":");
                        method.increaseContentPadding();
                    } else if (first) {
                        method.addContentLine("if (hash == " + constantName + ") {");
                        first = false;
                    } else {
                        method.addContentLine(" else if (hash == " + constantName + ") {");
                    }
                    if (entry.getValue().size() > 1) {
                        method.addContentLine("parser.resetToMark();");
                        method.addContentLine("String name = parser.readString();");
                        method.addContentLine("parser.nextToken(); // Token : was already checked before");
                        method.addContentLine("parser.nextToken();");
                        method.addContentLine("switch(name) {");
                        for (JsonProperty property : entry.getValue()) {
                            String deserializationName = property.deserializationName().orElseThrow();
                            method.addContentLine("case \"" + deserializationName + "\":");
                            method.increaseContentPadding();
                            addTypeHandling(property,
                                            converterInfo,
                                            method,
                                            classBuilder,
                                            hasCreator,
                                            hasBuilder,
                                            toConfigure,
                                            fieldNames);
                            method.addContentLine("break;");
                            method.decreaseContentPadding();
                        }
                        method.addContentLine("default:").padContent();
                        if (converterInfo.failOnUnknown()) {
                            method.addContent("throw parser.createException("
                                                      + "\"Unknown properties are not allowed for this type: \" + ")
                                    .addContent(converterInfo.converterType()).addContentLine(".class.getName());");
                        } else {
                            method.addContentLine("parser.skip();");
                        }
                        method.addContentLine("}");
                    } else {
                        if (collisionsDetected) {
                            method.addContentLine("parser.clearMark();");
                        }
                        addTypeHandling(jsonProperty,
                                        converterInfo,
                                        method,
                                        classBuilder,
                                        hasCreator,
                                        hasBuilder,
                                        toConfigure,
                                        fieldNames);
                    }
                    if (!switchUsed) {
                        method.addContent("}");
                    } else {
                        method.addContentLine("break;");
                        method.decreaseContentPadding();
                    }
                }
            if (switchUsed) {
                method.addContentLine("default:").increaseContentPadding();
            } else {
                method.addContentLine(" else {");
            }
            if (collisionsDetected) {
                method.addContentLine("parser.clearMark();");
            }
            if (converterInfo.failOnUnknown()) {
                method.addContent("throw parser.createException(\"Unknown properties are not allowed for this type: \" + ")
                        .addContent(converterInfo.converterType()).addContentLine(".class.getName());");
            } else {
                method.addContentLine("parser.skip();");
            }
            method.addContentLine("}");
        } else if (converterInfo.failOnUnknown()) {
            method.addContent("throw parser.createException(\"Unknown properties are not allowed for this type: \" + ")
                    .addContent(converterInfo.converterType()).addContentLine(".class.getName());");
        } else {
            method.addContentLine("parser.skip();");
        }
        method.addContentLine("lastByte = parser.nextToken();")
                .addContent("if (lastByte == ")
                .addContent(BYTES)
                .addContentLine(".COMMA_BYTE) {")
                .addContentLine("lastByte = parser.nextToken();")
                .addContentLine("continue;")
                .decreaseContentPadding()
                .addContent("} else if (lastByte == ")
                .addContent(BYTES)
                .addContentLine(".BRACE_CLOSE_BYTE) {")
                .addContentLine("break;")
                .decreaseContentPadding()
                .addContentLine("} else {")
                .addContentLine("throw parser.createException(\"Expected ',' or '}'\", lastByte);")
                .addContentLine("}");
        method.addContentLine("}");
    }

    private static void earlyReturnForEmptyObjects(Method.Builder method,
                                                   ConvertedTypeInfo converterInfo,
                                                   List<JsonProperty> jsonProperties,
                                                   boolean hasCreator,
                                                   ElementKind creatorKind,
                                                   CreatorInfo creatorInfo,
                                                   boolean hasBuilder) {
        method.addContent("if (lastByte == ")
                .addContent(BYTES)
                .addContentLine(".BRACE_CLOSE_BYTE) {");
        String required = jsonProperties.stream()
                .filter(JsonProperty::required)
                .map(it -> it.deserializationName().orElseThrow())
                .collect(Collectors.joining(", "));
        if (!required.isEmpty()) {
            method.addContentLine("throw parser.createException(\"The following properties were required to be present, "
                                          + "but none were found: " + required + "\");");
        } else if (hasCreator) {
            TypeName originalType = converterInfo.instanceType();

            method.addContent("return ");
            if (creatorKind == ElementKind.METHOD) {
                method.addContent(originalType.genericTypeName()).addContent("." + creatorInfo.method() + "(");
            } else {
                method.addContent("new ").addContent(originalType).addContent("(");
            }
            method.addContent(creatorArguments(converterInfo, creatorInfo)).addContentLine(");");
        } else if (hasBuilder) {
            BuilderInfo builderInfo = converterInfo.builderInfo().get();
            method.addContent("return builder.").addContent(builderInfo.buildMethodName()).addContentLine("();");
        } else {
            method.addContentLine("return instance;");
        }
        method.addContentLine("}");
    }

    private static void createPreProcessingVariables(Method.Builder method,
                                                     ConvertedTypeInfo converterInfo,
                                                     List<JsonProperty> jsonProperties,
                                                     boolean hasCreator,
                                                     ElementKind creatorKind,
                                                     CreatorInfo creatorInfo,
                                                     boolean hasBuilder) {
        jsonProperties.stream()
                .filter(JsonProperty::required)
                .map(JsonConverterGenerator::convertToMissingName)
                .forEach(name -> method.addContent(boolean.class).addContentLine(" " + name + " = true;"));
        if (hasCreator) {
            creatorInfo.parameters()
                    .stream()
                    .map(parameterName -> creatorProperty(converterInfo, parameterName))
                    .forEach(jsonProperty -> addPropertyVariable(method, jsonProperty, converterInfo));
            jsonProperties.stream()
                    .filter(not(JsonProperty::usedInCreator))
                    .forEach(jsonProperty -> addPropertyVariable(method, jsonProperty, converterInfo));
        } else if (creatorKind == ElementKind.METHOD) {
            TypeName originalType = converterInfo.instanceType();
            method.addContent(originalType).addContent(" instance = ")
                    .addContent(originalType.genericTypeName()).addContent("." + creatorInfo.method() + "();");
        } else if (hasBuilder) {
            BuilderInfo builderInfo = converterInfo.builderInfo().get();
            TypeName builder = builderInfo.builderType();
            method.addContent(builder).addContent(" builder = ");
            if (builderInfo.builderMethodName().isPresent()) {
                TypeName originalType = converterInfo.originalType().genericTypeName();
                method.addContent(originalType).addContentLine(".builder();");
            } else {
                method.addContent("new ").addContent(builder).addContentLine("();");
            }
            for (JsonProperty jsonProperty : jsonProperties) {
                if (jsonProperty.usedInBuilder()) {
                    //This property is handled by the builder
                    continue;
                }
                addPropertyVariable(method, jsonProperty, converterInfo);
            }
        } else {
            TypeName originalType = converterInfo.instanceType();
            method.addContent(originalType).addContent(" instance = new ")
                    .addContent(originalType).addContentLine("();");
        }
    }

    private static String convertToMissingName(JsonProperty jsonProperty) {
        return jsonProperty.identifier() + MISSING_SUFFIX;
    }

    private static String creatorArguments(ConvertedTypeInfo converterInfo, CreatorInfo creatorInfo) {
        return creatorInfo.parameters()
                .stream()
                .map(parameterName -> creatorProperty(converterInfo, parameterName).identifier()
                        + PROPERTY_NAME_SUFFIX)
                .collect(Collectors.joining(", "));
    }

    private static JsonProperty creatorProperty(ConvertedTypeInfo converterInfo, String parameterName) {
        JsonProperty property = converterInfo.jsonProperties().get(parameterName);
        if (property == null) {
            throw new IllegalStateException("Could not find JSON property for creator parameter: " + parameterName);
        }
        return property;
    }

    private static void addPropertyVariable(Method.Builder method, JsonProperty jsonProperty, ConvertedTypeInfo converterInfo) {
        TypeName type = jsonProperty.deserializationType().orElseThrow();
        method.addContent(converterInfo.typeUse(type))
                .addContent(" " + jsonProperty.identifier() + PROPERTY_NAME_SUFFIX + " = ")
                .addContentLine(DEFAULT_TYPE_VALUES.getOrDefault(type.genericTypeName(), DEFAULT_TYPE_VALUE).get() + ";");
    }

    private static String constantName(String propertyName) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < propertyName.length(); i++) {
            char c = propertyName.charAt(i);
            if (Character.isUpperCase(c)) {
                result.append('_');
            }
            result.append(Character.toUpperCase(c));
        }
        return GeneratedNames.normalize(result.toString());
    }

    private static void addTypeMethodFactory(Method.Builder method, ConvertedTypeInfo converterInfo) {
        method.name("type")
                .returnType(builder -> builder.type(TypeName.builder()
                                                            .from(TypeNames.GENERIC_TYPE)
                                                            .addTypeArgument(converterInfo.wildcardsGenerics())
                                                            .build()))
                .addAnnotation(Annotation.create(Override.class))
                .addContent("return ")
                .addContent(TypeNames.GENERIC_TYPE)
                .addContent(".create(type);");
    }

    private static void addTypeMethod(Method.Builder method, ConvertedTypeInfo converterInfo) {
        method.name("type")
                .returnType(builder -> builder.type(TypeName.builder()
                                                            .from(TypeNames.GENERIC_TYPE)
                                                            .addTypeArgument(converterInfo.wildcardsGenerics())
                                                            .build()))
                .addAnnotation(Annotation.create(Override.class))
                .addContent("return ")
                .addContent(TypeNames.GENERIC_TYPE)
                .addContent(".create(")
                .addContent(converterInfo.originalType())
                .addContentLine(".class);");
    }

    @SuppressWarnings("checkstyle:ParameterNumber")
    private static void addTypeHandling(JsonProperty property,
                                        ConvertedTypeInfo converterInfo,
                                        Method.Builder method,
                                        ClassBase.Builder<?, ?> classBuilder,
                                        boolean hasCreator,
                                        boolean hasBuilder,
                                        Map<String, TypeToConfigure> toConfigure,
                                        GeneratedNames fieldNames) {
        TypeName type = property.deserializationType().orElseThrow();
        String name = property.deserializationName().orElseThrow();
        Optional<CustomDeserializer> custom = property.deserializer().map(deserializer -> {
            String constant = fieldNames.unique(constantName(name) + "_DESERIALIZER");
            classBuilder.addField(field -> field.name(constant)
                    .type(deserializer)
                    .isStatic(true)
                    .isFinal(true)
                    .addContent("new ").addContent(deserializer).addContent("()"));
            return new CustomDeserializer(constant, name);
        });
        if (custom.isPresent() && (!needsResolving(type) || converterInfo.converterParameters().isEmpty())) {
            valueWritingMethod(property, method, hasCreator, hasBuilder, custom.get().reference());
            return;
        }

        // A custom deserializer belongs to one property, even if other fields have the same generic type.
        String fieldName = custom.isPresent() || !type.typeArguments().isEmpty()
                ? fieldNames.unique("deserializer" + capitalize(name))
                : fieldNames.deserializer(type, "deserializer" + ensureUpperStart(type));
        if (!toConfigure.containsKey(fieldName)) {
            TypeName fieldType = TypeName.builder(JsonTypes.JSON_DESERIALIZER_TYPE)
                    .addTypeArgument(converterInfo.typeUse(type.boxed()))
                    .build();
            classBuilder.addField(field -> field.name(fieldName).isVolatile(true).type(fieldType));
            toConfigure.put(fieldName, new TypeToConfigure(TypeConfigMode.DESERIALIZATION,
                                                           fieldName,
                                                           type.boxed(),
                                                           type,
                                                           custom));
        }
        valueWritingMethod(property, method, hasCreator, hasBuilder, fieldName);
    }

    private static void valueWritingMethod(JsonProperty property,
                                           Method.Builder method,
                                           boolean hasCreator,
                                           boolean hasBuilder,
                                           String reference) {
        if (hasCreator || (hasBuilder && !property.usedInBuilder())) {
            String deserPropertyName = property.identifier();
            method.addContent(deserPropertyName + PROPERTY_NAME_SUFFIX + " = ")
                    .addContentLine("parser.checkNull() ? " + reference + ".deserializeNull() : "
                                            + reference + ".deserialize(parser);");
        } else {
            String instanceName = hasBuilder ? "builder" : "instance";
            String value = "parser.checkNull() ? " + reference + ".deserializeNull() : " + reference + ".deserialize(parser)";
            if (property.setterName().isPresent()) {
                if (needsResolving(property.deserializationType().orElseThrow())) {
                    // Give a generic setter argument a standalone type before invoking the setter.
                    String local = property.identifier() + PROPERTY_NAME_SUFFIX;
                    method.addContentLine("var " + local + " = " + value + ";");
                    value = local;
                }
                method.addContentLine(instanceName + "." + property.setterName().orElseThrow() + "(" + value + ");");
            } else {
                String field = property.fieldName().filter(_ -> property.directFieldWrite()).orElseThrow();
                method.addContentLine(instanceName + "." + field + " = " + value + ";");
            }
        }
        if (property.required()) {
            String name = convertToMissingName(property);
            method.addContentLine(name + " = false;");
        }
    }

    private static String ensureUpperStart(TypeName typeName) {
        int dimensions = 0;
        TypeName componentType = typeName;
        while (componentType.array()) {
            dimensions++;
            Optional<TypeName> component = componentType.componentType();
            if (component.isEmpty()) {
                break;
            }
            componentType = component.orElseThrow();
        }
        String className = componentType.wildcard() ? TypeNames.OBJECT.className() : componentType.className();
        return capitalize(className) + "Array".repeat(dimensions);
    }

    private static int calculateNameHash(String name) {
        int fnvHash = FNV_OFFSET_BASIS;
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            fnvHash ^= (b & 0xFF);
            fnvHash *= FNV_PRIME;
        }
        return fnvHash;
    }

    private enum TypeConfigMode {
        SERIALIZATION("serializer"),
        DESERIALIZATION("deserializer");

        private final String method;

        TypeConfigMode(String method) {
            this.method = method;
        }
    }

    private record TypeToConfigure(TypeConfigMode mode,
                                   String fieldName,
                                   TypeName resolved,
                                   TypeName original,
                                   Optional<CustomDeserializer> custom) {
        private TypeToConfigure(TypeConfigMode mode, String fieldName, TypeName resolved, TypeName original) {
            this(mode, fieldName, resolved, original, Optional.empty());
        }
    }

    private record CustomDeserializer(String reference, String property) {
    }

    private record AliasInfo(String alias, TypeName boundType) {
    }

}
