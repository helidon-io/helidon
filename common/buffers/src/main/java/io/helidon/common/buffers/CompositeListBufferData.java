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

package io.helidon.common.buffers;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.ListIterator;

class CompositeListBufferData extends ReadOnlyBufferData implements CompositeBufferData {
    private final List<BufferData> data;

    CompositeListBufferData() {
        this.data = new LinkedList<>();
    }

    CompositeListBufferData(BufferData initial) {
        this.data = new LinkedList<>();
        this.data.add(initial);
    }

    CompositeListBufferData(List<BufferData> data) {
        this.data = new ArrayList<>(data);
    }

    @Override
    public CompositeBufferData add(BufferData bufferData) {
        data.add(bufferData);
        return this;
    }

    @Override
    public BufferData rewind() {
        for (BufferData datum : data) {
            datum.rewind();
        }
        return this;
    }

    @Override
    public void writeTo(OutputStream out) {
        if (data.size() == 1) {
            BufferData datum = data.get(0);
            if (!(datum instanceof CompositeBufferData)) {
                datum.writeTo(out);
                return;
            }
        }
        copy().writeTo(out);
    }

    @Override
    public int readFrom(InputStream in) {
        for (BufferData datum : data) {
            if (datum.capacity() > 0) {
                return datum.readFrom(in);
            }
        }
        throw new IllegalStateException("The composite buffer is fully written, cannot write additional bytes");
    }

    @Override
    public int readFrom(ByteBuffer buf) {
        for (BufferData datum : data) {
            if (datum.capacity() > 0) {
                return datum.readFrom(buf);
            }
        }
        throw new IllegalStateException("The composite buffer is fully written, cannot write additional bytes");
    }

    @Override
    public int read() {
        for (BufferData datum : data) {
            if (!datum.consumed()) {
                return datum.read();
            }
        }

        throw new ArrayIndexOutOfBoundsException("This buffer has no more bytes");
    }

    @Override
    public int read(byte[] buffer, int position, int length) {
        int myPosition = position;
        int remaining = length;

        for (BufferData datum : data) {
            if (datum.available() > 0) {
                int read = datum.read(buffer, myPosition, remaining);
                myPosition += read;
                remaining -= read;
                if (remaining == 0) {
                    break;
                }
            }
        }

        return myPosition - position;
    }

    @Override
    public String readString(int length, Charset charset) {
        byte[] buffer = new byte[length];

        int read = read(buffer, 0, length);
        if (read != length) {
            throw new ArrayIndexOutOfBoundsException("Requested " + length + "bytes, but only " + read + " were available");
        }
        return new String(buffer, charset);
    }

    @Override
    public boolean consumed() {
        boolean consumed = true;

        for (BufferData datum : data) {
            if (!datum.consumed()) {
                consumed = false;
            }
        }

        return consumed;
    }

    @Override
    public ByteBuffer[] readOnlyBuffers() {
        List<ByteBuffer> buffers = new ArrayList<>(data.size());
        for (BufferData datum : data) {
            if (datum.available() == 0) {
                continue;
            }
            ByteBuffer[] childBuffers = datum.readOnlyBuffers();
            if (childBuffers == null) {
                return null;
            }
            for (ByteBuffer childBuffer : childBuffers) {
                buffers.add(childBuffer);
            }
        }
        return buffers.toArray(new ByteBuffer[0]);
    }

    @Override
    public int writeTo(ByteBuffer writeBuffer, int limit) {
        int written = 0;

        for (BufferData datum : data) {
            if (datum.consumed()) {
                continue;
            }
            int datumWrote = datum.writeTo(writeBuffer, limit - written);
            if (datumWrote == 0) {
                // not consumed and wrote 0 -> full
                break;
            }
            written += datumWrote;
        }

        return written;
    }

    @Override
    public String debugDataBinary() {
        StringBuilder result = new StringBuilder();

        for (BufferData datum : data) {
            result.append(datum.debugDataBinary());
        }

        return result.toString();
    }

    @Override
    public String debugDataHex(boolean fullBuffer) {
        StringBuilder result = new StringBuilder();

        for (BufferData datum : data) {
            result.append(datum.debugDataHex(fullBuffer));
        }

        return result.toString();
    }

    @Override
    public int available() {
        int available = 0;
        for (BufferData datum : data) {
            available += datum.available();
        }
        return available;
    }

    @Override
    public void skip(int length) {
        int remaining = length;
        for (BufferData datum : data) {
            int toSkip = Math.min(datum.available(), remaining);
            datum.skip(toSkip);
            remaining -= toSkip;
            if (remaining <= 0) {
                return;
            }
        }
    }

    @Override
    public int indexOf(byte aByte) {
        int index;
        int indexPrefix = 0;

        for (BufferData datum : data) {
            index = datum.indexOf(aByte);
            if (index > -1) {
                return indexPrefix + index;
            }
            indexPrefix += datum.available();
        }

        return -1;
    }

    @Override
    public int lastIndexOf(byte aByte, int length) {
        int index;
        int lengthRemaining = length;
        int indexPrefix = 0;

        ListIterator<BufferData> iterator = data.listIterator();
        while (iterator.hasNext()) {
            if (lengthRemaining <= 0) {
                break;
            }
            BufferData datum = iterator.next();
            int available = datum.available();
            if (lengthRemaining <= available) {
                index = datum.lastIndexOf(aByte, lengthRemaining);
                if (index > -1) {
                    return indexPrefix + index;
                }
                iterator.previous();
                break;
            }
            lengthRemaining -= available;
            indexPrefix += available;
        }

        while (iterator.hasPrevious()) {
            BufferData datum = iterator.previous();
            int available = datum.available();
            indexPrefix -= available;
            index = datum.lastIndexOf(aByte, available);
            if (index > -1) {
                return indexPrefix + index;
            }
        }
        return -1;
    }

    @Override
    public BufferData trim(int x) {
        if (available() < x) {
            throw new IllegalArgumentException("Trimming more bytes than available");
        }
        int toRemove = x;
        List<BufferData> bufferList = new ArrayList<>(data);
        for (int i = bufferList.size() - 1; i > -1; i--) {
            if (toRemove == 0) {
                return this;
            }
            BufferData datum = bufferList.get(i);
            if (datum.available() > 0) {
                int removed = Math.min(datum.available(), toRemove);
                toRemove -= removed;
                datum.trim(removed);
            }
        }
        if (toRemove == 0) {
            return this;
        }

        throw new IllegalStateException("Could not trim buffer by " + x + " bytes");
    }

    @Override
    public int get(int index) {
        int inDataIndex = index;

        for (BufferData datum : data) {
            int available = datum.available();

            if (available <= inDataIndex) {
                inDataIndex -= available;
                continue;
            }
            return datum.get(inDataIndex);
        }
        throw new ArrayIndexOutOfBoundsException("Invalid index to get: " + index);
    }

    @Override
    public String toString() {
        return "comp-list: a=" + available();
    }
}
