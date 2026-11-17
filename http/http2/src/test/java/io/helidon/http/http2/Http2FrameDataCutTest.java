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

package io.helidon.http.http2;

import io.helidon.common.buffers.BufferData;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;

class Http2FrameDataCutTest {
    @Test
    void publicCutCopiesBothPiecesAndConsumesSource() {
        byte[] bytes = {1, 2, 3, 4};
        BufferData source = BufferData.create(bytes);
        Http2FrameData[] parts = frame(source, true).cut(2);

        assertThat(parts.length, is(2));
        assertThat(source.available(), is(0));
        bytes[0] = 99;
        bytes[2] = 98;
        assertThat(parts[0].data().readBytes(), is(new byte[] {1, 2}));
        assertThat(parts[1].data().readBytes(), is(new byte[] {3, 4}));
        assertThat(parts[0].header().flags(Http2FrameTypes.DATA).endOfStream(), is(false));
        assertThat(parts[1].header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
    }

    @Test
    void retainedCutLeavesSourceUntouchedWhenCreditIsZeroOrComplete() {
        BufferData source = BufferData.create(new byte[] {1, 2, 3, 4});
        Http2FrameData original = frame(source, true);

        assertThat(original.cutRetainingRemainder(0).length, is(0));
        assertThat(source.available(), is(4));
        for (int credit : new int[] {4, 5}) {
            Http2FrameData[] complete = original.cutRetainingRemainder(credit);
            assertThat(complete.length, is(1));
            assertThat(complete[0], sameInstance(original));
        }
        assertThat(source.available(), is(4));
        assertThat(original.data().readBytes(), is(new byte[] {1, 2, 3, 4}));
        assertThat(original.header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
    }

    @Test
    void retainedCutPreservesEmptyEndStreamFrameWithNoCredit() {
        Http2FrameData original = frame(BufferData.empty(), true);

        Http2FrameData[] parts = original.cutRetainingRemainder(0);

        assertThat(parts.length, is(1));
        assertThat(parts[0], sameInstance(original));
        assertThat(parts[0].header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
    }

    @Test
    void retainedCutAdvancesOriginalAcrossRepeatedFragments() {
        BufferData source = BufferData.create(new byte[] {1, 2, 3, 4, 5});
        Http2FrameData[] first = frame(source, true).cutRetainingRemainder(2);

        assertThat(first.length, is(2));
        assertThat(first[1].data(), sameInstance(source));
        assertThat(source.available(), is(3));
        assertThat(first[0].header().length(), is(2));
        assertThat(first[1].header().length(), is(3));
        assertThat(first[0].header().flags(Http2FrameTypes.DATA).endOfStream(), is(false));
        assertThat(first[1].header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
        assertThat(first[0].data().readBytes(), is(new byte[] {1, 2}));

        Http2FrameData[] second = first[1].cutRetainingRemainder(1);
        assertThat(second[1].data(), sameInstance(source));
        assertThat(source.available(), is(2));
        assertThat(second[0].header().length(), is(1));
        assertThat(second[1].header().length(), is(2));
        assertThat(second[0].header().flags(Http2FrameTypes.DATA).endOfStream(), is(false));
        assertThat(second[1].header().flags(Http2FrameTypes.DATA).endOfStream(), is(true));
        assertThat(second[0].data().readBytes(), is(new byte[] {3}));
        assertThat(second[1].data().readBytes(), is(new byte[] {4, 5}));
    }

    @Test
    void retainedCutSupportsCompositeAndNonTerminalFrames() {
        BufferData source = BufferData.create(BufferData.create(new byte[] {1, 2}),
                                              BufferData.create(new byte[] {3, 4, 5}));
        Http2FrameData[] parts = frame(source, false).cutRetainingRemainder(3);

        assertThat(parts[1].data(), sameInstance(source));
        assertThat(source.available(), is(2));
        assertThat(parts[0].data().readBytes(), is(new byte[] {1, 2, 3}));
        assertThat(parts[1].data().readBytes(), is(new byte[] {4, 5}));
        assertThat(parts[0].header().flags(Http2FrameTypes.DATA).endOfStream(), is(false));
        assertThat(parts[1].header().flags(Http2FrameTypes.DATA).endOfStream(), is(false));
    }

    @Test
    void retainedCutRespectsReadOnlyOffset() {
        byte[] bytes = {99, 1, 2, 3, 4, 98};
        BufferData source = BufferData.createReadOnly(bytes, 1, 4);
        Http2FrameData[] parts = frame(source, true).cutRetainingRemainder(2);

        assertThat(parts[1].data(), sameInstance(source));
        assertThat(source.available(), is(2));
        assertThat(parts[0].data().readBytes(), is(new byte[] {1, 2}));
        assertThat(parts[1].data().readBytes(), is(new byte[] {3, 4}));
    }

    private static Http2FrameData frame(BufferData data, boolean endStream) {
        return new Http2FrameData(Http2FrameHeader.create(data.available(), Http2FrameTypes.DATA,
                Http2Flag.DataFlags.create(endStream ? Http2Flag.END_OF_STREAM : 0), 1), data);
    }
}
