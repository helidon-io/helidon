/*
 * Copyright (c) 2018, 2026 Oracle and/or its affiliates.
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

package io.helidon.security.jwt;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import io.helidon.common.Errors;
import io.helidon.security.jwt.jwk.JwkRSA;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit test for {@link Jwt}.
 */
public class JwtTest {
    private static final Logger LOGGER = Logger.getLogger(JwtTest.class.getName());

    @Test
    public void testBuilderBasicJwt() {
        String id = UUID.randomUUID().toString();
        String audience = "id_of_audience";

        Jwt jwt = Jwt.builder()
                .jwtId(id)
                .algorithm(JwkRSA.ALG_RS256)
                .addAudience(audience)
                .build();

        assertThat(jwt.jwtId(), is(Optional.of(id)));
        assertThat(jwt.algorithm(), is(Optional.of(JwkRSA.ALG_RS256)));
        assertThat(jwt.audience(), is(Optional.of(List.of(audience))));
    }

    @Test
    public void testOidcJwt() {
        String audience = "id_of_audience";
        String subject = "54564645646465";
        String username = "jarda@jarda.com";
        String issuer = "I am issuer";
        Instant now = Instant.now();
        Instant expiration = now.plus(1, ChronoUnit.HOURS);
        Instant notBefore = now.minus(2, ChronoUnit.SECONDS);

        Jwt jwt = Jwt.builder()
                .jwtId(UUID.randomUUID().toString())
                .addScope("link")
                .addScope("lank")
                .addScope("lunk")
                .subject(subject)
                .preferredUsername(username)
                .algorithm(JwkRSA.ALG_RS256)
                .addAudience(audience)
                .issuer(issuer)
                // time info
                .issueTime(now)
                .expirationTime(expiration)
                .notBefore(notBefore)
                .build();

        assertThat(jwt.scopes(), is(Optional.of(List.of("link", "lank", "lunk"))));
        assertThat(jwt.subject(), is(Optional.of(subject)));
        assertThat(jwt.preferredUsername(), is(Optional.of(username)));
        assertThat(jwt.issueTime(), is(Optional.of(now)));
        assertThat(jwt.expirationTime(), is(Optional.of(expiration)));
        assertThat(jwt.notBefore(), is(Optional.of(notBefore)));

        //and this one should be valid
        List<Validator<Jwt>> vals = Jwt.defaultTimeValidators();
        Jwt.addIssuerValidator(vals, issuer, true);
        Jwt.addAudienceValidator(vals, audience, true);

        Errors errors = jwt.validate(vals);

        errors.log(LOGGER);
        errors.checkValid();

        //another try with defaults
        errors = jwt.validate(issuer, audience);
        errors.log(LOGGER);
        errors.checkValid();
    }

    @Test
    public void testMultiIssuers() {
        String audience = "id_of_audience";
        String subject = "54564645646465";
        String username = "jarda@jarda.com";
        String issuer = "I am issuer";
        String secondIssuer = "I am second issuer";
        String invalidIssuer = "I am invalid issuer";
        Instant now = Instant.now();

        Jwt jwt = Jwt.builder()
                .jwtId(UUID.randomUUID().toString())
                .subject(subject)
                .preferredUsername(username)
                .algorithm(JwkRSA.ALG_RS256)
                .addAudience(audience)
                .addIssuer(issuer)
                .addIssuer(secondIssuer)
                // time info
                .issueTime(now)
                .build();

        //and this one should be valid
        List<Validator<Jwt>> vals = new ArrayList<>();
        Jwt.addIssuerValidator(vals, issuer, true);
        Jwt.addIssuerValidator(vals, secondIssuer, true);

        Errors errors = jwt.validate(vals);

        errors.log(LOGGER);
        errors.checkValid();

        //another try with defaults
        errors = jwt.validate(issuer, audience);
        errors.log(LOGGER);
        errors.checkValid();

        Errors.ErrorMessagesException exception = assertThrows(Errors.ErrorMessagesException.class, () -> {
            List<Validator<Jwt>> validators = new ArrayList<>();
            Jwt.addIssuerValidator(validators, invalidIssuer, true);
            Errors errors2 = jwt.validate(validators);
            errors2.log(LOGGER);
            errors2.checkValid();
        });
        assertThat(exception.getMessage(),
                   startsWith("FATAL: Issuer must contain issuer \"I am invalid issuer\", "
                                      + "yet it contains: [I am issuer, I am second issuer]"));
    }

    @Test
    public void testIssueTimeAtConfiguredSkewBoundary() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        Duration skew = Duration.ofSeconds(30).plusNanos(1);

        Jwt atBoundary = Jwt.builder().issueTime(now.plus(skew)).build();
        Jwt outsideBoundary = Jwt.builder().issueTime(now.plus(skew).plusNanos(1)).build();

        assertThat(atBoundary.validate(Jwt.defaultTimeValidators(now, skew, false)).isValid(), is(true));
        assertThat(outsideBoundary.validate(Jwt.defaultTimeValidators(now, skew, false)).isValid(), is(false));
    }

    @Test
    public void testNotBeforeAtConfiguredSkewBoundary() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        Duration skew = Duration.ofSeconds(30).plusNanos(1);

        Jwt atBoundary = Jwt.builder().notBefore(now.plus(skew)).build();
        Jwt outsideBoundary = Jwt.builder().notBefore(now.plus(skew).plusNanos(1)).build();

        assertThat(atBoundary.validate(Jwt.defaultTimeValidators(now, skew, false)).isValid(), is(true));
        assertThat(outsideBoundary.validate(Jwt.defaultTimeValidators(now, skew, false)).isValid(), is(false));
    }

    @Test
    public void testExpirationAtConfiguredSkewBoundary() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        Duration skew = Duration.ofSeconds(30).plusNanos(1);

        Jwt atBoundary = Jwt.builder().expirationTime(now.minus(skew)).build();
        Jwt outsideBoundary = Jwt.builder().expirationTime(now.minus(skew).minusNanos(1)).build();

        assertThat(atBoundary.validate(Jwt.defaultTimeValidators(now, skew, false)).isValid(), is(true));
        assertThat(outsideBoundary.validate(Jwt.defaultTimeValidators(now, skew, false)).isValid(), is(false));
    }

    @Test
    public void testConfigurableTimeSkewRejectsInvalidArguments() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        assertThrows(NullPointerException.class, () -> Jwt.defaultTimeValidators(null, Duration.ZERO, false));
        assertThrows(NullPointerException.class, () -> Jwt.defaultTimeValidators(now, null, false));
        assertThrows(IllegalArgumentException.class,
                     () -> Jwt.defaultTimeValidators(now, Duration.ofNanos(-1), false));
    }

    @Test
    public void testConfigurableTimeSkewPreservesOptionalTimeClaims() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        Jwt withoutTimes = Jwt.builder().build();

        assertThat(withoutTimes.validate(Jwt.defaultTimeValidators(now, Duration.ZERO, false)).isValid(), is(true));
        assertThat(withoutTimes.validate(Jwt.defaultTimeValidators(now, Duration.ZERO, true)).isValid(), is(false));
    }
}
