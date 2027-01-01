# Decisions

Why springboard is built the way it is. Each entry records the decision, the alternatives weighed and the rationale, so a later developer (or their Claude) can see why before changing it.

**Rules**

- Append only. New entries go at the bottom with the next number and today's date.
- Never rewrite an old entry. To reverse a decision, add a new entry that says "Supersedes D-xxx" and set the old one's status to `Superseded by D-yyy`.
- Don't deviate from an `Accepted` decision without a new entry agreed with the owner.

---

## D-001 · 2026-12-21 · Services declare only the springboard parent
**Status:** Accepted

- **Decision:** A service's pom needs only `<parent>com.skillz.boot:springboard</parent>` with `<relativePath/>`. `springboard-core` reaches it through the parent's `<dependencies>`.
- **Alternatives:** (a) Parent plus an explicit `springboard-core` dependency in every service, as in the previous framework. (b) A BOM imported in `<dependencyManagement>` with no parent.
- **Rationale:** One block of setup, and a service can't forget core. A BOM can't carry plugins, the enforcer or the test stack; a parent can.

## D-002 · 2026-12-21 · Code lives in modules, not the root `src/`
**Status:** Accepted

- **Decision:** The root `springboard` pom is `packaging=pom` with no code; code lives in `core/`, `web/` and later modules.
- **Alternatives:** Put core's code directly under the root `src/`.
- **Rationale:** A POM used as `<parent>` must be `packaging=pom`, and pom packaging never compiles `src/`.

## D-003 · 2026-12-21 · `springboard-build` as the shared parent
**Status:** Accepted

- **Decision:** Version pins, depMgmt, plugins, enforcer and the test stack live in `build/pom.xml` (`springboard-build`). The root and every module parent on it.
- **Alternatives:** Keep everything in the root pom and have modules parent on the root.
- **Rationale:** The root depends on `springboard-core`; if `core` also inherited from the root, Maven would report a cycle.

## D-004 · 2026-12-21 · Optional infrastructure as separate modules
**Status:** Accepted

- **Decision:** Kafka, Redis (Redisson), Postgres/JPA, MongoDB and the HTTP client are each an opt-in module (`springboard-<name>`) that a service adds as a version-less dependency. The always-on stack (Log4j 2, actuator + Micrometer, validation, Jackson, Lombok, MapStruct, Guava, Apache Commons, MDC) stays in core.
- **Alternatives:** (a) Everything in core, enforced on every service (the previous framework). (b) One jar with `<optional>` dependencies activated by `@ConditionalOnClass`.
- **Rationale:** Services stop carrying drivers and auto-configuration they don't use. One dependency brings the right libraries and exclusions together, activation doesn't hinge on class-presence conditions being exactly right, and modules can't reach into each other.

## D-005 · 2026-12-21 · Web is its own module
**Status:** Accepted

- **Decision:** Spring MVC, Jetty, springdoc, `RequestContext`, the request filter, the error envelope and projections live in `springboard-web`.
- **Alternatives:** Keep the web stack in core.
- **Rationale:** Workers and consumers that serve no HTTP don't carry a servlet container, Spring MVC and Swagger.

## D-006 · 2026-12-21 · Jetty only
**Status:** Accepted

- **Decision:** Jetty is the servlet container. Tomcat starters and `tomcat-embed-core`/`-websocket` are excluded and banned by the enforcer.
- **Alternatives:** Tomcat (Boot's default); Undertow.
- **Rationale:** Fleet standard chosen by the owner; one container to tune and patch.

## D-007 · 2026-12-21 · Log4j 2 async; Logback banned
**Status:** Accepted

- **Decision:** Log4j 2 with `AsyncLoggerContextSelector` (LMAX Disruptor), ECS JSON on the `prod`/`dev` profiles. Every starter excludes `spring-boot-starter-logging`; the enforcer bans Logback. The async ring buffer holds 64K events; when it is full, INFO and below are discarded (`log4j2.asyncQueueFullPolicy=Discard`, `log4j2.discardThreshold=INFO`). WARN and ERROR are not guaranteed either (corrected 2026-12-27): the first one waits for a slot, then Log4j 2.26 reads the buffer as over capacity and discards every level until it drains; with stdout blocked, 58–90% of WARN lines were lost in measurement.
- **Alternatives:** Logback (Boot's default). For a full buffer: block every logging thread (Log4j's default), or discard every level.
- **Rationale:** Throughput and garbage-free logging; one config fleet-wide. The enforcer catches a missed exclusion, because Maven honours an exclusion only on the dependency that wins resolution. `log4j2.enable.threadlocals=true` silently shrinks Log4j's default buffer to 4096 slots, and the default policy blocks when it's full, so a burst or a slow stdout stalled request threads; 64K slots absorb bursts (about 6 s of buffer at 10k lines/s). Each slot keeps its reusable message buffers once used, so the buffer's heap grows from about 14 MB to about 40 MB; 256K slots measured about 150 MB, so it was cut to 64K on 2026-12-26 (second performance review). If even that fills, routine lines go first, but a sustained stall loses errors too: the policy protects request latency, and only a stdout that keeps up protects the errors. Per-event console flushing stays: Log4j 2.26's `ConsoleAppender` hard-codes it and ignores `immediateFlush`.

## D-008 · 2026-12-21 · Test stack inherited at test scope
**Status:** Accepted

- **Decision:** `spring-boot-starter-test` (Logback excluded) is in `springboard-build`'s `<dependencies>` at `test` scope.
- **Alternatives:** Each service declares its own test dependencies.
- **Rationale:** No per-service boilerplate; JUnit and Mockito never reach the production classpath.

## D-009 · 2026-12-21 · Explicit `@Bean` auto-configuration, no component scan
**Status:** Accepted

- **Decision:** Each module declares beans in `@AutoConfiguration` classes listed in `AutoConfiguration.imports`. No `@ComponentScan`; no `@Component` on library classes.
- **Alternatives:** A blanket `@ComponentScan` of the springboard package in one configuration class (the previous framework).
- **Rationale:** All modules share the `com.skillz.boot.springboard` root, so a scan from one would pick up every other module's classes and bypass their conditions. Explicit beans also allow `@ConditionalOnMissingBean` overrides.

## D-010 · 2026-12-21 · `SkillzException` carries its HTTP status
**Status:** Accepted

- **Decision:** Every intentional exception extends `SkillzException`, which carries an `ErrorCode` and the HTTP status. `GlobalExceptionInterceptor` has one handler for all of them.
- **Alternatives:** One `@ExceptionHandler` per exception type in the global handler (the previous framework).
- **Rationale:** A new status or a new module's exception needs a subclass, not a change to springboard-web (open/closed).

## D-011 · 2026-12-21 · Spring MVC errors keep their own status
**Status:** Accepted

- **Decision:** Unknown path (404), wrong method (405), unsupported media type (415) and malformed JSON (400) return their status in the standard envelope. Only unexpected exceptions return 500.
- **Alternatives:** Map everything unrecognised to 500 (the previous framework).
- **Rationale:** Client mistakes reported as 500 hide real failures on dashboards and alerts.

## D-012 · 2026-12-21 · Jackson 3 throughout
**Status:** Accepted

- **Decision:** `tools.jackson.*` types; annotations stay `com.fasterxml.jackson.annotation.*`. `com.fasterxml.jackson.core:jackson-databind` is never added.
- **Alternatives:** Stay on Jackson 2, or mix both (the previous framework).
- **Rationale:** Spring Boot 4's default. Mixing meant two configurations and two failure modes. Consequence: keys serialize alphabetically, so tests compare JSON trees, not strings.

## D-013 · 2026-12-21 · MDC decorator on both scheduler types
**Status:** Accepted

- **Decision:** `MdcSchedulingTaskDecorator` is applied to `SimpleAsyncTaskScheduler` and `ThreadPoolTaskScheduler`, composed with every `TaskDecorator` bean (springboard's goes innermost).
- **Alternatives:** Decorate only `ThreadPoolTaskScheduler` (the previous framework). Set springboard's decorator alone on the scheduler.
- **Rationale:** With `spring.threads.virtual.enabled=true`, Boot uses `SimpleAsyncTaskScheduler`; decorating only the pool left scheduled jobs without a request id. A scheduler customizer runs after Boot has set the decorator from the `TaskDecorator` beans, so setting ours alone silently dropped a service's tracing or security decorator on every `@Scheduled` job. Ours goes innermost because `MdcTaskDecorator` restores the MDC captured at scheduling time, which is empty, and would wipe the request id.

## D-014 · 2026-12-21 · `Response<T>` is deserializable
**Status:** Accepted

- **Decision:** `Response<T>` has a no-arg constructor.
- **Alternatives:** Builder-only, as inherited.
- **Rationale:** Without it a service can't deserialize another service's response. Found by the round-trip test.

## D-015 · 2026-12-21 · Projection filter via a mix-in on the HTTP mapper only
**Status:** Accepted

- **Decision:** The projection filter attaches to `BaseDto` through a Jackson mix-in registered on Spring MVC's mapper.
- **Alternatives:** `@JsonFilter` directly on `BaseDto`.
- **Rationale:** An annotation on `BaseDto` would make every other mapper (`DefaultObjectMapper`, Kafka, Redis) fail or need its own filter provider.

## D-016 · 2026-12-21 · Client IP from RFC 7239 `Forwarded`
**Status:** Accepted — revisit when the Skillz edge is known

- **Decision:** `RequestContext.ipAddress` comes from `Forwarded: for=`, else the transport address. `X-Forwarded-For` is ignored.
- **Alternatives:** Leftmost or rightmost `X-Forwarded-For` entry.
- **Rationale:** Behind a load balancer `X-Forwarded-For` can carry an internal hop or a spoofed value. Revisit if the Skillz edge sets a different trusted header.

## D-017 · 2026-12-21 · Identity- and money-specific pieces of the previous framework not carried over
**Status:** Accepted · money half superseded by D-026

- **Decision:** No token-type header or principal types, and no currency-conversion helpers, in the foundation.
- **Alternatives:** Port them as-is.
- **Rationale:** The token claims belonged to the previous identity service and Skillz's aren't defined yet; money helpers aren't foundation. Each comes back with its own entry when needed.

## D-018 · 2026-12-21 · Claude guidance as project skills plus docs
**Status:** Accepted

- **Decision:** Task-shaped guidance (coding principles, service conventions, wiring, new-module checklist) lives in `.claude/skills/<name>/SKILL.md`. Reference material lives in `artifacts/`, which the wiring skill points to. CLAUDE.md stays short and routes to both.
- **Alternatives:** Everything inlined in CLAUDE.md; everything in `artifacts/` only.
- **Rationale:** Skills load automatically when a task matches and cost nothing otherwise; docs stay readable by people. README and CLAUDE.md stay short.

## D-019 · 2026-12-21 · Resilience dashboards are Grafana over Prometheus only
**Status:** Accepted

- **Decision:** Circuit-breaker, retry and client-call visibility comes from metrics exported to Prometheus and a Grafana dashboard shipped as JSON in this repo. No in-app dashboard.
- **Alternatives:** Hystrix dashboard; an in-app UI served by springboard-web.
- **Rationale:** The Hystrix dashboard is retired. Prometheus and Grafana are already the metrics stack, so one place shows breakers alongside every other metric, and services ship no extra UI or endpoint.

## D-020 · 2026-12-21 · Outbox: store contract in core, stores in jpa and mongo, relay in kafka
**Status:** Accepted

- **Decision:** Kafka publishing supports two modes per call: direct (fire and forget) and transactional outbox. Core holds the `OutboxStore` contract and the outbox event type. `springboard-jpa` provides a Postgres store (table; rows claimed with `FOR UPDATE SKIP LOCKED`), `springboard-mongo` a Mongo store (collection; events claimed with `findAndModify`). `springboard-kafka` holds the relay, which publishes from whichever store the service has. Everything is opt-in; a service that doesn't use the outbox carries no table, collection or relay.
- **Alternatives:** (a) A separate `springboard-kafka-outbox` module depending on both kafka and jpa. (b) Outbox only for Postgres services.
- **Rationale:** Services on MongoDB need the outbox too, and (a) would tie it to JPA and break "modules depend on core only". Putting the contract in core keeps that rule: each module depends on core alone, and the store is a strategy picked by which persistence module the service uses. Mongo stores need a replica set (or sharded cluster) for multi-document transactions.

## D-021 · 2026-12-21 · gRPC through Spring gRPC, unary calls only
**Status:** Accepted

- **Decision:** `springboard-grpc` builds on the Spring gRPC project (Boot auto-configuration over grpc-java) for server and client. springboard adds the interceptors for `CustomHeaders`/MDC metadata, `SkillzException` ↔ gRPC status mapping, and defaults. Request/response (unary) calls only for now.
- **Alternatives:** grpc-java wired by hand (our own server lifecycle, channels, metrics, health and version pins); supporting streaming from the start.
- **Rationale:** Matches how `springboard-web` sits on Spring Boot: far less code to own, Micrometer metrics and health included, versions managed with Spring. No service needs streaming yet. Check that the Spring gRPC release supports Spring Boot 4.2 before starting; if it doesn't, revisit with a new entry.

## D-022 · 2026-12-21 · Virtual threads on by default
**Status:** Accepted

- **Decision:** `SpringboardCoreDefaultsEnvironmentPostProcessor` sets `spring.threads.virtual.enabled=true` at the lowest precedence. Jetty request handling, `@Async` and the `@Scheduled` scheduler run on virtual threads in every service. A service opts out with `false`. `@Async` runs on Spring Boot's own `applicationTaskExecutor`: springboard declares no `Executor` bean, registers `MdcTaskDecorator` as a bean (Boot applies it, composed with any `TaskDecorator` beans a service adds), makes `virtualThreadExecutor` an alias of `applicationTaskExecutor`, and defaults `spring.task.execution.shutdown.await-termination=true` with a 30 s period. springboard-web raises `server.jetty.threads.max` to 10,000 while virtual threads are on (added 2026-12-27).
- **Alternatives:** Leave it to each service's `application.yaml` (the previous framework and the foundation until now). For `@Async`: springboard's own `virtualThreadExecutor` bean, with `spring.task.execution.mode=force` so Boot builds its executor too, or named `taskExecutor` so Spring's `@Async` falls back to it.
- **Rationale:** The parent is meant to be the whole setup; the coding principles already assume virtual threads, and a forgotten property silently put services back on platform-thread pools. Cost: code using `synchronized` around blocking calls, or blocking native calls, can pin carrier threads — use `ReentrantLock` (already a rule). Boot builds `applicationTaskExecutor` only when no `Executor` bean exists; a springboard `Executor` bean switched it off, so with a second executor present (the scheduler `@EnableScheduling` creates) plain `@Async` fell back to a new, unbounded platform thread per call without MDC, MVC async requests ran on platform threads, `spring.task.execution.*` was ignored and in-flight work was dropped at shutdown. `mode=force` would leave two executors with springboard's undrained; `taskExecutor` would keep the settings ignored and MVC async on platform threads. An alias, unlike a second bean, keeps `@Async("virtualThreadExecutor")` working without switching Boot's executor off. On virtual threads `server.jetty.threads.max` is a cap on requests in flight, not a pool, and Boot's 200 throttled I/O-bound work about tenfold (measured: 1.8k vs 18.8k req/s, same heap) while a low cap let its queue grow until the heap ran out; the real limits are the connection pools and outbound clients, which already bound their waits. It stays untouched when a service turns virtual threads off, because then it sizes a platform-thread pool. The cap that protects the heap is on open connections (about 0.11 MB each, measured), but `server.jetty.max-connections` is left to each environment, sized at about 4 per MB of heap as `web.md` describes: a fixed default fits only one heap size, and one derived from the heap at startup was declined in favour of an explicit per-environment value.

## D-023 · 2026-12-26 · Package root `com.springboard`; services parent on `com.springboard.boot:springboard-parent`
**Status:** Accepted · updates the coordinate in D-001 and the package root in D-009's rationale; both decisions otherwise stand

- **Decision:** All springboard modules use the `com.springboard` package root (`com.springboard.<area>`, `com.springboard.web.<area>` in web) instead of `com.skillz.boot.springboard`. The Maven groupId of the modules (`springboard-build`, `springboard-core`, `springboard-web`, …) moves from `com.skillz.boot` to `com.springboard`. The root pom services parent on becomes `com.springboard.boot:springboard-parent` (was `com.skillz.boot:springboard`); opt-in modules are still declared as `com.springboard:springboard-<name>`.
- **Alternatives:** Keep `com.skillz.boot.springboard`, the `com.skillz.boot` groupId and the `springboard` parent artifactId; one groupId (`com.springboard`) for the parent too.
- **Rationale:** Shorter imports in every service, and package and coordinates that name the framework, not the org; `springboard-parent` makes the parent's role explicit in a service pom, as `spring-boot-starter-parent` does. The no-`@ComponentScan` rule still holds: modules still share one root.

## D-024 · 2026-12-26 · Base exception is `SpringboardException`
**Status:** Accepted · renames the class in D-010; the decision otherwise stands

- **Decision:** The base class every intentional exception extends is `com.springboard.exception.SpringboardException` (was `SkillzException`). It carries an `ErrorCode` and the HTTP status. A 4xx doesn't capture a stack trace; a 5xx does. A template that doesn't fit its arguments falls back to `CODE_NAME [args]` instead of throwing.
- **Alternatives:** Keep `SkillzException`; `ServiceException` (reads as the `*Service` layer); `ApplicationException` / `BaseException` (vague). For 4xx traces: capture every trace (Java's default).
- **Rationale:** Matches the `com.springboard` package root and the framework's other names, and clashes with no Spring or JDK type. A 4xx describes the request, not a bug; the web layer logs it at WARN without a trace, so capturing one is pure cost on a path a bot can drive. A formatting failure inside the constructor turned the intended 4xx into a 500 and lost the real error.

## D-025 · 2026-12-26 · Request ids are ULIDs, minted without a lock
**Status:** Accepted

- **Decision:** `IdGenerator.generateId()` (was `generateRandomUUID()`) returns a ULID. The 48-bit timestamp comes from `System.currentTimeMillis()` and the 80 random bits from `ThreadLocalRandom`; `ulid-creator`'s `Ulid` type only encodes them. Ids are not monotonic within a millisecond.
- **Alternatives:** (a) Keep `UUID.randomUUID()` (unsortable, and `SecureRandom` per call). (b) `UlidCreator.getUlid()` / `getMonotonicUlid()` (one `ReentrantLock` shared by every caller, `SecureRandom` by default). (c) Hand-roll the Crockford encoding too.
- **Rationale:** Ids that sort by time make logs and traces easier to follow. Request ids are minted on every request and scheduled run, so a shared lock would serialise virtual threads under load; with `ThreadLocalRandom` there is no shared state. Trace ids need uniqueness, not unpredictability, so a non-secure generator is enough. Reusing the library's `Ulid` keeps encoding, parsing and validation out of springboard's code.

## D-026 · 2026-12-26 · Currency conversion helpers in core, on `BigDecimal`
**Status:** Accepted · supersedes the money half of D-017; the token-type half stands

- **Decision:** `springboard-core` ships `CurrencyUtil` (minor ↔ major units) and `SupportedCurrency`. Major units are `BigDecimal`; minor units are `Long`. `toMinor` rounds half-up and throws on `Long` overflow; `null` converts to `null`. `SupportedCurrency` lists USD only, with fraction digits from ISO 4217; USD is the default.
- **Alternatives:** (a) Port the previous framework's version as is (`Double` major units; USD, INR, JPY). (b) Accept any `java.util.Currency` instead of an enum. (c) Leave money to each service (D-017).
- **Rationale:** Services need the same conversion, and hand-rolled `/ 100.0` drifts. `double` can't hold most decimal amounts exactly, so sums and comparisons of major amounts could be off by a cent; `BigDecimal` can. USD is the only currency in use; the enum grows when a service needs another.

## D-027 · 2026-12-26 · springboard-jpa: identity ids, JDBC for bulk inserts, routing on the read-only flag
**Status:** Accepted

- **Decision:** `BaseJpaEntity<ID>` is a `@MappedSuperclass` with `id` (`GenerationType.IDENTITY`), `createdAt`/`updatedAt` (Hibernate `@CreationTimestamp`/`@UpdateTimestamp`) and `@Version Integer version`, matching `BaseDto`. Bulk inserts go through `JdbcTemplate`/`JdbcClient` in the Dao, relying on column defaults for the base columns. Reader/writer routing is on only when `springboard.datasource.reader.url` is set: an `AbstractRoutingDataSource` keyed on `TransactionSynchronizationManager.isCurrentTransactionReadOnly()`, behind a `LazyConnectionDataSourceProxy`. The reader pool is bound from `spring.datasource.hikari.*` (the writer's settings), then `springboard.datasource.reader.hikari.*`; credentials and driver default to the writer's. It starts at application startup; if the reader is unreachable then, a WARN is logged and the pool starts without a connection, so the app still starts and reads fail until the reader is back. A service's own `DataSource` bean turns routing off. The `db` health contributor is replaced: `writer` and `reader`, each probed once, and an unreachable reader reports `UNKNOWN`, so it never turns the app DOWN. The reader's probe answers within 1 s (it runs on a virtual thread, one at a time, and a caller waits at most 1 s), so a dead replica can't hold `/actuator/health` past a load balancer's probe timeout. Integration tests use Testcontainers, skipped without Docker.
- **Alternatives:** (a) `SEQUENCE` ids with a pooled optimizer, so Hibernate batches inserts itself (one sequence per table, ids allocated in blocks with gaps). (b) Routing on `LazyConnectionDataSourceProxy.setReadOnlyDataSource`, which keys on `Connection.setReadOnly` and depends on how Hibernate hands out connections. (c) A full second set of `spring.datasource.reader.*` properties with no inheritance. (d) Integration tests gated on a system property pointing at an external Postgres. (e) Copy a hand-picked list of settings from the writer pool, or `HikariConfig.copyStateTo`. (f) Start the reader pool lazily on the first read, or fail the startup when the reader is unreachable. (g) Leave Spring Boot's `db` health as is (the reader's DOWN takes the app DOWN), or drop the reader from health.
- **Rationale:** Identity ids are what the previous framework used and need no per-table sequence. The only cost, no Hibernate insert batching, is already covered by the JDBC bulk path, which is faster than JPA batching anyway and gets multi-row inserts with `reWriteBatchedInserts=true`. Keying on the transaction flag routes the same way whatever JPA's connection handling does. Inheriting writer settings keeps the common case (same credentials, same pool shape) to one property. A hand-picked list missed `autoCommit`, isolation, schema, init SQL and the credentials provider (with `auto-commit=false` on the writer, every read-only transaction failed at commit), and `copyStateTo` shares the writer's `Properties` object, so the reader's `socketTimeout` would leak into the writer; binding the same properties gives the reader exactly the writer's configuration. A lazy start hid a wrong URL until the first read in production and made concurrent reads queue behind one lock while the reader was down; failing the startup would let a replica outage block deploys. For the same reason a replica outage must not fail `/actuator/health`, which load balancers probe: (g) would pull every instance from the load balancer and stop writes too, or hide the outage. `UNKNOWN` is the standard status Spring Boot ranks below `UP`. The probe borrows a pool connection, so without the 1 s cap it took the reader's `connection-timeout` (measured 30 s at Hikari's default) to answer, by which time the load balancer's probe had timed out. Testcontainers runs the real database with no setup, and CI can run it.

## D-028 · 2026-12-26 · Pool waits and socket timeouts are short by default
**Status:** Accepted · updated 2026-12-26 after the second performance review (was: reader-only socket timeout, writer none)

- **Decision:** `springboard-jpa` defaults:
  - Connection wait (`connection-timeout`): writer 5 s, reader 2 s. The reader's `validation-timeout` is 1 s.
  - Socket timeout (`data-source-properties.socketTimeout`): writer 300 s, reader 30 s. Reader statements also get `options=-c statement_timeout=25s`.
  - Flyway's connections have no socket timeout (`SpringboardFlywayAutoConfiguration` wraps the migration `DataSource` and sets the network timeout to 0; Hikari restores it on return).
  Services can change any of them, or set `socketTimeout=` on a URL, which takes precedence.
- **Alternatives:** (a) No defaults, documented only. (b) No writer socket timeout (the first version of this decision). (c) A fallback from the reader to the writer when the reader is down. (d) Writer connection wait 3 s or 10 s, reader 1 s.
- **Rationale:** Under virtual threads a request waiting for a connection holds one of Jetty's request slots. At Hikari's 30 s wait, about 7 reads a second on a dead replica filled every slot and stalled writes too (a simulation completed 1,791 of 9,000 writes, against 9,000 with a 2 s reader wait), and during a writer slowdown requests queued past every client timeout. Hikari doesn't cap its idle-connection check at the connection wait, so the reader's 5 s validation default made a read on a hung replica take 5 s; at 1 s it takes 2 s (`SpringboardJpaReaderOutageIntegrationTest`). With pgjdbc's default (no socket timeout), a statement waits forever when the database host vanishes without resetting connections. (b) was chosen first to protect long migrations and batch writes, but it left a blackholed writer hanging statements and the health probe for many minutes. 5 min frees them, and exempting Flyway keeps `CREATE INDEX CONCURRENTLY` safe (`SpringboardJpaSocketTimeoutIntegrationTest`: a 2 s migration runs under a 1 s socket timeout that fails a 2 s statement). (c) would hide replica outages and send replica traffic to the primary; not adopted. A socket timeout only drops the connection: the query keeps running on the replica, so the statement timeout, 5 s shorter, makes the replica cancel it first.

## D-029 · 2026-12-26 · Persistent base classes are named after their store
**Status:** Accepted · renames the class in D-027; the decision otherwise stands

- **Decision:** Each store module ships its own base class, named after the store: `com.springboard.jpa.domain.BaseJpaEntity<ID>` (was `BaseEntity`) and, when `springboard-mongo` is built, `com.springboard.mongo.domain.BaseMongoEntity<ID>`. Both have the Java fields of `BaseDto`: `id`, `createdAt`, `updatedAt`, `version`. `BaseMongoEntity` uses Spring Data's annotations: `@Id` (usually a `String` id), `@CreatedDate` and `@LastModifiedDate` (the module turns on Mongo auditing), and `@Version Integer` for optimistic locking. A service's persistent classes keep the `*Entity` suffix in both stores, and `BaseMapper` in core stays generic over the entity type.
- **Alternatives:** (a) `BaseEntity` in both modules, in different packages. (b) A single base class in core. (c) `BaseDocument` / `*Document` for Mongo.
- **Rationale:** With (a), a service that uses both stores gets two `BaseEntity` classes from auto-import. A JPA entity extending the Mongo base still compiles but loses its JPA mappings, and that only shows up at startup or at runtime. (b) is impossible without putting JPA or Spring Data Mongo annotations, and their dependencies, in core: the two stores need different `@Id`/`@Version` types. (c) would bring a second naming family, and every `*Entity` layering rule would need a Mongo twin. Store names in the base class match the existing `*JpaRepository` / `*MongoRepository` rule.

## D-030 · 2026-12-26 · `BaseMapper.patch` never copies the base fields
**Status:** Accepted

- **Decision:** `patch` ignores `id`, `version`, `createdAt` and `updatedAt`; they keep the loaded row's values. `BaseMapper`'s DTO type is bounded to `BaseDto<?>`, which those ignore rules need. A service that wants the client's `v` checked compares it in its Dao before patching.
- **Alternatives:** Ignore `id` and the timestamps, but throw a 409 when the client's `v` differs from the loaded version.
- **Rationale:** With the base fields copied, a body carrying another `id` turned "load row 5, patch, save" into an update of a different row, and a client-chosen `v` defeated optimistic locking. A version check in the mapper would make every service inherit an HTTP contract (If-Match semantics) that only some want.

## D-031 · 2026-12-26 · Paging inputs are bounded by validation on `BaseRequest`
**Status:** Accepted

- **Decision:** `BaseRequest.offset` (`o`) is `@PositiveOrZero`; `limit` (`l`) is `@Positive @Max(BaseRequest.MAX_LIMIT)`, 100. On a `@Valid` request an out-of-range value is a 400 in the standard envelope. Absent values stay `null` for the service to default.
- **Alternatives:** Clamp silently in the getter, with a configurable maximum.
- **Rationale:** Pagination is mandatory, but without a framework bound `l=1000000` reached the database. A 400 tells the client what is wrong, where clamping returns fewer rows than asked with no signal. A bean-validation bound is fixed at compile time; a service that needs a larger page validates its own request field.

## D-032 · 2026-12-27 · springboard-redis: plain Redisson on a service-declared client, fail-fast defaults
**Status:** Accepted

- **Decision:** `springboard-redis` depends on plain `org.redisson:redisson` (4.9.0, which has Jackson 3 codecs and no compile dependency on jackson-databind 2). springboard never creates a `RedissonClient`. The service declares one as a bean, built with `RedissonClientBuilder`, and every bean in the module (`RedisClient`, `DistributedLockClient`, `RedisPubSubClient`, `RedisStreamClient`, `QueueFactory`) is `@ConditionalOnBean(RedissonClient.class)` and `@ConditionalOnMissingBean`. Other choices:
  - **Builder defaults:** a command times out after 1 s and is retried once after a fixed 500 ms; connecting gets 1 s; 64 pooled connections per node (24 idle).
  - **Codec:** values go through `TypedJsonJackson3Codec` on a copy of `DefaultObjectMapper` with `USE_BIG_DECIMAL_FOR_FLOATS`.
  - **Queue properties:** under `springboard.redis.queue.*`, validated at startup.
  - **Lock failure:** a lock not acquired, or an interrupt before or during the wait, throws `LockAcquireException` (409, `RedisErrorCode.LOCK_ACQUIRE_ERROR`). `unlock` releases even on an interrupted thread.
  - **Executors:** `RedisStreamConsumer` and `Queue` own their executors (virtual threads for loops and jobs, a few named platform threads for scheduling and event dispatch) instead of using `Promise.runAsync`.
  - **Tests:** integration tests run Redis in Testcontainers.
- **Alternatives:** (a) Redisson's Spring Boot starter, or Spring Data Redis on Lettuce, configured from `spring.data.redis.*`. (b) springboard creates the client from its own properties. (c) The previous framework's defaults: 3 s timeout, 3 retries at 1.5 s. (d) Keep the previous `queue.*` property prefix. (e) Decode JSON decimals as `double`, as the previous framework did. (f) `Promise.runAsync` for the consumer and queue loops.
- **Rationale:**
  - **(a) and (b):** The Redisson starter binds Spring Boot's `RedisProperties`, which changed in Spring Boot 4, and it creates a client in every service that has the jar. A service-declared bean keeps connection details in the service and makes "no client, no Redis" explicit. Spring Data Redis would replace the whole API services already use (`RBatch`, `RLock`, streams, scripts).
  - **(c):** Under virtual threads a hung Redis doesn't exhaust a thread pool; it piles up requests. At 3 s × (1 + 3 retries) + 4.5 s of delays a call held its request about 16 s. At 1 s and one retry it gives up in about 2.5 s (`RedisFailFastIntegrationTest` pauses the container and measures it). A service with slow scripts raises `timeoutMs`.
  - **(d):** `queue.*` is a generic name a service may already use for its own settings. Every other springboard property sits under `springboard.*`.
  - **(e):** The client's codec decodes untyped, so a decimal went through `double` before reaching the caller's type. `123456789012345678.90` came back as `1.2345678901234568E+17`, and `12.50` lost its scale. A money amount stored in Redis must read back exactly.
  - **Locks:** found while porting. On a thread already interrupted, Redisson throws `RedisException(InterruptedException)` rather than `InterruptedException`, so callers got a 500 instead of the documented exception. Worse, an action inside `runWithLock` that left the flag set made `unlock` fail, and the watchdog then renewed the orphaned lock for as long as the JVM lived.
  - **(f):** `close()` must stop the loops, drain in-flight work and wait for it within a bound, then interrupt as a last resort. That needs an executor the owner can shut down and await, which `Promise.runAsync` doesn't give. The stream consumer's threads are named after the stream, so they're identifiable in a thread dump.

## D-033 · 2026-12-27 · springboard-redis: an area moves to its own Redis by bean name
**Status:** Accepted

- **Decision:** cache (`RedisClient`), locks (`DistributedLockClient`), messaging (`RedisPubSubClient`, `RedisStreamClient`) and the job queue (`QueueFactory`) each take their `RedissonClient` from `RedissonClients.forArea(RedisArea)`. That is the bean named `cacheRedissonClient`, `lockRedissonClient`, `messagingRedissonClient` or `queueRedissonClient` if the service declared one, otherwise the main client: the only `RedissonClient` bean not named for an area, or the `@Primary` one. Areas share an endpoint through one bean with several names. With no main client and no bean for the area, startup fails with a message naming the bean to add. A service with one client sees no change.
- **Alternatives:** (a) Properties such as `springboard.redis.queue.client` naming the bean. (b) No change: the service marks one client `@Primary` and declares its own `RedisClient`, `QueueFactory` and so on with `@Qualifier`, which springboard's `@ConditionalOnMissingBean` beans back off for. (c) springboard creates one client per area from its own properties.
- **Rationale:**
  - **(a):** One more place to configure, and a typo in a property surfaces later than a bean name does. A bean name is the whole configuration; the endpoint behind it differs by environment through its yaml block (D-034), and locally every block can point at the same Redis.
  - **(b):** Every service with two endpoints would repeat four bean declarations. Before this change a second `RedissonClient` bean without `@Primary` failed startup with an ambiguous-bean error that didn't say what to do.
  - **(c):** Goes against D-032: connection details stay in the service.
  - **Failing with no main client:** a service whose only client is `queueRedissonClient` would otherwise run its cache on the queue's Redis without saying so.

## D-034 · 2026-12-27 · springboard-redis: `RedisEndpointConfig` binds an endpoint from yaml
**Status:** Accepted

- **Decision:** springboard ships `RedisEndpointConfig`, a `@Validated` bindable type holding one endpoint's settings (`mode`, `uri`, pool sizes, timeouts, retries, idle timeout, read mode), and `RedissonClientBuilder.from(RedisEndpointConfig)`. The service picks the yaml prefix and binds it with `@ConfigurationProperties` on a `@Bean` method, then builds its client from it. Only `uri` is required; an unset field keeps the builder's default, so defaults live in one place. In the same change the builder's minimum idle, when not set, became the smaller of 24 and the pool size: `connectionPoolSize(10)` alone used to fail at startup with "connectionPoolSize can't be lower than connectionMinimumIdleSize". An explicit minimum above the pool still fails.
- **Alternatives:** (a) springboard binds `springboard.redis.{cache,lock,messaging,queue}.*` and creates the clients. (b) No type: each service writes its own binding, as services did on the previous framework (`cache.*` and `messaging.*` read by a config class in each service).
- **Rationale:**
  - **(a):** Goes against D-032: springboard would create clients and own their names, and a service could no longer choose its prefix or share one endpoint between areas by bean name (D-033).
  - **(b):** Every service with Redis repeated the same dozen properties and the code passing each one to the builder.
  - **Minimum idle:** found by moving the example service to yaml blocks. Lowering the pool is the common change for a small endpoint, and it shouldn't need a second setting to start.

## D-035 · 2026-12-27 · springboard-redis: `RedisClient` sends non-idempotent calls once, takes `Duration` TTLs
**Status:** Accepted

- **Decision:**
  - **Retries:** a call whose effect or answer a second run would change is sent with `retryAttempts(0)` and throws on a timeout, its outcome unknown. That covers Lua scripts (`executeScript`, `incrementCounterWithTTL`, `populateBitsIfAbsentWithTTL`), batches (`execute`), `getAndDeleteFromBucket`, `getAndSetInBucket`, pops, `deleteKeys`, and the set and sorted-set adds and removes that report a result. Plain writes and the idempotent internal scripts keep the client's retry.
  - **TTLs:** every `*WithTTL` method takes a `java.time.Duration` (at least 1 ms, at most a century) instead of `long` + `TimeUnit`.
  - **Batched reads:** an `*Async` read returns `RedisResult<T>`, a `RedisCommand` whose `get()` gives the reply after `execute` ran.
  - **API:** the 21 additions from the review: bucket set-if-absent, keep-TTL, multi-get, get-and-set and sliding expiry; key TTL, expire, persist, multi-delete and count; map put-if-absent and increment; typed sorted-set reads with scores, score-range paging, score and rank lookups, trimming and pops; a set API; counter reads and decrements. Existence checks return `boolean`, not `Boolean`. `putAllInMap*` removes the field of a `null` property instead of skipping it. `incrementCounterWithTTL` also pins the TTL on a counter it finds without one.
  - **Template cache:** `CacheKeyFormatter` caches at most 10,000 templates.
- **Alternatives:** (a) Keep the retry everywhere and document that handlers must be idempotent. (b) Turn retries off client-wide. (c) Keep `long` + `TimeUnit` and add `Duration` overloads.
- **Rationale:**
  - **(a):** Measured: a Redis stall of 1 to 2 s ran one call per pooled connection twice (64 of 256 with the default pool) and reported each as a single success, so a counter over-counted and a get-and-delete handed one value to two callers. `RedisClientStallIntegrationTest` reproduces it with a paused container.
  - **(b):** A retried plain `GET` or `SET` is safe and rides out a brief blip; turning that off makes every caller handle more timeouts for nothing.
  - **(c):** Two forms of every TTL method doubles that part of the API. `Duration` is what the rest of springboard and Spring use, and springboard-redis hasn't shipped, so no caller has to move.
  - **Template cache:** a template built from user input would otherwise grow the cache without bound.

## D-036 · 2026-12-27 · springboard-redis: 50 subscriptions per connection; messaging off Redisson's shared threads
**Status:** Accepted

- **Decision:**
  - **Subscriptions:** `subscriptionsPerConnection` defaults to 50 (was Redisson's 5), so a client has 2,500 subscriptions (50 connections × 50) shared by lock waiters, pub/sub channels and queue channels.
  - **Pub/sub:** each subscription runs its handler on its own virtual thread, in arrival order, behind a backlog of 10,000 messages; past that messages are dropped with a rate-limited WARN.
  - **Streams:** the consumer's reclaim walks the whole pending list each `reclaimInterval` with the `XAUTOCLAIM` cursor, in pages of `reclaimBatchSize` (100). A batch's handled entries are acked in one `XACK`. A group recreated after `NOGROUP` starts at id 0, not `$`. `blockTimeout` defaults to 1 s (was 5 s).
- **Alternatives:** (a) Raise `subscription-connection-pool-size` instead. (b) Leave pub/sub handlers on Redisson's listener threads and document "keep handlers short". (c) An unbounded per-subscription backlog.
- **Rationale:**
  - **Subscriptions, (a):** measured: 300 lock waiters on different keys (each takes a subscription) exhausted the old 250 and failed with a timeout while the locks were free. More subscriptions per connection costs nothing at rest; more connections means more sockets per pod.
  - **(b):** Redisson delivers every channel, lock release and queue event on 16 shared threads, so 16 slow handlers stalled every other channel and every lock waiter on the client.
  - **(c):** A handler slower than the publish rate grew the heap until the pod died; pub/sub is lossy anyway, so dropping with a WARN is the better failure.
  - **Streams:** the old reclaim always started from the head of the pending list, 10 entries per 30 s, so 30 entries that always fail hid every stranded entry behind them. A group recreated at `$` skipped entries written to the new stream before it came back. A 5 s block made shutdown wait 5 s per consumer, one after another.

## D-037 · 2026-12-27 · springboard-redis: queue defaults and worker bounds
**Status:** Accepted

- **Decision:**
  - **Defaults:** `remove-on-success` and `activate-delayed-jobs` default to `true` (were `false`).
  - **Pool guard:** `Queue.process` logs a WARN when the worker fetchers of every queue on one `RedissonClient` leave fewer than a quarter of its pool (at least 8 connections) free.
  - **Timeouts:** a timed-out handler that ignores the interrupt keeps its worker's concurrency slot until it returns.
  - **Close:** `WorkerLoop.stop()` no longer interrupts fetchers; each finishes its pop (at most `poll-timeout`) and the job it returns runs.
  - **Failure callbacks:** this instance's `onRetrying` / `onFailed` / `onFailedFatal` go through a second dispatcher thread that blocks the worker when full instead of dropping, as one task per outcome.
  - **Job cache:** with `store-jobs`, a terminal event that arrives before the cache put is remembered for a minute (up to 10,000 ids) so the late put is undone, and `getJob` doesn't cache a finished job.
- **Alternatives:** (a) Keep the old defaults and document them. (b) Fail startup instead of warning on the pool guard. (c) Release the slot on timeout and cap abandoned handlers separately. (d) Run failure callbacks on the worker's own thread.
- **Rationale:**
  - **(a):** measured: with `remove-on-success: false` every succeeded job stays in Redis forever (about 300 bytes each, 2.6 GB a day at 100 jobs/s), sharing memory and eviction with the cache it falls back to. With `activate-delayed-jobs: false` on every instance, delayed jobs and retry backoffs never run, which a new service finds out in production.
  - **Pool guard, (b):** at worker concurrency equal to the pool size, a cache `GET` on the same client went from 0.2 ms to about 1 s with no error. A WARN names the fix without stopping a service whose numbers are deliberate.
  - **Timeouts, (c):** measured: at `concurrency` 1, five timed-out handlers that ignored interrupts ran at once. Holding the slot keeps `concurrency` meaning what it says with no second limit to configure.
  - **Close:** measured: closing a worker during a pop left 4 to 6 jobs in `active` with nobody running them until another pod's stall check, 7 to 10 s later.
  - **Failure callbacks, (d):** measured: a slow `onSucceeded` listener filled the shared dispatcher, and 53% of `onFailedFatal` callbacks were dropped with it. On the worker's thread, a listener would be called from many threads at once; a second dispatcher keeps it to two.
  - **Job cache:** measured: a `store-jobs` producer kept 24 to 93 stale entries per 5,000 jobs that answered `CREATED` for jobs that had succeeded.

## D-038 · 2026-12-27 · springboard-redis: no retry on PUBLISH and queue scripts; lock, stream and queue shutdown fixes
**Status:** Accepted. Supersedes the stream page size in D-036 and the close bullet in D-037.

- **Decision:**
  - **Retries:** the D-035 rule now also covers `RedisPubSubClient.publish`/`publishRaw` and the job queue's Lua scripts and `saveAll` pipeline, all sent with `retryAttempts(0)`.
  - **Locks:** an interrupt during an acquire cancels the attempt instead of unlocking. If the attempt still takes the lock afterwards, Redisson undoes that one hold. `runWithLock`/`callWithLock` log a release failure after a successful action and return its result.
  - **Streams:** reclaim pages are `batchSize`, and the `reclaimBatchSize` option is gone. A batch stops before its next entry once `close()` has begun.
  - **Queue:** a fetcher's pop that returns after `stop()`, or whose job the closing executor refuses, puts the id back in `waiting` instead of running it. A timed-out handler that never started is not waited for.
- **Alternatives:** (a) Require `close-timeout` > `poll-timeout` instead of requeueing. (b) Keep `reclaimBatchSize` and document that it must be handled within `reclaimIdle`. (c) On an interrupted acquire, compare the hold count before and after.
- **Rationale:**
  - **Retries:** measured: with a 2.2 s stall, the retried PUBLISH reached the subscriber twice, and `save()` and `saveAll` enqueued every job twice. Every mutating queue script repeats its effect when sent again.
  - **Locks:** a release failure after success throws only to invite a retry of work already done, while the lease expires on its own. (c) would cost a round trip per interrupt and still guess when the attempt is still in flight.
  - **(a):** a validation would break existing configs, and closing would still drop a late pop. Requeueing keeps the job one script away from another worker.
  - **(b):** an `XAUTOCLAIM` page resets every claimed entry's idle time at once. A page bigger than what can be handled in `reclaimIdle` is claimed again by another pod and run twice. `batchSize` is already what `close()` budgets for.

## D-039 · 2026-12-28 · springboard-http: blocking `RestClient` over a Reactor Netty pool per provider
**Status:** Accepted

- **Decision:** `springboard-http` builds each `ApiClient` on Spring's `RestClient` with a `ReactorClientHttpRequestFactory`. Every client has its own Reactor Netty `ConnectionProvider`, so pool limits, timeouts and the base URL belong to one provider. Other choices:
  - **No client of its own:** springboard creates no client. It auto-configures `ApiClientFactory`, and the service declares one `ApiClient` bean per provider from a yaml block bound to `HttpEndpointConfig`, as `RedisEndpointConfig` does (D-034).
  - **Builder:** the factory starts every client from Spring Boot's `RestClient.Builder` prototype, so the application's message converters, `ObservationRegistry` and `RestClientCustomizer`s apply.
  - **TLS:** handled by Spring Boot's `ReactorHttpClientBuilder` from an SSL bundle named in the block.
- **Alternatives:**
  - (a) `WebClient` with `callSync()` (`block()`) and `callAsync()` returning `Mono`, as in the previous framework.
  - (b) `RestClient` on the JDK `HttpClient`, which has no pool limit or acquire timeout.
  - (c) springboard creates clients from its own `springboard.http.*` properties.
  - (d) The service passes an `ObservationRegistry` into a static builder, as in the previous framework.
- **Rationale:**
  - **The measurement:** each client ran in its own JVM (512 MB heap, 8 s warm-up, 15 s measured, 3 runs) against a Reactor Netty stub with a 1 KB JSON body, on the same pool settings for every option.
    - With a 20 ms upstream and 256 callers on 256 connections: `RestClient` 11,300 req/s at p99 27.9 ms, `WebClient` + `block()` 11,357 at p99 28.2 ms, `WebClient` async 11,445 at p99 27.7 ms.
    - With 2,000 callers queued on 100 connections: 4,369, 4,348 and 4,345 req/s, p99 within 2%, live heap 27.0, 27.7 and 22.7 MB.
    - With no upstream latency and 64 callers: 135k, 134k and 145k req/s. Only there did async lead: about 7%, and p99 3.5 ms against 5.4 ms.
    - `RestClient` allocated 40 KB per call against 25 KB for both `WebClient` styles, about 1.6× the young GCs, with GC time under 1% in every run.
  - **(a):** performance doesn't separate the two at outbound rates a service reaches. `RestClient` fits virtual threads (D-022). Interceptors run on the calling thread, so MDC and `CustomHeaders` are there without Reactor context propagation, which the async path needed. Exceptions and stack traces are plain, and spring-webflux stays off the classpath. A service fans out with `Promise.runAsync`.
  - **(b):** without a per-provider connection cap and acquire timeout, one slow upstream holds unbounded sockets and requests.
  - **(c):** which upstreams a service calls is its own configuration, and bean names already tell clients apart.
  - **(d):** starting from Boot's builder needs no argument a service could forget, and picks up Boot's converters and customizers.

## D-040 · 2026-12-28 · springboard-http: fail-fast defaults, 502/504 mapping, no redirects, a response cap
**Status:** Accepted

- **Decision:**
  - **Defaults:** connect 1 s; response 5 s; 50 connections; wait for a connection 2 s; at most twice the pool waiting; idle connections closed after 30 s; connections renewed after 5 min; bodies capped at 10 MB. Every value can be changed per client.
  - **Per-call timeout:** `ApiRequest.timeout(Duration)` replaces the response timeout for one call. A `ScopedValue` carries it to the request factory, which uses a copy of the client's `HttpClient` on the same pool.
  - **Failures:** a status that isn't 2xx is a 502 `ApiClientException` with the upstream status, unless the call's `ApiErrorMapper` returns an exception. A connect, pool-acquire or response timeout is a 504 `ApiTimeoutException`. Anything else without a response is a 502: refused connection, TLS failure, full pending queue, oversized or unparseable body. Messages name the client, method and URI template, never the expanded URL, and cut an error body at 512 characters.
  - **Redirects** are not followed.
  - **Headers:** `CustomHeaders` travel from MDC through a request interceptor, and the caller's value wins.
  - **Logging:** calls are logged at DEBUG only, with credential headers redacted and no bodies.
- **Alternatives:**
  - (a) The previous framework's values: 5 s connect, 90 s pool wait, unbounded wait queue, 90 s idle, 120 s lifetime, no body cap.
  - (b) A single 502 for every failure, as before.
  - (c) Pass an upstream 4xx through with its status.
  - (d) Follow redirects, Spring's default.
  - (e) Propagate headers with a `ClientHttpRequestInitializer`.
  - (f) Log each call at INFO and each unmapped failure at ERROR.
- **Rationale:**
  - **(a):** under virtual threads a stuck upstream doesn't exhaust a pool. It piles up requests in memory, each holding a Jetty slot (D-022, D-028). A 90 s wait behind an unbounded queue held every caller for minutes. The 30 s idle limit sits under a load balancer's 60 s, so a pooled connection isn't reset in use; the 5 min lifetime picks up DNS changes.
  - **The cap:** RestClient reads a body of any size into memory, so one upstream could fill the heap.
  - **(b):** a 504 tells a dashboard and the caller that the upstream was slow, not broken.
  - **(c):** an upstream's 401 or 404 would reach this service's caller as if it were its own. An `ApiErrorMapper` makes that choice explicit where the status and body are both in hand.
  - **(d):** an API client points at a known base URL, and a redirect followed silently can take credentials to another host.
  - **(e):** RestClient runs initializers before it adds the caller's headers, so both values would be sent.
  - **(f):** INFO per call is volume at scale, and the metrics already count calls. An ERROR per failure duplicated the line springboard-web writes for the 5xx and flooded logs during an outage.

## D-041 · 2026-12-28 · springboard-http: requests tagged by client and URI template, pool metrics on by default
**Status:** Accepted

- **Decision:**
  - **Request metrics:** `http.client.requests` takes `client.name` from the client's name rather than the upstream host. `uri` is the template the call was made with. Calls take a template and variables (`get("/wallets/{id}", id)`). `management.metrics.distribution.percentiles-histogram.http.client.requests` defaults to `true`.
  - **Pool metrics:** every pool publishes Reactor Netty's metrics (active, idle, pending, max, acquire time), tagged with the client's name.
- **Alternatives:**
  - (a) Pin `uri` to `none`, as in the previous framework, which passed finished paths.
  - (b) Keep Spring's `client.name`, the upstream host.
  - (c) Reactor Netty's own HTTP client metrics.
  - (d) Leave pool metrics off.
- **Rationale:**
  - **(a):** with templates the tag stays bounded and says which endpoint is slow. Spring Boot's `max-uri-tags` filter (100) still stops a caller who concatenates ids.
  - **(b):** two providers behind one gateway host would share a series.
  - **(c):** they duplicate `http.client.requests` under other names.
  - **(d):** a pool's pending count is the early warning before 504s. The pool's meters reach the service's registry through Micrometer's global registry, which Spring Boot joins by default.

## D-042 · 2026-12-30 · springboard-http: failures mid-body, how a response is closed, write timeout, header checks, buffered request bodies
**Status:** Accepted (amends D-040)

A review with probes against a raw-socket upstream found nine problems, and a second review four more. Each is fixed, and each has a test that failed before the fix.

- **Decision:**
  - **Failures mid-body:** a body that stalls is a 504; one cut off halfway is a 502. Spring's Reactor Netty stream throws these unchecked, so they escaped as raw Netty and Reactor exceptions (a 500). The bounded stream now rethrows them as `IOException`. A `Content-Type` that doesn't parse is a 502, and on an error response the body is decoded as UTF-8 and still reaches the `ApiErrorMapper`.
  - **Closing a response:**
    - If at most 8 KB of body is left, it is read out and the connection is reused. Anything longer is cut, which drops the connection.
    - After a failed read, or an error body past its limit, the body is cut at once.
    - A 2xx response whose `Content-Length` is over the cap is cut without reading.
    - `send()` reads the body through the cap, so its connection is reused.
  - **Error bodies** are read up to 64 KB (or `maxResponseSize` if smaller), and an error over the cap keeps its upstream status. The cap's `Content-Length` check applies only to a 2xx that isn't a `HEAD`.
  - **Write timeout:** each write of the request must finish within the call's response timeout (the client's, or the one `.timeout(...)` set), enforced by a Netty `WriteTimeoutHandler` added per request. A longer per-call timeout for a large upload therefore covers sending it.
  - **TLS handshake timeout** is a 504 like every other timeout. Its limit stays Reactor Netty's 10 s.
  - **Header checks:** a header name or value that Netty would refuse (a line break, a control character) is checked before the request is built. Set by the caller, it throws `IllegalArgumentException` at `.header(...)`, a 500 for the caller's own bug; Netty would have refused it while sending, which read as a 502 against the provider. From MDC, the header isn't sent and a warning is logged, so a bad context value can't fail the call.
  - **Per-call timeout:** `ApiRequest` binds the per-call timeout on every call, to `null` when none is set. A call made inside another (from an `ApiErrorMapper`, a converter or a child task) therefore never inherits it. One per-call request factory is cached per distinct timeout, up to 16; past that, a timeout computed per call gets a fresh one.
  - **Request bodies stay buffered:** the body is serialized in full before it is sent. Spring does this because the client has interceptors (MDC headers, the response cap).
- **Alternatives:**
  - (a) Keep Spring's close, which reads the body to the end.
  - (b) Always cut the body on close.
  - (c) Stream request bodies: move the two interceptors into the request factory, so nothing buffers.
  - (d) A write timeout of its own, as a new setting.
  - (e) Key the per-call timeout by client.
- **Rationale:**
  - **(a):** measured, a 4 KB cap still took 20 s against a declared 1 GB body or an endless chunked one. The response timeout is a gap between reads, so a trickling upstream held the caller and the connection with no end.
  - **(b):** Jackson 3 reads a JSON body to its end (`FAIL_ON_TRAILING_TOKENS`), and `send()` and error bodies read through too, so the common paths already leave nothing unread. A converter that stops early (one reading a stream or a resource) would leave a remainder; cutting it would drop a pooled connection on every such call. The 8 KB read-out keeps pooling for those, and the cut bounds the rest.
  - **(c):** measured with a 1 KB JSON body and 64 callers: streaming gave 71k calls/s at p99 10.9 ms and 84 µs CPU per call; buffering gave 87k calls/s at p99 2.2 ms and 56 µs. A streamed body goes out with `Transfer-Encoding: chunked` and no `Content-Length`, which some upstreams and proxies refuse. The cost of buffering is heap during large uploads, two to three times the body. A service that uploads large files can get a streaming option when one needs it.
  - **(d):** a write that can't finish in the time the upstream has to answer is already failing, and there is one less setting to tune.
  - **(e):** rebinding on every call fixes nesting for every client at once, with no per-client state.
  - **The cache:** copying the HTTP client per call cost about 13% throughput with no upstream latency (110k against 129k calls/s). Most callers pass a constant, so 16 entries cover them, and a computed timeout can't grow the map.

## D-043 · 2026-12-31 · springboard-kafka: Boot's auto-configuration plus springboard hooks, the previous framework's builders, one shared producer
**Status:** Accepted

- **Decision:**
  - **Wiring:** Boot's `KafkaAutoConfiguration` owns the connection, `spring.kafka.*`, the client metrics and the listener container configurer. springboard adds beans next to it: `KafkaProducerRegistry`, `KafkaListenerFactories`, the error handler, the MDC record interceptor and a producer-factory customizer that adds the MDC producer interceptor to Boot's own factory.
  - **Producer API, as in the previous framework:** a `KafkaProducerBuilder` per topic registered with `KafkaProducerRegistry.register(...)`, which returns a `KafkaTemplate` with that topic as its default; `KafkaMessage<T>` (`data`, `requestId`, `userId`) as the envelope. Builders start from what Boot binds, and a builder setting wins for one topic.
  - **One producer per distinct config:** templates whose settings match share one `DefaultKafkaProducerFactory`, so ten topics with default settings use one Kafka producer, its buffer and its I/O thread.
  - **Idempotent producer, no transactions:** `acks=all` with `enable.idempotence=true`; a builder can set other acks only with `idempotence(false)`.
  - **Serialization, as in the previous framework:** String keys; JSON values through `DefaultObjectMapper`, with `__TypeId__` headers; the consumer trusts the payload class's package unless told otherwise. Both deserializers are wrapped in `ErrorHandlingDeserializer`, so a record that doesn't decode goes to the dead-letter topic instead of stopping the partition.
  - **Context headers:** every `CustomHeaders` entry in MDC is written to the record, unless the caller set it; the consumer reads them back into MDC for the listener and restores the previous MDC after it. A consumer whose record has no usable `X-Req-Id` mints one. A value over 256 characters or with a control character is skipped with a WARN, both ways.
- **Alternatives:**
  - (a) springboard's own auto-configuration, replacing Boot's.
  - (b) Boot's single `KafkaTemplate` and no builders.
  - (c) A producer per topic, as in the previous framework.
  - (d) Transactions for exactly-once.
  - (e) Avro with a schema registry.
- **Rationale:**
  - **(a):** Boot already binds SSL bundles, SASL and client metrics; copying it would drift with every Boot release.
  - **(b):** services on the previous framework configure producers per topic; keeping the API keeps their code and lets one hot topic tune linger or batching without touching the rest.
  - **(c):** each producer holds its own 64 MB buffer and sender thread; sharing removes that cost with no change to the API.
  - **(d):** transactions add a coordinator round trip per send and need read-committed consumers everywhere; idempotence already removes duplicates from producer retries. Events tied to a DB write wait for the outbox (roadmap 2.4.1).
  - **(e):** no service needs it yet, and the type header keeps JSON consumers decoding the right class.

## D-044 · 2026-12-31 · springboard-kafka: bounded retries in place, then a dead-letter topic
**Status:** Accepted

- **Decision:**
  - A listener that throws gets 4 deliveries in all, with waits of 1 s, 2 s and 4 s (`springboard.kafka.consumer.retry.*`), then the record is published to `<topic>-dlt`, same partition, with Spring Kafka's exception headers.
  - Not retried: a record that doesn't decode, a `jakarta.validation.ValidationException`, and a `SpringboardException` whose status is 4xx anywhere in the cause chain. They go to the dead-letter topic on the first failure.
  - If the dead-letter publish fails, the record is not committed and is delivered again. Nothing is dropped.
  - The error handler and the record interceptor are beans (`@ConditionalOnMissingBean`), so Boot's configurer puts them on every listener factory, including Boot's default one.
  - Counters `springboard.kafka.retry.attempts` (topic, attempt, exception) and `springboard.kafka.dlt.records` (topic, exception), tagged with the listener's real exception.
  - Fixed from the previous framework: its "max attempts 4" gave 5 deliveries (Spring's `ExponentialBackOff` counts retries, not deliveries); its counters tagged `ListenerExecutionFailedException` instead of the cause; its dead-letter counter counted twice per record; and its per-topic templates had no send timers, because they never got the application context.
  - Dropped from the previous framework: `IllegalArgumentException` as not retryable. It is too broad: a library can throw it for a transient state.
- **Alternatives:**
  - (a) Retry topics (non-blocking retries).
  - (b) Infinite retries, as Spring Kafka's default with no recoverer.
  - (c) Log and skip after the last attempt.
- **Rationale:**
  - **(a):** they lose order per key, and each topic needs several more topics provisioned. Blocking retries hold the partition for at most 7 s.
  - **(b):** one poison record stops its partition until someone deploys a fix.
  - **(c):** a skipped record is lost; a dead-letter record can be inspected and replayed.
  - **Partition count:** a dead-letter topic must have at least as many partitions as its source, or the publish fails and the record is redelivered forever. Services provision it with the same count.

## D-045 · 2026-12-31 · springboard-kafka: the container commits, listeners run on virtual threads, batch listeners supported
**Status:** Accepted

- **Decision:**
  - The container commits a record's offset once the listener returns (Boot's default `BATCH` ack mode, auto-commit off). A listener never takes an `Acknowledgment`.
  - Consumers run on virtual threads, through Boot's configurer when `spring.threads.virtual.enabled` is on.
  - `KafkaConsumerBuilder.batchListener(true)` builds a batch factory. A listener throws `BatchListenerFailedException` with the failing index to commit the records before it and retry from that one; any other exception retries the whole batch and then dead-letters its records one by one.
- **Alternatives:**
  - (a) Manual acks, as first asked for, so a failed DB insert is retried.
- **Rationale:**
  - **(a):** a throw is retried in either mode; manual acks only add a way to forget the ack, which stalls the partition after a rebalance. The owner chose container commits on that basis.

## D-046 · 2026-12-31 · springboard-kafka: fail-fast send defaults and timer histograms
**Status:** Accepted

- **Decision:**
  - springboard seeds `spring.kafka.*` at the lowest precedence with the previous framework's values (`acks=all`, idempotence, `linger.ms=10`, 32 KB batches, 64 MB buffer, lz4; consumers from `earliest`, 10 records a poll, 50 ms fetch wait), plus a send that fails fast: `max.block.ms=5000`, `request.timeout.ms=10000`, `delivery.timeout.ms=30000`.
  - `management.metrics.distribution.percentiles-histogram` is `true` for `spring.kafka.template` and `spring.kafka.listener`.
- **Alternatives:**
  - (a) Kafka's defaults: a send blocks up to 60 s for metadata and retries for 120 s.
  - (b) No histograms, Spring Kafka's default.
- **Rationale:**
  - **(a):** under virtual threads a broker outage doesn't exhaust a pool; it piles up blocked request threads and buffered records (as for HTTP, D-040). Failing in 5 s returns an error the caller can act on.
  - **(b):** without buckets, send and handling latency can't be aggregated across pods into percentiles, the same reason as for `http.client.requests` (D-041).

## D-047 · 2026-12-31 · Service layout for Kafka: `*Consumer`, `*Producer`, `*Message`
**Status:** Accepted

- **Decision:** a service puts listeners in `domain/<feature>/consumer/*Consumer`, senders in `domain/<feature>/producer/*Producer`, payloads in `data/message/*Message` and the templates and listener factories in `config/KafkaConfig`. A consumer is an entry point like a controller; a producer is a leaf like a client.
- **Alternatives:**
  - (a) Send from the service through the template directly.
  - (b) Payloads in `domain/<feature>/model/`.
- **Rationale:**
  - **(a):** a producer class keeps the key choice and the message shape in one place, and services mock one method in tests.
  - **(b):** payloads are this service's wire types, like the request and response envelopes in `data/`.

## D-048 · 2026-12-31 · springboard-kafka: review fixes to retries, dead letters, batch listeners and defaults
**Status:** Accepted. Supersedes the parts of D-043, D-044, D-045 and D-046 named below.

- **Decision:**
  - **Every `SpringboardException` is retried**, whatever its status (supersedes D-044's 4xx rule). Only a record that doesn't decode and a `jakarta.validation.ValidationException` skip the retries.
  - **A dead-letter record carries the bytes the record arrived with.** The value deserializer keeps them in an internal header, and the recoverer publishes them unchanged and drops the header. The type header and every other header are kept, as before.
  - **A batch listener never sees a record that can't be read** (extends D-045). springboard wraps every `@KafkaListener` batch listener built by `KafkaListenerFactories`. The listener gets only the records before the first unreadable one. If it returns, they are committed, the unreadable record goes to the dead-letter topic, and the rest come in the next poll. If it throws anything but `BatchListenerFailedException`, the failure is pinned on the first record, which is retried and dead-lettered as a record listener's would be.
  - **One serializer setup for every producer, the dead-letter one included** (supersedes D-043's String keys): a type-delegating serializer writes `byte[]`, `String`, `Long`, `Integer`, `Short`, `Double`, `Float`, `UUID`, `Bytes` and `ByteBuffer` as Kafka does and anything else as JSON. The dead-letter template shares the default-settings producer instead of having its own.
  - **Defaults** (supersedes D-046's): 100 records a poll; Kafka's own 32 MB buffer, no compression and 500 ms fetch wait.
  - **Producer settings are checked at startup** with Kafka's own `ProducerConfig` validation, for Boot's factory and every registry factory, so a yaml `acks=1` with idempotence on fails startup instead of the first send.
  - **A registered template's timer is named after its topic**, also when the service exposes it as a `@Bean`, and has one timer.
  - **`spring.json.*` consumer properties work**: the value deserializer is configured through properties, never setters, so Spring Kafka no longer refuses to start when they are present.
  - **Correction to D-044's rationale:** a dead-letter topic with fewer partitions than its source does not cause endless redelivery. Spring Kafka publishes to a partition Kafka chooses and logs a warning. Services still provision the same count.
- **Alternatives:**
  - (a) Keep 4xx skipping the retries.
  - (b) Re-serialize the decoded value for the dead-letter record, as Spring Kafka does.
  - (c) Throw from the batch's list when the listener reaches the unreadable record, or filter it out in a batch interceptor.
  - (d) Keep the previous framework's 10 records, 50 ms fetch wait, 64 MB buffer and lz4.
- **Rationale:**
  - **(a):** a status describes the HTTP answer, not whether a retry can work. A 409 from a busy lock or a 404 for a row not yet written succeeds a second later, and dead-lettering them loses work an operator then replays by hand. A record that is truly wrong costs three extra deliveries, about 7 s.
  - **(b):** decoding drops fields the consumer's class doesn't have and normalizes the rest, so the dead-letter copy is not what was sent and can't be replayed faithfully.
  - **(c):** a listener that saves the whole list at once (`saveAll`) would never reach the throw, and the container would commit records that were never written. A batch interceptor's filtering is unsafe for the same reason: the container commits the original poll. Calling the listener with the readable records before the bad one has neither problem.
  - **(d):** the container commits once per poll, so 10 records a poll capped a consumer at about 1,700 records/s on a local broker, against about 15,000 at 100. lz4 allocates a 64 KB buffer per batch with little gain on small JSON records, a 50 ms fetch wait multiplies idle fetch requests by ten, and a 64 MB buffer is kept for the process's life once used. Services that want them set them per topic or in yaml.

## D-049 · 2026-12-31 · springboard-kafka: one scheduler for consumer checks and client-metrics refreshes
**Status:** Accepted

- **Decision:**
  - springboard owns one `SimpleAsyncTaskScheduler` with virtual threads, its timer included. Every listener container factory bean (Boot's default one included) checks its consumers on it, unless the factory already has a scheduler of its own. Every client factory Boot's customizers reach has Boot's Micrometer client-metrics listener swapped for one that refreshes on it.
  - The scheduler is held by a springboard bean, not exposed as a `TaskScheduler` bean, and is closed when that bean is destroyed.
- **Alternatives:**
  - (a) Leave Spring Kafka's and Micrometer's defaults: a `ThreadPoolTaskScheduler` per consumer and a refresh thread per client.
  - (b) Expose the scheduler as a `TaskScheduler` bean.
  - (c) A `ThreadPoolTaskScheduler` with one platform thread.
- **Rationale:**
  - **(a):** each consumer cost three platform threads, two of them asleep for all but microseconds a minute. The load test on the local broker went from 55 platform threads to 36 with 9 consumers and one producer, with no change in throughput. A service with 30 consumers saves about 60.
  - **(b):** a `TaskScheduler` bean replaces Boot's own scheduler for `@Scheduled`, and as a bean it shuts down on the context-closed event, before the web server and the listener containers stop, so a producer first created during a graceful shutdown would fail.
  - **(c):** one thread would run the jobs one after another, so a slow non-responsive-consumer event listener would delay every other job; with virtual threads each run is separate and the scheduler holds no platform thread.
  - **Ordering:** the swap runs as a client-factory customizer after Boot's metrics customizers, which Boot registers first; unordered customizers keep that order. Tests check that each factory ends with exactly one metrics listener.

## D-050 · 2026-12-31 · springboard-kafka: second review fixes to batch failures, the raw-value header, failure metrics, MDC cost and throughput defaults
**Status:** Accepted. Supersedes D-048's 100 records a poll and corrects its rationale and its batch-listener wording.

- **Decision:**
  - **A batch listener's own `BatchListenerFailedException` stands when it arrives wrapped.** Spring's adapter wraps whatever a `@KafkaListener` method throws, so the unreadable-record wrapper looks for that exception anywhere in the cause chain before pinning a failure on the first record. Before, a poll holding an unreadable record had the listener's named failure re-pinned on the first record, which redelivered records that had succeeded and dead-lettered them.
  - **springboard's producers drop the raw-value header** (`springboard_raw_value`) before sending. Listeners still see it in a record's headers. A listener that sends a record's headers on no longer sends a second copy of the value, which had doubled a record's size and failed one near the 1 MB limit.
  - **The rest of a poll stays in memory after a failure** (`DefaultErrorHandler.setSeekAfterError(false)`) instead of being fetched again. Retries still run in place, and the consumer still polls while paused between them.
  - **500 records a poll**, Kafka's default (supersedes D-048's 100).
  - **Failure metrics name the listener's own exception and count every failed delivery once.** The `exception` tag skips Spring's wrapper exceptions, `BatchListenerFailedException` included. A batch that fails as a whole counts once per record per attempt. A batch failure that names its record is counted for that record alone. With `max-attempts` 1 the delivery behind each recovery is counted, since Spring reports no failed delivery then.
  - **`MdcRecordInterceptor` reads the MDC once, writes it once and restores it once per record**, putting back the whole map, so keys a listener adds no longer carry over to the next record. Header checks use loops instead of streams and a regex.
- **Alternatives:**
  - (a) Keep fetching the rest of the poll again, with a shorter `fetch.max.wait.ms` (20 ms).
  - (b) Asynchronous commits instead of more records a poll.
  - (c) Hide the raw-value header from listeners by handing them a copy of each record.
- **Rationale:**
  - **Seek after error:** each failed record re-fetched the rest of its poll, and the fetch waited up to `fetch.max.wait.ms` (500 ms) for data. Unreadable records reached the dead-letter topic at about 11 a second across 6 consumers on the local broker. Without the re-fetch, 5,000 went through in 11.6 s (431 a second), and an in-place retry no longer waits the extra 500 ms. (a) reached about 184 a second in the review's measurements, and idle consumers would send about 25 times more fetch requests.
  - **500 records a poll:** the container commits synchronously after each poll, and a Kafka 4 broker holds every offset commit for at least `group.coordinator.append.linger.ms` (5 ms). That, not the round trip D-048 blamed, capped a consumer at about 14,000 records a second at 100 records a poll. The load test on the local broker drained a backlog with 6 batch consumers at 257,000 records a second (avg 467 a call), against 89,000 at 100. A crash or rebalance can redeliver up to 500 records per partition instead of 100. (b) is faster still (over 700,000), but a failed asynchronous commit is only logged, so a rebalance could redeliver more than one poll.
  - **Raw-value header:** stripping it where it leaves (the producer interceptor every springboard producer runs, and the dead-letter recoverer) is enough to stop the size blow-up. (c) would add a copy of every record on the hot path.
  - **MDC:** Log4j copies the whole context map on every put and remove, and the interceptor made about 30 such calls a record. The review measured about 970 ns and 3.6 KB per record, against about 200 ns and 0.8 KB for one write and one restore.

## D-051 · 2026-12-31 · springboard-kafka: low-severity review fixes and fixed buckets for the listener timer
**Status:** Accepted. Supersedes D-046's percentile histogram for `spring.kafka.listener`.

- **Decision:**
  - **The listener timer gets ten fixed buckets** (`management.metrics.distribution.slo.spring.kafka.listener`: 5 ms to 10 s) instead of a full percentile histogram. The send timer keeps its full histogram.
  - **A `__TypeId__` header naming the consumer's `clazz` is mapped to it** through `spring.json.type.mapping`, so the deserializer finds it in a map instead of loading the class by name for every record. A mapping the service sets in yaml comes after and wins for the same name. Trust is unchanged: Spring already trusts the target class's package.
  - **The producer builder no longer has an `acks` rule of its own.** Kafka's check at `register` decides, so `acks("1")` works when idempotence is off in yaml, and a conflict fails with Kafka's `ConfigException`, as documented.
  - **`batchListener` on the consumer builder is optional**: unset, the factory follows `spring.kafka.listener.type`. The unreadable-record wrapper is applied by the factory itself, after any container customizer or post-processor, rather than through the factory's single container-customizer slot.
  - **springboard's error handler fills MDC from the failed record's headers** while it retries and dead-letters it, and puts it back after. A record that couldn't be read never reaches the record interceptor, so before this its log lines carried none of its ids.
  - **The startup producer check keeps logging the config.** Kafka has no public way to run its producer checks without printing the settings, so each producer factory's settings appear once more in the startup log.
- **Alternatives:**
  - (a) Keep the listener's full histogram, or drop it.
  - (b) Silence Kafka's config logger, or drop the startup check.
- **Rationale:**
  - **(a):** the listener timer is tagged per consumer, so a full histogram is about 70 series per consumer: 10 listeners at concurrency 3 add about 2,100 series per pod. Ten buckets keep `histogram_quantile` usable across pods at about 12 series per consumer. Dropping it would lose cross-pod percentiles entirely.
  - **Type mapping:** the review measured the type lookup at about 542 ns and 1.9 KB per record, against about 248 ns and 1.2 KB with the mapping, about 8% of consume throughput.
  - **(b):** the same logger prints every Kafka client's settings, which people read when debugging a connection. Without the startup check, a bad `acks` or `retries` fails at the first send instead of at startup.
