# springboard-jpa

Opt-in persistence on Postgres: Spring Data JPA, the Postgres driver, Flyway, `BaseJpaEntity<ID>`, optional reader/writer routing, and Hibernate/HikariCP defaults.

```xml
<dependency>
  <groupId>com.springboard</groupId>
  <artifactId>springboard-jpa</artifactId>
</dependency>
```

```yaml
spring:
  datasource:
    url: jdbc:postgresql://db:5432/wallet?reWriteBatchedInserts=true
    username: wallet
    password: ${DB_PASSWORD}
```

`reWriteBatchedInserts=true` lets the driver send a JDBC batch of inserts as multi-row `INSERT`s. It's not set for you, because it's part of the URL each service owns.

## `BaseJpaEntity<ID>` — `com.springboard.jpa.domain`

A `@MappedSuperclass` whose fields match `BaseDto` one to one, so a `BaseMapper` needs no mapping config:

| Field | Column | Filled by |
|---|---|---|
| `id` | `id` | Postgres identity (`GenerationType.IDENTITY`) |
| `createdAt` | `created_at` | Hibernate on insert (`@CreationTimestamp`), never updated |
| `updatedAt` | `updated_at` | Hibernate on every update (`@UpdateTimestamp`) |
| `version` | `version` | `@Version`: starts at 0, bumped per update; a stale update throws `OptimisticLockException` |

```java
@Entity
@Table(name = "wallet")
@Getter @Setter @SuperBuilder @NoArgsConstructor
public class WalletEntity extends BaseJpaEntity<Long> {
    @Column(name = "user_id", nullable = false) private Long userId;
    @Column(nullable = false) private Long balance;
}
```

The matching migration. The column defaults matter for rows written outside JPA (bulk inserts, below):

```sql
CREATE TABLE wallet (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id    BIGINT      NOT NULL,
    balance    BIGINT      NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    version    INTEGER     NOT NULL DEFAULT 0
);
```

Use `BaseJpaEntity<Integer>` with an `INTEGER` identity for small tables. There's no `equals`/`hashCode`: an entity's id is null until it's saved, so equality by object identity is the safe default.

## Single-row writes in the Dao

Map after `saveAndFlush`, not `save`, when the call can run inside a transaction:

```java
public WalletDto save(WalletDto wallet) {
    return walletMapper.fromEntity(walletJpaRepository.saveAndFlush(walletMapper.toEntity(wallet)));
}
```

Hibernate bumps `version` and sets `updatedAt` at flush. Inside a service transaction, a plain `save` doesn't flush until commit, so the DTO you map would carry the old version and timestamp. A full Dao is in [example-service.md](example-service.md).

`saveAndFlush` is for one row per call. Don't call it in a loop: each flush dirty-checks every entity the transaction has loaded so far, so n rows cost about n²/2 checks. For many rows use `saveAll` (one flush) for updates, or the JDBC bulk path below for inserts.

## Bulk writes: JDBC, not JPA

Hibernate can't batch inserts with identity ids: it needs each generated id back before it can move on. So JPA is for single-row writes and reads, and bulk inserts go through JDBC, which Spring Boot auto-configures (`JdbcTemplate`, `JdbcClient`). Like every repository call, it lives in the Dao:

```java
@Repository
@RequiredArgsConstructor
public class WalletDao {
    private final WalletJpaRepository walletJpaRepository;
    private final WalletMapper walletMapper;
    private final JdbcTemplate jdbcTemplate;

    public void insertAll(List<WalletDto> wallets) {
        jdbcTemplate.batchUpdate("INSERT INTO wallet (user_id, balance) VALUES (?, ?)",
                wallets, 500, (ps, w) -> { ps.setLong(1, w.getUserId()); ps.setLong(2, w.getBalance()); });
    }
}
```

- Leave out `id`, `created_at`, `updated_at` and `version`: the column defaults fill them.
- Ids aren't returned. If the caller needs them, use `INSERT ... RETURNING id` or a natural key.
- Bulk updates do bypass `@Version`. Write `version = version + 1, updated_at = now()` in the SQL if other writers rely on them.
- JPA's `saveAll` still works, but it sends one insert per row.

## Reader/writer routing — `com.springboard.jpa.datasource`

Off by default. Setting a reader URL turns it on; a blank one (`url: ${DB_READER_URL:}` with the variable unset) leaves it off:

```yaml
springboard:
  datasource:
    reader:
      url: jdbc:postgresql://db-replica:5432/wallet?reWriteBatchedInserts=true
      # username / password: default to spring.datasource.*
      # hikari.*: defaults to spring.datasource.hikari.*; e.g. hikari.maximum-pool-size: 30
```

- `@Transactional(readOnly = true)` work gets a reader connection. Everything else, including Flyway, gets the writer.
- The writer pool is built as Spring Boot would build it: from a `JdbcConnectionDetails` bean if there is one (Testcontainers `@ServiceConnection`, Docker Compose support), otherwise from `spring.datasource.*`, plus `spring.datasource.hikari.*`.
- The reader pool gets every `spring.datasource.hikari.*` setting the writer has (auto-commit, transaction isolation, schema, connection init SQL, credentials provider, timeouts, pool size, driver properties), then `springboard.datasource.reader.hikari.*` on top; credentials and driver default to the writer's. It is named `reader` in Hikari metrics.
- The reader pool starts at application startup, so a wrong URL or password shows up in the startup log rather than on the first read. If the reader is unreachable then, the app still starts and logs a WARN (`Reader database unreachable at startup`); the pool keeps retrying in the background and reads fail until the reader is reachable.
- A service that declares its own `DataSource` bean turns routing off.
- **Health:** `/actuator/health` shows `db.writer` and `db.reader`, each probed once. An unreachable reader reports `UNKNOWN` (with the error and its impact in the details), which Spring Boot ranks below `UP`, so a replica outage never turns the app DOWN or takes it out of a load balancer; the writer being down still does. Pool gauges (`jdbc.connections.*`) are reported once per pool, `name=writer` and `name=reader`.
- **Statement timeout:** reader connections cancel any statement after 25 s (`options=-c statement_timeout=25s`), under the 30 s socket timeout, so a slow read stops on the replica too instead of running on after the app has given up. A read that needs longer runs in a read-write transaction (writer), or raises `springboard.datasource.reader.hikari.data-source-properties.options`. If the writer sets `data-source-properties.options` (e.g. a `search_path`), repeat it in the reader's value: the reader's default replaces it.
- **Spring Data's own read methods (`findById`, `findAll`, `count`, …) are `readOnly` transactions.** Called outside a service transaction, they read the replica. To read your own write before the replica catches up, call them inside a read-write `@Transactional` service method.
- How it works: an `AbstractRoutingDataSource` keyed on the transaction's read-only flag, behind a `LazyConnectionDataSourceProxy` that defers fetching the physical connection until the first statement, when the flag is known.

### Environments without a replica

Leave the reader URL unset there (a QA database with no replica, say). Routing is then off, Spring Boot builds its usual single pool, and every query, `readOnly` or not, runs on the primary. Nothing in the code changes. `@Transactional(readOnly = true)` keeps its meaning: Hibernate doesn't flush, and the transaction runs read-only on the primary, so a write in it is rejected (`cannot execute … in a read-only transaction`) just as a replica would reject it.

- One `application.yaml` can serve both kinds of environment: `url: ${DB_READER_URL:}` turns routing on where `DB_READER_URL` is set and leaves it off where it isn't, because a blank reader URL counts as unset. A profile file (`application-prod.yaml`) or the `SPRINGBOARD_DATASOURCE_READER_URL` environment variable works too.
- Don't point the reader URL at the primary to "keep the config the same": it works, but opens a second pool against the same database.

### AWS Aurora and RDS

An Aurora cluster has two endpoints. The writer goes in `spring.datasource.url`, the reader in `springboard.datasource.reader.url`:

| Endpoint | Host | Use |
|---|---|---|
| Cluster (writer) | `<cluster>.cluster-<id>.<region>.rds.amazonaws.com` | `spring.datasource.url` |
| Reader | `<cluster>.cluster-ro-<id>.<region>.rds.amazonaws.com` | `springboard.datasource.reader.url` |

```yaml
# application-prod.yaml
spring:
  datasource:
    url: jdbc:postgresql://wallet.cluster-c1a2b3.us-east-1.rds.amazonaws.com:5432/wallet?reWriteBatchedInserts=true
    username: wallet
    password: ${DB_PASSWORD}
springboard:
  datasource:
    reader:
      url: jdbc:postgresql://wallet.cluster-ro-c1a2b3.us-east-1.rds.amazonaws.com:5432/wallet?reWriteBatchedInserts=true
      # username / password: the same cluster users, so they default to spring.datasource.*
```

- Use the two cluster endpoints, not instance endpoints (`<instance>.<id>.<region>…`). An instance endpoint stays on one instance, so after a failover it points at the wrong one; the cluster endpoints follow the roles.
- The reader endpoint spreads **connections**, not queries: it's DNS that answers with one replica per lookup. Each pooled connection stays on the replica it opened against until `max-lifetime` (30 min) retires it, so a newly added replica takes traffic gradually.
- The JVM caches DNS answers for 30 s by default (`networkaddress.cache.ttl`). Leave it there or lower, or a new connection may go to an instance that has changed role.
- An Aurora cluster with no replicas sends its reader endpoint to the writer, so the same config also works on a single-instance QA cluster (at the cost of a second pool against the same instance).
- RDS Postgres (not Aurora) has no reader endpoint: each read replica has its own. With one replica, use its endpoint as the reader URL; with several, put RDS Proxy (which has a read-only endpoint) or your own DNS in front of them.

### When the reader is unavailable

Measured in `SpringboardJpaReaderOutageIntegrationTest`, with the reader's `connection-timeout` at 2 s and its socket timeout at 3 s:

- **There's no fallback to the writer.** Read-only transactions fail and everything else carries on: writes, read-write transactions, and statements outside a transaction.
- **The error comes from the first statement**, not from the start of the transaction, because the connection is fetched lazily. It's a `DataAccessException`; the subtype depends on how the connection died (`DataAccessResourceFailureException`, or `JpaSystemException` when Postgres sends its shutdown notice first), so catch `DataAccessException`.
- **Reader stopped (connection refused):** a connection used in the last 500 ms is handed out without a check and fails at once (I/O error). After that, reads wait out the reader's `connection-timeout` (Hikari's default is 30 s) and then fail.
- **Reader hung (accepts TCP, never answers):** an idle connection fails Hikari's validation after `validation-timeout` (5 s), then the read waits out `connection-timeout`. A statement on a connection already in use fails after the reader's socket timeout (30 s by default; pgjdbc alone would wait forever). Change it with `springboard.datasource.reader.hikari.data-source-properties.socketTimeout`, or with `socketTimeout=` on the reader URL, which takes precedence.
- **Reader down at startup:** the app starts with a WARN; reads fail as above until the reader is reachable.
- Once the reader is back, reads recover without a restart.

## Defaults

All set at lowest precedence; a service's own config wins.

| Property | Default | Why |
|---|---|---|
| `spring.jpa.open-in-view` | `false` | Never hold a connection while the response is written |
| `spring.jpa.hibernate.ddl-auto` | `validate` | Flyway owns the schema; Hibernate only checks it |
| `spring.jpa.properties.hibernate.jdbc.time_zone` | `UTC` | Timestamps stored in UTC |
| `spring.jpa.properties.hibernate.jdbc.batch_size` | `50` | Batches updates (and inserts of non-identity entities) |
| `spring.jpa.properties.hibernate.order_inserts` / `order_updates` | `true` | Groups statements so they batch |
| `spring.jpa.properties.hibernate.default_batch_fetch_size` | `16` | Loads lazy associations in batches, against N+1 |
| `spring.datasource.hikari.keepalive-time` | `120000` | Keeps idle connections alive through NAT/LB timeouts |
| `springboard.datasource.reader.hikari.data-source-properties.socketTimeout` | `30` (seconds) | Caps a statement waiting on a hung replica. Reader only: the writer has no socket timeout, so long migrations and batch writes aren't cut off |
| `springboard.datasource.reader.hikari.data-source-properties.options` | `-c statement_timeout=25s` | The replica cancels a statement before the socket timeout gives up on it. Reader only |
| `management.metrics.distribution.percentiles-histogram.hikaricp.connections.acquire` / `.usage` | `true` | p95/p99 of pool wait and hold time |

Pool sizes aren't defaulted: set `spring.datasource.hikari.maximum-pool-size` per environment. Hikari leak detection is off: it captures a stack trace on every connection borrow and warns falsely on migrations and batch writes. Turn it on in one environment while hunting a leak (`spring.datasource.hikari.leak-detection-threshold: 60000`).

## Migrations

Flyway runs `classpath:db/migration/V<n>__<desc>.sql` on startup, against the writer. Never edit an applied migration. Index changes follow the rules in the coding principles (`CREATE INDEX CONCURRENTLY` in a non-transactional migration).

## Testing

- `SpringboardJpaIntegrationTest` runs Postgres with Testcontainers (`@Testcontainers(disabledWithoutDocker = true)`), so it is skipped on a machine without Docker. Its "reader" is a second database in the same container, which shows where each statement was routed. It covers routing, propagation, concurrency, `BaseJpaEntity`, optimistic locking, rollback and bulk inserts.
- `SpringboardJpaReaderOutageIntegrationTest` runs the writer and the reader in separate containers, then pauses (hung) or stops (refused) the reader. It checks the outage behaviour described above, and that reads recover.
- `SpringboardJpaLocalStackIntegrationTest` runs against a real primary and a streaming-replication standby, using `pg_is_in_recovery()` to show where each statement ran. It covers replication lag, writes rejected on the standby, and Flyway changes reaching the standby. It is off unless `-Dspringboard.it.local-stack=true` is set. The defaults match the local Docker stack (primary `localhost:5432`, replica `localhost:5433`, user/password `springboard`); override them with `-Dspringboard.it.postgres.writer-url`, `…reader-url`, `…username`, `…password`. Its tables live in the `springboard_jpa_it` schema.

Services can use Testcontainers with `spring-boot-testcontainers` and `testcontainers-postgresql`, which the Spring Boot BOM manages. `@ServiceConnection` covers the writer and Flyway. If `application.yaml` sets a reader URL, override it in the test (for example to the container's own URL), or reads go to the configured replica. [example-service.md](example-service.md) has a complete test.

