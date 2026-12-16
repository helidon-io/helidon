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

package io.helidon.codegen.apt;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.URI;
import java.util.List;

import javax.annotation.processing.Filer;
import javax.lang.model.element.Element;
import javax.tools.FileObject;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;

import org.junit.jupiter.api.Test;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class FilerResourceImplTest {
    private static final String LOCATION = "META-INF/helidon/test-resource";

    @Test
    void testWriteWhenDeleteFails() {
        var filer = new RecordingFiler();
        var resource = new FilerResourceImpl(filer, LOCATION, new Element[0], new UndeletableFileObject(), new byte[] {1});

        resource.bytes(new byte[] {2, 3});
        resource.write();

        assertThat(filer.written.toByteArray(), is(new byte[] {2, 3}));
    }

    @Test
    void testWriteTextWhenDeleteFails() {
        var filer = new RecordingFiler();
        var resource = new FilerTextResourceImpl(filer, LOCATION, new Element[0], new UndeletableFileObject(), List.of("old"));

        resource.lines(List.of("new"));
        resource.write();

        assertThat(filer.written.toString(UTF_8), is("new" + System.lineSeparator()));
    }

    private static final class UndeletableFileObject extends SimpleJavaFileObject {
        private UndeletableFileObject() {
            super(URI.create("file:///" + LOCATION), JavaFileObject.Kind.OTHER);
        }

        @Override
        public boolean delete() {
            // IdeInputFileObject in the Eclipse IDE also does this.
            throw new IllegalStateException("An annotation processor is not permitted to delete resources");
        }
    }

    private static final class RecordingFiler implements Filer {
        private final ByteArrayOutputStream written = new ByteArrayOutputStream();

        @Override
        public JavaFileObject createSourceFile(CharSequence name, Element... originatingElements) {
            throw new UnsupportedOperationException();
        }

        @Override
        public JavaFileObject createClassFile(CharSequence name, Element... originatingElements) {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileObject createResource(JavaFileManager.Location location,
                                         CharSequence moduleAndPkg,
                                         CharSequence relativeName,
                                         Element... originatingElements) {
            return new SimpleJavaFileObject(URI.create("file:///" + relativeName), JavaFileObject.Kind.OTHER) {
                @Override
                public OutputStream openOutputStream() {
                    return written;
                }
            };
        }

        @Override
        public FileObject getResource(JavaFileManager.Location location,
                                      CharSequence moduleAndPkg,
                                      CharSequence relativeName) {
            throw new UnsupportedOperationException();
        }
    }
}
