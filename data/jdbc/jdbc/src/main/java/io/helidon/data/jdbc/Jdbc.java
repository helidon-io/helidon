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
package io.helidon.data.jdbc;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.sql.JDBCType;

import io.helidon.common.Api;

/**
 * Declares JDBC behavior for Helidon Data repository methods.
 * <p>
 * Each repository method supplies one SQL statement and may specify how the
 * statement is executed or mapped. Code generation reads these annotations,
 * the JDBC provider does not inspect them at runtime.
 */
@Api.Incubating
@Api.Since("27.0.0")
public final class Jdbc {

    // Use one provider identifier for repository selection, service qualifiers, and transaction lifecycle events.
    static final String PROVIDER = "jdbc";

    /**
     * Prevents construction.
     */
    private Jdbc() {
        throw new UnsupportedOperationException("The Jdbc class cannot be instantiated.");
    }

    /**
     * Execution choices supported by the JDBC repository provider.
     */
    public enum ExecutionType {
        /**
         * Allows code generation to infer query, update, or callable behavior from
         * the method signature and its JDBC annotations. Output declarations select
         * callable execution. SQL text alone does not select callable execution.
         */
        AUTO,

        /**
         * Executes the statement as a query and maps its rows.
         */
        QUERY,

        /**
         * Executes the statement as an update.
         */
        UPDATE,

        /**
         * Executes a callable statement with registered outputs or direct results.
         */
        CALL
    }

    /**
     * Selects the JDBC client managed by the registry, used by a repository.
     * <p>
     * The value names the required {@link JdbcClient} qualified with
     * {@link io.helidon.service.registry.Service.Named}. When this annotation
     * is absent, code generation selects the client named
     * {@link io.helidon.service.registry.Service.Named#DEFAULT_NAME}.
     */
    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.SOURCE)
    public @interface Client {

        /**
         * Returns the required JDBC client name.
         *
         * @return JDBC client name
         */
        String value();
    }

    /**
     * Declares one SQL statement executed by a repository method.
     * <p>
     * Every abstract JDBC repository method must declare this annotation.
     * The required value supplies literal SQL or one complete configuration reference,
     * such as {@code "${application.orders.find}"}, with an optional SQL default.
     * Literal and configured SQL support named, positional, or no markers and must
     * not mix marker styles. Named markers match effective
     * {@link io.helidon.data.Data.Param} aliases or reliable Java parameter names.
     * A method with any explicit or inherited alias requires named SQL. Positional
     * markers bind arguments in declaration order with an exact marker count.
     * A leading callable return is handled separately and may precede named IN markers.
     * <p>
     * A repository invocation supplies the SQL, after rewriting any named bind
     * markers, to the driver as one {@link java.sql.PreparedStatement}. Helidon
     * validates the repository method and bind markers but does not parse
     * database grammar, split scripts, or validate statement boundaries
     * specific to a database. The literal or configured SQL must therefore describe
     * exactly one SQL statement. SQL scripts, batches, compound or multiple statement
     * strings specific to a JDBC driver, SQL that
     * controls transactions, and commands that change connection or session
     * state, including auto-commit mode, are not supported.
     * <p>
     * A single schema definition statement may be executed when the repository
     * invocation does not participate in a Helidon local JDBC transaction. The
     * invocation then uses its own connection in auto-commit mode, and the
     * statement executes as an independent auto-commit operation. Schema
     * definition statements and any other statements with semantics specific
     * to a database that implicitly commit or otherwise end a transaction are
     * not supported while participating in a Helidon local JDBC transaction.
     * This restriction applies regardless of whether the database supports
     * transactional DDL.
     * <p>
     * Helidon treats the SQL as opaque: it does not classify statements or
     * reliably detect an implicit commit. If unsupported SQL is executed
     * within a local transaction, a database may commit pending work while
     * leaving JDBC auto-commit disabled. A later rollback cannot undo that
     * committed work. Consequently, a repository operation or transaction
     * failure does not establish that the database made no changes, and
     * applications must not retry the operation automatically.
     */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.CLASS)
    public @interface Statement {

        /**
         * Returns literal SQL or one complete configuration reference with an optional default.
         * A reference uses the owning registry's root configuration at repository activation.
         * Resolved SQL remains fixed until a new repository is created. Named or positional
         * markers are supported. Only CALL permits a leading return followed by named arguments.
         * Positional arguments without a leading return follow declaration order and cannot accompany output declarations.
         * A leading callable return requires one unnamed output declaration. Its inputs
         * may be named or positional, with positional inputs starting at JDBC position two.
         * Either escape form may invoke a procedure or function when the driver supports it.
         * The application supplies the SQL and driver connection settings.
         * Methods with effective {@link io.helidon.data.Data.Param}
         * aliases require named markers. SQL and inline defaults are trusted application input.
         * Inline defaults remain visible in source, classfiles, and generated literals.
         *
         * @return The value supplies literal SQL or one whole configuration reference.
         */
        String value();

    }

    /**
     * Selects how a repository statement is executed.
     */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.CLASS)
    public @interface Execution {

        /**
         * Returns the requested execution type.
         *
         * @return execution type
         */
        ExecutionType value() default ExecutionType.AUTO;
    }

    /**
     * Requests generated keys from an update statement.
     * <p>
     * An empty value requests the generated keys selected by the JDBC driver.
     * Otherwise, the provided values are passed to JDBC in declaration order.
     * <p>
     * Without a local transaction, the update may be committed before the repository finishes reading or mapping the
     * generated keys, checking the expected number of keys, or releasing JDBC resources. Such a failure does not
     * establish that the update was rolled back and must not be retried automatically. When key materialization and the
     * update must be atomic, execute the repository method within a Helidon local transaction and allow the failure to
     * escape the transaction boundary.
     */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.CLASS)
    public @interface GeneratedKeys {

        /**
         * Returns the requested generated column names.
         *
         * @return column names, or an empty array to request the keys selected
         *         by the JDBC driver
         */
        String[] value() default {};
    }

    /**
     * Registers an output on a repository method. A nonempty value selects a named SQL marker.
     * An empty value declares the leading callable return, whose logical name is {@code return}.
     * The leading return must be the only output declaration. Other output declarations
     * require named SQL markers, while the leading return may precede named or positional inputs.
     * A leading return requires registration even when its value is discarded.
     * Multiple named method outputs map to unannotated record components with matching names.
     * Omitted types are inferred from automatically mapped Java outputs as described by {@link #type()}.
     */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.METHOD)
    @Repeatable(OutParameterDeclarations.class)
    public @interface OutParameter {
        /**
         * Returns the marker name, or an empty string for the contextual default.
         *
         * @return The output marker name.
         */
        String value() default "";

        /**
         * Returns the JDBC registration type. An explicitly supplied value always wins,
         * including {@link JDBCType#NULL}. When omitted, generation infers the type from
         * a single automatically mapped method output or a matched aggregate record component.
         * <p>
         * Standard mappings are Boolean to BOOLEAN, Byte to TINYINT, Short to SMALLINT,
         * Integer to INTEGER, Long to BIGINT, Float to REAL, Double to DOUBLE,
         * BigDecimal to DECIMAL, String to VARCHAR, byte[] to VARBINARY, LocalDate to DATE,
         * LocalTime to TIME, and LocalDateTime to TIMESTAMP. Primitive equivalents,
         * Optional scalar wrappers, and the corresponding java.sql temporal types use
         * the same registrations. Supported non-scalar materialized cursor shapes
         * infer REF_CURSOR. A singular scalar cursor requires an explicit REF_CURSOR.
         * <p>
         * Callbacks, snapshots, void methods, outputs without an automatic mapping, and nonempty
         * {@link #typeName()} require explicit types. Inference uses resolved output
         * types at compile time and does not inspect routine metadata or input types.
         * The default NULL permits omission in Java source and is never an inferred registration.
         *
         * @return The JDBC registration type.
         */
        JDBCType type() default JDBCType.NULL;

        /**
         * Returns the database type name when named registration is required.
         *
         * @return The type name, or an empty string when unspecified.
         */
        String typeName() default "";

        /**
         * Returns the fractional scale for NUMERIC or DECIMAL output registration.
         * This scale does not control the scale of an INOUT input value.
         *
         * @return A nonnegative scale, or minus one when unspecified.
         */
        int scale() default -1;
    }

    /**
     * Holds repeated callable output declarations.
     */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.METHOD)
    public @interface OutParameterDeclarations {
        /**
         * Returns the output declarations in source order.
         *
         * @return The output declarations.
         */
        OutParameter[] value();
    }

    /**
     * Selects an application row mapper for query rows, generated keys, direct callable rows,
     * or rows from a single callable {@code REF_CURSOR} output.
     * <p>
     * Apply this annotation to repository methods. Record components and their accessors
     * cannot select individual mappers.
     * <p>
     * With a mapper class, generated code injects that exact service type.
     * Without an explicit mapper class, generated code requires a row mapper
     * service whose generic result type exactly matches the mapped row type.
     * When this annotation is absent for these row results,
     * supported scalar results are mapped from column one, and supported records
     * use generated component mapping.
     * <p>
     * Use {@link JdbcClient.CallMapper} to supply custom cursor mappers when a
     * callable method combines several outputs into an application result.
     * <p>
     * A mapper used by a singleton repository must be stateless or safe for
     * concurrent use. The mapper receives a scoped {@link JdbcClient.Row} and
     * never owns JDBC resources.
     */
    @Target({ElementType.METHOD, ElementType.RECORD_COMPONENT})
    @Retention(RetentionPolicy.CLASS)
    public @interface RowMapper {

        /**
         * Returns the mapper service type.
         *
         * @return service type, or the raw {@link JdbcClient.RowMapper} contract
         *         to select by generic result type
         */
        Class<? extends JdbcClient.RowMapper> value()
                default JdbcClient.RowMapper.class;
    }
}
