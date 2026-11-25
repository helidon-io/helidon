# Streaming query results in Helidon Data JDBC

Use `handle` to calculate a value from query rows and `process` to perform an action.
Both keep JDBC consumption inside a synchronous callback and attempt cleanup before
returning or reporting a failure.

| Caller task | Terminal | Typical use |
| --- | --- | --- |
| Calculate and return a value | `handle(Function<Stream<T>, R>)` | Counts, totals, statistics, or a bounded list. |
| Perform work without returning a value | `process(Consumer<Stream<T>>)` | Export rows without collecting the complete result. |

Existing `one()`, `optional()`, and `list()` terminals continue to return detached
results. Streaming applies to ordinary queries. Generated-key streaming is rejected,
and caller-owned query streams, callable results, and configured query streaming are
outside this contract.

## Public API

The streaming methods on
[`JdbcClient.Rows<T>`](jdbc/src/main/java/io/helidon/data/jdbc/JdbcClient.java) are:

~~~java
<R> R handle(Function<Stream<T>, R> calculation);
void process(Consumer<Stream<T>> action);
~~~

A row stage can execute only once. Create a fresh stage for each calculation or action.

Both callbacks must be nonnull. Helidon checks them before state checks, unsupported
operation checks, or resource acquisition. A null callback produces `NullPointerException`.
A row mapper or calculation that returns null produces `DataException`. A nonnull
`Optional.empty()` is a valid calculation result.

`handle` returns its value only after successful callback completion and cleanup.
That value must be independent of the live JDBC scope. Generic `R` does not prove
that a result is detached.

The interface supplies default methods that validate the callback and report unsupported
streaming. Other `Rows<T>` implementations can retain that behavior.

## Imperative usage

These snippets assume a configured `JdbcClient` named `client`, an `orderId`, and an
application `Consumer<OrderLine>` named `exporter`.

~~~java
record OrderLine(long id, int quantity) {
}

String sql = "SELECT ID, QUANTITY FROM ORDER_LINE WHERE ORDER_ID = ? ORDER BY ID";
JdbcClient.RowMapper<OrderLine> mapper = row -> {
    Objects.requireNonNull(row, "The row must not be null.");
    return new OrderLine(row.get("ID", Long.class), row.get("QUANTITY", Integer.class));
};

long total = client.create(sql)
        .bind(1, orderId)
        .map(mapper)
        .handle(lines -> lines.mapToLong(OrderLine::quantity).sum());

long count = client.create(sql)
        .bind(1, orderId)
        .map(mapper)
        .handle(Stream::count);

client.create(sql)
        .bind(1, orderId)
        .map(mapper)
        .process(lines -> lines.forEachOrdered(exporter));
~~~

The calculations return their values directly, without captured mutable holders.
The exporter receives detached order lines as the stream advances. Adapt checked I/O
failures to `UncheckedIOException` when writing from a callback.

Use `map(Class<T>)` for supported scalar types. Map records through a row mapper in
imperative code:

~~~java
long total = client.create("SELECT QUANTITY FROM ORDER_LINE WHERE ORDER_ID = ?")
        .bind(1, orderId)
        .map(Integer.class)
        .handle(values -> values.mapToLong(Integer::longValue).sum());
~~~

## Declarative usage

Repository methods declare exactly one `Function<Stream<T>, R>` or
`Consumer<Stream<T>>` control. The function requires a compatible nonvoid method
return. The consumer requires a void return. Method names belong to the application.

~~~java
@Data.Repository
@Data.Provider("jdbc")
interface OrderLinesRepository {
    String SQL = "SELECT ID AS id, QUANTITY AS quantity FROM ORDER_LINE "
            + "WHERE ORDER_ID = :orderId ORDER BY ID";

    @Jdbc.Statement(SQL)
    <R> R calculate(@Data.Param("orderId") long selectedOrder,
                    Function<Stream<OrderLine>, R> calculation);

    @Jdbc.Statement(SQL)
    void export(@Data.Param("orderId") long selectedOrder,
                Consumer<Stream<OrderLine>> action);

    @Jdbc.Statement("SELECT QUANTITY FROM ORDER_LINE WHERE ORDER_ID = ?")
    <R> R quantities(long orderId, Function<Stream<Integer>, R> calculation);
}
~~~

The first two methods use `Data.Param` aliases. The scalar query uses positional
binding. Named SQL parameters can also use Java parameter names without an alias.

~~~java
long total = orders.calculate(orderId,
        lines -> lines.mapToLong(OrderLine::quantity).sum());

Optional<OrderLine> first = orders.calculate(orderId, Stream::findFirst);

List<OrderLine> preview = orders.calculate(orderId, lines -> lines.limit(3).toList());

IntSummaryStatistics statistics = orders.quantities(orderId,
        values -> values.mapToInt(Integer::intValue).summaryStatistics());

orders.export(orderId, lines -> lines.forEachOrdered(exporter));
~~~

An empty selection returns `Optional.empty()` from `findFirst`. Only the preview
materializes rows into a list, with an explicit limit of three.

Code generation selects the row mapper from `T`, independently of the calculation
result `R`. It supports scalar and record mapping, plus application mapper services
selected with `@Jdbc.RowMapper`. Supported generic calculation results and compatible
boxed or primitive method returns follow Java assignability rules.

Callbacks are query controls, never SQL inputs. Generated methods validate them before
staging SQL and exclude them from binding coverage. `Data.Param` is valid on ordinary
inputs and invalid on either callback. Ordinary nullable repository inputs retain
typed SQL NULL binding. Imperative bind values remain nonnull.

Generation rejects raw or ambiguous controls, multiple controls, unresolved row types,
incompatible returns, nonquery execution, generated keys, and callback-free query
methods returning a live `Stream<T>`.

## Callback lifetime and cleanup

Creating a statement stage, binding values, and choosing a mapper perform no database
work. Calling `handle` or `process` executes the query and obtains its result set
before invoking the callback exactly once. If setup fails, Helidon skips the callback
and attempts cleanup of resources acquired so far.

Rows are read and mapped lazily through an ordered, sequential, unsplittable source
with an unknown size. Consumption and stream closure must stay on the invocation thread.
Do not use parallel traversal or pass the query stream to another thread.

Each `JdbcClient.Row` view expires when its mapper returns, before downstream processing
receives the mapped value. Materialize values that depend on an open JDBC resource.
Do not retain a scoped row or return a live JDBC LOB, result set, or reader backed by one.

JDBC cleanup, Java stream closure, and callback completion are separate events:

| Event | Resource behavior |
| --- | --- |
| Observed source exhaustion | Helidon attempts to release the result set, statement, and standalone connection lease. Exhaustion does not invoke Java stream close handlers or end the callback. |
| Partial or absent traversal | Callback exit triggers stream closure and remaining JDBC cleanup attempts. |
| Explicit stream closure inside the callback | Cleanup is attempted immediately. The callback can continue, but the query source cannot be traversed again. |
| Provider-observed read or mapping failure | The result permanently fails, further source access is rejected, and resource cleanup is attempted. |
| Callback exit after any of these events | Helidon attempts stream closure and any remaining cleanup before the terminal completes. Repeated closure is idempotent. |

A stream terminal returning does not prove exhaustion. For example, `limit` can stop
without checking whether more rows remain. Application close handlers run in registration
order when the stream closes, including when the callback never traverses it.

Neither terminal transfers JDBC ownership to the caller. Outside a participating local
transaction, the operation owns its connection lease. Within one, the transaction keeps
the physical connection until transaction completion. Streaming does not take ownership
of an application-supplied datasource.

Retained query streams, iterators, spliterators, or suppliers cannot prolong JDBC access
after scope completion. Already detached values, including buffered values, may remain
usable. Helidon does not inspect application object graphs to find hidden live references.

Cleanup can fail or block while the driver drains or releases results. The contract
requires cleanup attempts at the managed boundaries, not guaranteed physical release
or immediate cancellation.

## Transactions and failures

Keep consumption inside the transaction that owns the participating connection:

~~~java
long transactionTotal = Tx.transaction(() -> registryClient.create(sql)
        .bind(1, orderId)
        .map(mapper)
        .handle(lines -> lines.mapToLong(OrderLine::quantity).sum()));

long repositoryTotal = Tx.transaction(() -> orders.calculate(orderId,
        lines -> lines.mapToLong(OrderLine::quantity).sum()));
~~~

Use a registry-managed client for local JDBC transaction participation. A standalone
client created with `JdbcClient.create(...)` owns its operation lease and does not
join an ambient local transaction. Imperative applications can obtain a registry-managed
client, as the runnable example does.

A participating transaction reserves its connection through callback completion and
all terminal cleanup. Exhaustion or explicit closure does not release that reservation.
Nested ordinary queries, updates, and generated-key operations using that connection
are rejected, as is suspension of its owning transaction. Rejection occurs before JDBC
or transaction association changes. Operations using unrelated connections remain
subject to their own scopes and pool limits.

Closing the stream does not explicitly commit or roll back its transaction. No
transaction is required by the streaming API, and neither terminal silently changes
automatic commit mode to enable fetching.

A provider-observed read, mapping, metadata, callback, or cleanup failure permanently
fails the operation. Catching it inside the callback, or returning a fallback from
`handle`, cannot turn the operation into success. Such a failure also marks a
participating local JDBC transaction for rollback. Catching the terminal failure
inside the transaction cannot clear that marker. An application failure caught
entirely before crossing a provider boundary remains unobservable to Helidon.

The first retained failure remains primary unless an `Error` takes precedence over
a non-`Error` failure. The first `Error` remains primary. Later failures are suppressed
without self-suppression or cycles. Application and mapper exceptions retain their
identity, while infrastructure failures use sanitized diagnostics. Cleanup attempts
continue after failures, including failures in close handlers.

## Fetching large results

Streaming suits exports and Java processing that visit many rows without retaining
them. A reduction can also avoid the list created by `list()`. For counts or sums
expressible in SQL, database aggregation can avoid transferring the rows altogether.

Lazy Java traversal controls when Helidon maps rows. It does not determine how many
rows the JDBC driver fetches or buffers. Operations such as `sorted`, `distinct`,
or an unbounded `toList()` can also retain many mapped values.

Use supported driver or datasource fetching settings for the deployed driver version.
A fetch size is a hint, not a portable memory limit. The row terminals add no fetch-size
or query-timeout control and make no performance guarantee.

| Driver | Fetching considerations |
| --- | --- |
| PostgreSQL pgJDBC | Cursor fetching requires automatic commit disabled, a forward-only result, one SQL statement, and a positive fetch size. Configure a driver default such as `defaultRowFetchSize` and use an explicit participating local transaction. Otherwise the driver can collect the full result. See the [query guide](https://jdbc.postgresql.org/documentation/query/) and [fetch properties](https://jdbc.postgresql.org/documentation/use/). |
| MySQL Connector/J | Cursor fetching requires `useCursorFetch=true` and a positive `defaultFetchSize`. The separate row streaming mode has different settings and restricts other operations until the result is consumed or closed. See the [performance properties](https://dev.mysql.com/doc/connector-j/en/connector-j-connp-props-performance-extensions.html) and [implementation notes](https://dev.mysql.com/doc/connector-j/en/connector-j-reference-implementation-notes.html). |
| Oracle JDBC | Row prefetch controls driver buffering. Oracle JDBC 26ai can tune prefetch automatically when the application leaves the default unchanged. Explicit prefetch or statement fetch-size settings disable the corresponding automatic tuning. See the [Oracle JDBC coding tips](https://docs.oracle.com/en/database/oracle/oracle-database/26/jjdbc/JDBC-coding-tips.html). |

Short-circuit processing does not promise bounded memory or immediate cancellation.
Driver draining and cleanup can take time even when Java consumes only one row.

## Runnable examples and verification

The `helidon-examples` repository contains Oracle applications under:

- `examples/declarative/data-jdbc/streaming`
- `examples/imperative/data-jdbc/streaming`

Their READMEs cover database setup, build and run commands, row-count configuration,
CSV exports, and cleanup. Both demonstrate reductions, bounded previews, empty results,
explicit closure, and rollback after a caught processing failure.

The [integration fixtures](../../tests/integration/data-jdbc) cover Oracle, PostgreSQL,
and MySQL through imperative and declarative usage. Verification should cover both
terminals with full, partial, and absent traversal, escaped references, off-thread
access, mapping and metadata failures, caught failures, close-handler failures,
transaction boundaries, connection reservations, pool recovery, and connection reuse.
Compiler checks should cover generic results, binding controls, inherited declarations,
and unsupported signatures.

Record actual driver versions, fetching settings, automatic commit mode, and cleanup
outcomes. Mapper counts show Java mapping behavior. Establish incremental driver fetching
separately with driver or protocol traces; use heap measurements for memory claims.
Neither low mapper counts nor close counters alone prove incremental network fetching
or successful pool return.
