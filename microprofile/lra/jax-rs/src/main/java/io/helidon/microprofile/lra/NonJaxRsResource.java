/*
 * Copyright (c) 2021, 2026 Oracle and/or its affiliates.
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
package io.helidon.microprofile.lra;

import java.lang.annotation.Annotation;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import io.helidon.common.Reflected;
import io.helidon.common.configurable.ThreadPoolSupplier;
import io.helidon.common.http.HttpRequest;
import io.helidon.common.reactive.Single;
import io.helidon.config.Config;
import io.helidon.lra.coordinator.client.PropagatedHeaders;
import io.helidon.webserver.RequestHeaders;
import io.helidon.webserver.ServerRequest;
import io.helidon.webserver.ServerResponse;
import io.helidon.webserver.Service;

import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.lra.LRAResponse;
import org.eclipse.microprofile.lra.annotation.AfterLRA;
import org.eclipse.microprofile.lra.annotation.LRAStatus;
import org.eclipse.microprofile.lra.annotation.ParticipantStatus;

import static org.eclipse.microprofile.lra.annotation.ws.rs.LRA.LRA_HTTP_CONTEXT_HEADER;
import static org.eclipse.microprofile.lra.annotation.ws.rs.LRA.LRA_HTTP_ENDED_CONTEXT_HEADER;
import static org.eclipse.microprofile.lra.annotation.ws.rs.LRA.LRA_HTTP_PARENT_CONTEXT_HEADER;

@Reflected
class NonJaxRsResource {

    private static final Logger LOGGER = Logger.getLogger(NonJaxRsResource.class.getName());

    static final String CONFIG_CONTEXT_KEY = "lra.participant.non-jax-rs";
    static final String CONFIG_CONTEXT_PATH_KEY = CONFIG_CONTEXT_KEY + ".context-path";
    static final String CONTEXT_PATH_DEFAULT = "/lra-participant";
    private static final String LRA_PARTICIPANT = "lra-participant";

    private final ExecutorService exec;

    private static final Map<ParticipantStatus, Supplier<Response>> PARTICIPANT_RESPONSE_BUILDERS =
            Map.of(
                    ParticipantStatus.Compensating, () -> LRAResponse.compensating(ParticipantStatus.Compensating),
                    ParticipantStatus.Compensated, () -> LRAResponse.compensated(ParticipantStatus.Compensated),
                    ParticipantStatus.Active, () -> Response.ok(ParticipantStatus.Active.name()).build(),
                    ParticipantStatus.FailedToCompensate,
                    () -> LRAResponse.failedToCompensate(ParticipantStatus.FailedToCompensate),
                    ParticipantStatus.Completing, () -> LRAResponse.compensating(ParticipantStatus.Completing),
                    ParticipantStatus.Completed, () -> LRAResponse.compensating(ParticipantStatus.Completed),
                    ParticipantStatus.FailedToComplete, () -> LRAResponse.failedToComplete(ParticipantStatus.FailedToComplete)
            );

    private final ParticipantService participantService;
    private final String contextPath;
    private final NonJaxRsCallbackAuthenticator callbackAuthenticator;

    @Inject
    NonJaxRsResource(ParticipantService participantService,
                     @ConfigProperty(name = CONFIG_CONTEXT_PATH_KEY,
                             defaultValue = CONTEXT_PATH_DEFAULT) String contextPath,
                     NonJaxRsCallbackAuthenticator callbackAuthenticator,
                     Config config) {
        this.participantService = participantService;
        this.contextPath = contextPath.startsWith("/") ? contextPath : "/" + contextPath;
        this.callbackAuthenticator = callbackAuthenticator;
        exec = ThreadPoolSupplier.builder()
                .name(LRA_PARTICIPANT)
                .config(config.get(CONFIG_CONTEXT_KEY))
                .build()
                .get();
    }

    String contextPath() {
        return contextPath;
    }

    Service createNonJaxRsParticipantResource() {
        return rules -> rules
                .any("/{type}/{fqdn}/{methodName}", (req, res) -> {
                    LOGGER.log(Level.FINE, () -> "Non JAX-RS LRA resource " + req.method().name()
                            + " " + req.uri().getRawPath());
                    RequestHeaders headers = req.headers();
                    HttpRequest.Path path = req.path();

                    URI lraId = headers.first(LRA_HTTP_CONTEXT_HEADER)
                            .or(() -> headers.first(LRA_HTTP_ENDED_CONTEXT_HEADER))
                            .map(URI::create)
                            .orElse(null);

                    URI parentId = headers.first(LRA_HTTP_PARENT_CONTEXT_HEADER)
                            .map(URI::create)
                            .orElse(null);

                    PropagatedHeaders propagatedHeaders = participantService.prepareCustomHeaderPropagation(headers.toMap());

                    String fqdn = path.param("fqdn");
                    String method = path.param("methodName");
                    String type = path.param("type");

                    if (!callbackAuthenticator.authenticate(
                            req.queryParams().all(NonJaxRsCallbackAuthenticator.CAPABILITY_QUERY_PARAMETER),
                            lraId, type, fqdn, method)) {
                        res.status(Response.Status.FORBIDDEN.getStatusCode()).send();
                        return;
                    }

                    Optional<Class<? extends Annotation>> callbackAnnotation =
                            Optional.ofNullable(ParticipantImpl.NON_JAX_RS_PARTICIPANT_CALLBACKS.get(type));
                    if (callbackAnnotation.isEmpty()) {
                        LOGGER.severe(() -> "Unexpected non Jax-Rs LRA compensation type "
                                + type + ": " + req.uri().getRawPath());
                        res.status(Response.Status.NOT_FOUND.getStatusCode()).send();
                        return;
                    }

                    Class<? extends Annotation> annotation = callbackAnnotation.get();
                    if (annotation == AfterLRA.class) {
                        req.content()
                                .as(String.class)
                                .map(LRAStatus::valueOf)
                                .observeOn(exec)
                                .flatMapSingle(s -> Single.defer(() ->
                                        participantService.invoke(fqdn, method, annotation, lraId, s, propagatedHeaders)))
                                .onComplete(res::send)
                                .onError(t -> sendError(lraId, req, res, t))
                                .ignoreElement();
                    } else if (annotation == org.eclipse.microprofile.lra.annotation.Status.class) {
                        Single.<Optional<?>>empty()
                                .observeOn(exec)
                                .onCompleteResumeWithSingle(o ->
                                        participantService.invoke(fqdn, method, annotation, lraId, parentId, propagatedHeaders))
                                .forSingle(result -> result.ifPresentOrElse(
                                        r -> sendResult(res, r),
                                        // If the participant has already responded successfully
                                        // to a @Compensate or @Complete method invocation
                                        // then it MAY report 410 Gone HTTP status code
                                        // or in the case of non-JAX-RS method returning ParticipantStatus null.
                                        () -> res.status(Response.Status.GONE.getStatusCode()).send()))
                                .exceptionallyAccept(t -> sendError(lraId, req, res, t));
                    } else if (annotation == org.eclipse.microprofile.lra.annotation.Forget.class) {
                        Single.<Optional<?>>empty()
                                .observeOn(exec)
                                .onCompleteResumeWithSingle(o ->
                                        participantService.invoke(fqdn, method, annotation, lraId, parentId, propagatedHeaders))
                                .onComplete(res::send)
                                .onError(t -> sendError(lraId, req, res, t))
                                .ignoreElement();
                    } else {
                        Single.<Optional<?>>empty()
                                .observeOn(exec)
                                .onCompleteResumeWithSingle(o ->
                                        participantService.invoke(fqdn, method, annotation, lraId, parentId, propagatedHeaders))
                                .forSingle(result -> result.ifPresentOrElse(
                                        r -> sendResult(res, r),
                                        res::send))
                                .exceptionallyAccept(t -> sendError(lraId, req, res, t));
                    }
                });
    }

    private void sendError(URI lraId, ServerRequest req, ServerResponse res, Throwable t) {
        LOGGER.log(Level.FINE, t, () -> "Non Jax-Rs LRA participant resource "
                + req.uri().getRawPath()
                + " responds with error."
                + "LRA id: " + lraId);
        Throwable responseError = t;
        while ((responseError instanceof CompletionException || responseError instanceof ExecutionException)
                && responseError.getCause() != null) {
            responseError = responseError.getCause();
        }
        if (responseError instanceof WebApplicationException) {
            sendResponse(res, ((WebApplicationException) responseError).getResponse());
        } else {
            res.send(responseError);
        }
    }

    private void sendResult(ServerResponse res, Object result) {
        if (result instanceof Response) {
            sendResponse(res, (Response) result);
        } else if (result instanceof ParticipantStatus) {
            ParticipantStatus status = (ParticipantStatus) result;
            sendResponse(res, PARTICIPANT_RESPONSE_BUILDERS
                    .getOrDefault(status, () -> Response.ok(status.name()).build())
                    .get());
        } else {
            res.send(result);
        }
    }

    private void sendResponse(ServerResponse res, Response response) {
        res.status(response.getStatus());
        response.getHeaders()
                .forEach((k, values) -> res.addHeader(k,
                        values.stream()
                                .map(String::valueOf)
                                .collect(Collectors.toList())
                ));
        Object entity = response.getEntity();
        if (entity == null) {
            res.send();
        } else if (entity instanceof ParticipantStatus) {
            res.send(((ParticipantStatus) entity).name());
        } else {
            res.send(entity);
        }
    }

   @PreDestroy
    void terminate() {
        exec.shutdown();
        try {
            if (!exec.awaitTermination(300, TimeUnit.MILLISECONDS)) {
                exec.shutdownNow();
            }
        } catch (InterruptedException e) {
            LOGGER.warning("Participant executor shutdown interrupted.");
            exec.shutdownNow();
        }
    }
}
