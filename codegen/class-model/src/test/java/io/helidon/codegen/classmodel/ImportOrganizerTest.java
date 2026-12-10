/*
 * Copyright (c) 2023, 2026 Oracle and/or its affiliates.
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

package io.helidon.codegen.classmodel;

import java.io.IOException;
import java.io.StringWriter;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import io.helidon.common.types.ElementKind;
import io.helidon.common.types.TypeName;
import io.helidon.common.types.TypeNames;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.CoreMatchers.hasItem;
import static org.hamcrest.CoreMatchers.hasItems;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.collection.IsEmptyCollection.empty;

class ImportOrganizerTest {
    @Test
    void qualifiesTypesDespiteRequestedImports() throws IOException {
        TypeName iterator = TypeName.create("java.util.Iterator<java.lang.String>");
        TypeName nested = TypeName.builder()
                .type(List.class)
                .addTypeArgument(TypeName.builder()
                                         .className("?")
                                         .wildcard(true)
                                         .addUpperBound(iterator)
                                         .build())
                .build();
        for (boolean qualified : List.of(false, true)) {
            ClassModel.Builder model = ClassModel.builder()
                    .packageName("com.acme")
                    .name("Example")
                    .addImport(Iterator.class)
                    .addMethod(method -> method.name("accept")
                            .addParameter(parameter -> parameter.name("direct").type(iterator))
                            .addParameter(parameter -> parameter.name("nested").type(nested))
                            .addParameter(parameter -> parameter.name("rest").type(iterator).vararg(true)));
            if (qualified) {
                model.qualifyType(TypeName.create(Iterator.class));
            }
            StringWriter writer = new StringWriter();
            model.build().write(writer);

            String iteratorName = qualified ? "java.util.Iterator" : "Iterator";
            String iteratorImport = qualified ? "" : "import java.util.Iterator;\n";
            assertThat("The generated signature must honor qualification=" + qualified + ".", writer.toString(), is("""
                    package com.acme;

                    %simport java.util.List;

                    public class Example {

                        public void accept(%2$s<String> direct, List<? extends %2$s<String>> nested, %2$s<String>... rest) {
                        }

                    }
                    """.formatted(iteratorImport, iteratorName)));
        }
    }

    @Test
    void qualifiesMemberNameWhenImportsAreDisabled() {
        ImportOrganizer.Builder imports = ImportOrganizer.builder()
                .packageName("com.acme")
                .typeName("Example");
        imports.qualifyType(TypeNames.MAP);

        Type entry = Type.fromTypeName(TypeName.create(Map.Entry.class));
        assertThat(imports.build().typeName(entry, false), is("java.util.Map.Entry"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "Default imports, , Map, Map.Entry, true",
            "Qualified owner, java.util.Map, java.util.Map, java.util.Map.Entry, false",
            "Qualified member, java.util.Map.Entry, Map, java.util.Map.Entry, true"
    })
    void qualifiesMemberSignatures(String scenario, String qualifiedType, String ownerName, String entryName, boolean importsMap)
            throws IOException {
        TypeName entry = TypeName.builder(TypeName.create(Map.Entry.class))
                .addTypeArgument(TypeNames.STRING)
                .addTypeArgument(TypeNames.STRING)
                .build();
        ClassModel.Builder model = ClassModel.builder()
                .packageName("com.acme")
                .name("Example")
                .addImport(Map.class)
                .addMethod(method -> method.name("accept")
                        .addParameter(parameter -> parameter.name("map").type(TypeNames.MAP))
                        .addParameter(parameter -> parameter.name("entry").type(entry)));
        if (qualifiedType != null) {
            model.qualifyType(TypeName.create(qualifiedType));
        }
        var writer = new StringWriter();
        model.build().write(writer);

        String mapImport = importsMap ? "import java.util.Map;\n\n" : "";
        assertThat(scenario + " must use the expected type names and imports.", writer.toString(), is("""
                package com.acme;

                %spublic class Example {

                    public void accept(%s map, %s<String, String> entry) {
                    }

                }
                """.formatted(mapImport, ownerName, entryName)));
    }

    @Test
    void testImportSystemLoggerLevel() throws IOException {
        TypeName typeNameLevel = TypeName.create(System.Logger.Level.class);
        assertThat(typeNameLevel.className(), is("Level"));
        assertThat(typeNameLevel.enclosingNames(), hasItems("System", "Logger"));
        assertThat(typeNameLevel.packageName(), is("java.lang"));

        Type type = Type.fromTypeName(typeNameLevel);
        assertThat(type.packageName(), is("java.lang"));
        assertThat(type.declaringClass(), is(Optional.of(Type.fromTypeName(TypeName.create(System.class)))));
        assertThat(type.innerClass(), is(true));

        ImportOrganizer io = ImportOrganizer.builder()
                .typeName("io.helidon.NotImportant")
                .packageName("io.helidon")
                .addImport(type)
                .build();
        StringWriter writer = new StringWriter();
        ModelWriter modelWriter = new ModelWriter(writer, "");
        type.writeComponent(modelWriter, Set.of(), io, ElementKind.CLASS);

        String written = writer.toString();
        assertThat(written, is("System.Logger.Level"));

        List<String> imports = io.imports();
        assertThat(imports, empty());
    }

    @Test
    void testImportOrganizerHsonStruct() throws IOException {
        TypeName typeNameStruct = TypeName.create("io.helidon.metadata.hson.Hson.Struct.Builder");
        assertThat(typeNameStruct.className(), is("Builder"));
        assertThat(typeNameStruct.enclosingNames(), hasItems("Hson", "Struct"));
        assertThat(typeNameStruct.packageName(), is("io.helidon.metadata.hson"));

        Type type = Type.fromTypeName(typeNameStruct);
        assertThat(type.packageName(), is("io.helidon.metadata.hson"));
        assertThat(type.declaringClass(), is(Optional.of(Type.fromTypeName(TypeName.create("io.helidon.metadata.hson.Hson")))));
        assertThat(type.innerClass(), is(true));

        ImportOrganizer io = ImportOrganizer.builder()
                .typeName("io.helidon.NotImportant")
                .packageName("io.helidon")
                .addImport(type)
                .build();
        StringWriter writer = new StringWriter();
        ModelWriter modelWriter = new ModelWriter(writer, "");
        type.writeComponent(modelWriter, Set.of(), io, ElementKind.CLASS);

        String written = writer.toString();
        assertThat(written, is("Hson.Struct.Builder"));

        List<String> imports = io.imports();
        assertThat(imports, hasItem("io.helidon.metadata.hson.Hson"));
    }

    @Test
    void testImportDoubleInnerType() throws IOException {
        TypeName typeNameLevel = TypeName.create("io.helidon.service.registry.Interception.Interceptor.Chain");
        TypeName topLevelType = TypeName.create("io.helidon.service.registry.Interception");

        assertThat(typeNameLevel.className(), is("Chain"));
        assertThat(typeNameLevel.enclosingNames(), hasItems("Interception", "Interceptor"));
        assertThat(typeNameLevel.packageName(), is("io.helidon.service.registry"));

        Type type = Type.fromTypeName(typeNameLevel);
        assertThat(type.packageName(), is("io.helidon.service.registry"));
        assertThat(type.declaringClass(), is(Optional.of(Type.fromTypeName(topLevelType))));
        assertThat(type.innerClass(), is(true));

        ImportOrganizer io = ImportOrganizer.builder()
                .typeName("io.helidon.NotImportant")
                .packageName("io.helidon")
                .addImport(type)
                .build();
        StringWriter writer = new StringWriter();
        ModelWriter modelWriter = new ModelWriter(writer, "");
        type.writeComponent(modelWriter, Set.of(), io, ElementKind.CLASS);

        String written = writer.toString();
        assertThat(written, is("Interception.Interceptor.Chain"));

        List<String> imports = io.imports();
        assertThat(imports, hasItem("io.helidon.service.registry.Interception"));
    }
}
