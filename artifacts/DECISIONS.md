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

- **Decision:** Log4j 2 with `AsyncLoggerContextSelector` (LMAX Disruptor), ECS JSON on the `prod`/`dev` profiles. Every starter excludes `spring-boot-starter-logging`; the enforcer bans Logback. The async ring buffer holds 256K events; when it is full, INFO and below are discarded (`log4j2.asyncQueueFullPolicy=Discard`, `log4j2.discardThreshold=INFO`) while WARN and ERROR wait for a slot.
- **Alternatives:** Logback (Boot's default). For a full buffer: block every logging thread (Log4j's default), or discard every level.
- **Rationale:** Throughput and garbage-free logging; one config fleet-wide. The enforcer catches a missed exclusion, because Maven honours an exclusion only on the dependency that wins resolution. `log4j2.enable.threadlocals=true` silently shrinks Log4j's default buffer to 4096 slots, and the default policy blocks when it's full, so a burst or a slow stdout stalled request threads; 256K slots (roughly 30-60 MB preallocated) absorb bursts, and if even that fills, routine lines are the ones to lose, never an incident's errors. Per-event console flushing stays: Log4j 2.26's `ConsoleAppender` hard-codes it and ignores `immediateFlush`.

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

- **Decision:** `SpringboardCoreDefaultsEnvironmentPostProcessor` sets `spring.threads.virtual.enabled=true` at the lowest precedence. Jetty request handling, `@Async` and the `@Scheduled` scheduler run on virtual threads in every service. A service opts out with `false`. `@Async` runs on Spring Boot's own `applicationTaskExecutor`: springboard declares no `Executor` bean, registers `MdcTaskDecorator` as a bean (Boot applies it, composed with any `TaskDecorator` beans a service adds), makes `virtualThreadExecutor` an alias of `applicationTaskExecutor`, and defaults `spring.task.execution.shutdown.await-termination=true` with a 30 s period.
- **Alternatives:** Leave it to each service's `application.yaml` (the previous framework and the foundation until now). For `@Async`: springboard's own `virtualThreadExecutor` bean, with `spring.task.execution.mode=force` so Boot builds its executor too, or named `taskExecutor` so Spring's `@Async` falls back to it.
- **Rationale:** The parent is meant to be the whole setup; the coding principles already assume virtual threads, and a forgotten property silently put services back on platform-thread pools. Cost: code using `synchronized` around blocking calls, or blocking native calls, can pin carrier threads — use `ReentrantLock` (already a rule). Boot builds `applicationTaskExecutor` only when no `Executor` bean exists; a springboard `Executor` bean switched it off, so with a second executor present (the scheduler `@EnableScheduling` creates) plain `@Async` fell back to a new, unbounded platform thread per call without MDC, MVC async requests ran on platform threads, `spring.task.execution.*` was ignored and in-flight work was dropped at shutdown. `mode=force` would leave two executors with springboard's undrained; `taskExecutor` would keep the settings ignored and MVC async on platform threads. An alias, unlike a second bean, keeps `@Async("virtualThreadExecutor")` working without switching Boot's executor off.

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

- **Decision:** `BaseJpaEntity<ID>` is a `@MappedSuperclass` with `id` (`GenerationType.IDENTITY`), `createdAt`/`updatedAt` (Hibernate `@CreationTimestamp`/`@UpdateTimestamp`) and `@Version Integer version`, matching `BaseDto`. Bulk inserts go through `JdbcTemplate`/`JdbcClient` in the Dao, relying on column defaults for the base columns. Reader/writer routing is on only when `springboard.datasource.reader.url` is set: an `AbstractRoutingDataSource` keyed on `TransactionSynchronizationManager.isCurrentTransactionReadOnly()`, behind a `LazyConnectionDataSourceProxy`. The reader pool is bound from `spring.datasource.hikari.*` (the writer's settings), then `springboard.datasource.reader.hikari.*`; credentials and driver default to the writer's. It starts at application startup; if the reader is unreachable then, a WARN is logged and the pool starts without a connection, so the app still starts and reads fail until the reader is back. A service's own `DataSource` bean turns routing off. The `db` health contributor is replaced: `writer` and `reader`, each probed once, and an unreachable reader reports `UNKNOWN`, so it never turns the app DOWN. Integration tests use Testcontainers, skipped without Docker.
- **Alternatives:** (a) `SEQUENCE` ids with a pooled optimizer, so Hibernate batches inserts itself (one sequence per table, ids allocated in blocks with gaps). (b) Routing on `LazyConnectionDataSourceProxy.setReadOnlyDataSource`, which keys on `Connection.setReadOnly` and depends on how Hibernate hands out connections. (c) A full second set of `spring.datasource.reader.*` properties with no inheritance. (d) Integration tests gated on a system property pointing at an external Postgres. (e) Copy a hand-picked list of settings from the writer pool, or `HikariConfig.copyStateTo`. (f) Start the reader pool lazily on the first read, or fail the startup when the reader is unreachable. (g) Leave Spring Boot's `db` health as is (the reader's DOWN takes the app DOWN), or drop the reader from health.
- **Rationale:** Identity ids are what the previous framework used and need no per-table sequence. The only cost, no Hibernate insert batching, is already covered by the JDBC bulk path, which is faster than JPA batching anyway and gets multi-row inserts with `reWriteBatchedInserts=true`. Keying on the transaction flag routes the same way whatever JPA's connection handling does. Inheriting writer settings keeps the common case (same credentials, same pool shape) to one property. A hand-picked list missed `autoCommit`, isolation, schema, init SQL and the credentials provider (with `auto-commit=false` on the writer, every read-only transaction failed at commit), and `copyStateTo` shares the writer's `Properties` object, so the reader's `socketTimeout` would leak into the writer; binding the same properties gives the reader exactly the writer's configuration. A lazy start hid a wrong URL until the first read in production and made concurrent reads queue behind one lock while the reader was down; failing the startup would let a replica outage block deploys. For the same reason a replica outage must not fail `/actuator/health`, which load balancers probe: (g) would pull every instance from the load balancer and stop writes too, or hide the outage. `UNKNOWN` is the standard status Spring Boot ranks below `UP`. Testcontainers runs the real database with no setup, and CI can run it.

## D-028 · 2026-12-26 · Reader connections get a 30 s socket timeout by default
**Status:** Accepted

- **Decision:** `springboard-jpa` defaults `springboard.datasource.reader.hikari.data-source-properties.socketTimeout` to 30 seconds, and `...data-source-properties.options` to `-c statement_timeout=25s`. The writer gets neither. Services can change the defaults, or set `socketTimeout=` on the reader URL, which takes precedence.
- **Alternatives:** (a) No default, documented only. (b) The same timeout on the writer too. (c) A fallback from the reader to the writer when the reader is down.
- **Rationale:** `SpringboardJpaReaderOutageIntegrationTest` showed that with pgjdbc's default (no socket timeout), a statement on a reader connection already in use waits forever when the replica hangs. Under load every request holding a reader connection would block, and the pool would run dry. Reads on the request path should finish in well under 30 s. On the writer, a socket timeout would cut off long migrations (`CREATE INDEX CONCURRENTLY`) and large batch writes, so (b) was rejected. (c) would hide replica outages and send replica traffic to the primary; not adopted. A socket timeout only drops the connection: the query keeps running on the replica, using its CPU for a result nobody reads. The statement timeout, 5 s shorter, makes the replica cancel it first.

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
