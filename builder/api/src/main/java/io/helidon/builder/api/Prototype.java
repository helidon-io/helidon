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

package io.helidon.builder.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.List;
import java.util.Set;

import io.helidon.common.Api;

/**
 * Prototype is generated from a prototype blueprint, and it is expected to be part of the public API of the module.
 * This class holds all types related to generating prototypes form a blueprint.
 */
@Api.Stable
public final class Prototype {
    private Prototype() {
    }

    /**
     * Marker interface for the prototype API, usually a generated interface.
     */
    public interface Api {
    }

    /**
     * Terminating method of this builder that creates a prototype instance.
     * If the object is a factory, it has a further method {@code build}, that produces the target runtime instance
     * created from this builder or setup object instance.
     *
     * @param <BUILDER>   type of the builder. see {@link #self()}
     * @param <PROTOTYPE> type of the prototype to be built
     * @see Prototype.Factory#build()
     */
    public interface Builder<BUILDER, PROTOTYPE> {
        /**
         * Create an instance of the {@link Prototype}. This method is available on
         * all generated builders for {@link Prototype.Blueprint}.
         * <p>
         * Calling this method may update the builder from providers and decorators, so repeated calls may have side
         * effects such as repeated provider discovery.
         *
         * @return an instance of the setup object created from this builder
         */
        PROTOTYPE buildPrototype();

        /**
         * Instance of this builder as the correct type.
         *
         * @return this instance typed to correct type
         */
        @SuppressWarnings("unchecked")
        default BUILDER self() {
            return (BUILDER) this;
        }
    }

    /**
     * A prototype {@link Prototype.Blueprint} may extend this interface
     * to explicitly reference the associated runtime type.
     * <p>
     * For example a {@code RetryPrototypeBlueprint} that extends a {@link Prototype.Factory}
     * of {@code Retry}, will add methods to the prototype interface and builder to build an instance of
     * {@code Retry} directly.
     * A factory method must exist either on the runtime type (such as {@code Retry}) with signature
     * {@code static Retry create(RetryPrototype)}, or on the prototype blueprint.
     *
     * @param <T> type of the runtime object (such as {@code Retry} in the description above)
     */
    public interface Factory<T> {
        /**
         * Create a new instance of the runtime type from this config object.
         *
         * @return new configured runtime instance
         */
        T build();
        /*
        This method intentionally clashes with io.helidon.common.Builder.build(), as we need to have it
        available both on the builder and on the prototype instance.
         */
    }

    /**
     * A package local type (by design) that defines getter methods and possible static factory methods
     * that form prototype information that is generated through annotation processing.
     * <p>
     * The following names are prohibited from being builder properties:
     * <ul>
     *     <li>{@code build} - builder terminating method that builds runtime type from builder,
     *                          and creates runtime type from prototype</li>
     *     <li>{@code buildPrototype} - builder terminating method that builds prototype</li>
     *     <li>{@code get} - same as {@code build}, inherited from {@link java.util.function.Supplier}</li>
     * </ul>
     */
    @Target(ElementType.TYPE)
    // note: class retention needed for cases when derived builders are inherited across modules
    @Retention(RetentionPolicy.CLASS)
    public @interface Blueprint {
        /**
         * The generated interface is public by default. We can switch it to package local
         * by setting this property to {@code false}.
         *
         * @return whether the generated interface should be public
         */
        boolean isPublic() default true;

        /**
         * Builder can be set to be package local only. In such a case, all handling must be done
         * through other static factory methods (hides the builder from the world).
         *
         * @return whether factory methods to obtain builder should be public on prototype
         */
        boolean builderPublic() default true;

        /**
         * Method create(config) is public by default.
         *
         * @return whether factory method create(config) should be public on prototype
         */
        boolean createFromConfigPublic() default true;

        /**
         * Method create() is created whenever there are no fields required (or all have default values).
         * This property can disable generation of the method.
         *
         * @return whether factory method create() should be created on prototype
         */
        boolean createEmptyPublic() default true;

        /**
         * Whether to use bean style setters and getters, or not (default is not).
         * If set to {@code true}, only methods starting with {@code get} would be used,
         * and all setters will start with {@code set}, except for add methods.
         * <p>
         * NOTE: bean style must be consistent in a hierarchy, otherwise we cannot discover properties correctly.
         *
         * @return whether to use bean style accessors, defaults to false
         */
        boolean beanStyle() default false;

        /**
         * Used to decorate the builder, right before method build is called.
         * Validations are done AFTER the decorator is handled.
         * This class may be package local if located in the same package as blueprint.
         * The class must have accessible constructor with no parameters.
         *
         * @return decorator type
         */
        Class<? extends BuilderDecorator> decorator() default BuilderDecorator.class;

        /**
         * If set to {@code true} the generated type will not extend the blueprint interface.
         *
         * @return whether to detach the generated type from the blueprint interface
         */
        boolean detach() default false;
    }

    /**
     * Generate the prototype API as a sealed interface.
     * <p>
     * The generated prototype cannot be extended and must be a leaf in a prototype hierarchy. Its generated
     * implementation is private and final.
     * <p>
     * This annotation must be used together with {@link Prototype.Blueprint}.
     */
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.CLASS)
    public @interface Sealed {
    }

    /**
     * A blueprint annotated with this annotation will create a prototype that can be created from a
     * {@code io.helidon.config.Config} instance. The builder will also have a method {@code config(Config)} that
     * reads all options annotated with {@link io.helidon.builder.api.Option.Configured} from the config.
     */
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.CLASS)
    public @interface Configured {
        /**
         * Configuration node this type is read from.
         * This implies a root configuration node by default, can be overridden using {@link #root()}.
         *
         * @return configuration key of this type, from the root of configuration
         */
        String value() default "";

        /**
         * If {@link #value()} is specified, it is considered to be a root configuration node.
         * Set this property to {@code false} to explicitly mark this configuration as non-root.
         * This is useful for services that provide an implementation of a provider.
         *
         * @return whether this is a root node, ignored if {@link #value()} is an empty string
         */
        boolean root() default true;

        /**
         * Whether to include this type in generated configuration metadata.
         * This setting does not affect configuration reading.
         *
         * @return whether to include this type in generated configuration metadata
         */
        boolean metadata() default true;

        /**
         * Optional type with a static {@code validateConfiguration(builder, config)} method. The generated
         * builder calls the method before applying any values from the configuration node. The parameters
         * must accept the generated builder base and {@code io.helidon.config.Config}, respectively.
         *
         * @return type declaring the configuration validator
         */
        Class<?> validator() default Configured.class;
    }

    /**
     * Types provided by this configured type. Complementary to {@link io.helidon.builder.api.Option.Provider}.
     */
    @Target(ElementType.TYPE)
    @Inherited
    @Retention(RetentionPolicy.CLASS)
    public @interface Provides {
        /**
         * Types this type provides, probably through {@link java.util.ServiceLoader}.
         * For example security expects a {@code SecurityProvider} - basic authentication provider is such a provider, so it
         * can be marked to provide this type.
         *
         * @return types this configured type provides in addition to its qualified class name
         */
        Class<?>[] value();
    }

    /**
     * Provides a contract by which the {@link Prototype.Blueprint}
     * annotated type can be decorated.
     * <p>
     * The implementation class type must provide a no-arg accessible constructor available to the generated class
     * <p>
     * The builder provides accessors to all types, using {@link java.util.Optional} for any field that is optional,
     * or any other field unless it has a default value. Primitive types are an exception (unless declared as required).
     *
     * @param <T> the type of the builder to decorate
     * @see io.helidon.builder.api.Prototype.Blueprint#decorator()
     */
    @FunctionalInterface
    public interface BuilderDecorator<T> {
        /**
         * Provides the ability to decorate the target.
         *
         * @param target the target being decorated
         */
        void decorate(T target);
    }

    /**
     * Provides a way to decorate a single option when it is applied to the builder.
     * The decorator must have an accessible no argument constructor (at least package local).
     *
     * @param <B> the type of the builder to decorate
     * @param <T> the type of the option to decorate
     * @see io.helidon.builder.api.Prototype.Blueprint#decorator()
     */
    @FunctionalInterface
    public interface OptionDecorator<B, T> {
        /**
         * Provides the ability to decorate option as it is being set on the target builder.
         * This method is invoked from within the setter of the value before the value is set on the builder (i.e. the
         * builder still contains previous value).
         * Do not call the same setter again from within this method, as it would end in a stack overflow.
         *
         * @param builder     the target builder being decorated
         * @param optionValue option value set by the caller of the setter method
         */
        void decorate(B builder, T optionValue);

        /**
         * Decorate a list of values, when a setter that replaces values is called.
         *
         * @param builder      the target builder being decorated
         * @param optionValues option values set by the caller of the setter method, this is a read-only list
         */
        default void decorateSetList(B builder, List<T> optionValues) {
        }

        /**
         * Decorate a list of values, when a setter that adds values is called.
         *
         * @param builder      the target builder being decorated
         * @param optionValues option values set by the caller of the setter method, this is a read-only list
         */
        default void decorateAddList(B builder, List<T> optionValues) {
        }

        /**
         * Decorate a set of values, when a setter that replaces values is called.
         *
         * @param builder      the target builder being decorated
         * @param optionValues option values set by the caller of the setter method, this is a read-only set
         */
        default void decorateSetSet(B builder, Set<T> optionValues) {
        }

        /**
         * Decorate a set of values, when a setter that adds values is called.
         *
         * @param builder      the target builder being decorated
         * @param optionValues option values set by the caller of the setter method, this is a read-only set
         */
        default void decorateAddSet(B builder, Set<T> optionValues) {
        }
    }

    /**
     * Adding this annotation in conjunction with the {@link Prototype.Blueprint} on a target interface
     * type or method causes the {@link #value()} be added to the generated implementation class and methods respectfully.
     */
    @Target({ElementType.METHOD, ElementType.TYPE})
    @Retention(RetentionPolicy.CLASS)
    public @interface Annotated {

        /**
         * The annotation(s) to add to the generated methods and field names on the generated class w/ builder.
         *
         * @return The annotation(s) to add the generated method and field names
         */
        String[] value();

    }

    /**
     * Factory method that is added to the generated prototype.
     * <p>
     * This annotation MUST be on a static method that is part of a type referenced from blueprint through
     * {@link io.helidon.builder.api.Prototype.CustomMethods}.
     */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.CLASS)
    public @interface PrototypeFactoryMethod {
    }

    /**
     * Factory method that creates an option from a config instance.
     * The config (the only parameter) must be of type {@code io.helidon.config.Config}.
     * <p>
     * The return type of the method must match the type of the option.
     * <p>
     * This annotation MUST be on a static method that is part of a type referenced from blueprint through
     * {@link io.helidon.builder.api.Prototype.CustomMethods}.
     */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.CLASS)
    public @interface ConfigFactoryMethod {
        /**
         * An explicit option name can be defined to only use this factory method for the specified option.
         * If none is specified, the factory method will be used for all options of the matching type.
         *
         * @return option name
         */
        String value() default "";
    }

    /**
     * Factory method that creates an option from a prototype instance.
     * The prototype (the only parameter) must be a type that has {@code builder} method that returns a builder,
     * that can be built using {@code build} method (method names are customizable).
     * <p>
     * The return type of the method must match the type of the option.
     * <p>
     * This annotation MUST be on a static method that is part of a type referenced from blueprint through
     * {@link io.helidon.builder.api.Prototype.CustomMethods}.
     */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.CLASS)
    public @interface RuntimeTypeFactoryMethod {
        /**
         * An explicit option name can be defined to only use this factory method for the specified option.
         * If none is specified, the factory method will be used for all options of the matching type.
         *
         * @return option name
         */
        String value() default "";

        /**
         * Name of the builder method on the prototype.
         * If set to {@code <init>}, the builder will be created through its constructor, in such a case
         * {@link #builderType()} must be provided as well.
         *
         * @return builder method name, defaults to {@code builder} if not set
         */
        String builderMethodName() default "builder";

        /**
         * Name of the build method on the builder to create an instance of the desired type.
         *
         * @return build method name, defaults to {@code build} if not set
         */
        String buildMethodName() default "build";

        /**
         * Type of the builder to use when creating the prototype instance.
         *
         * @return type of the builder, defaults to the type returned by the {@link #builderMethodName()}
         */
        Class<?> builderType() default RuntimeTypeFactoryMethod.class;

        /**
         * Type of the class declaring a {@link #builderMethodName()} used to get an instance of the builder to send
         * to the generated setter with consumer.
         *
         * @return type declaring the builder method
         */
        Class<?> builderMethodType() default RuntimeTypeFactoryMethod.class;
    }

    /**
     * Additional methods from this type will be added to the prototype and its builder.
     * All methods must be declared as static.
     * <p>
     * These methods can be annotated with:
     * <ul>
     *     <li>{@link Prototype.PrototypeFactoryMethod} - to create a static factory method on prototype</li>
     *     <li>{@link Prototype.ConfigFactoryMethod} - to create a config-based factory method for an option</li>
     *     <li>{@link Prototype.RuntimeTypeFactoryMethod} - to create a runtime type from another prototype</li>
     *     <li>{@link Prototype.BuilderMethod} - to create an additional method on prototype builder, first
     *     parameter is the builder instance, may have additional parameters, must be void</li>
     *     <li>{@link Prototype.PrototypeMethod} - to be added to the prototype interface, first parameter
     *     is the prototype instance, may have additional parameters</li>
     * </ul>
     */
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.CLASS)
    public @interface CustomMethods {
        /**
         * Type that implements static methods to be available on the prototype.
         *
         * @return type with static methods annotated with supported custom-method annotations
         */
        Class<?> value();
    }

    /**
     * Annotated static method of a custom methods type to be added to builder.
     * First parameter must be the builder type. Return type must be void.
     */
    @Target({ElementType.METHOD, ElementType.TYPE})
    @Retention(RetentionPolicy.CLASS)
    public @interface BuilderMethod {
    }

    /**
     * Annotated static method of a custom methods type to be added to prototype interface.
     * First parameter must be the prototype instance.
     */
    @Target({ElementType.METHOD, ElementType.TYPE})
    @Retention(RetentionPolicy.CLASS)
    public @interface PrototypeMethod {
    }

    /**
     * Annotated constant of a custom methods type to be added to prototype interface.
     * The constant will be generated as a reference to the annotated constant (so it must be package local).
     */
    @Target(ElementType.FIELD)
    @Retention(RetentionPolicy.CLASS)
    public @interface Constant {
    }

    /**
     * Add additional interfaces to implement by the prototype. Provide correct types (fully qualified) for generics.
     */
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.CLASS)
    public @interface Implement {
        /**
         * Interfaces to implement, such as {@code java.lang.Comparable<io.helidon.common.types.TypeName>}.
         *
         * @return interfaces to implement
         */
        String[] value();
    }

    /**
     * Generate support for Service Registry ({@code helidon-service-registry}) for any option that is annotated
     * as {@link io.helidon.builder.api.Option.Provider}.
     * When enabled (i.e. when this annotation is present), the service registry would be used to discover any service
     * implementations including implementations discovered by service loader - appropriate {@code service.loader}
     * metadata file will be generated for the service provider interfaces.
     * <p>
     * Simply add this annotation to your {@link io.helidon.builder.api.Prototype.Blueprint} type to enable service registry.
     * If this annotation is not present, registry support is inherited from the nearest parent blueprint or prototype.
     * If no parent enables registry support, {@link java.util.ServiceLoader} is used instead. An explicit value of
     * {@code false} disables registry discovery for provider options declared by the annotated blueprint, without removing
     * registry support already owned by its parent builder.
     * <p>
     * When using this annotation, you cannot use {@code serviceRegistry} as a custom option in your blueprint, as it will
     * be added by the annotation processor, to allow customization of the registry instance.
     */
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.CLASS)
    public @interface RegistrySupport {
        /**
         * Whether to enable (default) or disable (set to {@code false}) registry support for this blueprint.
         *
         * @return whether the registry support should be enabled
         */
        boolean value() default true;
    }

    /**
     * Include default methods from the blueprint and its super types (interface methods declared as {@code default}).
     * <p>
     * If the value is specified, only methods with names matching the values are included, as long as they qualify as
     * blueprint methods (i.e. they have a non-void return type and zero parameters).
     * <p>
     * This can be used to define backward compatible changes.
     * <p>
     * Behavior for handling {@code default} methods on interfaces in blueprints:
     * <ul>
     *     <li>If this annotation is NOT present on a blueprint, methods declared as {@code default} are ignored</li>
     *     <li>If this annotation is present on a blueprint and has empty value, all methods declared as {@code default} are
     *          included as long as they are property getters (non-void, no parameters, not private)</li>
     *     <li>If this annotation is present on a blueprint and has non-empty value, only methods with names matching a
     *          value are included as long as they are property getters (non-void, no parameters, not private</li>
     * </ul>
     */
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.CLASS)
    public @interface IncludeDefaultMethods {
        /**
         * Names of default methods from super types or this blueprint to include as prototype properties.
         * This can be used for backward compatibility.
         *
         * @return names of methods, if left blank, all default methods are included
         * @see IncludeDefaultMethods
         */
        String[] value() default {};
    }

    /**
     * Extension definition for a blueprint.
     * Extensions allow modification of the generated code that is outside the scope of the default builder codegen.
     * This can be used, for example, to generate {@code JSON} binding annotations.
     */
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.CLASS)
    @Repeatable(Extensions.class)
    @io.helidon.common.Api.Incubating
    public @interface Extension {
        /**
         * Type the extension supports, see documentation of appropriate extension.
         *
         * @return type the extension supports
         */
        Class<?> value();
    }

    /**
     * Container of {@link io.helidon.builder.api.Prototype.Extension} annotations, to allow more than one extension to be
     * used.
     */
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.CLASS)
    @io.helidon.common.Api.Incubating
    public @interface Extensions {
        /**
         * Extensions to use.
         *
         * @return extensions to use
         */
        Extension[] value();
    }
}
