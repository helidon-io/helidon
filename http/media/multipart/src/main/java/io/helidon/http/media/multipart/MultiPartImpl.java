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

package io.helidon.http.media.multipart;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.NoSuchElementException;

import io.helidon.common.buffers.DataReader;
import io.helidon.http.Http1HeadersParser;
import io.helidon.http.HttpException;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.media.EntityReaderContext;
import io.helidon.http.media.MediaContext;

class MultiPartImpl extends MultiPart {
    private final String boundary;
    private final String endBoundary;
    private final int maxNewLine;
    private final DataReader dataReader;
    private final MediaContext context;
    private final EntityReaderContext readerContext;
    private final InputStream stream;
    private ReadablePartAbstract next;
    private ReadablePartAbstract inProgress;
    private boolean finished;
    private boolean streamClosed;
    private int index;

    MultiPartImpl(MediaContext context, String boundary, InputStream stream) {
        this(context, boundary, stream, null);
    }

    MultiPartImpl(MediaContext context, String boundary, InputStream stream, EntityReaderContext readerContext) {
        this.context = context;
        this.readerContext = readerContext;
        this.stream = stream;
        this.boundary = "--" + boundary;
        this.endBoundary = "--" + boundary + "--";
        this.maxNewLine = this.boundary.length() + 6;
        byte[] readBuffer = new byte[1024];
        this.dataReader = DataReader.create(() -> {
            try {
                int r = stream.read(readBuffer);
                if (r == -1) {
                    closeStream(false);
                    return null;
                }
                return Arrays.copyOf(readBuffer, r);
            } catch (IOException e) {
                var failure = new UncheckedIOException(e);
                finishOnFailure(failure);
                throw failure;
            } catch (RuntimeException | Error e) {
                finishOnFailure(e);
                throw e;
            }
        }, true);
    }

    @Override
    public boolean hasNext() {
        if (finished) {
            return false;
        }
        try {
            return readNext();
        } catch (IOException e) {
            var failure = new UncheckedIOException(e);
            finishOnFailure(failure);
            throw failure;
        } catch (RuntimeException | Error e) {
            finishOnFailure(e);
            throw e;
        }
    }

    @Override
    public ReadablePart next() {
        if (hasNext()) {
            inProgress = next;
            next = null;
            return inProgress;
        } else {
            throw new NoSuchElementException("No more parts");
        }
    }

    @Override
    public void close() {
        try {
            finish(false);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to close multipart message", e);
        }
    }

    private boolean readNext() throws IOException {
        if (next != null) {
            return true;
        }
        if (inProgress != null) {
            inProgress.finish();
            inProgress = null;
        }
        // we need to find the next boundary\r\n for first, \r\nboundary\r\n for others
        if (dataReader.startsWithNewLine()) {
            dataReader.skip(2);
        }
        int newLine = dataReader.findNewLine(maxNewLine);
        if (newLine == maxNewLine) {
            finish(false);
            return false;
        }

        String probablyBoundary = dataReader.readAsciiString(newLine);
        if (probablyBoundary.equals(boundary)) {
            if (index == MultiPartSupport.DEFAULT_MAX_PARTS) {
                throw new HttpException("Maximum multipart part count exceeded", Status.REQUEST_ENTITY_TOO_LARGE_413);
            }
            dataReader.skip(2); // skip the new line after boundary
            WritableHeaders<?> headers = Http1HeadersParser.readHeaders(dataReader, 1024, true);
            next = new ReadablePartNoLength(context, headers, dataReader, index++, boundary, endBoundary, readerContext);
            return true;
        }
        boolean closingBoundaryRead = probablyBoundary.equals(endBoundary);
        if (closingBoundaryRead) {
            // Discard the delimiter's CRLF and any buffered epilogue without reading more input.
            dataReader.skip(dataReader.available());
        }
        finish(closingBoundaryRead);
        return false;
    }

    private void finish(boolean closingBoundaryRead) throws IOException {
        finished = true;
        next = null;
        inProgress = null;
        closeStream(closingBoundaryRead);
    }

    private void closeStream(boolean closingBoundaryRead) throws IOException {
        if (!streamClosed) {
            streamClosed = true;
            try (InputStream input = stream) {
                if (closingBoundaryRead && readerContext != null) {
                    readerContext.streamCompleted(input);
                }
            }
        }
    }

    private void finishOnFailure(Throwable failure) {
        try {
            finish(false);
        } catch (IOException | RuntimeException | Error e) {
            failure.addSuppressed(e);
        }
    }
}
