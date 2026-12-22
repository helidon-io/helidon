<!--@frontmatter
description: "Execute prepared DML batches and inspect individual outcomes"
-->
# Batch Processing

Use a batch to run the same `INSERT`, `UPDATE`, or `DELETE` statement for several
items. Helidon captures every parameter set before acquiring JDBC resources, then
reuses one prepared statement. `BatchResult` provides immutable outcomes in input order.

Batching leaves transaction boundaries to the caller. The driver determines how many
network exchanges a submission requires. If one set-based SQL statement can do the
work, consider using it directly.

The examples use a CONTACT table with application-supplied identifiers. Client setup
and repository generation follow the existing [configuration](data-jdbc.md#configuration)
and [annotation processing](declarative.md#annotation-processing) guidance.

## Declarative Repositories

Omit `@Jdbc.Execution` or use `AUTO` to infer batching from an exact
`JdbcClient.BatchResult` return type, provided that the method requests neither row
mapping nor generated keys. To batch a `void` method, select `BATCH` explicitly.
Use literal or configured SQL and include at least one source that supplies a bound value.

```java
import io.helidon.common.Api;
import io.helidon.data.Data;
import io.helidon.data.jdbc.Jdbc;
import io.helidon.data.jdbc.JdbcClient;

@SuppressWarnings({Api.SUPPRESS_INCUBATING, Api.SUPPRESS_PREVIEW})
@Data.Repository
@Data.Provider("jdbc")
@Jdbc.Client("contacts")
interface ContactBatchRepository {
    @Jdbc.Statement("""
            INSERT INTO CONTACT (ID, NAME, EMAIL, STATUS)
            VALUES (:id, :name, :email, :state)
            """)
    JdbcClient.BatchResult insertAll(Iterable<ContactChange> contacts,
                                    @Data.Param("state") String status);

    @Jdbc.Statement("UPDATE CONTACT SET EMAIL = :emails WHERE ID = :ids OR ID = :ids")
    JdbcClient.BatchResult updateEmails(@Data.Param("emails") String[] replacements,
                                       @Data.Param("ids") long... identifiers);

    @Jdbc.Statement("UPDATE CONTACT SET STATUS = ? WHERE ID = ?")
    @Jdbc.Execution(Jdbc.ExecutionType.BATCH)
    void updateStatus(String status, long... identifiers);
}

record ContactChange(long id, String name, String email) {
}
```

`insertAll` expands each record into its `id`, `name`, and `email` components and
repeats `status` for every item. Its alias supplies the `:state` marker. A null email
becomes typed SQL NULL using the JDBC type for `String`.

`updateEmails` aligns its array and varargs sources. Each replacement email has one
identifier, reused at both `:ids` positions. `updateStatus` uses positional binding,
repeating `status` for every identifier.

Return `JdbcClient.BatchResult` to inspect item statuses, counts, and the exact total
when available. Use `void` to discard a successful result. In both cases,
`JdbcBatchException` preserves the available outcomes on JDBC failure. Batch methods
cannot return counts directly as `int`, `long`, `int[]`, or `long[]`.

`BATCH` cannot be combined with `@Jdbc.GeneratedKeys` or `@Jdbc.RowMapper`. These
combinations fail compilation. Flat-record sources supply input bindings and do not
enable result mapping. Use ordinary [generated-key operations](declarative.md#return-generated-keys)
or [query result mapping](declarative.md#result-mapping) when those outputs are required.

Input containers, wrapped results such as `Optional<JdbcClient.BatchResult>`, and
subtypes of `BatchResult` do not select batching. See
[Execution Types](declarative.md#execution-types) for the shared selection rules.

### SQL From Configuration

A batch method can select SQL through a complete configuration reference:

```java
@Jdbc.Statement("${application.contacts.insert-all}")
JdbcClient.BatchResult insertAll(Iterable<ContactChange> contacts,
                                @Data.Param("state") String status);
```

This declaration uses the record and imports above. Its configured SQL must use named
markers for `id`, `name`, `email`, and `state` because `@Data.Param` requires named SQL.
Markers may repeat or appear in a different order. See
[SQL In Configuration](configured-statements.md#declarative-repositories) for lookup
rules and optional defaults.

Helidon validates inline defaults at compilation. It resolves and validates deployment
SQL when the repository activates, before source traversal or batch JDBC acquisition,
even for empty input. Activation can be lazy, and the client or data source can activate
first. The repository instance keeps the resolved SQL. See
[Lifetime and Configuration Changes](configured-statements.md#lifetime-and-configuration-changes).

## Imperative Applications

`Statement.executeBatch(items, binder)` accepts a finite source and a `BatchBinder<T>`
callback. Helidon invokes the binder once per item on the calling thread. Its
`BatchBindings` argument captures values by physical JDBC position, starting at one,
or by input name from a prepared definition. It exposes no connection or prepared statement.

Here, `jdbcClient` is an existing client. The snippet uses the `ContactChange` record
above and supplies all four values for each insert:

```java
import java.sql.JDBCType;
import java.util.List;
import java.util.Objects;

import io.helidon.data.jdbc.JdbcClient;

List<ContactChange> contacts = List.of(
        new ContactChange(201L, "Ada", null),
        new ContactChange(202L, "Lin", "lin@example.test"));

JdbcClient.BatchResult result = jdbcClient.create("""
        INSERT INTO CONTACT (ID, NAME, EMAIL, STATUS)
        VALUES (?, ?, ?, ?)
        """).executeBatch(contacts, (bindings, contact) -> {
            Objects.requireNonNull(bindings, "The batch bindings must not be null.");
            Objects.requireNonNull(contact, "The batch item must not be null.");
            bindings.bind(1, contact.id())
                    .bind(2, contact.name());
            String email = contact.email();
            if (email == null) {
                bindings.bindNull(3, JDBCType.VARCHAR);
            } else {
                bindings.bind(3, email);
            }
            bindings.bind(4, "ACTIVE");
        });
```

Supply a non-null source, binder, and item values. Use `bind` for a non-null
[supported scalar](declarative.md#supported-scalar-types) and `bindNull` with an
explicit `JDBCType` for SQL `NULL`.

Prepared definitions also support batching. Here, `config` is the application root
`Config`, and `contacts` is the list above. The key `application.contacts.update-status`
contains `UPDATE CONTACT SET STATUS = :state WHERE ID = :id`:

```java
import java.util.Objects;
import java.util.function.Supplier;

import io.helidon.data.jdbc.JdbcClient;

String sql = config.get("application.contacts.update-status").asString().get();
Supplier<JdbcClient.Statement> updateStatus = jdbcClient.prepare(sql);

JdbcClient.BatchResult updated = updateStatus.get().executeBatch(contacts, (bindings, contact) -> {
    Objects.requireNonNull(bindings, "The batch bindings must not be null.");
    Objects.requireNonNull(contact, "The batch item must not be null.");
    bindings.bind("id", contact.id())
            .bind("state", "ACTIVE");
});
```

`prepare(sql)` takes input names from named markers. `prepare(sql, inputNames)` can
also assign names to positional inputs. A named `bind` or `bindNull` assigns every
position associated with that input, including repeated markers. Unknown names throw
`IllegalArgumentException`. A statement created through `create(sql)` has no input
names, so named batch binding throws `IllegalStateException`. See
[Imperative Applications](configured-statements.md#imperative-applications) for the
shared preparation and input-name rules.

## Sources and Parameter Binding

Each declarative batch item combines one element from each source with any scalar
constants. To use an SQL `IN` list, supply a separate parameter and marker for each
value in that list.

| Input | Behavior |
| --- | --- |
| `Iterable<T>`, including collections | Obtains one iterator and traverses it once. Elements are supported scalars or flat records. |
| `Iterator<T>` | Consumes the supplied iterator directly. It can call `hasNext()` more than once per item. |
| One-dimensional arrays and varargs | Traverse supported scalar or flat record elements in array order, including arrays of supported primitives. |
| An ordinary scalar parameter | Repeats its value for every logical item. A declarative reference constant may be null. |
| Non-varargs `byte[]` | Supplies one binary scalar constant. `byte...` supplies repeated byte scalars. `Iterable<byte[]>` supplies binary source elements. |

Multiple sources advance together. Unequal lengths throw `IllegalArgumentException`
during capture before JDBC acquisition. No matching prefix is executed. All sources
must be empty for an empty result. Sources remain application-owned and are not closed
by Helidon.

Scalar reference elements and supported reference record components may be null and
become typed SQL NULL. Containers and record elements must not be `null`. Each record
accessor is evaluated once per item, even when a marker repeats. Raw or unresolved
source types, wildcard elements, multidimensional arrays, nested records, arbitrary
beans, and stream or publisher sources are unsupported.

Named binding uses each scalar input's explicit or inherited `@Data.Param` alias,
or its resolved Java name when it has no alias. Record components use their own names
without a prefix. `@Data.Param` applies only to scalar sources and constants.

Named SQL needs a known, unique name for every input. If any input uses an alias,
both defaults and deployment SQL must use named markers, and a declaration with missing
or duplicate names fails compilation. A configured method without aliases can use
positional SQL when names collide or Java parameter names are unavailable.

Positional SQL binds parameters in declaration order and record components in component
order, allowing record sources with duplicate component names. Every bindable input
must be used, and the marker count must match the expanded scalar values. Repeated
named markers reuse the captured value at each physical position. Use one marker
style per statement.

See [Statement Parameters](declarative.md#statement-parameters) for alias syntax,
inheritance, Java parameter name requirements, and SQL NULL predicates, and
[Supported Scalar Types](declarative.md#supported-scalar-types) for canonical null types.

Generated methods require independent nonempty source iterators. Passing the same
nonempty iterator through two sources fails before consuming elements or acquiring
JDBC resources. Shared exhausted iterators are valid. Distinct iterator wrappers
that share hidden traversal state remain the application responsibility.

## Capture and Binding Lifetime

Helidon checks the source, binder, and statement state before claiming the
statement. It then captures and validates all bindings before acquiring JDBC resources.

Each callback must assign every physical position exactly once. A named assignment can
fill several positions. Assigning a position by both name and index is a duplicate.
A duplicate assignment, unknown name, out-of-range position, or unsupported value
throws `IllegalArgumentException`. An unbound position throws `IllegalStateException`.
If the statement already has ordinary bindings, `executeBatch` throws
`IllegalArgumentException` and leaves it available for ordinary execution. Starting
capture consumes the statement and any row or generated-key stages selected from it,
even if the source or binder fails.
Create a fresh statement through the same client or prepared definition for later operations.

The binding view is valid only during its callback on the calling thread. It expires
when the callback returns or throws. Later use or use from another thread throws
`IllegalStateException`. Null reference arguments are rejected first. Do not retain
the view or use it for asynchronous work.

Capture copies byte arrays and SQL `Date`, `Time`, and `Timestamp` values at bind time,
preserving timestamp nanoseconds. The application must coordinate concurrent changes
to its inputs.

`bindNull` captures a JDBC type without calling the driver. The type must support SQL
NULL without a database type name. `NULL`, `REF_CURSOR`, `ARRAY`, `DISTINCT`,
`JAVA_OBJECT`, `REF`, and `STRUCT` are rejected. Generated repositories choose the type
from the declared Java scalar rather than database metadata or the first item.

Empty input uses the statement's single execution and returns no entries with an exact
total of zero. It invokes no binder and acquires no batch JDBC resources. An enclosing
transaction still follows its own lifecycle.

## Outcomes and Partial Failures

`BatchResult.entries()` is an immutable list with one entry per captured item in
input order. Each zero-based `itemIndex()` identifies the item's position in the
full input, across all submissions. The result can outlive the inputs and JDBC resources.

| Status | `updateCount()` | Meaning |
| --- | --- | --- |
| `EXACT_COUNT` | Present, including zero | The driver reported an exact nonnegative affected-row count. |
| `SUCCESS_NO_INFO` | Empty | The driver reported success without an exact count. |
| `EXECUTE_FAILED` | Empty | The driver explicitly reported item failure. |
| `NOT_REPORTED` | Empty | The available counts leave this item's execution outcome unknown. |

Successful returns contain only `EXACT_COUNT` and `SUCCESS_NO_INFO` entries.
`totalUpdateCount()` is present only when every count is exact and the sum fits in a
`long`. Empty input has an exact total of zero.

A `JdbcBatchException` preserves available outcomes in `result()`. For example, with
an existing `ContactBatchRepository repository` and the `contacts` list above:

```java
import io.helidon.data.jdbc.JdbcBatchException;
import io.helidon.data.jdbc.JdbcClient;

try {
    JdbcClient.BatchResult outcome = repository.insertAll(contacts, "ACTIVE");
    outcome.totalUpdateCount().ifPresent(total ->
            System.out.printf("Affected rows: %d%n", total));
} catch (JdbcBatchException failure) {
    for (JdbcClient.BatchResult.Entry entry : failure.result().entries()) {
        System.out.printf("Item %d: %s%n", entry.itemIndex(), entry.status());
    }
    throw failure;
}
```

`JdbcBatchException` extends `DataException`. Helidon throws it for nonfatal failures
during JDBC acquisition, preparation, binding, execution, or cleanup, and for invalid
driver counts. The result contains one entry per captured item. It preserves earlier
outcomes and any attributable counts from the failing submission, including counts
for items that succeeded after the driver encountered a failure. Helidon stops further
submissions and marks items with no reliable counts `NOT_REPORTED`. A nonfatal cleanup
failure after successful execution still produces an exception with the successful entries.

JDBC success and partial-failure counts retain their full `long` range through
`executeLargeBatch()` and `getLargeUpdateCounts()`. No integer execution fallback is
attempted. The total is absent if any outcome is not exact or the sum overflows `long`.

The exception preserves supported SQLSTATE and vendor-code diagnostics while excluding
SQL, bound values, credentials, and raw driver messages. Source traversal and application
binder failures propagate unchanged before batch JDBC work and are not automatically
redacted. See
[Errors and JDBC Warnings](data-jdbc.md#errors-and-jdbc-warnings) for shared diagnostic rules.

When an `Error` reaches the batch runner from JDBC work or a resource release, it
takes precedence over nonfatal failures already observed by that runner. For example,
if execution throws an `SQLException` and statement cleanup then throws an `Error`,
Helidon propagates the `Error` with the sanitized execution failure suppressed. It
still attempts the remaining resource releases. This path exposes no `BatchResult`
through `JdbcBatchException`. Ordinary query, update, and generated-key operations
instead keep an existing SQL execution failure primary.

Nested connection invalidation retains its existing failure policy. If an owned
connection fails to close with an `SQLException`, a later `Error` from `abort()` does
not replace that SQL failure. After successful batch execution, the runner reports
`JdbcBatchException` with the successful outcomes.

If a transaction boundary wraps a `JdbcBatchException` in `TxException`, follow the
cause chain to find the batch exception and its result. Check the transaction outcome
before treating a reported success as committed.

An alternate provider can use `JdbcBatchException.create(result, cause)` after
cleanup to expose the same exception contract. The factory copies and validates
entry values and sanitizes the supplied JDBC exception. It derives the total from
those entries. Providers remain responsible for selecting the primary failure and
propagating fatal errors before calling the factory.

## Transactions and Cleanup

A captured, nonempty batch uses one connection lease and one prepared statement and
adds one complete parameter set per item. Without an explicit submission size,
successful execution calls JDBC `executeLargeBatch()` once. An
[explicit submission size](#batch-size-and-limits) can require several calls through
the same lease and prepared statement. Helidon closes the
statement and releases the lease before returning or throwing, attempting later releases
even if an earlier cleanup action fails. Operation-owned connections are closed.
The transaction owner remains responsible for committing, rolling back, and releasing
a participating connection.

Batching creates no implicit transaction. Registry-managed clients participate in the
existing local JDBC transaction. Standalone clients retain independent connection
ownership. Outside a transaction, earlier items may become durable before a later
failure. Inside one, successful counts can describe work that is subsequently rolled
back. Use transactional DML and let failures reach the transaction owner when the batch
must be atomic. Keep DDL and transaction-control SQL out of the batch.

A failure escaping a joined transactional invocation marks the transaction for rollback,
even if its caller catches it afterward. Catching a client failure inside the owning
method or callback does not itself request rollback, although the driver can abort the
transaction or leave the connection unusable. A capture failure caught inside an otherwise
healthy transaction does not independently prevent other operations from committing.

Transaction completion can fail after batch execution. This does not change the existing
batch result. Verify database state before retrying when completion is uncertain. See
[Local Transactions](data-jdbc.md#local-transactions) for propagation and provider restrictions,
and [Resource Management](imperative.md#resource-management) for shared ownership rules.

## Batch Size and Limits

An explicit submission size limits the number of parameter sets in each JDBC
`executeLargeBatch()` call. It counts parameter sets rather than affected rows or bytes.

For declarative repositories, add `@Jdbc.BatchSize` to the method. For example, this
declaration replaces `updateStatus` in the repository above and uses the same imports:

```java
@Jdbc.Statement("UPDATE CONTACT SET STATUS = ? WHERE ID = ?")
@Jdbc.Execution(Jdbc.ExecutionType.BATCH)
@Jdbc.BatchSize(2)
void updateStatus(String status, long... identifiers);
```

Use `@Jdbc.BatchSize` on a method that already resolves to `BATCH`, with either
literal or configured SQL. Omitting the value, supplying a nonpositive value, or
annotating a method that resolves to another execution type fails compilation.

Imperative applications pass the size to `executeBatch(items, batchSize, binder)`.
Here, `jdbcClient` is an existing client:

```java
import java.util.List;
import java.util.Objects;

import io.helidon.data.jdbc.JdbcClient;

JdbcClient.BatchResult result = jdbcClient.create("UPDATE CONTACT SET STATUS = ? WHERE ID = ?")
        .executeBatch(List.of(201L, 202L, 203L, 204L, 205L), 2, (bindings, id) -> {
            Objects.requireNonNull(bindings, "The batch bindings must not be null.");
            Objects.requireNonNull(id, "The batch item must not be null.");
            bindings.bind(1, "ACTIVE").bind(2, id);
        });
```

The imperative size must also be positive. A nonpositive size throws
`IllegalArgumentException` before traversal or JDBC work and leaves an otherwise
usable statement available for execution.

With five items and size two, successful execution makes two submissions of two
parameter sets and a final submission of one. The result contains five entries with
indices zero through four. Submission boundaries do not create transaction boundaries
or change transaction completion ownership. Empty input still performs no batch JDBC
work.

Supply finite, bounded inputs. Helidon holds all captured bindings and copied mutable
values in memory for the invocation, even with an iterator or an explicit submission
size. The driver may use additional storage. Detached outcomes also take space
proportional to the number of items.

Partition large inputs explicitly and use a fresh statement for each partition. Each
invocation has its own result indices and failure boundary. Earlier partitions may
already be committed when a later one fails outside a transaction. An explicit
surrounding transaction can group their effects. Helidon does not choose a submission
size automatically or retry failed submissions.

Follow the [SQL guidelines](data-jdbc.md#sql-guidelines) when writing prepared DML
and check transaction behavior on the databases your application supports. Generated
configured batches require a client from the Helidon JDBC provider. Other providers
may reject `executeBatch` with `UnsupportedOperationException` after validating its
arguments and before traversing input.
