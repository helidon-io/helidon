<!--@frontmatter
description: "Calculate results and consume query rows with managed streams"
-->
# Streaming Query Results

Use a managed stream to process query rows as you need them, such as when
exporting records without first collecting them. Use `handle` when the caller
needs a value and `process` when it only needs to perform an action. Both run a
synchronous callback and attempt cleanup before returning. Streaming applies to
ordinary queries. Generated keys and configured SQL queries use their supported
materialized terminals.

Data JDBC is incubating. Set up the
[imperative client](imperative.md) or [repository annotation processing](declarative.md#annotation-processing)
before trying the examples.

## Imperative Queries

`JdbcClient.Rows<T>` provides two terminals. Create a fresh row stage for each
call.

```java
<R> R handle(Function<Stream<T>, R> calculation);
void process(Consumer<Stream<T>> action);
```

```java
String sql = "SELECT QUANTITY FROM ORDER_LINE WHERE ORDER_ID = ? ORDER BY ID";

long total = client.create(sql)
        .bind(1, orderId)
        .map(Integer.class)
        .handle(quantities -> quantities.mapToLong(Integer::longValue).sum());

client.create(sql)
        .bind(1, orderId)
        .map(Integer.class)
        .process(quantities -> quantities.forEachOrdered(exporter));
```

The example returns a total and passes each quantity to the application's
`Consumer<Integer>` named `exporter`. Both terminals also work with a
[custom row mapper](imperative.md#custom-row-mapping). For a reduction the
database can perform directly, consider using SQL to avoid transferring the
rows.

## Declarative Queries

Declare one callback in a repository query. A `Function<Stream<T>, R>` returns
a value compatible with the method return type. A `Consumer<Stream<T>>` requires
a `void` method. `T` selects the scalar, record, or explicit row mapper. `R` is
the result of your calculation.

```java
@SuppressWarnings(Api.SUPPRESS_INCUBATING)
@Data.Repository
@Data.Provider("jdbc")
interface OrderLines {
    String QUANTITIES = "SELECT QUANTITY FROM ORDER_LINE WHERE ORDER_ID = :id ORDER BY ID";

    @Jdbc.Statement(QUANTITIES)
    <R> R quantities(@Data.Param("id") long orderId, Function<Stream<Integer>, R> calculation);

    @Jdbc.Statement(QUANTITIES)
    void export(@Data.Param("id") long orderId, Consumer<Stream<Integer>> action);
}
```

```java
long count = orders.quantities(orderId, Stream::count);
Optional<Integer> first = orders.quantities(orderId, Stream::findFirst);
orders.export(orderId, quantities -> quantities.forEachOrdered(exporter));
```

Bind SQL values through the ordinary method parameters. You can use positional
markers, Java parameter names, or `@Data.Param` aliases. The callback is never
bound to SQL and cannot be annotated with `@Data.Param`. Ordinary nullable
repository parameters keep their SQL `NULL` binding behavior.

## Lifetime and Transactions

Helidon executes the query before it calls your function or consumer. It reads
and maps each row as the stream advances. Use the stream on the callback thread
and keep its iterators inside the callback. A row mapper must finish reading
its current row before the same stream can advance.

Passing a null callback throws `NullPointerException` before database work
begins. A row mapper or calculation that returns null fails with `DataException`.
Return a value that can be used after cleanup. For example, `findFirst()` can
return `Optional.empty()` and `limit(10).toList()` can return a bounded preview.

When the source reaches the end, Helidon attempts to release the result set,
statement, and any lease owned by the operation. This does not run Java stream
close handlers. Helidon closes the stream at callback exit, including after short
circuiting or when the callback reads no rows. You can also close it explicitly
inside the callback. Close handlers run in registration order. Explicit close
reports the first close failure. The managed terminal reports retained failures
after cleanup, with an `Error` taking precedence over a nonfatal failure.

A client obtained from the Service Registry can participate in a
[local JDBC transaction](data-jdbc.md#local-transactions). To start one, wrap the
entire query call in `Tx.transaction`.

```java
long countInTransaction = Tx.transaction(() -> orders.quantities(orderId, Stream::count));
```

The transaction keeps its connection, and the terminal reserves it through
callback completion and cleanup, even after exhaustion or explicit closure.
The callback cannot start another operation on the reserved connection or
suspend the owning transaction. If Helidon observes a processing or cleanup
failure, the managed terminal fails and a participating transaction must roll
back even if the application catches the failure and returns a fallback.

## Driver Fetching

The JDBC driver can buffer rows before Helidon maps them. Configure fetching
through the datasource or driver. The streaming terminals leave automatic
commit mode under the application's transaction control.

- **Oracle JDBC** uses row prefetch to control how many rows it retrieves at
  a time. See [Oracle row prefetch][oracle-prefetch].
- **PostgreSQL** cursor fetching needs a forward-only result from a single SQL
  statement, a positive fetch size, and a transaction with automatic commit
  disabled. Set `defaultRowFetchSize` to configure the driver default. See
  [PostgreSQL cursor fetching][pg-fetch].
- **MySQL Connector/J** supports cursor fetching with `useCursorFetch=true`
  and a positive `defaultFetchSize`. See [Connector/J cursor fetching][mysql-fetch].

Operations such as `sorted()` or an unbounded `toList()` can also retain rows in
Java. Cleanup can block or fail even when the callback reads only one row.

[oracle-prefetch]: https://docs.oracle.com/en/database/oracle/oracle-database/26/jjdbc/JDBC-coding-tips.html
[pg-fetch]: https://jdbc.postgresql.org/documentation/query/#getting-results-based-on-a-cursor
[mysql-fetch]: https://dev.mysql.com/doc/connector-j/en/connector-j-connp-props-performance-extensions.html
