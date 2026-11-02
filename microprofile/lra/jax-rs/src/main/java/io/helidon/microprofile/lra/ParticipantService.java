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
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

import io.helidon.common.Reflected;
import io.helidon.common.context.Contexts;
import io.helidon.common.reactive.Single;
import io.helidon.lra.coordinator.client.CoordinatorClient;
import io.helidon.lra.coordinator.client.Participant;
import io.helidon.lra.coordinator.client.PropagatedHeaders;
import io.helidon.microprofile.server.ServerCdiExtension;

import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.DeploymentException;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@Reflected
class ParticipantService {

    static final String CONFIG_PARTICIPANT_URL_KEY = "mp.lra.participant.url";
    private static final Logger LOGGER = Logger.getLogger(ParticipantService.class.getName());

    private final LraCdiExtension lraCdiExtension;
    private final BeanManager beanManager;
    private final String nonJaxRsContextPath;
    private final Optional<URI> participantUri;
    private final Set<String> propagationPrefixes;
    private final NonJaxRsCallbackAuthenticator callbackAuthenticator;

    private final Map<Class<?>, Map<Class<? extends Annotation>, Set<Method>>> participantMethods = new ConcurrentHashMap<>();
    private final Map<Class<?>, ParticipantFactory> participantFactories = new ConcurrentHashMap<>();

    @Inject
    ParticipantService(LraCdiExtension lraCdiExtension,
                       BeanManager beanManager,
                       @ConfigProperty(name = NonJaxRsResource.CONFIG_CONTEXT_PATH_KEY,
                               defaultValue = NonJaxRsResource.CONTEXT_PATH_DEFAULT) String nonJaxRsContextPath,
                       @ConfigProperty(name = CONFIG_PARTICIPANT_URL_KEY) Optional<URI> participantUri,
                       @ConfigProperty(
                               name = CoordinatorClient.CONF_KEY_COORDINATOR_HEADERS_PROPAGATION_PREFIX,
                               defaultValue = ""
                       ) Set<String> propagationPrefixes,
                       NonJaxRsCallbackAuthenticator callbackAuthenticator) {
        this.lraCdiExtension = lraCdiExtension;
        this.beanManager = beanManager;
        this.nonJaxRsContextPath = nonJaxRsContextPath;
        this.participantUri = participantUri;
        this.propagationPrefixes = propagationPrefixes;
        this.callbackAuthenticator = callbackAuthenticator;
    }

    Participant participant(URI defaultBaseUri, Class<?> clazz, URI lraId) {
        Map<Class<? extends Annotation>, Set<Method>> methods =
                participantMethods.computeIfAbsent(clazz, ParticipantFactory::methods);
        if (participantUri.isEmpty()) {
            return new ParticipantFactory(defaultBaseUri, nonJaxRsContextPath, clazz, methods)
                    .participant(lraId, callbackAuthenticator);
        }
        return participantFactories.computeIfAbsent(clazz, participantClass -> {
            URI baseUri = participantUri.get();
            if (baseUri.getPort() == 0) {
                baseUri = UriBuilder.fromUri(baseUri)
                        .port(beanManager.getExtension(ServerCdiExtension.class).port())
                        .build();
            }
            return new ParticipantFactory(baseUri, nonJaxRsContextPath, participantClass, methods);
        })
                .participant(lraId, callbackAuthenticator);
    }

    void validateConfiguration() {
        if (participantUri.isEmpty()) {
            throw new DeploymentException("Configuration property " + CONFIG_PARTICIPANT_URL_KEY
                                                  + " is required for non-JAX-RS LRA participant callbacks"
                                                  + " and JAX-RS participants that use @Leave");
        }
        URI uri = participantUri.get();
        String scheme = uri.getScheme();
        if (!uri.isAbsolute()
                || scheme == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null) {
            throw new DeploymentException("Configuration property " + CONFIG_PARTICIPANT_URL_KEY
                                                  + " must be an absolute HTTP or HTTPS URI without user info,"
                                                  + " query, or fragment: " + uri);
        }
    }

    PropagatedHeaders prepareCustomHeaderPropagation(Map<String, List<String>> headers) {
        PropagatedHeaders propagatedHeaders = PropagatedHeaders.create(propagationPrefixes);
        // Scan for compatible headers
        propagatedHeaders.scan(headers);
        return propagatedHeaders;
    }

    /**
     * Invokes a registered non-JAX-RS participant callback method with the expected LRA annotation.
     */
    Single<Optional<?>> invoke(String classFqdn,
                               String methodName,
                               Class<? extends Annotation> expectedAnnotation,
                               URI lraId,
                               Object secondParam,
                               PropagatedHeaders propagatedHeaders) {
        try {
            Map.Entry<Class<?>, Bean<?>> participant = lraCdiExtension.lraCdiBeanReferences()
                    .entrySet()
                    .stream()
                    .filter(entry -> entry.getKey().getName().equals(classFqdn))
                    .findFirst()
                    .orElseThrow(() -> new NotFoundException("Missing participant method: "
                                                                      + classFqdn + "#" + methodName));
            Class<?> clazz = participant.getKey();
            Bean<?> bean = participant.getValue();
            Method method = ParticipantImpl.scanForLRAMethods(clazz)
                    .getOrDefault(expectedAnnotation, Set.of())
                    .stream()
                    .filter(m -> m.getName().equals(methodName))
                    .filter(m -> ParticipantImpl.isNonJaxRsParticipantMethod(clazz, m))
                    .findFirst()
                    .orElseThrow(() -> new NotFoundException("Cant find participant method " + methodName
                            + " with participant method: " + classFqdn + "#" + methodName));

            int paramCount = method.getParameters().length;

            setHeaderPropagationContext(propagatedHeaders);

            Object result = method.invoke(LraCdiExtension.lookup(bean, beanManager),
                    Stream.of(lraId, secondParam).limit(paramCount).toArray());

            return resultToSingle(result);

        } catch (IllegalAccessException e) {
            return Single.error(new RuntimeException("Cant invoke participant method " + methodName
                    + " with participant method: " + classFqdn + "#" + methodName, e));
        } catch (InvocationTargetException e) {
            if (e.getTargetException() instanceof WebApplicationException) {
                return Single.just(Optional.ofNullable(((WebApplicationException) e.getTargetException()).getResponse()));
            } else if (e.getTargetException() instanceof RuntimeException) {
                return Single.error((RuntimeException) e.getTargetException());
            } else {
                return Single.error(e.getTargetException());
            }
        } catch (WebApplicationException e) {
            return Single.error(e);
        } catch (Throwable t) {
            LOGGER.log(Level.SEVERE, t, () -> "Un-caught exception in non-jax-rs LRA method "
                    + classFqdn + "#" + methodName
                    + " LRA id: " + lraId);
            return Single.error(t);
        }
    }

    private void setHeaderPropagationContext(PropagatedHeaders propagatedHeaders) {
        String key = PropagatedHeaders.class.getName();
        Contexts.context()
                .ifPresent(context -> context.register(key, propagatedHeaders));
    }

    private Single<Optional<?>> resultToSingle(Object result) {
        if (result == null) {
            return Single.just(Optional.empty());
        } else if (result instanceof Response) {
            return Single.just((Response) result)
                    .map(this::optionalMapper);
        } else if (result instanceof Single) {
            return ((Single<?>) result)
                    .map(this::optionalMapper);
        } else if (result instanceof CompletionStage) {
            return Single.create(((CompletionStage<?>) result).thenApply(this::optionalMapper));
        } else {
            return Single.just(optionalMapper(result));
        }
    }

    private Optional<?> optionalMapper(Object item) {
        if (item == null) {
            return Optional.empty();
        } else if (item instanceof Optional) {
            return (Optional<?>) item;
        } else {
            return Optional.of(item);
        }
    }
}
