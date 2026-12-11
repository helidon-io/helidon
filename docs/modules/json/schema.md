<!--@frontmatter
description: "Helidon JSON Schema"
-->
# JSON Schema

## Overview

JSON Schema is a specification for describing the structure and validation rules
of JSON data. It lets you define what properties are required, their types,
allowed values, and more. By using JSON Schema, you can validate that incoming
or outgoing JSON matches the expected contract, provide clear documentation for
APIs, and enable tooling support such as code generation and auto-completion.

Helidon provides two complementary ways to work with JSON Schema.

- In the declarative approach, you describe the schema using annotations in a
  [`JsonSchema`][jsonschema] class.
- In the imperative approach, you build the schema programmatically with the
  fluent [`Schema`][schema] builder API.

Helidon currently supports only schema generation.

> JSON Schema is incubating. Its APIs may change or be removed in any release.

## Maven Coordinates

To enable JSON Schema, add the following dependency to your project’s `pom.xml`
(see [Managing Dependencies](../../dependency-management.md)).

```xml [pom.xml]
<dependency>
  <groupId>io.helidon.json.schema</groupId>
  <artifactId>helidon-json-schema</artifactId>
</dependency>
```

## Usage

When the API-stability annotation processor is enabled, including through
`helidon-bundles-apt`, it rejects Incubating API usage by default. Acknowledge
this usage with `@SuppressWarnings(Api.SUPPRESS_INCUBATING)` on the class that
uses these APIs. Class-level suppression also covers imports of Incubating
types. The examples below use `Api` from `io.helidon.common.Api`.

### Imperative Schema Creation

The entry point for each runtime JSON schema creation is a [`Schema`][schema]
class. The imperative approach gives you full programmatic control over JSON
Schema creation. Using the fluent Schema builder API, you can construct schemas
step by step, configure properties, and apply constraints directly in code. This
is useful when schemas need to be generated dynamically or when fine-grained
customization is required.

```java
@SuppressWarnings(Api.SUPPRESS_INCUBATING)
class SchemaExample {
    Schema createSchema() {
        return Schema.builder()
                .rootObject(builder -> builder.description("Example JSON Schema")
                        .addIntegerProperty("exampleProperty", intBuilder -> intBuilder.minimum(0)))
                .build();
    }
}
```

Once the [`Schema`][schema] object is created, you can generate the JSON Schema
as a String. The result looks like this:

```json
{
    "$schema": "https://json-schema.org/draft/2020-12/schema",
    "description": "Example JSON Schema",
    "type": "object",
    "properties": {
        "exampleProperty": {
            "type": "integer",
            "minimum": 0
        }
    }
}
```

### Parsing and Embedding Schemas

`Schema.parse` accepts object-form schemas. It preserves an explicit dialect,
definitions and keywords without a single `type`. A document without a
`$schema` declaration uses Draft 2020-12. Boolean schemas are supported inside
a document. `generateNoKeywords()` and `generateObjectNoKeywords()` omit only
the outer `$schema` and `$id`.

A builder can add an anonymous constraint such as `{"minLength":1}` as a
property. A standalone schema with a local reference such as
`{"$defs":{"label":{"type":"string"}},"$ref":"#/$defs/label"}` needs its own
absolute `$id` to keep that reference local when embedded. For example, adding
`"$id":"https://example.org/schemas/label"` gives the child its own reference
base. An embedded resource can also declare its own supported dialect.
`addSchema` checks Draft 7 and Draft 2020-12 and throws `JsonSchemaException`
when it cannot preserve the resource context, including dynamic references and
keywords with unknown embedding behavior. Use unique resource identifiers
throughout the completed document.

### Declarative Schema Creation

The declarative approach lets you define JSON Schema through annotations in a
[`JsonSchema`][jsonschema] class. At compile time, the
`helidon-json-schema-codegen` generator processes these annotations and produces
a provider class and a UTF-8 JSON resource in the same package. This approach keeps your schema
definitions close to your data model and ensures schemas are generated
automatically without manual coding.

<!--@mdc ::code-callout -->
```java
@SuppressWarnings(Api.SUPPRESS_INCUBATING)
@JsonSchema.Schema // <1>
@JsonSchema.Description("Example JSON Schema")
public record ExampleSchema(@JsonSchema.Integer.Minimum(0) int exampleProperty) {
}
```
1. Schema defining annotation. Without this annotation the class/record will not
   be processed as a JSON schema
<!--@mdc :: -->

In addition, the following section must be added to the `build` of the Maven
`pom.xml` to enable annotation processors that generate the necessary code:

```xml [pom.xml]
<plugins>
  <plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-compiler-plugin</artifactId>
    <configuration>
      <annotationProcessorPaths>
        <path>
          <groupId>io.helidon.bundles</groupId>
          <artifactId>helidon-bundles-apt</artifactId>
          <version>${helidon.version}</version>
        </path>
      </annotationProcessorPaths>
    </configuration>
  </plugin>
</plugins>
```

Compilation writes `ExampleSchema__JsonSchema.class` and
`ExampleSchema__JsonSchema.json` into the model package in the compiler class
output. The generated provider loads the resource relative to `ExampleSchema.class`.
A standard Maven JAR includes both files. When filtering or shading a JAR, keep
the companion JSON resource in the same package as the model.
The service registry discovers the provider automatically, so it is
possible to inject the [`Schema`][schema] with the
[`@Service.Named`][service-named] and desired class (such as
`ExampleSchema.class`) as a value.

```java
@SuppressWarnings(Api.SUPPRESS_INCUBATING)
class SchemaConsumer {
    public void myMethod(@Service.Named(ExampleSchema.class) Schema schema) {
        //...
    }
}
```

Or obtain it over the static `find` method on the [`Schema`][schema] class. This
methods searches the ServiceRegistry for a Schema bound to the provided class
over the parameter.

```java
@SuppressWarnings(Api.SUPPRESS_INCUBATING)
class SchemaLookup {
    Optional<Schema> findSchema() {
        return Schema.find(MyClass.class);
    }
}
```

### Collection and Array Items

For a declared list or set, the generator infers an item schema from the element
type and its upper bounds. An unknown element type leaves the items unconstrained.
A collection with a known element type constrains each element to its inferred
representation. Java reference arrays also allow JSON null at each nullable array position.
Primitive array elements retain their primitive JSON type. JSON-P values use
their JSON representation, including arrays for `jakarta.json.JsonArray`.

Items declared as `Number`, `BigInteger`, or `BigDecimal` can exceed the
magnitude or precision of an IEEE 754 double. JSON-B 3.0 section 3.16 specifies
a string representation for such values. Their inferred item schemas accept
numbers and strings with JSON number syntax. The string constraint checks
syntax only. For a custom serialization policy, supply the corresponding schema.

### Enum and Date/Time Properties

For record and model properties, schema generation infers the following string
schemas. An enum annotated with `@JsonSchema.Schema` can also define a root
schema, using the enum constant names as its allowed values.

| Java type | Generated JSON Schema |
| --- | --- |
| Enum | `type: "string"`, with `enum` containing the constant names in declaration order |
| `LocalDate` | `type: "string"`, `format: "date"` |
| `Instant` | `type: "string"`, `format: "date-time"` |
| `LocalDateTime`, `LocalTime`, `OffsetDateTime`, `OffsetTime`, `ZonedDateTime`, `Duration`, `Period` | `type: "string"`, without an inferred `format` |

The `date` and `date-time` formats describe the usual four-digit-year values.
The other listed date/time types do not infer a standard format: depending on
the type, Java's string representation can omit seconds or an offset, include
a zone ID, or represent an amount of time instead of a date or time.

Custom schema providers can use the `SchemaString` builder methods
`format(String)`, `enumValues(List<JsonValue>)`, and `addEnumValue(JsonValue)` to
describe their schema. The `addEnumValue(String)` overload adds a JSON string.
Schema parsing and generation preserve `format` and every `enum` entry, including
JSON null, numbers, booleans, objects, and arrays. Entries retain their JSON types
and declaration order; they are not converted to strings or discarded.
The `type: "string"` constraint still applies independently when validating an
instance. An absent `enum` imposes no enum restriction; an explicit empty `enum`
array allows no values.
This metadata describes the JSON contract; it does not validate values or add
serialization support for Java types.

[jsonschema]: https://helidon.io/docs/core/v28/apidocs/io.helidon.json.schema/io/helidon/json/schema/JsonSchema.html
[schema]: https://helidon.io/docs/core/v28/apidocs/io.helidon.json.schema/io/helidon/json/schema/Schema.html
[service-named]: https://helidon.io/docs/core/v28/apidocs/io.helidon.service.registry/io/helidon/service/registry/Service.Named.html
