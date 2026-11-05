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

package io.helidon.security.integration.jersey;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.TypeVariable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

import io.helidon.common.serviceloader.HelidonServiceLoader;
import io.helidon.config.Config;
import io.helidon.jersey.common.InvokedResource;
import io.helidon.security.AuditEvent;
import io.helidon.security.Security;
import io.helidon.security.SecurityContext;
import io.helidon.security.SecurityLevel;
import io.helidon.security.annotations.Audited;
import io.helidon.security.annotations.Authenticated;
import io.helidon.security.annotations.Authorized;
import io.helidon.security.integration.common.ResponseTracing;
import io.helidon.security.integration.common.SecurityTracing;
import io.helidon.security.internal.SecurityAuditEvent;
import io.helidon.security.providers.common.spi.AnnotationAnalyzer;
import io.helidon.webserver.ServerRequest;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.Priority;
import jakarta.ws.rs.ConstrainedTo;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.RuntimeType;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import org.glassfish.jersey.internal.util.ReflectionHelper;
import org.glassfish.jersey.server.ExtendedUriInfo;
import org.glassfish.jersey.server.ServerConfig;
import org.glassfish.jersey.server.model.AbstractResourceModelVisitor;
import org.glassfish.jersey.server.model.Invocable;
import org.glassfish.jersey.server.model.Resource;
import org.glassfish.jersey.server.model.ResourceMethod;
import org.glassfish.jersey.server.model.RuntimeResource;

/**
 * A filter that handles authentication and authorization.
 */
@Priority(Priorities.AUTHENTICATION)
@ConstrainedTo(RuntimeType.SERVER)
public class SecurityFilter extends SecurityFilterCommon implements ContainerRequestFilter, ContainerResponseFilter {
    private static final Logger LOGGER = Logger.getLogger(SecurityFilter.class.getName());
    private static final Set<String> STANDARD_SECURITY_ANNOTATIONS = Set.of(
            "jakarta.annotation.security.DenyAll",
            "jakarta.annotation.security.PermitAll",
            "jakarta.annotation.security.RolesAllowed",
            "javax.annotation.security.DenyAll",
            "javax.annotation.security.PermitAll",
            "javax.annotation.security.RolesAllowed");
    private static final Set<Class<? extends Annotation>> HELIDON_ACCESS_ANNOTATIONS = Set.of(
            Authenticated.class, Authorized.class);

    /**
     * Since Helidon supports multiple {@code Application} subclasses as well as resource
     * sharing among them, the caching for security definitions is first keyed on the
     * application class.
     */
    private final Map<Class<?>, CacheEntry> applicationClassCache = new ConcurrentHashMap<>();
    private final Map<ResourceMethodIdentity, ResourceMethodKey> resourceMethodKeyCache = new ConcurrentHashMap<>();

    /**
     * Cache entry for main cache. Includes application class security definition as
     * well as security definitions for resource classes, methods and sub-resources.
     */
    private static class CacheEntry {
        private SecurityDefinition appClassSecurity;
        private final Map<Class<?>, Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse>> classicResourceClassAnalysis =
                new ConcurrentHashMap<>();
        private final Map<ClassicRootKey, Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse>>
                classicResourceMethodAnalysis = new ConcurrentHashMap<>();
        private final Map<ClassicSubresourceKey, List<ClassicAnalysis>> classicSubresourceAnalysis =
                new ConcurrentHashMap<>();
        private final Map<ResourceClassKey, SecurityDefinition> resourceClassSecurity = new ConcurrentHashMap<>();
        private final Map<ResourceMethodKey, SecurityDefinition> resourceMethodSecurity = new ConcurrentHashMap<>();
        private final Map<List<ResourceMethodKey>, SecurityDefinition> subResourceMethodSecurity = new ConcurrentHashMap<>();
    }

    private CacheEntry appClassCacheEntry(Class<?> appClass) {
        return applicationClassCache.computeIfAbsent(appClass, c -> {
            SecurityDefinition appClassSecurity = securityForClass(c,
                                                                  null,
                                                                  ClassAnnotationScope.ALL_EXCLUDING_STANDARD_SECURITY,
                                                                  Map.of());
            CacheEntry entry = new CacheEntry();
            entry.appClassSecurity = appClassSecurity;
            return entry;
        });
    }

    private SecurityDefinition appClassSecurity(Class<?> appClass) {
        return appClassCacheEntry(appClass).appClassSecurity;
    }

    private Map<ResourceMethodKey, SecurityDefinition> resourceMethodSecurity(Class<?> appClass) {
        return appClassCacheEntry(appClass).resourceMethodSecurity;
    }

    private Map<List<ResourceMethodKey>, SecurityDefinition> subResourceMethodSecurity(Class<?> appClass) {
        return appClassCacheEntry(appClass).subResourceMethodSecurity;
    }

    @Context
    private ServerConfig serverConfig;

    @Context
    private SecurityContext securityContext;

    @Context
    private ServerRequest serverRequest;

    private final List<AnnotationAnalyzer> analyzers = new LinkedList<>();

    /**
     * Default constructor to be used by Jersey when creating an instance of this class.
     */
    public SecurityFilter() {
        loadAnalyzers();
    }

    // due to a bug in Jersey @Context in constructor injection is failing
    // this method is needed for unit tests
    SecurityFilter(FeatureConfig featureConfig,
                   Security security,
                   ServerConfig serverConfig,
                   SecurityContext securityContext) {

        super(security, featureConfig);

        this.serverConfig = serverConfig;
        this.securityContext = securityContext;

        loadAnalyzers();
    }

    private void loadAnalyzers() {
        HelidonServiceLoader.builder(ServiceLoader.load(AnnotationAnalyzer.class))
                .build()
                .forEach(analyzers::add);
    }

    /**
     * A life-cycle method invoked by Jersey that finished initialization of the filter.
     */
    @PostConstruct
    public void postConstruct() {
        // we must initialize the analyzers before using them in appWideSecurity
        Config analyzersConfig = config("jersey.analyzers");
        analyzers.forEach(analyzer -> analyzer.init(analyzersConfig));
    }

    @Override
    public void filter(ContainerRequestContext request) {
        if (featureConfig().shouldUsePrematchingAuthentication() && featureConfig().shouldUsePrematchingAuthorization()) {
            return;
        }
        // only filter when not pre-matching (see SecurityPreMatchingFilter)
        doFilter(request, securityContext, serverRequest);
    }

    @Override
    protected void processSecurity(ContainerRequestContext request,
                                   FilterContext filterContext,
                                   SecurityTracing tracing,
                                   SecurityContext securityContext) {

        // if we use pre-matching authentication, skip this step
        if (!featureConfig().shouldUsePrematchingAuthentication()) {
            /*
             * Authentication
             */
            authenticate(filterContext, securityContext, tracing.atnTracing());
            LOGGER.finest(() -> "Filter after authentication. Should finish: " + filterContext.isShouldFinish());
            // authentication failed
            if (filterContext.isShouldFinish()) {
                return;
            }

            filterContext.clearTrace();
        }

        // for the sake of consistency, check this again
        if (!featureConfig().shouldUsePrematchingAuthorization()) {
            /*
             * Authorization
             */
            authorize(filterContext, securityContext, tracing.atzTracing());

            LOGGER.finest(() -> "Filter completed (after authorization)");
        }
    }

    @Override
    public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext) {
        jakarta.ws.rs.core.SecurityContext jSecurityContext = requestContext.getSecurityContext();
        if (null == jSecurityContext) {
            return;
        }

        JerseySecurityContext jerseySecurityContext;
        if (jSecurityContext instanceof JerseySecurityContext) {
            jerseySecurityContext = (JerseySecurityContext) jSecurityContext;
        } else {
            return;
        }

        FilterContext fc = (FilterContext) requestContext.getProperty(PROP_FILTER_CONTEXT);
        SecurityDefinition methodSecurity = jerseySecurityContext.methodSecurity();
        SecurityContext securityContext = jerseySecurityContext.securityContext();

        if (fc.isExplicitAtz() && !securityContext.atzChecked()) {
            // now we have an option that the response code is already an error (e.g. BadRequest)
            // in such a case we return the original error, as we may have never reached the method code
            switch (responseContext.getStatusInfo().getFamily()) {
            case CLIENT_ERROR:
            case SERVER_ERROR:
                break;
            case INFORMATIONAL:
            case SUCCESSFUL:
            case REDIRECTION:
            case OTHER:
            default:
                // authorization should have been explicit, yet it was not checked - this is a programmer error
                if (featureConfig().isDebug()) {
                    responseContext.setEntity("Authorization was marked as explicit, yet it was never called in resource method");
                } else {
                    responseContext.setEntity("");
                }
                responseContext.setStatus(Response.Status.INTERNAL_SERVER_ERROR.getStatusCode());
                LOGGER.severe("Authorization failure. Request for" + fc.getResourcePath() + " has failed, as it was marked"
                                      + "as explicitly authorized, yet authorization was never called on security context. The "
                                      + "method was invoked and may have changed data. Marking as internal server error");
                fc.setShouldFinish(true);
                break;
            }
        }

        ResponseTracing responseTracing = SecurityTracing.get().responseTracing();

        try {
            if (methodSecurity.isAudited()) {
                AuditEvent.AuditSeverity auditSeverity;
                if (responseContext.getStatusInfo().getFamily() == Response.Status.Family.SUCCESSFUL) {
                    auditSeverity = methodSecurity.getAuditOkSeverity();
                } else {
                    auditSeverity = methodSecurity.getAuditErrorSeverity();
                }

                SecurityAuditEvent auditEvent = SecurityAuditEvent
                        .audit(auditSeverity, methodSecurity.getAuditEventType(), methodSecurity.getAuditMessageFormat())
                        .addParam(AuditEvent.AuditParam.plain("method", fc.getMethod()))
                        .addParam(AuditEvent.AuditParam.plain("path", fc.getResourcePath()))
                        .addParam(AuditEvent.AuditParam.plain("status", String.valueOf(responseContext.getStatus())))
                        .addParam(AuditEvent.AuditParam.plain("subject",
                                                              securityContext.user()
                                                                      .or(securityContext::service)
                                                                      .orElse(SecurityContext.ANONYMOUS)))
                        .addParam(AuditEvent.AuditParam.plain("transport", "http"))
                        .addParam(AuditEvent.AuditParam.plain("resourceType", fc.getResourceName()))
                        .addParam(AuditEvent.AuditParam.plain("targetUri", fc.getTargetUri()));

                securityContext.audit(auditEvent);
            }
        } finally {
            responseTracing.finish();
        }
    }

    @Override
    protected FilterContext initRequestFiltering(ContainerRequestContext requestContext) {
        FilterContext context = new FilterContext();
        InvokedResource invokedResource = InvokedResource.create(requestContext);

        return invokedResource
                .definitionMethod()
                .map(definitionMethod -> {
                    context.setMethodSecurity(getMethodSecurity(invokedResource,
                                                                definitionMethod,
                                                                (ExtendedUriInfo) requestContext.getUriInfo()));
                    context.setResourceName(definitionMethod.getDeclaringClass().getSimpleName());

                    return configureContext(context, requestContext, requestContext.getUriInfo());
                })
                .orElseGet(() -> {
                    // this will end in 404, just let it on
                    context.setShouldFinish(true);
                    return context;
                });
    }

    @Override
    protected Logger logger() {
        return LOGGER;
    }

    /**
     * Creates security definition based on the annotations on a class and using a
     * parent as a starting point. Obtains real class before processing to skip
     * proxies.
     *
     * @param theClass class from which to create security definition
     * @param parent base security definition or {@code null}
     * @return security definition for the class
     */
    private SecurityDefinition securityForClass(Class<?> theClass,
                                                SecurityDefinition parent,
                                                ClassAnnotationScope annotationScope,
                                                Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> classicResponses) {
        return securityForClass(theClass, parent, annotationScope, classicResponses, List.of());
    }

    private SecurityDefinition securityForClass(Class<?> theClass,
                                                SecurityDefinition parent,
                                                ClassAnnotationScope annotationScope,
                                                Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> classicResponses,
                                                List<Class<?>> processedClasses) {
        Class<?> realClass = getRealClass(theClass);
        Annotation[] annotations = annotationScope == ClassAnnotationScope.INHERITED_ONLY
                ? unprocessedInheritedAnnotations(realClass, processedClasses)
                : classAnnotations(realClass, annotationScope);
        if (annotationScope == ClassAnnotationScope.INHERITED_ONLY && annotations.length == 0) {
            return parent;
        }

        SecurityDefinition definition = (
                (null == parent)
                        ? new SecurityDefinition(featureConfig().shouldAuthorizeAnnotatedOnly(),
                                                 featureConfig().failOnFailureIfOptional())
                        : parent.copyMe());
        if (parent == null && !featureConfig().shouldAuthenticateAnnotatedOnly()) {
            definition.requiresAuthentication(true);
        }
        definition.add(findAnnotation(annotations, Authenticated.class));
        definition.add(findAnnotation(annotations, Authorized.class));
        definition.add(findAnnotation(annotations, Audited.class));

        Map<Class<? extends Annotation>, List<Annotation>> customAnnotsMap = new HashMap<>();
        addCustomAnnotations(customAnnotsMap, annotations);

        SecurityLevel securityLevel = SecurityLevel.create(realClass.getName())
                .withClassAnnotations(customAnnotsMap)
                .build();
        definition.getSecurityLevels().add(securityLevel);

        for (AnnotationAnalyzer analyzer : analyzers) {
            AnnotationAnalyzer.AnalyzerResponse analyzerResponse;
            if (null == parent) {
                analyzerResponse = analyzer.analyze(realClass);
            } else if (analyzer.supportsExpandedEndpointAnalysis()) {
                if (annotationScope == ClassAnnotationScope.INHERITED_ONLY
                        && !analyzer.supportsFilteredClassAnalysis()) {
                    continue;
                }
                analyzerResponse = analyzer.analyze(realClass,
                                                    Arrays.asList(annotations),
                                                    parent.analyzerResponse(analyzer));
            } else {
                analyzerResponse = classicResponses.get(analyzer);
                if (analyzerResponse == null) {
                    continue;
                }
            }
            definition.analyzerResponse(analyzer, analyzerResponse);
        }
        return definition;
    }

    /**
     * Returns the real class of this object, skipping proxies.
     *
     * @param object The object.
     * @return Its class.
     */
    private static Class<?> getRealClass(Class<?> object) {
        Class<?> result = object;
        while (result.isSynthetic()) {
            result = result.getSuperclass();
        }
        return result;
    }

    private static Annotation[] classAnnotations(Class<?> resourceClass, ClassAnnotationScope scope) {
        return switch (scope) {
            case ALL -> resourceClass.getAnnotations();
            case ALL_EXCLUDING_STANDARD_SECURITY -> withoutStandardSecurity(resourceClass.getAnnotations());
            case DECLARED_ONLY -> resourceClass.getDeclaredAnnotations();
            case DECLARED_ONLY_EXCLUDING_STANDARD_SECURITY -> withoutStandardSecurity(resourceClass.getDeclaredAnnotations());
            case DECLARED_ONLY_EXCLUDING_ACCESS_SECURITY -> Arrays.stream(resourceClass.getDeclaredAnnotations())
                    .filter(annotation -> !isStandardSecurity(annotation))
                    .filter(annotation -> !HELIDON_ACCESS_ANNOTATIONS.contains(annotation.annotationType()))
                    .toArray(Annotation[]::new);
            case INHERITED_ONLY -> Arrays.stream(resourceClass.getAnnotations())
                    .filter(annotation -> resourceClass.getDeclaredAnnotation(annotation.annotationType()) == null)
                    .toArray(Annotation[]::new);
        };
    }

    private static Annotation[] unprocessedInheritedAnnotations(Class<?> handlingClass,
                                                                 List<Class<?>> processedClasses) {
        return Arrays.stream(classAnnotations(handlingClass, ClassAnnotationScope.INHERITED_ONLY))
                .filter(annotation -> !previouslyAnalyzed(handlingClass, processedClasses, annotation))
                .toArray(Annotation[]::new);
    }

    private static boolean previouslyAnalyzed(Class<?> handlingClass,
                                              List<Class<?>> processedClasses,
                                              Annotation annotation) {
        for (Class<?> origin = handlingClass.getSuperclass(); origin != null; origin = origin.getSuperclass()) {
            if (origin.getDeclaredAnnotation(annotation.annotationType()) != null) {
                for (Class<?> processedClass : processedClasses) {
                    if (origin.isAssignableFrom(processedClass)
                            && processedClass.isAssignableFrom(handlingClass)) {
                        return true;
                    }
                }
                return false;
            }
        }
        return false;
    }

    private static Annotation[] withoutStandardSecurity(Annotation[] annotations) {
        return Arrays.stream(annotations)
                .filter(annotation -> !isStandardSecurity(annotation))
                .toArray(Annotation[]::new);
    }

    private static boolean isStandardSecurity(Annotation annotation) {
        return STANDARD_SECURITY_ANNOTATIONS.contains(annotation.annotationType().getName());
    }

    private static <T extends Annotation> T findAnnotation(Annotation[] annotations, Class<T> annotationType) {
        return Arrays.stream(annotations)
                .filter(annotationType::isInstance)
                .map(annotationType::cast)
                .findFirst()
                .orElse(null);
    }

    private SecurityDefinition getMethodSecurity(InvokedResource invokedResource,
                                                 Method definitionMethod,
                                                 ExtendedUriInfo uriInfo) {
        Class<?> definitionClass = getRealClass(invokedResource.definitionClass()
                .orElseThrow(() -> new SecurityException("Got definition method, cannot get definition class")));
        Method observedHandlingMethod = invokedResource.handlingMethod().orElse(definitionMethod);
        Class<?> handlingClass = invokedResource.handlingClass()
                .map(SecurityFilter::getRealClass)
                .orElseGet(() -> getRealClass(observedHandlingMethod.getDeclaringClass()));
        ResourceMethodKey resource = resourceMethodKey(definitionClass,
                                                       handlingClass,
                                                       definitionMethod,
                                                       observedHandlingMethod,
                                                       false,
                                                       false);

        Application appInstance = serverRequest.context().get(Application.class).get();
        Class<?> appRealClass = getRealClass(appInstance.getClass());
        CacheEntry cache = appClassCacheEntry(appRealClass);
        SecurityDefinition appClassSecurity = cache.appClassSecurity;

        if (definitionClass.getAnnotation(Path.class) == null) {
            PathVisitor visitor = new PathVisitor();
            visitor.visit(uriInfo.getMatchedRuntimeResources());
            Collections.reverse(visitor.list);
            List<ResourceMethodKey> resourcePath = new ArrayList<>();
            ResourceMethodKey previousLocator = null;
            for (Invocable invocable : visitor.list) {
                ResourceMethodKey locator = resourceMethodKey(invocable, previousLocator == null);
                if (previousLocator != null) {
                    locator = locatedResourceKey(previousLocator, locator);
                }
                resourcePath.add(locator);
                previousLocator = locator;
            }
            if (previousLocator != null) {
                resource = locatedResourceKey(previousLocator, resource);
            }
            resourcePath.add(resource);
            List<ResourceMethodKey> cacheKey = List.copyOf(resourcePath);
            return subResourceMethodSecurity(appRealClass).computeIfAbsent(cacheKey, path -> {
                ClassicSubresourceKey classicKey = new ClassicSubresourceKey(
                        definitionClass, path.stream().map(ResourceMethodKey::definitionMethod).toList());
                List<ClassicAnalysis> classicStages = cache.classicSubresourceAnalysis.computeIfAbsent(
                        classicKey, key -> analyzeClassicSubresources(path, appClassSecurity));
                SecurityDefinition current = appClassSecurity;
                for (int index = 0; index < path.size(); index++) {
                    current = securityForResource(path.get(index), current, classicStages.get(index));
                }
                return current;
            });
        }

        return resourceMethodSecurity(appRealClass).computeIfAbsent(resource, endpoint -> {
            ClassicAnalysis classicAnalysis = classicRootAnalysis(cache,
                                                                  definitionClass,
                                                                  definitionMethod,
                                                                  appClassSecurity);
            ResourceClassKey classKey = ResourceClassKey.create(endpoint, classicAnalysis.classType());
            SecurityDefinition classSecurity = cache.resourceClassSecurity.computeIfAbsent(
                    classKey, key -> securityForDefinitionClass(key, appClassSecurity, classicAnalysis));
            return securityForResourceMethod(endpoint, classSecurity, classicAnalysis);
        });
    }

    private SecurityDefinition securityForResource(ResourceMethodKey resource,
                                                   SecurityDefinition parent,
                                                   ClassicAnalysis classicAnalysis) {
        SecurityDefinition classSecurity = securityForDefinitionClass(ResourceClassKey.create(resource,
                                                                                              classicAnalysis.classType()),
                                                                    parent,
                                                                    classicAnalysis);
        return securityForResourceMethod(resource, classSecurity, classicAnalysis);
    }

    private SecurityDefinition securityForResourceMethod(ResourceMethodKey resource,
                                                         SecurityDefinition classSecurity,
                                                         ClassicAnalysis classicAnalysis) {
        SecurityDefinition current = classSecurity;
        boolean implementationOwnsDefinition = implementationOwnsDefinitionMethod(resource);
        if (!implementationOwnsDefinition) {
            current = processMethod(current, resource, resource.definitionMethod(), classicAnalysis);
        }

        boolean processHandlingMethod = !resource.definitionMethod().equals(resource.handlingMethod())
                || implementationOwnsDefinition;
        boolean handlingClassAdded = !resource.definitionClass().equals(resource.handlingClass());
        boolean classicClassProcessed = definitionProcessesClass(resource, classicAnalysis.classType());
        ClassicAnalysis handlingAnalysis = classicClassProcessed ? ClassicAnalysis.EMPTY : classicAnalysis;

        if (processHandlingMethod) {
            current = securityForHandlingClasses(resource, current, handlingAnalysis);
        } else if (handlingClassAdded) {
            current = securityForClass(resource.handlingClass(),
                                       current,
                                       ClassAnnotationScope.DECLARED_ONLY_EXCLUDING_ACCESS_SECURITY,
                                       classicClassResponses(resource.handlingClass(), handlingAnalysis));
        }
        if (!classicClassProcessed
                && !handlingProcessesClass(resource, classicAnalysis.classType(), processHandlingMethod, handlingClassAdded)) {
            applyAnalyzerResponses(current, classicAnalysis.classResponses());
        }

        return processHandlingMethod
                ? processMethod(current,
                                resource,
                                resource.handlingMethod(),
                                implementationOwnsDefinition ? classicAnalysis : ClassicAnalysis.EMPTY)
                : current;
    }

    private SecurityDefinition securityForDefinitionClass(ResourceClassKey resource,
                                                          SecurityDefinition parent,
                                                          ClassicAnalysis classicAnalysis) {
        Class<?> definitionClass = resource.definitionClass();
        Class<?> methodClass = resource.definitionMethodClass();
        ClassAnnotationScope methodScope = resource.definitionMethodStandardSecurityApplies()
                ? ClassAnnotationScope.ALL
                : ClassAnnotationScope.ALL_EXCLUDING_STANDARD_SECURITY;
        SecurityDefinition current;
        if (resource.implementationOwnsDefinitionMethod()) {
            current = securityForClass(definitionClass,
                                       parent,
                                       ClassAnnotationScope.ALL_EXCLUDING_STANDARD_SECURITY,
                                       classicClassResponses(definitionClass, classicAnalysis));
        } else if (definitionClass.equals(methodClass)) {
            current = securityForClass(definitionClass,
                                       parent,
                                       methodScope,
                                       classicClassResponses(definitionClass, classicAnalysis));
        } else if (methodClass.isAssignableFrom(definitionClass)) {
            current = securityForClass(methodClass,
                                       parent,
                                       methodScope,
                                       classicClassResponses(methodClass, classicAnalysis));
            current = securityForClass(definitionClass,
                                       current,
                                       ClassAnnotationScope.ALL_EXCLUDING_STANDARD_SECURITY,
                                       classicClassResponses(definitionClass, classicAnalysis));
        } else {
            current = securityForClass(definitionClass,
                                       parent,
                                       ClassAnnotationScope.ALL_EXCLUDING_STANDARD_SECURITY,
                                       classicClassResponses(definitionClass, classicAnalysis));
            current = securityForClass(methodClass,
                                       current,
                                       methodScope,
                                       classicClassResponses(methodClass, classicAnalysis));
        }
        if (resource.inheritHandlingClassAnnotations()) {
            current = securityForClass(resource.handlingClass(),
                                       current,
                                       ClassAnnotationScope.INHERITED_ONLY,
                                       Map.of(),
                                       resource.implementationOwnsDefinitionMethod()
                                               ? List.of(definitionClass)
                                               : List.of(definitionClass, methodClass));
        }
        return current;
    }

    private SecurityDefinition securityForHandlingClasses(ResourceMethodKey resource,
                                                          SecurityDefinition parent,
                                                          ClassicAnalysis classicAnalysis) {
        Class<?> handlingClass = resource.handlingClass();
        Class<?> methodClass = getRealClass(resource.handlingMethod().getDeclaringClass());
        boolean includeStandardSecurity = standardSecurityApplies(resource, resource.handlingMethod());
        if (handlingClass.equals(methodClass)) {
            ClassAnnotationScope scope = includeStandardSecurity
                    ? ClassAnnotationScope.DECLARED_ONLY
                    : ClassAnnotationScope.DECLARED_ONLY_EXCLUDING_STANDARD_SECURITY;
            return securityForClass(handlingClass, parent, scope, classicClassResponses(handlingClass, classicAnalysis));
        }
        ClassAnnotationScope scope = includeStandardSecurity
                ? ClassAnnotationScope.ALL
                : ClassAnnotationScope.ALL_EXCLUDING_STANDARD_SECURITY;
        SecurityDefinition current = securityForClass(methodClass,
                                                      parent,
                                                      scope,
                                                      classicClassResponses(methodClass, classicAnalysis));
        return securityForClass(handlingClass,
                                current,
                                ClassAnnotationScope.DECLARED_ONLY_EXCLUDING_ACCESS_SECURITY,
                                classicClassResponses(handlingClass, classicAnalysis));
    }

    private SecurityDefinition processMethod(SecurityDefinition current,
                                             ResourceMethodKey resource,
                                             Method method,
                                             ClassicAnalysis classicAnalysis) {
        SecurityDefinition methodDefinition = current.copyMe();
        methodDefinition.add(method.getAnnotation(Authenticated.class));
        Authorized methodAuthorization = method.getAnnotation(Authorized.class);
        methodDefinition.add(methodAuthorization);
        methodDefinition.add(method.getAnnotation(Audited.class));
        Annotation[] annotations = standardSecurityApplies(resource, method)
                ? method.getAnnotations() : withoutStandardSecurity(method.getAnnotations());
        addMethodSecurityLevel(methodDefinition, method, annotations);
        if (methodAuthorization == null && Arrays.stream(annotations).anyMatch(SecurityFilter::isStandardSecurity)) {
            methodDefinition.setRequiresAuthorization(true);
        }
        for (AnnotationAnalyzer analyzer : analyzers) {
            AnnotationAnalyzer.AnalyzerResponse response;
            if (analyzer.supportsExpandedEndpointAnalysis()) {
                response = analyzer.analyze(method, Arrays.asList(annotations), current.analyzerResponse(analyzer));
            } else {
                response = classicAnalysis.methodResponses().get(analyzer);
                if (response == null) {
                    continue;
                }
            }
            methodDefinition.analyzerResponse(analyzer, response);
        }
        return methodDefinition;
    }

    private void addMethodSecurityLevel(SecurityDefinition definition, Method method, Annotation[] annotations) {
        Map<Class<? extends Annotation>, List<Annotation>> methodAnnotations = new HashMap<>();
        addCustomAnnotations(methodAnnotations, annotations);
        List<SecurityLevel> levels = definition.getSecurityLevels();
        int lastIndex = levels.size() - 1;
        String methodClassName = getRealClass(method.getDeclaringClass()).getName();
        if (lastIndex >= 0 && methodClassName.equals(levels.get(lastIndex).getClassName())) {
            levels.set(lastIndex, SecurityLevel.create(levels.get(lastIndex))
                    .withMethodName(method.getName())
                    .withMethodAnnotations(methodAnnotations)
                    .build());
        } else {
            levels.add(SecurityLevel.create(methodClassName)
                               .withMethodName(method.getName())
                               .withMethodAnnotations(methodAnnotations)
                               .build());
        }
    }

    private static boolean standardSecurityApplies(ResourceMethodKey resource, Method method) {
        return !method.getDeclaringClass().isInterface() && method.equals(resource.handlingMethod());
    }

    private static boolean implementationOwnsDefinitionMethod(ResourceMethodKey resource) {
        Class<?> methodClass = getRealClass(resource.definitionMethod().getDeclaringClass());
        return resource.definitionMethod().equals(resource.handlingMethod())
                && !methodClass.isInterface()
                && methodClass.equals(resource.handlingClass())
                && !methodClass.isAssignableFrom(resource.definitionClass());
    }

    private static boolean definitionProcessesClass(ResourceMethodKey resource, Class<?> classicClass) {
        if (classicClass == null) {
            return false;
        }
        return resource.definitionClass().equals(classicClass)
                || (!implementationOwnsDefinitionMethod(resource)
                    && getRealClass(resource.definitionMethod().getDeclaringClass()).equals(classicClass));
    }

    private static boolean handlingProcessesClass(ResourceMethodKey resource,
                                                  Class<?> classicClass,
                                                  boolean processHandlingMethod,
                                                  boolean handlingClassAdded) {
        if (classicClass == null) {
            return false;
        }
        if (processHandlingMethod) {
            return resource.handlingClass().equals(classicClass)
                    || getRealClass(resource.handlingMethod().getDeclaringClass()).equals(classicClass);
        }
        return handlingClassAdded && resource.handlingClass().equals(classicClass);
    }

    private static Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> classicClassResponses(
            Class<?> resourceClass, ClassicAnalysis classicAnalysis) {
        return getRealClass(resourceClass).equals(classicAnalysis.classType())
                ? classicAnalysis.classResponses() : Map.of();
    }

    private ResourceMethodKey resourceMethodKey(Invocable invocable, boolean rootLocator) {
        Method definitionMethod = invocable.getDefinitionMethod();
        Method handlingMethod = invocable.getHandlingMethod() == null ? definitionMethod : invocable.getHandlingMethod();
        Class<?> handlingClass = getRealClass(invocable.getHandler().getHandlerClass());
        Class<?> definitionClass = rootLocator
                ? jaxRsDefinitionClass(handlingClass) : getRealClass(definitionMethod.getDeclaringClass());
        return resourceMethodKey(definitionClass, handlingClass, definitionMethod, handlingMethod, true, false);
    }

    private ResourceMethodKey resourceMethodKey(Class<?> definitionClass,
                                                Class<?> handlingClass,
                                                Method definitionMethod,
                                                Method handlingMethod,
                                                boolean locator,
                                                boolean inheritHandlingClassAnnotations) {
        ResourceMethodIdentity identity = new ResourceMethodIdentity(definitionClass,
                                                                     handlingClass,
                                                                     definitionMethod,
                                                                     handlingMethod,
                                                                     locator,
                                                                     inheritHandlingClassAnnotations);
        return resourceMethodKeyCache.computeIfAbsent(identity, key -> {
            Method resolvedMethod = HandlingMethodResolver.resolve(key.handlingClass(),
                                                                   key.definitionMethod(),
                                                                   key.handlingMethod());
            Class<?> resolvedDefinitionClass = resourceDefinitionClass(key.definitionClass(),
                                                                       key.handlingClass(),
                                                                       key.definitionMethod());
            boolean inheritAnnotations = key.inheritHandlingClassAnnotations()
                    || !resolvedDefinitionClass.equals(key.handlingClass());
            Class<?> definitionResponseType = null;
            if (key.locator() && key.definitionMethod().getGenericReturnType() instanceof TypeVariable<?>) {
                definitionResponseType = resolvedResponseType(key.handlingClass(), key.definitionMethod());
            }
            Class<?> handlingResponseType = null;
            if (key.locator()
                    && !key.definitionMethod().equals(resolvedMethod)
                    && resolvedMethod.getGenericReturnType() instanceof TypeVariable<?>) {
                handlingResponseType = resolvedResponseType(key.handlingClass(), resolvedMethod);
            }
            return new ResourceMethodKey(resolvedDefinitionClass,
                                         key.handlingClass(),
                                         key.definitionMethod(),
                                         resolvedMethod,
                                         covariantInterface(definitionResponseType, handlingResponseType),
                                         key.locator(),
                                         inheritAnnotations);
        });
    }

    private static Class<?> resourceDefinitionClass(Class<?> definitionClass,
                                                    Class<?> handlingClass,
                                                    Method definitionMethod) {
        Class<?> methodClass = getRealClass(definitionMethod.getDeclaringClass());
        boolean selectedDefinition = definitionClass.isAssignableFrom(handlingClass);
        if (selectedDefinition && definitionClass.isAnnotationPresent(Path.class)) {
            return definitionClass;
        }
        selectedDefinition = selectedDefinition
                && (definitionClass.isAssignableFrom(methodClass) || methodClass.isAssignableFrom(definitionClass));

        Class<?> current = handlingClass;
        while (current != null) {
            if (current.isAnnotationPresent(Path.class)) {
                return current;
            }
            current = current.getSuperclass();
        }

        if (selectedDefinition && !definitionClass.equals(methodClass)
                && (definitionClass.isInterface() || !methodClass.isInterface())) {
            return definitionClass;
        }
        if (methodClass.isInterface()) {
            current = handlingClass;
            while (current != null) {
                for (Class<?> resourceInterface : current.getInterfaces()) {
                    Class<?> candidate = resourceDefinitionInterface(resourceInterface, methodClass, true);
                    if (candidate != null) {
                        return candidate;
                    }
                }
                current = current.getSuperclass();
            }
        }
        if (selectedDefinition && (definitionClass.isInterface() || !methodClass.isInterface())) {
            return definitionClass;
        }
        if (methodClass.isInterface()) {
            Class<?> selectedInterface = null;
            current = handlingClass;
            while (current != null) {
                for (Class<?> resourceInterface : current.getInterfaces()) {
                    Class<?> candidate = resourceDefinitionInterface(resourceInterface, methodClass, false);
                    if (candidate == null || candidate.equals(selectedInterface)
                            || (selectedInterface != null && candidate.isAssignableFrom(selectedInterface))) {
                        continue;
                    }
                    if (selectedInterface != null && !selectedInterface.isAssignableFrom(candidate)) {
                        return methodClass;
                    }
                    selectedInterface = candidate;
                }
                current = current.getSuperclass();
            }
            if (selectedInterface != null) {
                return selectedInterface;
            }
        }
        return methodClass;
    }

    private static Class<?> jaxRsDefinitionClass(Class<?> resourceClass) {
        Class<?> interfaceDefinition = null;
        Class<?> current = resourceClass;
        do {
            if (current.isAnnotationPresent(Path.class)) {
                return current;
            }
            if (interfaceDefinition == null) {
                for (Class<?> candidate : current.getInterfaces()) {
                    if (candidate.isAnnotationPresent(Path.class)) {
                        interfaceDefinition = candidate;
                        break;
                    }
                }
            }
        } while ((current = current.getSuperclass()) != null);
        return interfaceDefinition == null ? resourceClass : interfaceDefinition;
    }

    private ResourceMethodKey locatedResourceKey(ResourceMethodKey locator, ResourceMethodKey resource) {
        Class<?> locatedType = locatedResourceType(locator, resource);
        Class<?> resourceType = resource.definitionClass();
        if (locatedType == null
                || (locatedType.isInterface() && resourceType.isInterface()
                    && locatedType.isAssignableFrom(resourceType))) {
            return resource;
        }
        boolean inheritAnnotations = resource.inheritHandlingClassAnnotations()
                || (!locatedType.equals(resource.definitionClass())
                    && locatedType.isAssignableFrom(resource.definitionClass())
                    && resource.definitionClass().equals(resource.handlingClass()));
        return resourceMethodKey(locatedType,
                                 resource.handlingClass(),
                                 resource.definitionMethod(),
                                 resource.handlingMethod(),
                                 resource.locator(),
                                 inheritAnnotations);
    }

    private static Class<?> locatedResourceType(ResourceMethodKey locator, ResourceMethodKey resource) {
        Class<?> definitionType = locatedResourceType(locator.resolvedResponseType(), resource);
        if (definitionType == null) {
            definitionType = locatedResourceType(locator.definitionMethod().getReturnType(), resource);
        }
        Class<?> handlingType = locatedResourceType(locator.handlingMethod().getReturnType(), resource);
        return covariantInterface(definitionType, handlingType);
    }

    private static Class<?> locatedResourceType(Class<?> locatedType, ResourceMethodKey resource) {
        Class<?> methodClass = getRealClass(resource.definitionMethod().getDeclaringClass());
        if (locatedType != null
                && !Object.class.equals(locatedType)
                && locatedType.isAssignableFrom(resource.handlingClass())
                && (locatedType.isAssignableFrom(methodClass) || methodClass.isAssignableFrom(locatedType))) {
            return locatedType;
        }
        return null;
    }

    private static Class<?> covariantInterface(Class<?> definitionType, Class<?> handlingType) {
        if (definitionType == null) {
            return handlingType;
        }
        if (handlingType != null && definitionType.isInterface() && handlingType.isInterface()
                && !definitionType.equals(handlingType) && definitionType.isAssignableFrom(handlingType)) {
            return handlingType;
        }
        return definitionType;
    }

    private static Class<?> resourceDefinitionInterface(Class<?> candidate,
                                                        Class<?> methodClass,
                                                        boolean pathRequired) {
        if (!methodClass.isAssignableFrom(candidate)) {
            return null;
        }
        if (!pathRequired || candidate.isAnnotationPresent(Path.class)) {
            return candidate;
        }
        for (Class<?> parentInterface : candidate.getInterfaces()) {
            Class<?> selectedInterface = resourceDefinitionInterface(parentInterface, methodClass, true);
            if (selectedInterface != null) {
                return selectedInterface;
            }
        }
        return null;
    }

    private static List<Class<?>> resourceInterfaces(Class<?> type) {
        List<Class<?>> result = new ArrayList<>();
        Set<Class<?>> processed = new HashSet<>();
        addResourceInterface(type, result, processed);
        return List.copyOf(result);
    }

    private static void addResourceInterface(Class<?> type, List<Class<?>> result, Set<Class<?>> processed) {
        if (!processed.add(type)) {
            return;
        }
        for (Class<?> parentInterface : type.getInterfaces()) {
            addResourceInterface(parentInterface, result, processed);
        }
        result.add(type);
    }

    private static Class<?> resolvedResponseType(Class<?> handlingClass, Method method) {
        Class<?> rawType = getRealClass(method.getReturnType());
        Class<?> current = handlingClass;
        while (current != null) {
            for (Class<?> candidate : resourceInterfaces(current)) {
                if (!method.getDeclaringClass().isAssignableFrom(candidate)) {
                    continue;
                }
                Class<?> responseType = getRealClass(ReflectionHelper.resolveGenericType(candidate,
                                                                                         method.getDeclaringClass(),
                                                                                         method.getReturnType(),
                                                                                         method.getGenericReturnType())
                                                             .rawClass());
                if (!rawType.equals(responseType)) {
                    return responseType;
                }
            }
            current = current.getSuperclass();
        }
        return null;
    }

    private ClassicAnalysis classicRootAnalysis(CacheEntry cache,
                                                Class<?> classicClass,
                                                Method method,
                                                SecurityDefinition parent) {
        Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> classResponses =
                cache.classicResourceClassAnalysis.computeIfAbsent(classicClass,
                                                                    key -> analyzeClassicClass(key, parent));
        Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> methodResponses =
                cache.classicResourceMethodAnalysis.computeIfAbsent(new ClassicRootKey(classicClass, method), key -> {
                    SecurityDefinition classicParent = parent.copyMe();
                    applyAnalyzerResponses(classicParent, classResponses);
                    return analyzeClassicMethod(method, classicParent);
                });
        return new ClassicAnalysis(classicClass, classResponses, methodResponses);
    }

    private List<ClassicAnalysis> analyzeClassicSubresources(List<ResourceMethodKey> resources,
                                                             SecurityDefinition parent) {
        SecurityDefinition current = parent.copyMe();
        List<ClassicAnalysis> stages = new ArrayList<>();
        for (ResourceMethodKey resource : resources) {
            Method method = resource.definitionMethod();
            Class<?> classType = getRealClass(method.getDeclaringClass());
            Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> classResponses =
                    analyzeClassicClass(classType, current);
            applyAnalyzerResponses(current, classResponses);
            Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> methodResponses =
                    analyzeClassicMethod(method, current);
            applyAnalyzerResponses(current, methodResponses);
            stages.add(new ClassicAnalysis(classType, classResponses, methodResponses));
        }
        return List.copyOf(stages);
    }

    private Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> analyzeClassicClass(
            Class<?> resourceClass, SecurityDefinition parent) {
        Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> responses = new IdentityHashMap<>();
        for (AnnotationAnalyzer analyzer : analyzers) {
            if (!analyzer.supportsExpandedEndpointAnalysis()) {
                responses.put(analyzer, analyzer.analyze(resourceClass, parent.analyzerResponse(analyzer)));
            }
        }
        return Collections.unmodifiableMap(responses);
    }

    private Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> analyzeClassicMethod(
            Method method, SecurityDefinition parent) {
        Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> responses = new IdentityHashMap<>();
        for (AnnotationAnalyzer analyzer : analyzers) {
            if (!analyzer.supportsExpandedEndpointAnalysis()) {
                responses.put(analyzer, analyzer.analyze(method, parent.analyzerResponse(analyzer)));
            }
        }
        return Collections.unmodifiableMap(responses);
    }

    private void applyAnalyzerResponses(SecurityDefinition definition,
                                        Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> responses) {
        for (AnnotationAnalyzer analyzer : analyzers) {
            AnnotationAnalyzer.AnalyzerResponse response = responses.get(analyzer);
            if (response != null) {
                definition.analyzerResponse(analyzer, response);
            }
        }
    }

    private void addCustomAnnotations(Map<Class<? extends Annotation>, List<Annotation>> customAnnotsMap,
                                      Annotation[] annotations) {
        for (Annotation annotation : annotations) {
            addToMap(annotation.annotationType(), customAnnotsMap, annotation);
        }
    }

    private void addToMap(Class<? extends Annotation> annotClass,
                          Map<Class<? extends Annotation>, List<Annotation>> customAnnotsMap,
                          Annotation... annot) {
        customAnnotsMap.computeIfAbsent(annotClass, key -> new LinkedList<>()).addAll(Arrays.asList(annot));
    }

    // unit test method
    List<AnnotationAnalyzer> analyzers() {
        return this.analyzers;
    }

    private enum ClassAnnotationScope {
        ALL,
        ALL_EXCLUDING_STANDARD_SECURITY,
        DECLARED_ONLY,
        DECLARED_ONLY_EXCLUDING_STANDARD_SECURITY,
        DECLARED_ONLY_EXCLUDING_ACCESS_SECURITY,
        INHERITED_ONLY
    }

    private record ResourceMethodIdentity(Class<?> definitionClass,
                                          Class<?> handlingClass,
                                          Method definitionMethod,
                                          Method handlingMethod,
                                          boolean locator,
                                          boolean inheritHandlingClassAnnotations) {
    }

    private record ResourceMethodKey(Class<?> definitionClass,
                                     Class<?> handlingClass,
                                     Method definitionMethod,
                                     Method handlingMethod,
                                     Class<?> resolvedResponseType,
                                     boolean locator,
                                     boolean inheritHandlingClassAnnotations) {
    }

    private record ResourceClassKey(Class<?> definitionClass,
                                    Class<?> handlingClass,
                                    Class<?> definitionMethodClass,
                                    Class<?> analyzerClass,
                                    boolean implementationOwnsDefinitionMethod,
                                    boolean definitionMethodStandardSecurityApplies,
                                    boolean inheritHandlingClassAnnotations) {

        private static ResourceClassKey create(ResourceMethodKey resource, Class<?> analyzerClass) {
            return new ResourceClassKey(resource.definitionClass(),
                                        resource.handlingClass(),
                                        getRealClass(resource.definitionMethod().getDeclaringClass()),
                                        getRealClass(analyzerClass),
                                        SecurityFilter.implementationOwnsDefinitionMethod(resource),
                                        SecurityFilter.standardSecurityApplies(resource, resource.definitionMethod()),
                                        resource.inheritHandlingClassAnnotations());
        }
    }

    private record ClassicRootKey(Class<?> resourceClass, Method method) {
    }

    private record ClassicSubresourceKey(Class<?> finalResourceClass, List<Method> methods) {
    }

    private record ClassicAnalysis(Class<?> classType,
                                   Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> classResponses,
                                   Map<AnnotationAnalyzer, AnnotationAnalyzer.AnalyzerResponse> methodResponses) {
        private static final ClassicAnalysis EMPTY = new ClassicAnalysis(null, Map.of(), Map.of());
    }

    private static final class PathVisitor extends AbstractResourceModelVisitor {
        private final List<Invocable> list = new LinkedList<>();

        private PathVisitor() {
        }

        @Override
        public void visitResource(Resource resource) {
            if (resource.getResourceLocator() != null) {
                resource.getResourceLocator().accept(this);
            }
        }

        @Override
        public void visitChildResource(Resource resource) {
            visitResource(resource);
        }

        @Override
        public void visitResourceMethod(ResourceMethod method) {
            list.add(method.getInvocable());
        }

        @Override
        public void visitRuntimeResource(RuntimeResource runtimeResource) {
            for (Resource resource : runtimeResource.getResources()) {
                resource.accept(this);
            }
        }

        public void visit(List<RuntimeResource> runtimeResources) {
            for (RuntimeResource runtimeResource : runtimeResources) {
                runtimeResource.accept(this);
            }
        }
    }
}
