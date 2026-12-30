# BJORM — Bare Metal Java ORM

**Experimental 0.3.19-SNAPSHOT** — a minimal, compile-time-assisted relational mapper for Java 25. Zero Spring/JPA/Hibernate dependencies in the core; SQL and JDBC remain visible and under application control.

> Early-stage source implementation. **Not production-ready**. It is not published to Maven Central. See [architecture and acceptance status](ARCHITECTURE.md).

## Philosophy

- Plain JDBC (`DataSource`, `PreparedStatement`, `ResultSet`) and no per-request reflection or dynamic proxy.
- Generated SQL, generated positional readers/binders, immutable mapper instances, explicit instance registration.
- Optional Active Record and a small typed query DSL; compiled `@Query` repositories for complex SQL including explicit joins.
- No framework-enforced session, identity map, dirty checking, implicit transaction propagation, global manager, or JPA API.
- Predictable allocations; use `forEach` to avoid loading large result sets, and batch writes for bulk workloads.

## Build

Requires JDK **25** and Maven 3.9+:

```shell
mvn -B clean verify
./scripts/verify.sh
```

The portable `verify.sh` also compiles and executes the source on Java 21 for smoke testing (it does **not** validate a JDK 25 Maven build).

## Usage: POJO, Active Record and the preferred W* query DSL

**Use the generated `WEntity` path** (for example `WProduct`) with
`WProduct.find(db)` or `db.selectFrom(WProduct.product)`. Both use the same
generated JDBC mapper and explicit connection/tenant context. `WEntity` is the
only generated query metamodel; no global session or Hibernate dependency exists.
`Product_BjormMapper` remains a generated infrastructure component, not
a query API that application services should call directly.

```java
@Table("products")
public class Product implements ActiveRecord<Product> {
    @Id private UUID id;
    private String name;
    @Column("unit_price") private BigDecimal price;
    @Version private int version;
    public Product() {}
    // public getters and setters for all fields
}

// Generated: Product_BjormMapper (JDBC), WProduct (typed query DSL).
var db = Bjorm.open(dataSource);    // discover generated mappers once at startup
// Or: Bjorm.open(dataSource, Product_BjormMapper.INSTANCE) for explicit registration.
Product p = new Product();
p.setId(UUID.randomUUID());
p.setName("Pencil");
p.insert(db);               // Optional ActiveRecord; explicit database context.
db.update(p);               // Version-controlled updates validate affected rows.
var found = db.find(Product.class, p.getId());
WProduct product = WProduct.product;
var list = WProduct.find(db)
        .where(product.name.in(List.of("Pencil", "Pen")))
        .orderBy(product.name.asc())
        .limit(20)
        .fetch();

db.tx(tx -> {
    tx.insert(anotherProduct);  // transaction-scoped CRUD and SQL
    tx.execute("UPDATE audit SET events = events + 1", StatementBinder.NONE);
});
```


The `W*` metamodel is generated with the entity and provides compiler-checked
numeric, text, UUID, boolean and temporal paths, plus automatic `t0`/`t1`
aliases in typed joins. `find(db)` is a static convenience method on the
generated **W-class**, not on the entity: `Product.find()` is not generated.
Use `.eq(...)` for predicates (not `.equals(...)`, which is Java object
equality). Use `@Query` for fixed, complex SQL and generated projections for
small result shapes. Legacy `Entity_` classes are no longer generated.
See [W* DSL guide](docs/compile-time-w-paths.md).

## Explicit primary-key generation strategy

Legacy `@Id` inference remains **unchanged** for source and storage compatibility:
`UUID` and `String` produce UUIDv7; numeric `int/long` use database identities.
New records can choose their strategy at compile time:

```java
public record ExternalRecord(@Id(strategy = IdStrategy.ASSIGNED) Long id, String name) {}
public record UuidRecord(@Id(strategy = IdStrategy.UUID_V7) UUID id, String name) {}
public record IdentityRecord(@Id(strategy = IdStrategy.IDENTITY) Long id, String name) {}
```

Do not combine `strategy` with legacy `generated`, `uuidV7`, or `assigned`
flags. The annotation processor checks invalid ID types and contradictory
settings at compilation, rather than generating invalid SQL.

Compiled `@Query` repositories detect PostgreSQL `::` casts only in executable
SQL, ignoring tokens inside comments and string literals. Attempting to execute
such a method with the MySQL dialect now fails **before** preparing SQL.
For cross-dialect queries, use the portable `CAST(expression AS type)` form,
taking into account vendor-specific type names. Native SQL remains dialect
specific beyond this targeted safeguard.

## Native aggregates and row locks (no JdbcClient required)

Use BJORM's generated field predicates for index-friendly COUNT and EXISTS, including
inside `db.tx` and injected Spring `@Transactional` methods:

```java
long total = db.count(Product.class, WProduct.product.name.eq("Pencil"));
boolean any = db.exists(Product.class, WProduct.product.name.eq("Pencil"));
// Result sets are not materialized: COUNT(*) and SELECT 1 ... LIMIT 1.
db.tx(tx -> {
    if (tx.lockOne(Product.class, WProduct.product.id.eq(productId), LockMode.UPDATE)) {
        // Update in the same transaction. Lock is released on commit/rollback.
    }
});
```

`LockMode.UPDATE` and `LockMode.SHARE` map to `FOR UPDATE` and
`FOR SHARE` (PostgreSQL and MySQL 8.4). `UPDATE_NOWAIT` / `SHARE_NOWAIT`
fail immediately when a matching row is locked by another transaction;
`UPDATE_SKIP_LOCKED` / `SHARE_SKIP_LOCKED` return `false` when the selected
row is locked, without waiting. `SKIP LOCKED` is appropriate for competing
workers but must not be treated as a consistent snapshot or proof that a
row does not exist. PostgreSQL raises SQLSTATE `55P03` for NOWAIT;
MySQL 8.4 raises error 3572. These modes are exercised with two actual
competing JDBC connections in integration tests.

`lockOne` requires a non-null typed predicate and a **caller-owned**
live transaction. Calls on auto-commit connections fail explicitly **before**
BJORM may create a short-lived tenant-scoped transaction, so locks are not
silently released. A row-missing predicate returns `false`.

For competing queue workers, `lockRows` reads and locks up to a caller-supplied
limit of **flat entities with one primary key**, ordered by that key:

```java
db.tx(tx -> {
    List<Product> claimed = tx.lockRows(Product.class,
        WProduct.product.status.eq(Status.PENDING), LockMode.UPDATE_SKIP_LOCKED, 50);
    // Process and update the claimed rows in this SAME transaction.
});
```

Both `tx.lockRows(...)` and direct `db.lockRows(...)` reject auto-commit,
null predicates and missing transaction ownership. The bound is limited by
`BjormOptions.maxBufferedRows`; graphs and composite-ID entities are rejected
rather than partially hydrated. SKIP LOCKED does **not** imply a stable page
or guarantee that a missing record does not exist.

The active `SqlDialect.bindValue(...)` handles UUID and `java.time.Instant`
portably (the latter as a JDBC `Timestamp`); native `db.query` / `db.execute`
callers can use it in their `StatementBinder` without custom temporal conversions.

PostgreSQL `INSERT/UPDATE/DELETE ... RETURNING` is available through the
opt-in native DML API. It binds values through `StatementBinder`, maps rows
with a typed `RowMapper<T>` and executes in one transaction:

```java
List<UUID> updatedIds=db.executeReturning(
    "UPDATE orders SET status=? WHERE status=? RETURNING id",
    db.params("READY","PENDING"), rs->JdbcValues.uuid(rs,1));
```

`executeReturning` can also be called on a `Transaction` and then joins
its existing boundary. It refuses MySQL because equivalent `RETURNING`
behavior is not available in BJORM's MySQL dialect. The result is bounded
by `BjormOptions.maxBufferedRows`; exceeding the budget throws and rolls
back a BJORM-owned transaction instead of silently truncating changed rows.
A caller-owned Spring transaction must be marked rollback-only on failure.
For tenant-required instances, native SQL remains forbidden unless an
already authorized tenant explicitly enables
`permitReviewedTenantNativeSql()`. A successful returned row indicates
execution, not proof of commit when an outer transaction owns the connection.

For native SQL, avoid duplicating `StatementBinder` lambdas. `Operations.params(...)`
captures positional arguments once, binds through the selected dialect and works
in the top-level `Bjorm` and in transaction-scoped `Operations`:

```java
long updated = db.execute(
    "UPDATE orders SET checked_at=? WHERE id=?",
    db.params(Instant.now(), orderId));
var result = db.query(
    "SELECT id, title FROM orders WHERE tenant_id=? LIMIT 25",
    db.params(tenantId),
    rs -> new OrderSummary((UUID) rs.getObject(1), rs.getString(2)));
```

All values remain bound parameters; never concatenate user input into SQL.
Use `db.select()`, `@Query` or mapped operations for ordinary queries.

For specialized PostgreSQL SQL (CTEs, aggregates with multiple JOINs, JSONB
expressions and conflict updates by composite key), **use BJORM's existing**
`db.query(sql, binder, mapper)`, `db.one(...)`, `db.execute(...)` or
compile `@Query` repositories before adding Spring JdbcClient. Those are
first-class BJORM APIs, not a reason to expand the DSL with every SQL feature.

## Stored procedures and functions (JDBC `CallableStatement`)

BJORM exposes stored routines through the same explicit `Bjorm` or `db.tx(tx -> ...)`
context used for all JDBC operations. No Spring `JdbcClient`, reflection,
global registry, or implicit session is required.

```java
import java.sql.JDBCType;

// Function (JDBC return at position 1):
int sum = db.function("bjorm_it_sum")
    .in("a", 4).in("b", 7)
    .returns(JDBCType.INTEGER)
    .execute().get("return", Integer.class);

// Procedure with IN, OUT and INOUT:
RoutineResult result = db.call("calculate_totals")
    .in("year", 2026)
    .out("total", JDBCType.DECIMAL)
    .inOut("revision", 1, JDBCType.INTEGER)
    .execute();
BigDecimal total = result.get("total", BigDecimal.class);

// Result sets from a procedure:
RoutineResult rows = db.call("find_reports")
    .in("year", 2026)
    .rows(rs -> new Report(rs.getLong(1), rs.getString(2)))
    .execute();
List<Report> reports = rows.rows(0, Report.class);

// Same behavior on the caller's transaction/connection:
db.tx(tx -> tx.call("close_month").in("month", 11).execute());
```

The `in/out/inOut` names are **result aliases**, not JDBC named-parameter
binding. Parameters are bound in declaration order, so always match the
database signature. `in(name, null, JDBCType.INTEGER)` and typed `inOut`
support NULL inputs. `get(name, type)` returns null for a SQL NULL output
and rejects unknown parameter names. One `.rows(mapper)` works for all
result sets; `.rows(mapper1, mapper2)` maps result sets by index.
Unmapped sets fail rather than silently dropping data. All JDBC resources
are closed before returning and total rows across sets are bounded by
`bjorm.jdbc.max-buffered-rows`. Use a regular paginated SQL query for
large sets or PostgreSQL set-returning functions; JDBC `REF_CURSOR`
output parameters are intentionally unsupported.

The routine identifier (optionally `schema.routine`) is validated, not
concatenated from arbitrary user input. Callbacks and SQL run with the
same timeout, tenant context and transaction semantics as native queries.
In tenant-required mode, routines remain **denied** until an authorized
tenant view uses `permitReviewedTenantNativeSql()`; database roles and
schema permissions are still mandatory. A stored procedure may modify
rows, so routine execution invalidates the transaction's identity cache.

**Dialect notes:** pgJDBC's default JDBC escape call mode converts
`{call ...}` into a function `SELECT`. BJORM therefore emits native
`CALL ...` for PostgreSQL procedures and JDBC `{? = call ...}` for
functions. MySQL uses JDBC call escape syntax. PostgreSQL procedures that
perform their own `COMMIT`/`ROLLBACK` are incompatible with BJORM's
transaction-owned execution; do not call them through this API.
`@Query`/native `SELECT` remain preferable for ordinary functions that
return tabular results.

## Fixed schema mapping (compile-time, not tenant routing)

A model can target a known PostgreSQL schema or MySQL database with
`@Table(value="jobs", schema="infrastructure")`. Both identifier parts are
validated by the annotation processor; generated SQL uses
`infrastructure.jobs` in `INSERT`, `SELECT`, `UPDATE`, `DELETE` and
dialect-specific UPSERT. No HTTP input or string interpolation is accepted for
the mapped schema name.

**Do not combine fixed and dynamic tenant schemas.** A BJORM created via
`tenantRequired(...)` refuses `forTenant(...)` if *any* registered mapper
declares a static schema. This protects tenant isolation from an explicit
`schema.table` generated reference bypassing PostgreSQL `search_path`.
Use a separate, least-privileged BJORM context for shared infrastructure
tables, and the tenant-required context for tenant-owned tables.

## Tenant-scoped JDBC operations (PostgreSQL and MySQL)

Tenant-aware deployments should build a **tenant-required** root instead of calling `Bjorm.open(...)`:

```java
Bjorm root = Bjorm.tenantRequired(
    dataSource, BjormOptions.defaults(), SqlDialects.POSTGRESQL
);
// Authorize the user's company via your IAM/tenant registry BEFORE mapping it to a schema.
// Never pass an unvalidated HTTP route/query parameter as the tenant schema.
String authorizedSchema = tenantRegistry.authorizedSchemaFor(authenticatedUser);
Bjorm tenantDb = root.forTenant(authorizedSchema);
var customers = tenantDb.select(Customer.class).limit(25).fetch();
tenantDb.tx(tx -> tx.insert(newCustomer));
```

The root rejects JDBC access until scoped. A scoped BJORM instance is immutable and
cannot be rebound to a different tenant. Tenant schema identifiers are strictly
validated; PostgreSQL uses `SET LOCAL search_path` in each transaction, with
`pg_catalog` first, tenant schema next and `pg_temp` last. This avoids
session-level `search_path` state leaking back to the connection pool and
removes `public` as a fallback. MySQL uses `setCatalog` and restores the
original catalog on exit, including failure paths. Unsupported dialects fail
closed. The same rules apply to transaction, batch and scalar APIs.

**Fail-closed native SQL (behavior change):** `query`, `one`, `execute` and
`scan` are denied by default for a `tenantRequired(...).forTenant(...)`
instance, including inside `tx`. This also applies to generated `@Query`
repositories, which execute raw SQL. PostgreSQL `search_path` and MySQL
catalog changes alone cannot prevent qualified SQL from accessing another
tenant when a shared database role has cross-schema privileges.

For a trusted server component that audits its SQL and uses restricted
database credentials, opt in explicitly on the authorized tenant view:

```java
Bjorm trustedTenantSql = root.forTenant(authorizedSchema)
    .permitReviewedTenantNativeSql();
List<MyProjection> rows = trustedTenantSql.query(
    "SELECT id FROM private_orders WHERE status = ?",
    trustedTenantSql.params("OPEN"), myGeneratedMapper);
```

Do not expose this privileged view to arbitrary SQL assembled from HTTP
requests, LLM output or user input. The explicit opt-in is **not an SQL parser
or a database privilege boundary**: enforce separate DB roles, schema grants,
row-level security (where applicable), and tenant checks in IAM.

**Important:** application authorization remains mandatory. Schema selection is
not a substitute for database permissions, RLS or security review of native SQL.
Create least-privilege DB roles, validate tenant-to-schema ownership in the IAM,
never accept arbitrary tenant schema names from clients, and do not run
untrusted native SQL. Prefer per-tenant DB grants when tenants are mutually
untrusted; a connection with access to every schema can still execute
fully-qualified native SQL if the application exposes it.

For PostgreSQL 17 / MySQL 8.4 provisioning SQL, dedicated tenant login
credentials, cross-schema security verification and migration guidance, see
[database-enforced tenant isolation](docs/tenant-database-permissions.md).
The PostgreSQL CI provisions an independent LOGIN and confirms that a
fully qualified cross-tenant UPDATE is rejected with SQLSTATE 42501.

## Cursor-backed Stream with automatic cleanup

`withStream(select, callback)` exposes a sequential Java `Stream` backed
by an open JDBC `ResultSet` within an explicit transaction. The callback
runs before resources are closed. Both the `ResultSet` and its
`PreparedStatement` close on normal return **and** on errors; the
transaction commits on success and rolls back on exception.

```java
long count = db.withStream(
    WProduct.find(db).where(WProduct.product.status.eq(Status.ACTIVE)),
    stream -> stream.filter(p -> p.price().signum() > 0).count()
);
```

Do not escape the stream from the callback or use `parallel()`: the
iterator checks that it is consumed only by the transaction's owner
thread. The cursor intentionally does **not** materialize a full list,
but this does not guarantee constant memory if the JDBC driver buffers
results internally. PostgreSQL cursor fetching requires a transaction
(`autoCommit=false`) plus a positive fetch size, which BJORM sets.
For MySQL, enable cursor fetching in the driver (e.g. `useCursorFetch=true`
with appropriate server-side statement settings) if streaming large
results. The new API streams flat mapped entities; for `@Children`
graphs continue to use `forEach` or bounded pages.

## Opt-in SQL execution metrics without sensitive data

`Bjorm.observeSql(SqlObserver)` creates an immutable view that tracks the
duration of individual JDBC `executeQuery`, `executeUpdate` and
`executeBatch` calls. When no observer is configured, those JDBC calls
remain direct, without timing or callback allocations.

```java
Bjorm monitored = db.observeSql((operation, durationNanos, succeeded) -> {
    if (durationNanos >= 100_000_000L) {
        metrics.recordSlowQuery(operation.name(), durationNanos, succeeded);
    }
});
```

The observer only receives an enum (`QUERY`, `UPDATE`, `BATCH`),
duration in nanoseconds and a success flag. It **never receives SQL text,
bound values, secrets, tenant schemas or exception messages**. This safe
interface is suitable for metrics cardinality control and slow-call counters.
A listener that throws a normal runtime exception cannot abort or mask the
JDBC call. A listener is synchronous and should not block or perform expensive
work; record a counter or publish to a buffered metrics sink.

Timing ends when JDBC `executeQuery` returns: it **does not include** the
time spent consuming ResultSet rows or rendering entities, and successful
execution does not imply semantic success of each batch row. Monitor full
request latency separately. Dynamic tenant views inherit the observer from
the scoped root; each tenant still uses isolated JDBC connection state.

## Transaction-local identity reuse

BJORM now keeps a **small first-level identity cache only for `tx.find(Type,id)`**
within an explicitly active transaction:

```java
db.tx(tx -> {
    Customer first = tx.find(Customer.class, id);
    Customer again = tx.find(Customer.class, id); // same Java instance, no second SELECT
    tx.update(first);                            // invalidates the per-tx cache
    Customer refreshed = tx.find(Customer.class, id); // fresh SELECT
});
```

The cache is not global, does not cross request threads or tenants, and is
discarded after commit/rollback. It does not intercept `list`, joined graph
queries or direct `Bjorm.find` outside a transaction; therefore it is not
a JPA persistence context or dirty-checking system. The cache is invalidated
by mapped mutations, row-lock acquisition, batch operations and native
`query/one/execute/scan` inside the transaction. If your code mutates the
connection through an API outside BJORM, bypassing these invalidation hooks,
do not rely on the cached instance being fresh.

## Native mapped mutations and richer compile-time mappings

```java
// Writes require a non-null typed predicate. Unknown property names are rejected.
tenantDb.updateBy(Customer.class, Map.of("name", "Updated"), WCustomer.customer.id.eq(id));
tenantDb.deleteBy(Customer.class, WCustomer.customer.id.eq(id));
tenantDb.batchDelete(List.of(customer1, customer2));
List<Customer> saved = tenantDb.batchUpsertReturning(List.of(customer3, customer4));
Customer current = tenantDb.updateReturning(customer); // reloaded @Version
List<Customer> currentBatch = tenantDb.batchUpdateReturning(List.of(customer1, customer2));

var tuned = new BjormOptions(30, 10_000, 128, 128); // timeout, buffered rows, fetch size, batch size
```

`updateBy/deleteBy` deliberately reject versioned entities and mapped child
graphs because set-based SQL would bypass version checks or child persistence.
Use `updateReturning`, `batchUpdateReturning` and `batchDelete` for those
cases. Versioned MySQL UPSERT is implemented with **one atomic INSERT ... ON DUPLICATE KEY
UPDATE**, whose generated primary-key guard compares both the primary key and
expected `@Version`. On success the stored version is incremented by one;
stale versions throw `OptimisticLockException`, while secondary UNIQUE-key
violations retain the database constraint error. A locking version lookup
runs only when the guard rejects the statement, allowing BJORM to classify
the failure without exposing sensitive SQL parameters. MySQL/InnoDB may still
report a deadlock or lock timeout under contention; these database errors
are propagated without an unsafe blind retry. For MySQL UPSERT, use
UUID/String primary keys. Numeric identity keys still require explicit
INSERT or UPDATE. The update-returning API
re-reads the stored entity within the transaction, so it costs an additional
SELECT, but never fabricates a new version after a failed UPDATE.

Compile-time audit annotations are also supported: `@CreatedAt` initializes a null
`Instant` or UTC `LocalDateTime` on INSERT and is excluded from UPDATE and
UPSERT changes. `@UpdatedAt` initializes a null value on INSERT and stamps
UPDATE, UPSERT and typed `updateBy` automatically. These timestamps are
application-clock based, so synchronize clocks or use database timestamps if
strict cross-node ordering is required. For a mutable POJO, an ordinary
**UPDATE** now binds the new `@UpdatedAt` directly to its prepared JDBC
statement without modifying the caller's object. On failure or rollback
the original POJO keeps its prior timestamp; use `updateReturning` or
`find` to obtain the persisted timestamp after commit. INSERT still
fills generated IDs/audit fields on POJOs before JDBC execution for
backward compatibility, and UPSERT retains its existing audit
materialization behavior; neither is covered by the UPDATE-only
rollback immutability guarantee. For new code, use the opt-in
`insertDetached(entity)` and `upsertDetached(entity)` operations to clone
mapped POJO properties via generated accessors before attempting the write.
The source entity is unchanged on success, failure or rollback. The returned
copy carries IDs and audit fields, but does not signify commit if the caller
owns an external transaction. Explicit `@Children` graphs now use generated recursive snapshots **before**
JDBC, including nested record/POJO children and composite sibling collections.
The processor permits mutable POJO children only when every collection has a
public replacement setter. Repeated references/cycles, unsupported custom mappers,
typed mutable JSON and converter values without a deep-copy contract are rejected
before a write. See [database security and detached writes](docs/tenant-database-permissions.md)
for limitations and examples. A generated mapper signals when UPSERT
must reload database-generated properties; otherwise record values can be stale.

The annotation processor supports `@Transient` (including record components),
`@Column(value="...", insertable=false, updatable=false)` and opt-in
`@EnumOrdinal` on enum properties. The ordinal is bounds-checked during reads.
Only use ordinal storage when the enum declaration will never be reordered.
Dynamic mapped writes use typed identifiers and dialect-aware JSON bindings;
no JPA, Hibernate or Spring JdbcClient is required.

## Find one and fetch only requested properties

`findOne` returns `Optional<T>` and issues `LIMIT 1` at the database; no matching row yields `Optional.empty()`.

```java
Optional<Product> first = db.findOne(Product.class, WProduct.product.name.eq("Pencil"));
Optional<Product> latest = WProduct.find(db)
    .orderBy(WProduct.product.name.desc()).first();
```

Use **Java property names**, not SQL column names. The processor compiles the mapping: `"price"` becomes `unit_price` for `@Column("unit_price")`. A mistaken or malicious property name fails validation before SQL is executed. The map returned by `findFields` is keyed by Java property names, keeps SQL `NULL` values, and **never creates partially initialized entities**.

```java
List<Map<String,Object>> products = db.findFields(
    Product.class, WProduct.product.name.eq("Pencil"), "id", "name", "price"
);
// SELECT t0.id, t0.name, t0.unit_price FROM products t0 WHERE t0.name = ?

Optional<Map<String,Object>> one = db.findOneFields(
    Product.class, WProduct.product.name.eq("Pencil"), "name", "price"
);

var ordered = db.select(Product.class).as("p")
    .fields("name", "price")
    .where(WProduct.product.as("p").name.like("P%"))
    .orderBy(WProduct.product.as("p").name.asc())
    .limit(20).fetch();
```

For one scalar column, avoid allocating row maps:

```java
List<String> names = db.findColumn(Product.class, "name", String.class,
    WProduct.product.price.gt(new BigDecimal("10.00")));
Optional<String> name = db.findColumnOne(Product.class, "name", String.class,
    WProduct.product.name.eq("Pencil"));
// DSL alternative: db.select(Product.class).fields("name").values(String.class);
```

For **multiple typed fields without maps**, use the generated `@Projection` record reader with the requested property names **in the same positional order** as the record components:

```java
@Projection public record ProductSummary(UUID id, String name) {}

List<ProductSummary> summaries = WProduct.find(db)
    .where(WProduct.product.name.eq("Pencil"))
    .fields("id", "name")
    .fetch(ProductSummary_BjormRowMapper.INSTANCE);

Optional<ProductSummary> summary = WProduct.find(db)
    .fields("id", "name")
    .first(ProductSummary_BjormRowMapper.INSTANCE);
```

The `db` and `tx` operations expose the same methods and share the same JDBC engine; `tx.findOne`, `tx.findFields` and `tx.findColumn` use the transaction's connection. `first()` means the first matching row, **not** a uniqueness assertion. Use `orderBy` when the first row must be deterministic. Both query builders are mutable and should be treated as single-use.

## Compile-time repositories and projections

```java
@Projection public record ProductSummary(UUID id, String name) {}

public interface ProductQueries {
    @Query("SELECT id, name FROM products WHERE name = :name")
    List<ProductSummary> byName(@Param("name") String name);
}

ProductQueries queries = new ProductQueries_Bjorm(db);
List<ProductSummary> summaries = queries.byName("Pencil");
// Pass tx instead of db to run the generated repository inside an explicit transaction.
```

The processor converts named parameters into JDBC `?` and generates positional bindings. It skips literal strings, comments, double-quoted identifiers, PostgreSQL `::` casts, and dollar-quoted strings. This is **named-parameter compilation**, not full SQL syntax or schema validation. For static joins and tailored projections, write ordinary SQL in `@Query`; the output has no runtime proxy.

## Performance-oriented features

- POJOs and public records; String, UUID, primitive/wrapper numeric/boolean, BigDecimal, supported `java.time` types and Java enums.
- `@Id` on `UUID` automatically creates UUID v7, and `@Id` on `String` creates its RFC UUID v7 text representation when null.
- `@Id` on `int`, `long`, `Integer` or `Long` uses the database identity column (`GENERATED ... AS IDENTITY`) and JDBC generated keys. Identity inserts omit the ID column.
- Explicit caller-managed identifiers use `@Id(assigned=true)`; `@Id(generated=true)` and `@Id(uuidV7=true)` remain available for explicit intent.
- For immutable Java `record`s, use `db.insertReturning(record)` / `db.upsertReturning(record)` / `db.batchInsertReturning(records)` to receive new instances with generated IDs. The void `insert(record)` intentionally refuses a missing ID.
- For POJOs, `db.insert(pojo)` assigns client-generated IDs via the public setter. `batchInsert(pojos)` also fills automatic client-side IDs. Batch inserts for database-generated numeric IDs use `batchInsertReturning` (individual inserts for generated keys).
- All ID generation and record reconstruction are emitted at compile time; no entity reflection on the critical JDBC path.
- `@Version` on int/long columns uses `UPDATE ... SET version = version+1 WHERE id=? AND version=?` and conditional delete. **Re-read the entity after successful updates:** versions are not mutated automatically, especially on records.
- `db.batchInsert` and `batchUpdate` use up to 256 rows per JDBC batch within one transaction; version-controlled unknown batch counts are rejected instead of assuming successful locking. `batchInsert` **rejects entity types with `@Children`**, instead of silently dropping child rows; use `insertReturning()` for a graph.
- SELECT methods apply the configured `fetchSize` JDBC hint; this is not a hard client-side memory bound. PostgreSQL cursors require `autoCommit=false` to stream incrementally. `db.forEach` and `db.scan(sql, binder, mapper, consumer)` therefore retain explicit transaction boundaries. Resources close before the scan returns; do not keep row cursors outside the callback.
- Explicit DSL joins are supported: `db.select(Product.class).as("p").join(User.class, "u", WProduct.product.as("p").id.sameAs(WUser.user.as("u").id)).fetch()`; identifiers are validated, and ON parameters precede WHERE parameters. BJORM does not interpret arbitrary ON SQL using regex.
- `@Json String payload` generates `CAST(? AS jsonb)` for PostgreSQL; callers provide serialized JSON. No JSON codec dependency in core.
- Call `db.query(sql, binder, mapper)` for manually optimized SQL; map DTOs using generated `@Projection` readers.

### Multitenant paging and compiled SQL

For an authorized tenant, bind the injected pagination helper before querying:
`BjormPages pages = injectedPages.forTenant(authorizedTenantSchema);`.
The unscoped pagination bean cannot execute tenant-required SQL. The tenant identifier
must be authorized by the service or IAM, not accepted directly from request input.
Compiled `@Query` repositories are native SQL and remain denied in tenant-required
contexts without an explicitly reviewed `permitReviewedTenantNativeSql()`
context and least-privileged per-tenant database permissions.

### Multi-row INSERT through JDBC driver batch rewriting

`batchInsert` uses `PreparedStatement.addBatch()/executeBatch()` with a bounded
chunk size (configurable `bjorm.jdbc.batch-size`, default 256). For compatible
INSERTs, configure the **DataSource/driver** rather than duplicating the mapper:

- PostgreSQL JDBC: `jdbc:postgresql://host/db?reWriteBatchedInserts=true`
- MySQL Connector/J: `jdbc:mysql://host/db?rewriteBatchedStatements=true`

The drivers may rewrite one-row prepared INSERT batches as a multi-values SQL
statement. Rewriting is not guaranteed for every shape; PostgreSQL statements
with `RETURNING` are not rewritten. Generated-ID, versioned UPSERT and graph
inserts retain their existing correctness checks. MySQL rewritten UPSERTs can
report `SUCCESS_NO_INFO` instead of per-row counts, which cannot establish
optimistic-lock success. Benchmark before changing default chunk budgets.

## Optional Spring Boot 4 integration

`bjorm-spring-boot` is an **optional** integration, not a core dependency. Include the module plus your usual Spring JDBC/DataSource configuration and register generated mapper beans:

```java
@Configuration
class BjormMappings {
    @Bean EntityMapper<Product> productMapper() {
        return Product_BjormMapper.INSTANCE;
    }
}
```

The adapter creates the `Bjorm` bean using `TransactionAwareDataSourceProxy`; if no mapper beans are registered, it discovers generated mappers via ServiceLoader. Calls to injected `Bjorm` from a Spring `@Transactional` method participate in Spring-managed JDBC connections.

Operations requiring several statements or a cursor (such as
`insertReturning` with children, `updateReturning`, `upsertReturning`,
`batchDelete`, `batchUpdateReturning`, `forEach` and `withStream`)
**join an existing framework-managed JDBC transaction** rather than
attempting a nested commit or rollback. If invoked without one, BJORM
opens and closes its own transaction. **Explicit application boundaries**
`db.tx(...)` and `db.txResult(...)` still reject nesting: use the
Spring transaction boundary *or* a BJORM explicit transaction, never both.
For an externally owned connection, the framework owns commit/rollback;
do not catch a persistence exception and then assume the transaction can
safely commit without marking it rollback-only.

For standalone BJORM transactions, explicit JDBC isolation is opt-in:
`db.tx(TransactionIsolation.READ_COMMITTED, tx -> { ... })` or
`db.txResult(TransactionIsolation.SERIALIZABLE, tx -> ...)`. Supported
levels are `READ_COMMITTED`, `REPEATABLE_READ`, and `SERIALIZABLE`.
The setting is applied only to newly owned connections **before** starting
the transaction, then the previous setting is restored. It is rejected in
Spring-owned/existing transactions to avoid changing an outer boundary.
BJORM performs **no implicit retry**. To opt in to replaying an
**entire**, idempotent, BJORM-owned transaction, use:

```java
var saved = db.txResultRetryable(TransactionIsolation.SERIALIZABLE, 3, tx -> {
    // Only idempotent JDBC work scoped to tx. No HTTP, queue publishes or files.
    return tx.insertReturning(new Order(...)); // choose stable IDs across retries
});
```

Or use `db.txResultRetryable(3, callback)` without an isolation override.
Retries are strictly limited to 1–8 total attempts, only for SQLSTATE
`40001` (transaction serialization failure, including MySQL deadlock) and
PostgreSQL `40P01` (deadlock). Each failure fully rolls back and closes
its transaction before a new connection/transaction is obtained.
No retry is attempted for unique violations, arbitrary runtime failures,
timeouts or externally owned Spring JDBC transactions.

**Important:** A callback may run multiple times. Ensure input IDs are stable
and avoid publishing messages, calling APIs, modifying files or changing
external state inside it. Those effects cannot be rolled back by the JDBC
transaction. In Spring, use a transaction-level retry policy at the application
boundary instead; do not nest BJORM retries inside `@Transactional`.
No backoff is provided; application workloads with sustained contention
should handle admission control and retry budgets explicitly.

A real-driver JUnit integration test exercises this contract through
`DataSourceTransactionManager` and `TransactionAwareDataSourceProxy` on
PostgreSQL 17 and MySQL 8.4, including successful version updates and
rollback of inserted/modified rows.

For schema-per-tenant applications, opt in to **fail-closed** Spring bean wiring:

```yaml
bjorm:
  dialect: postgresql
  tenant:
    required: true
  jdbc:
    batch-size: 128
    query-timeout-seconds: 30
    max-buffered-rows: 100000
    fetch-size: 128
```

With `bjorm.tenant.required=true`, the injected `Bjorm` is a tenant-required
root. Obtain the authorized schema using IAM and call
`bjorm.forTenant(authorizedSchema)` for every request or job. Methods invoked
on the unscoped root fail before acquiring a connection, including during
Spring transactions. `BjormPages` created for the root is also unscoped;
construct tenant-specific paging helpers from the scoped BJORM instance.

A JUnit integration test exercises Spring's `DataSourceTransactionManager` and
`TransactionAwareDataSourceProxy` with a simulated JDBC connection, verifying
connection reuse, rollback propagation, tenant-local PostgreSQL session settings
and rejection of nested `Bjorm.tx`. It does not replace an application-context
test or a real end-to-end Boot service test in your target deployment.

## Tests and benchmarks

- `scripts/verify.sh`: main smoke, advanced generated-code smoke, compile-time mapping checks, zero-framework core. All run without a database.
- `PostgresIntegrationTest`: opt-in **only in a disposable database**; creates and drops `bjorm_it_*` fixture tables. Supply `BJORM_TEST_JDBC_URL`, `BJORM_TEST_USER`, `BJORM_TEST_PASSWORD`, `BJORM_DRIVER_JAR` and execute `scripts/verify.sh`.
- `bjorm-benchmarks`: JMH microbenchmark against equivalent manual mapping with a simulated ResultSet, **not** proof of real JDBC/database performance; details in its README.
- Run real PostgreSQL JDBC/manual versus BJORM benchmarks with identical SQL, dataset, connection pool, transactions and concurrency before making performance claims.

## Design boundaries

No transparent lazy loading, L2 cache, implicit graph persistence, schema migrations, complete SQL parser or fallback reflective mapping. SQL table/column names are ASCII identifiers and not quoted; avoid reserved names. `@Projection` maps columns **in selection order**. Static `@Query` methods can return `List<T>`, `Optional<T>`, `T`, a supported scalar, or `int` for DML; there is no proxy-based fallback. Plain `db.list()` collects all results, so prefer `limit` or `forEach` for larger datasets.

See [ARCHITECTURE.md](ARCHITECTURE.md) and [`bjorm-examples`](bjorm-examples/src/main/java/com/github/rfdetoni/bjorm/examples).


## Maven versioning and publication

The canonical development branch is **`main`**. All code changes should be pushed to `main`; the GitHub Actions workflows handle Maven packages:

- **CI** (`.github/workflows/build.yml`): compiles the Maven reactor on JDK 25 and runs critical checks.
- **Snapshot publication** (`build.yml`): the `publish-snapshot` job runs only after Java 25, PostgreSQL 17 and MySQL 8.4 validation succeeds, then deploys `bjorm-core`, `bjorm-processor`, `bjorm-spring-boot` and parent POM to **GitHub Packages**. Stable-version commits skip this snapshot deploy. Examples and benchmarks are not published.
- **Stable release** (`release.yml`): manually dispatch from `main` with a version matching the currently committed snapshot (e.g., `0.3.17` for `0.3.17-SNAPSHOT`). The workflow updates every POM, verifies, commits and tags the stable release, deploys Maven artifacts, then advances `main` to the next development snapshot. All publication uses the workflow's `GITHUB_TOKEN` and no custom credentials are required in the repository.

### Release procedure

A stable release can be requested from an audited `main` commit to
`.github/release-request.txt` containing only the version (for example,
`0.3.18`). The `release-maven` workflow checks the current reactor snapshot
version, validates the release, creates the tag and publishes artifacts, then
advances `main` to the next development snapshot. The normal
`workflow_dispatch` route remains available. Release requests do not trigger
the snapshot build; no release is treated as published until the stable Maven
deploy step finishes successfully.



1. Make sure the latest changes have been pushed to `main` and CI passes.
2. In **GitHub → Actions → release-maven → Run workflow**, select `main` and enter the stable version, e.g. `0.3.17`.
3. Check that the release version commit and tag exist, the library packages were published, and `main` has the next snapshot version.

GitHub Actions must have **read/write workflow permissions**, and branch protection must permit the release workflow's pushes. The workflow uses the built-in token with `contents:write` and `packages:write` permissions. A failed deploy after the release tag is pushed requires explicit recovery; it does not mean the release was published successfully. Version checks prevent accidental mismatched reactor versions.

### Maven consumer example (GitHub Packages)

JDBC `javax.sql.DataSource` remains part of the Java SE 25 `java.sql` module: it is **not** a legacy Jakarta EE API and must not be replaced by a nonexistent `jakarta.sql.DataSource`. Similarly, the annotation processor uses `javax.annotation.processing` from the JDK `java.compiler` module.

The published Maven `groupId` and the Java API namespace are `com.github.rfdetoni.bjorm`. The GitHub Packages repository URL remains `https://maven.pkg.github.com/rfdetoni/bjorm`. Maven coordinates are not automatically derived from the GitHub URL; the declared namespace must be consistent across modules. Maven Central requires independent namespace verification.

```xml
<repositories>
  <repository>
    <id>github</id>
    <url>https://maven.pkg.github.com/rfdetoni/bjorm</url>
  </repository>
</repositories>
<dependencies>
  <dependency>
    <groupId>com.github.rfdetoni.bjorm</groupId>
    <artifactId>bjorm-core</artifactId>
    <version>0.3.17-SNAPSHOT</version>
  </dependency>
</dependencies>
```

For consumers outside GitHub Actions, GitHub Packages may require authenticated access; configure `settings.xml` with a token in your own environment, **never commit credentials**. The configured target is **GitHub Packages**, not Maven Central. Maven Central publication requires separately verifying the namespace and configuring Central Portal publishing/signing credentials.

## UUID v7, upsert and nested persistence (PostgreSQL)

`@Id` automatically infers its ID strategy from the Java type. For `UUID`, BJORM generates RFC 9562 UUID v7; for `String`, it generates UUID v7 text; for numeric IDs (`int`, `long` and their wrappers), the database must define an identity column and BJORM retrieves it using JDBC generated keys.

A mutable POJO receives a generated ID through its setter; a Java `record` is immutable, so use `insertReturning(...)` to receive a new record instance. The original record is never modified.

```java
@Table("users")
public record User(@Id UUID id, String name) {}
User saved = db.insertReturning(new User(null, "Alice")); // saved.id().version() == 7

@Table("legacy_numbers")
public record Numbered(@Id Long id, String name) {}
Numbered savedNumber = db.insertReturning(new Numbered(null, "Example"));
// PostgreSQL: id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY
```

For manually assigned IDs use `@Id(assigned=true)`. Client-generated identifiers preserve explicit non-null IDs rather than replacing them. For batches of immutable entities use `batchInsertReturning`, which returns a new list with populated IDs. Numeric identity batches use per-row inserts to recover their keys reliably.

```java
@Table("orders")
public class Order {
    @Id(uuidV7 = true) private UUID id;
    private String customer;
    @Children(mappedBy = "orderId") private List<OrderLine> lines;
    // public no-arg constructor + getters and setters
}

@Table("order_lines")
public class OrderLine {
    @Id(uuidV7 = true) private UUID id;
    private UUID orderId; // child FK; must match parent ID type
    private String sku;
    // public no-arg constructor + getters and setters
}

var db = Bjorm.open(dataSource);
db.insert(order);     // one transaction: parent, then children; FKs assigned
// Or update existing rows and insert new ones using native PostgreSQL ON CONFLICT:
db.upsert(order);
db.delete(order);     // one transaction: delete persisted children, then parent
```

- Child relations are explicit `@Children(mappedBy="childForeignKeyJavaProperty")` lists/collections. Only mapped columns are persisted; full-entity SELECTs eagerly load @Children with generated JOIN SQL.
- The parent ID is generated before saving children. Record children with null foreign keys are copied with the parent's ID; `insertReturning` returns the updated graph containing new record IDs. Conflicting non-null foreign keys are rejected.
- All graph writes run in a single transaction; use `insertReturning` when an immutable root entity lacks its ID.
- `upsert` is PostgreSQL native and matches on the primary key; it **does not** delete existing children omitted from the supplied collection. With `@Version`, the conflict branch rejects stale versions.
- Cascade deletion resolves persisted children by foreign key even if the in-memory collection is empty, and deletes descendants before their parents. Use DB foreign keys for referential integrity. This is **not** JPA orphan removal or lazy loading.
- Every graph is committed or rolled back atomically. Cyclic/repeated in-memory entities are rejected; this API has no identity map, no transparent retry, and no global context.

## Composite primary keys (assigned, compile-time)

For tables with two or more primary-key columns, use multiple
`@Id(strategy=IdStrategy.ASSIGNED)` properties:

```java
@Table("catalog_items")
public record CatalogItem(
    @Id(strategy=IdStrategy.ASSIGNED) UUID companyId,
    @Id(strategy=IdStrategy.ASSIGNED) String sku,
    String label,
    @Version int version
) {}

var key = CompositeId.of(companyId, "ITEM-1");
CatalogItem item = db.find(CatalogItem.class, key);
CatalogItem updated = db.updateReturning(
    new CatalogItem(companyId, "ITEM-1", "Updated", item.version()));
```

The generated mapper binds every ID part in declaration order for
`SELECT`, `UPDATE` and `DELETE`, and includes the optimistic version in
the update/delete predicate. `CompositeId` has immutable value equality
and does not rely on runtime entity reflection. All parts must be supplied
and non-null. Existing single-ID mapping and its UUIDv7/identity inference
remain unchanged. The generated DSL exposes each individual property for
predicate-based queries. Bulk mutation cannot modify any ID component.

**Current boundaries:** composite-key `upsert`, automatic composite-ID
generation, collection graphs, `@ManyToOne` using a composite FK,
automatic tuple keyset pagination and auto-generated root ID ordering
remain unsupported and fail explicitly. Use typed individual sort
properties and explicit INSERT/UPDATE for these cases.

## Composite primary keys (opt-in)

For entities whose primary key has more than one column, annotate **every**
component with `@Id(strategy=IdStrategy.ASSIGNED)`. The generated mapper
constructs an immutable, ordered `CompositeId` from the fields and uses
**every** key part in `SELECT`, `UPDATE` and `DELETE` predicates.
Ordinary single-column ID inference and UUIDv7 generation are unchanged.

```java
@Table("stock_items")
public record StockItem(
    @Id(strategy=IdStrategy.ASSIGNED) UUID tenantId,
    @Id(strategy=IdStrategy.ASSIGNED) String sku,
    String label,
    @Version int version
) {}

CompositeId key = CompositeId.of(tenantId, "SKU-42");
StockItem item = db.find(StockItem.class, key);
StockItem saved = db.updateReturning(new StockItem(tenantId,"SKU-42","New",item.version()));
```

Components are bound to prepared statements in declaration order. Both
PostgreSQL and MySQL use their normal UUID handling; `@Version` checks are
also applied to all composite-key updates and deletes. `updateBy` rejects
changes to **any** primary-key component.

To keep the contract explicit, composite keys currently do not support
generated identity/UUID keys, graph relations, UPSERT, or automatic
single-column keyset pagination. Use an explicit mapped tuple predicate
and ordering for multi-column cursor pagination. `find` requires a
`CompositeId` with the exact number and order of components; missing or
null key parts are rejected. This opt-in is not a migration of existing
one-column entities.

## Embedded immutable value objects

`@Embedded` flattens a **public immutable record** into the owning
`@Table` entity. The owner may itself be a record or a mutable POJO.
No additional table, JSON serialization, runtime field reflection or extra
SQL query is introduced.

```java
public record Address(String street,@Column("postal") String zipCode) {}

@Table("customers")
public record Customer(
    @Id UUID id,
    String name,
    @Embedded(prefix="shipping_") Address shipping
) {}
```

The generated SQL columns are `shipping_street` and `shipping_postal`.
Without an explicit prefix, BJORM uses `propertyName_`. Scalar value
attributes can use `@Column`, `@EnumOrdinal` and `@Json`; the generated
mappers expand and reconstruct the value with direct constructor calls.
Native `updateBy` accepts the exact Java path `"shipping.street"`, while
the generated typed DSL exposes `WCustomer.customer.shipping_street`.

The embedded value is required for INSERT and UPDATE (null owners are
rejected before execution). Recursive/nested embedded types and embedded
associations are not supported; use direct scalar record components,
a separate entity relation, or an explicit projection for those cases.
The processor rejects unsupported types, invalid SQL column names and
colliding generated DSL property names at compile time.

## Composite-key foreign keys (compile-time JOIN)

`@ManyToOne(mappedByParts={...})` supports referencing a flat entity whose
primary key has two or more explicitly assigned `@Id` components. Provide
**all local FK Java property names in the same declaration order as the
target key**. Both their number and types are checked by the annotation
processor, with no runtime entity reflection:

```java
@Table("products")
public record ProductKey(@Id(strategy=IdStrategy.ASSIGNED) UUID tenantId,
                         @Id(strategy=IdStrategy.ASSIGNED) String sku,
                         String title) {}

@Table("line_items")
public record LineItem(@Id UUID id, UUID tenantId, String productSku,
    String label,
    @ManyToOne(mappedByParts={"tenantId","productSku"}) ProductKey product) {}
```

The generated SQL joins on **both** key parts using prepared entity
mappers. A nullable `LEFT` relation yields `null` when no complete target
matches; the FK must still be protected by a matching database constraint.
Existing single-key `@ManyToOne(mappedBy="customerId")` remains unchanged.
The referenced entity must be flat: recursively referenced graphs, cycles
and composite-key `@Children` still need a separate planner. Rebinding or
manually setting a resolved reference does not cascade persistence to it.

## Eager ManyToOne with compile-time joins

`@ManyToOne(mappedBy="customerId")` connects a scalar foreign key on the
current entity to the `@Id` of another `@Table` type. The annotation
processor validates both Java types at compilation and generates the object
hydrator. There are no runtime proxies, reflection or additional SQL
requests per row.

```java
@Table("customers")
public record Customer(@Id UUID id, String name) {}

@Table("invoices")
public record Invoice(
    @Id UUID id,
    UUID customerId,
    String reference,
    @ManyToOne(mappedBy="customerId") Customer customer
) {}

Invoice invoice = bjorm.find(Invoice.class, invoiceId); // one SELECT with LEFT JOIN
Customer customer = invoice.customer();
List<Invoice> page = bjorm.select(Invoice.class)
    .orderBy(WInvoice.invoice.reference.asc()).limit(25).fetch();
```

`customer` is a read-only eager projection of the referenced row: only
`customerId` is persisted when inserting/updating an invoice.
`@ManyToOne(type=JoinType.INNER)` filters rows without a matching parent;
`LEFT` (default) preserves them with a null reference. Records are
reconstructed at compile time; POJOs require a public getter and setter.

The generated JOIN runs over a CTE containing the root query so root
`WHERE`, `LIMIT` and `OFFSET` apply before eager hydration.
Standalone root entities without `@Children` support multiple eager
`@ManyToOne` hops, including chains such as invoice link → invoice →
customer, in **one SELECT**. A recursive join tree is built only from
compiler-generated metadata, bounded to eight distinct entity types and
64 relation slots; cycles and referenced targets with to-many graphs fail
explicitly. Nested references currently require `LEFT` joins because
an INNER after a nullable ancestor would incorrectly filter away the root.
Root `WHERE`, `LIMIT` and `OFFSET` still apply before the JOINs.

A root entity may also declare both `@Children` and `@ManyToOne`:
BJORM appends the parent's columns and JOIN to each `UNION ALL`
branch for sibling child collections and hydrates those direct associations
**in the same SQL statement**.
The referenced parent is not inserted, updated or deleted transitively.
A child inside an `@Children` graph may also declare a **direct**
`@ManyToOne` to a flat target, including a composite-key target
with `mappedByParts`. Each `UNION ALL` branch joins
only the referenced targets belonging to its active child path, while all
branches project the same positional columns. The parent and nested child
references are hydrated in **one JDBC query**, including nullable LEFT JOINs.
Root pagination still executes before child expansion. Self-referential
cycles, to-one targets with their own child collections, and multi-hop
references **inside an existing @Children graph** remain unsupported
and fail explicitly. For standalone ManyToOne loading, explicit
user-written JOINs cannot be mixed with the implicit reference JOIN.
Use a dedicated projection for unsupported nested association shapes.

## Spring MVC Pageable, Page and Slice

The optional `bjorm-spring-boot` module depends on `spring-data-commons` **only for paging types**;
the JDBC-only core remains independent of Spring Data and JPA.

Enable Spring Data web argument resolution in your MVC application with `@EnableSpringDataWebSupport`:

```java
@GetMapping("/products/page")
Page<Product> page(@PageableDefault(sort = "name") Pageable pageable) {
    return bjormPages.page(Product.class, WProduct.product.active.eq(true), pageable);
}

@GetMapping("/products/slice")
Slice<Product> slice(@PageableDefault(sort = "name") Pageable pageable) {
    return bjormPages.slice(Product.class, WProduct.product.active.eq(true), pageable);
}
```

`Page` executes a paginated `SELECT` plus `SELECT COUNT(*)` with the same predicate;
`Slice` performs **one** `SELECT` using `LIMIT pageSize + 1` and `OFFSET`, then removes
the lookahead row and sets `hasNext`. Neither creates an intermediate row map.
A `sort` property is translated using the compile-time-generated entity mapper; unknown fields are rejected.
`ignoreCase` and non-native null-ordering requests are rejected rather than silently ignored.
`Pageable.getOffset()` is bound as a JDBC `long` to support high offsets, although
large-offset pagination may be slower than keyset pagination.
For stable ordering include a unique tie-break field (such as `sort=name,asc&sort=id,asc`).
For stable JSON APIs prefer `PagedModel` rather than directly serializing Spring Data `PageImpl`.

The `Page` count and row query are separate JDBC operations; use an appropriate database
transaction isolation level if a consistent snapshot across concurrent writes is required.


### JDBC driver-level row budgets (0.3.10)

Materialized SELECTs now also call `PreparedStatement.setMaxRows(maxBufferedRows + 1)` and reject the lookahead row. This prevents pgJDBC from fetching an unbounded materialized result before Java-side row checks. `forEach`/`scan` remain cursor-based, without a global row cutoff, but eager graph hydration bounds a single root's accumulated children. Query timeout is a driver cancellation request, not a hard deadline; consider database `statement_timeout`, `lock_timeout` and socket timeouts in production.

## Configurable @Children and QueryDSL-style JOIN (0.3.11)

`@Children(mappedBy="orderId", type=JoinType.LEFT)` uses LEFT JOIN, preserving
parents without children. `INNER` filters out parents without children (including `find(id)`). Other supported types are `INNER`, `RIGHT` and `FULL`;
the default is `LEFT` to preserve previous entity-loading semantics.

```java
var orders = db.select(ItOrder.class).as("o")
    .leftJoin(ItOrderLine.class,"l")
    .on(WItOrder.itOrder.as("o").id.sameAs(WItOrderLine.itOrderLine.as("l").orderId))
    .fetch();
```

The DSL also supports `join`/`innerJoin`, `rightJoin`, `fullJoin`/`outerJoin`
and `fullOuterJoin`, both directly and with `.on(...)`; `FieldSelect`
projections support the same join types. ON expressions use mapped typed fields.

Explicit JOINs and automatically generated child joins execute as one SQL
statement; root rows from explicit joins are deduplicated before expanding
collections. Sibling child collections use independent `UNION ALL` branches,
not a cartesian product. `LIMIT/OFFSET` over an explicit join is rejected.
RIGHT/FULL can produce unmatched child rows; rooted entity results skip them,
while SQL projections can expose the outer-join result directly.

## SQL dialects (0.3.12)

Mapped CRUD/joins now choose a dialect at BJORM construction. No JDBC driver is
bundled in the core; the consumer supplies the correct JDBC driver and DataSource.

```java
Bjorm db = Bjorm.open(source, BjormOptions.defaults(), SqlDialects.MYSQL,
                      Product_BjormMapper.INSTANCE);
```

In Spring Boot 4: set `bjorm.dialect: mysql` (default: `postgresql`).

- **PostgreSQL 17**: UUID native, JSONB, ON CONFLICT upsert and all join types.
- **MySQL 8.4**: store UUIDs in `CHAR(36)`, native JSON and
  `ON DUPLICATE KEY UPDATE` with row aliases.
- `FULL OUTER JOIN` is not available on MySQL; explicitly rejected.
- With `@Version`, MySQL performs a transaction-scoped INSERT-first CAS
  UPDATE; stale versions raise `OptimisticLockException`. Without versioning,
  a PK-equality guard rejects duplicate secondary UNIQUE keys instead of
  updating another entity. Numeric primary-key upsert remains unsupported
  because `AUTO_INCREMENT` may generate a key on UPDATE-to-NULL.
- Compiled `@Query` UUID parameters and scalar UUID results use the active
  dialect (PostgreSQL native UUID, MySQL `CHAR(36)`).
- `@Query` native SQL and manually supplied SQL may be database-specific;
  the dialect does not automatically rewrite arbitrary SQL.
- Extra dialect implementations can implement `SqlDialect`; verify the
  target JDBC driver's binding and SQL semantics using integration tests.

## Spring Boot integration

The optional `bjorm-spring-boot` adapter targets **Spring Boot 4.1.1** (stable) and uses Spring's JDBC transaction-aware DataSource so `@Transactional` works with the same connection. No Spring dependencies are added to `bjorm-core`. Integration is exercised in `bjorm-demo` against PostgreSQL, including commit and rollback. Configure `bjorm.dialect` to select the SQL dialect.

## Inherited entity fields (compile-time)

Entity classes can inherit mapped fields from plain Java superclasses. The BJORM processor walks the hierarchy oldest-first, generates access via public getters/setters, and rejects shadowed property names or duplicate mapped columns. Java records retain their own declared components.

```java
public class BaseEntity {
    @Id private UUID id;
    @Column("created_at") private LocalDateTime createdAt;
    // public getters and setters
}
@Table("patients")
public class Patient extends BaseEntity {
    private String name;
    public Patient() {}
    // public getters and setters
}
// db.insert(new Patient()) automatically creates UUID v7 and binds inherited properties.
```

Without `@CreatedAt` or `@UpdatedAt`, the framework does not infer or
change audit fields. With those annotations the generated lifecycle
rules documented above apply; authenticated-user audit attribution
remains the responsibility of the domain/service layer.

## Typed correlated subqueries

`SqlSubqueries` composes prepared, type-checked predicates without interpolating
table names or end-user SQL. Pass a **compile-time mapper**, a validated alias
and a `SqlPredicate` made from generated `Field<T>` values:

```java
SqlPredicate linked = WItInvoice.itInvoice.as("i").customerId
    .sameAs(WItUser.itUser.as("u").id)
    .and(WItInvoice.itInvoice.as("i").reference.eq("INV-42"));

List<ItUser> customers = db.select(ItUser.class).as("u")
    .where(SqlSubqueries.exists(ItInvoice_BjormMapper.INSTANCE, "i", linked))
    .fetch();

// Also available: SqlSubqueries.notExists(...), and
// SqlSubqueries.in(WItUser.itUser.as("u").id, ItInvoice_BjormMapper.INSTANCE,
//                  "i", WItInvoice.itInvoice.as("i").customerId, filter).
```

Aliases and table identifiers are strictly validated; `SqlSubqueries`
rejects statically qualified tables, so they cannot bypass tenant-required
schema/catalog routing through this DSL. Subquery values remain positional
JDBC parameters, including on MySQL (UUID string binding). Use distinct aliases
and an explicit root alias when writing correlated predicates. The queried
table must exist in the current authorized database; this DSL does not
perform joins across databases or open additional connections.

## Custom JDBC value converters (opt-in)

A `@Converted` property maps one immutable domain value into one JDBC
column without runtime entity reflection, JPA, Hibernate, or a Jackson
dependency. Implement a public, thread-safe `JdbcColumnConverter<T>`
with `write(T)` and `read(ResultSet, int)`, then annotate a record
component or POJO field:

```java
public record MoneyValue(BigDecimal amount) {}

public final class MoneyValueConverter implements JdbcColumnConverter<MoneyValue> {
    public Object write(MoneyValue value) { return value.amount(); }
    public MoneyValue read(ResultSet rs, int column) throws SQLException {
        BigDecimal amount = rs.getBigDecimal(column);
        return amount == null ? null : new MoneyValue(amount);
    }
}

@Table("invoice_lines")
public record InvoiceLine(@Id UUID id,
    @Converted(MoneyValueConverter.class) MoneyValue unitPrice, String label) {}
```

The annotation processor generates direct converter calls for INSERT/UPDATE,
SELECT, projections, `updateBy`, and type-safe predicates (`eq`, `in`,
`between`, etc.). Java compilation rejects incompatible converter generic
types and inaccessible constructors. IDs, versions, auditing fields, JSON
and primitive fields cannot be converted. Use an immutable value object:
`insertDetached`/`upsertDetached` on POJOs or records containing custom
converted fields are deliberately rejected until a safe snapshot contract
exists, even when the containing entity is an immutable record. Arbitrary
converter implementations may mutate nested value objects. A converter must be stateless/thread-safe because the generated
mapper retains a shared converter instance. Native `@Query` parameters
need explicit JDBC values; they are not automatically associated with a
particular entity converter.

## Dialect-aware JSON/JSONB predicates

`SqlJsonPredicates.contains` supports PostgreSQL `jsonb @> CAST(? AS jsonb)`
and MySQL `JSON_CONTAINS(column, CAST(? AS JSON))`. Use the current BJORM
dialect and a generated mapped `Field`:

```java
SqlPredicate filter = SqlJsonPredicates.contains(
    WItDocument.itDocument.payload, db.dialect(), "{\"published\":true}");
SqlPredicate matching = SqlJsonPredicates.textEquals(
    WItDocument.itDocument.payload, db.dialect(), List.of("meta", "status"), "ready");
```

`textEquals` binds each PostgreSQL `jsonb_extract_path_text` key
as a parameter; MySQL binds a constructed, strictly validated
`JSON_EXTRACT` object path as a single parameter. Only simple object keys
(maximum 16 segments) are supported, not arbitrary user JSONPath syntax.
Values and paths are never concatenated into SQL. SQL NULL and JSON null
are not treated as equal to a non-null expected text; use separate SQL null
predicates when that distinction matters. Always index frequent JSON
predicates for the target database; this feature does not silently generate
schema DDL or claim equivalent index plans across dialects.

## Typed JSON (no Jackson dependency in core)

`@Json String` still binds the text directly. For a domain object, list or map, supply a codec whose parameter exactly matches the Java property type:

```java
public final class IntListCodec implements JsonCodec<List<Integer>> {
    public String encode(List<Integer> value) { /* use your JSON serializer */ return "..."; }
    public List<Integer> decode(String json) { /* use your JSON parser */ return List.of(); }
}

@Table("documents")
public record Document(@Id UUID id, @Json(codec = IntListCodec.class) List<Integer> scores) {}
```

In production, implement codecs using your application's Jackson ObjectMapper (or another serializer). The generated mapper keeps one codec instance and calls it on a non-null value; null columns remain SQL NULL. Use thread-safe, stateless codecs because a generated mapper is shared across threads. SQL uses `CAST(? AS jsonb)` on PostgreSQL and `CAST(? AS JSON)` on MySQL. No reflective entity conversion is added to BJORM's hot path.

## GraalVM Native Image (Java 25)

The annotation processor emits narrow constructor reachability metadata for generated mapper SPI providers alongside the existing service index. Explicit mapper registration remains supported; no reflection is added to row mapping. Use a clean build when changing entity definitions. The native CI compiles and executes the JDBC integration suites with disposable PostgreSQL and MySQL databases. Run `bash scripts/verify-native.sh postgres` or `bash scripts/verify-native.sh mysql` with the corresponding test database environment variables and GraalVM 25 installed. Do not point integration tests at production databases.

Spring applications must also activate Spring Boot's native profile and validate their own dynamic libraries, JSON bindings and startup configuration; BJORM metadata does not cover arbitrary application classes or drivers.

## Quarkus (optional adapter)

Add `com.github.rfdetoni.bjorm:bjorm-quarkus:0.3.19-SNAPSHOT` to a Quarkus
4.0.2.1 application using Java 25, plus the corresponding `quarkus-jdbc-*`
JDBC driver extension. The adapter uses CDI, Agroal and Narayana; it does
not depend on Spring, JPA or Hibernate and leaves the core unchanged.

Configure the default JDBC datasource and transaction integration:

```properties
quarkus.datasource.db-kind=postgresql
quarkus.datasource.jdbc.transactions=enabled
bjorm.dialect=postgresql
bjorm.jdbc.query-timeout-seconds=30
bjorm.jdbc.max-buffered-rows=100000
bjorm.jdbc.fetch-size=128
bjorm.jdbc.batch-size=256
bjorm.tenant.required=false
```

Inject `Bjorm` with `@Inject`. Register generated stateless mappers as
`@Produces @Singleton EntityMapper<MyEntity>` for explicit registration,
particularly in a native image; if none are present BJORM uses its existing
ServiceLoader discovery. A custom CDI `@Produces @Singleton Bjorm` bean can
replace the adapter's default bean for named datasources or dedicated tenant
pools.

With `jakarta.transaction.Transactional`, Agroal borrows the enlisted
connection and Narayana owns commit/rollback. BJORM's internal multi-statement
methods join that transaction; do not call explicit `db.tx` or `db.txResult`
inside it. Outside JTA those methods can own the local JDBC transaction as
usual. The default producer rejects disabled JDBC transaction integration. Keep
`quarkus.datasource.jdbc.transactions=enabled` (or `xa` when required), and let failures
propagate through the transactional boundary (or mark it rollback-only if
handled). Do not share a JTA transaction between different tenant scopes or
mix tenant operations and unscoped/admin operations on one datasource.

For PostgreSQL schema multitenancy, set `bjorm.tenant.required=true` and use
`db.forTenant(authorizedSchema)` only after server-side tenant authorization.
The core rejects unscoped access, fixed-schema mappers and arbitrary tenant
native SQL by default; `SET LOCAL search_path` is transaction-scoped. Use
least-privileged roles or separate tenant pools where stronger database-level
isolation is necessary. The adapter is not an IAM or tenant registry.

Run `mvn -pl bjorm-quarkus -am test` for CDI and JTA tests (H2 by default).
Set `BJORM_TEST_JDBC_URL`, `BJORM_TEST_USER`, `BJORM_TEST_PASSWORD` to a disposable
PostgreSQL database for the same tests plus real schema/connection-reuse checks.
