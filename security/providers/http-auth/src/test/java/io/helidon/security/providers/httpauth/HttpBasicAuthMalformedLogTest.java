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

package io.helidon.security.providers.httpauth;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Filter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import io.helidon.security.AuthenticationResponse;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.SecurityResponse.SecurityStatus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.hasItem;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@Isolated("Temporarily configures the HTTP Basic provider logger")
class HttpBasicAuthMalformedLogTest {
    private static final String SECRET = "synthetic-sensitive-password";
    private static final String INVALID_CONTENT = "Basic authentication header with invalid content";
    private static final String REALM = "basic-log-probe";

    @Test
    void malformedRequiredCredentialsDoNotReachDiagnosticLog() {
        verifyMalformed(false);
    }

    @Test
    void malformedOptionalCredentialsDoNotReachDiagnosticLog() {
        verifyMalformed(true);
    }

    @Test
    void disabledFinestDoesNotEmitTheDiagnostic() {
        SecureUserStore store = mock(SecureUserStore.class);
        Observation observation = observe(encoded("user:" + SECRET + "\n"), false, Level.INFO, store);

        assertResponse(observation.response(), false, INVALID_CONTENT);
        assertThat(observation.messages(), is(List.of()));
        verifyNoMoreInteractions(store);
    }

    @Test
    void invalidBase64UsesTheEarlierGenericFailure() {
        SecureUserStore store = mock(SecureUserStore.class);
        Observation observation = observe("Basic !!!", false, Level.FINEST, store);

        assertResponse(observation.response(), false, INVALID_CONTENT + " - not base64 encoded");
        assertThat(observation.messages(), is(List.of()));
        verifyNoMoreInteractions(store);
    }

    @Test
    void otherAuthenticationSchemeHasGenericDiagnostics() {
        SecureUserStore store = mock(SecureUserStore.class);
        Observation observation = observe("Bearer " + SECRET, false, Level.FINEST, store);

        assertResponse(observation.response(), false, "Authorization header does not contain basic authentication");
        assertThat(observation.messages(), is(List.of()));
        verifyNoMoreInteractions(store);
    }

    @Test
    void wellFormedUnknownUserReachesTheUserStore() {
        SecureUserStore store = mock(SecureUserStore.class);
        when(store.user("user")).thenReturn(Optional.empty());
        Observation observation = observe(encoded("user:" + SECRET), false, Level.FINEST, store);

        assertResponse(observation.response(), false, "Invalid username or password");
        assertThat(observation.messages(), is(List.of()));
        verify(store).user("user");
        verifyNoMoreInteractions(store);
    }

    private static void verifyMalformed(boolean optional) {
        SecureUserStore store = mock(SecureUserStore.class);
        Observation observation = observe(encoded("user:" + SECRET + "\n"), optional, Level.FINEST, store);

        assertResponse(observation.response(), optional, INVALID_CONTENT);
        verifyNoMoreInteractions(store);
        assertThat("The enabled diagnostic path must be reached", observation.messages(), hasItem(startsWith(INVALID_CONTENT)));
        assertAll(
                () -> assertThat(observation.messages(), hasItem(INVALID_CONTENT)),
                () -> assertThat(observation.messages(), not(hasItem(containsString(SECRET)))));
    }

    private static String encoded(String credentials) {
        String header = "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
        assertThat(header, not(containsString("\n")));
        assertThat(header, not(containsString("\r")));
        return header;
    }

    private static Observation observe(String authorization, boolean optional, Level level, SecureUserStore store) {
        Logger logger = Logger.getLogger(HttpBasicAuthProvider.class.getName());
        Level previousLevel = logger.getLevel();
        Filter previousFilter = logger.getFilter();
        boolean previousParentHandlers = logger.getUseParentHandlers();
        List<String> messages = new CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (isLoggable(record)) {
                    messages.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        handler.setLevel(Level.FINEST);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            logger.setLevel(level);
            logger.setFilter(null);
            logger.setUseParentHandlers(false);
            logger.addHandler(handler);
            assertThat(logger.isLoggable(Level.FINEST), is(level == Level.FINEST));

            Security security = Security.builder()
                    .executorService(() -> executor)
                    .addAuthenticationProvider(HttpBasicAuthProvider.builder()
                                                       .realm(REALM)
                                                       .optional(optional)
                                                       .userStore(store))
                    .build();
            SecurityContext context = security.contextBuilder("basic-log-probe").build();
            context.env(context.env().derive()
                                .header(HttpBasicAuthProvider.HEADER_AUTHENTICATION, authorization)
                                .build());
            AuthenticationResponse response = context.authenticate();
            return new Observation(response, List.copyOf(messages));
        } finally {
            try {
                executor.shutdownNow();
                assertThat("Security test executor must terminate",
                           executor.awaitTermination(10, TimeUnit.SECONDS), is(true));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while stopping the Security test executor", e);
            } finally {
                logger.removeHandler(handler);
                logger.setLevel(previousLevel);
                logger.setFilter(previousFilter);
                logger.setUseParentHandlers(previousParentHandlers);
                handler.close();
            }
        }
    }

    private static void assertResponse(AuthenticationResponse response, boolean optional, String description) {
        assertAll(
                () -> assertThat(response.status(), is(optional ? SecurityStatus.ABSTAIN : SecurityStatus.FAILURE)),
                () -> assertThat(response.statusCode(), is(optional ? OptionalInt.empty() : OptionalInt.of(401))),
                () -> assertThat(response.description(), is(Optional.of(description))),
                () -> assertThat(response.responseHeaders(),
                                 is(optional ? Map.of() : Map.of(HttpBasicAuthProvider.HEADER_AUTHENTICATION_REQUIRED,
                                                                List.of("Basic realm=\"" + REALM + "\"")))));
    }

    private record Observation(AuthenticationResponse response, List<String> messages) {
    }
}
