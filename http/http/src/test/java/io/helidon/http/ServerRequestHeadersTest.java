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

package io.helidon.http;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ServerRequestHeadersTest {
    private static final String DATE = "Sun, 06 Nov 1994 08:49:37 GMT";
    private static final String OTHER_DATE = "Mon, 07 Nov 1994 08:49:37 GMT";

    @ParameterizedTest(name = "{0}")
    @MethodSource("conditionalDates")
    void conditionalDate(String scenario, ServerRequestHeaders headers, Optional<Instant> expected) {
        assertAll(scenario,
                  () -> assertEquals(expected, headers.ifModifiedSince().map(ZonedDateTime::toInstant), "If-Modified-Since"),
                  () -> assertEquals(expected, headers.ifUnmodifiedSince().map(ZonedDateTime::toInstant), "If-Unmodified-Since"));
    }

    @Test
    void eachAccessorReadsItsOwnHeader() {
        ServerRequestHeaders headers = ServerRequestHeaders.create(WritableHeaders.create()
                .add(HeaderNames.IF_MODIFIED_SINCE, DATE)
                .add(HeaderNames.IF_UNMODIFIED_SINCE, OTHER_DATE));

        assertEquals(Instant.parse("1994-11-06T08:49:37Z"), headers.ifModifiedSince().orElseThrow().toInstant());
        assertEquals(Instant.parse("1994-11-07T08:49:37Z"), headers.ifUnmodifiedSince().orElseThrow().toInstant());
    }

    private static Stream<Arguments> conditionalDates() {
        return Stream.of(
                Arguments.of("absent", ServerRequestHeaders.create(), Optional.empty()),
                Arguments.of("valid", conditionalHeaders(DATE), Optional.of(Instant.parse("1994-11-06T08:49:37Z"))),
                Arguments.of("repeated fields", conditionalHeaders(DATE, OTHER_DATE), Optional.empty()),
                Arguments.of("combined dates", conditionalHeaders(DATE + ", " + OTHER_DATE), Optional.empty()),
                Arguments.of("malformed date", conditionalHeaders("not a date"), Optional.empty()));
    }

    private static ServerRequestHeaders conditionalHeaders(String... values) {
        WritableHeaders<?> headers = WritableHeaders.create();
        for (String value : values) {
            headers.add(HeaderNames.IF_MODIFIED_SINCE, value)
                    .add(HeaderNames.IF_UNMODIFIED_SINCE, value);
        }
        return ServerRequestHeaders.create(headers);
    }
}
