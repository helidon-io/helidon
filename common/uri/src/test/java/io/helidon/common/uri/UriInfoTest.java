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

package io.helidon.common.uri;

import java.net.URI;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UriInfoTest {
    @Test
    void testDefaults() {
        UriInfo.Builder builder = UriInfo.builder();
        assertThat(builder.port(), is(-1));
        UriInfo uriInfo = builder.build();

        assertAll(
                () -> assertThat(uriInfo.scheme(), is("http")),
                () -> assertThat(uriInfo.host(), is("localhost")),
                () -> assertThat(uriInfo.port(), is(80)),
                () -> assertThat(uriInfo.authority(), is("localhost:80")),
                () -> assertThat(uriInfo.path(), is(UriPath.root())),
                () -> assertThat(uriInfo.query(), is(UriQuery.empty())),
                () -> assertThat(uriInfo.fragment(), is(UriFragment.empty())),
                () -> assertThat(uriInfo.toUri(), is(URI.create("http://localhost:80/")))
        );
    }

    @Test
    void testExplicitUndefinedPort() {
        UriInfo.Builder builder = UriInfo.builder()
                .scheme("https")
                .port(-1);

        assertThat(builder.port(), is(-1));
        assertThat(builder.build().port(), is(443));
    }

    @Test
    void testEmptyAuthorityPortKeepsConfiguredDefault() {
        UriInfo uriInfo = UriInfo.builder()
                .scheme("https")
                .authority("example.org:")
                .build();
        UriInfo ipv6Info = UriInfo.builder()
                .scheme("http")
                .authority("[::1]:")
                .build();

        assertThat(uriInfo.authority(), is("example.org:443"));
        assertThat(ipv6Info.authority(), is("[::1]:80"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[fe80::1%65]", "[fe80::1%6a]", "[fe80::1%6A]", "[fe80::1%be0]", "[fe80::ABCD%eth0]",
                           "[fe80::ABCD%25eth0]", "[2001:db8::1]"})
    void preservesIpv6ScopeIdentifier(String host) {
        UriInfo uriInfo = UriInfo.builder().authority(host + ":8080").build();
        assertAll(
                () -> assertThat(uriInfo.host(), is(host)),
                () -> assertThat(uriInfo.authority(), is(host + ":8080")),
                () -> assertThat(uriInfo.toUri().getHost(), is(host))
        );
    }

    @ParameterizedTest
    @CsvSource({"%65xample.org, example.org", "API%2fname, API%2Fname", "user%40host, user%40host",
                "service%3a443, service%3A443", "name%2cpart, name%2Cpart", "%7ename, ~name"})
    void registeredNameDecodingPreservesAuthorityBoundaries(String authority, String expectedHost) {
        UriInfo uriInfo = UriInfo.builder().authority(authority).build();
        assertAll(
                () -> assertThat(uriInfo.host(), is(expectedHost)),
                () -> assertThat(uriInfo.authority(), is(expectedHost + ":80")),
                () -> assertThat(uriInfo.toUri().getRawAuthority(), is(expectedHost + ":80"))
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"[fe%38::1]", "[fe80::1%25eth%30]"})
    void malformedIpv6LiteralIsNotRepairedByHostDecoding(String host) {
        UriInfo uriInfo = UriInfo.builder().authority(host + ":8080").build();
        assertThrows(IllegalArgumentException.class, uriInfo::toUri);
    }

    @Test
    void testUppercaseHttpsDefaultPort() {
        UriInfo uriInfo = UriInfo.builder()
                .scheme("HTTPS")
                .host("localhost")
                .build();

        assertThat(uriInfo.port(), is(443));
        assertThat(uriInfo.authority(), is("localhost:443"));
    }

    @Test
    void testExplicitZeroPort() {
        UriInfo uriInfo = UriInfo.builder()
                .host("localhost")
                .port(0)
                .build();

        assertThat(uriInfo.port(), is(0));
        assertThat(uriInfo.authority(), is("localhost:0"));
        assertThat(uriInfo.toUri(), is(URI.create("http://localhost:0/")));
    }

    @Test
    void testFullyCustomized() {
        UriInfo uriInfo = UriInfo.builder()
                .scheme("https")
                .host("helidon.io")
                .port(447)
                .path("/docs")
                .query(UriQueryWriteable.create()
                               .add("first", "firstValue")
                               .add("second", "secondValue"))
                .fragment(UriFragment.createFromDecoded("myNiceFragment"))
                .build();

        URI uri = URI.create("https://helidon.io:447/docs?first=firstValue&second=secondValue#myNiceFragment");
        assertAll(
                () -> assertThat(uriInfo.scheme(), is("https")),
                () -> assertThat(uriInfo.host(), is("helidon.io")),
                () -> assertThat(uriInfo.port(), is(447)),
                () -> assertThat(uriInfo.authority(), is("helidon.io:447")),
                () -> assertThat(uriInfo.path(), is(UriPath.create("/docs"))),
                () -> assertThat(uriInfo.query(), is(UriQueryWriteable.create()
                                                             .add("first", "firstValue")
                                                             .add("second", "secondValue"))),
                () -> assertThat(uriInfo.fragment(), is(UriFragment.create("myNiceFragment"))),
                () -> assertThat(uriInfo.toUri(), is(uri))
        );
    }

    @Test
    void encodesStructuralDelimitersInHostData() {
        UriInfo userInfoDelimiter = UriInfo.builder()
                .host("victim@attacker.example")
                .build();
        UriInfo portDelimiter = UriInfo.builder()
                .host("api.example.com:443")
                .build();
        UriInfo encodedSubDelimiter = UriInfo.builder()
                .authority("name%2cpart")
                .build();

        assertAll(
                () -> assertThat(userInfoDelimiter.authority(), is("victim%40attacker.example:80")),
                () -> assertThat(userInfoDelimiter.toUri(),
                                 is(URI.create("http://victim%40attacker.example:80/"))),
                () -> assertThat(portDelimiter.authority(), is("api.example.com%3A443:80")),
                () -> assertThat(portDelimiter.toUri(),
                                 is(URI.create("http://api.example.com%3A443:80/"))),
                () -> assertThat(encodedSubDelimiter.authority(), is("name%2Cpart:80")),
                () -> assertThat(encodedSubDelimiter.toUri(), is(URI.create("http://name%2Cpart:80/")))
        );
    }

    @ParameterizedTest
    @MethodSource("authorities")
    void testAuthority(AuthorityData data) {
        UriInfo uriInfo = UriInfo.builder()
                .port(4444)
                .authority(data.authority())
                .build();

        assertAll(
                () -> assertThat(uriInfo.authority(), is(data.expectedAuthority())),
                () -> assertThat(uriInfo.host(), is(data.expectedHost())),
                () -> assertThat(uriInfo.port(), is(data.expectedPort()))
        );

    }

    private static Stream<AuthorityData> authorities() {
        return Stream.of(
                new AuthorityData("localhost", "localhost:4444", "localhost", 4444),
                new AuthorityData("localhost:80", "localhost:80", "localhost", 80),
                new AuthorityData("192.168.1.1:4744", "192.168.1.1:4744", "192.168.1.1", 4744),
                new AuthorityData("[2356:0102:3238:3876:1122:2232:4321]",
                                  "[2356:0102:3238:3876:1122:2232:4321]:4444",
                                  "[2356:0102:3238:3876:1122:2232:4321]",
                                  4444),
                new AuthorityData("[2356:0102:3238:3876:1122:2232:4321]:8080",
                                  "[2356:0102:3238:3876:1122:2232:4321]:8080",
                                  "[2356:0102:3238:3876:1122:2232:4321]",
                                  8080)
        );
    }

    private record AuthorityData(String authority, String expectedAuthority, String expectedHost, int expectedPort) {
    }
}
