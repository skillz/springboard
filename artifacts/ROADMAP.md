# Roadmap

The build order for springboard. Every new session starts here to see what's done, what's next and what's blocked.

**Rules**

- Work the first `Next` item unless the owner says otherwise. One module per change.
- When an item ships, set it to `✅ Done` with the date and move on; add what it actually delivered in one line.
- A new item, a reorder or a dropped item needs the owner's agreement. A change of direction also gets a `DECISIONS.md` entry.
- Each module follows the `springboard-new-module` skill.

Status: `✅ Done` · `Next` · `Planned` · `Blocked (reason)`

---

## 1. Foundation — ✅ Done (2026-12-21)

- `springboard-build`: pins, depMgmt, compiler + Lombok/MapStruct processors, enforcer (Logback/Tomcat ban), JaCoCo + summary, test stack.
- `springboard-parent` root parent: brings `springboard-core`; services declare only the parent.
- `springboard-core`: Log4j 2, actuator + Prometheus, validation, Jackson 3, error model, envelope, `BaseDto`/`BaseMapper`, MDC, `Promise`, `DefaultObjectMapper`, `MetricsClient`, defaults.
- `springboard-web`: Spring MVC on Jetty, `RequestContext` + filter, error envelope, projections, OpenAPI.
- Docs, skills, `DECISIONS.md`, this roadmap.
- Verified: 65 tests; a worker and an API scratch service built with only the parent.

## 2. Modules (order confirmed by the owner, 2026-12-21; 2.4 moved ahead of 2.3.1 on 2026-12-31)

| # | Module | Status | Scope |
|---|---|---|---|
| 2.1 | `springboard-jpa` | ✅ Done (2026-12-26) | JPA + Postgres driver + Flyway; `BaseJpaEntity<ID>` (id, created/updated timestamps, version); reader/writer datasource routing; HikariCP defaults; `@Transactional(readOnly = true)` routed to the reader. |
| 2.2 | `springboard-redis` | ✅ Done (2026-12-27) | Redisson 4.9 on a service-declared client (D-032). Delivered: `RedissonClientBuilder` (1 s timeout, 1 retry, Jackson 3 codec keeping `BigDecimal` exact), the full `RedisClient`, `CacheKeyFormatter`, `DistributedLockClient` (409 `LockAcquireException`), pub/sub, streams with a managed consumer, and the job queue (`springboard.redis.queue.*`); Testcontainers integration tests. A measured review then fixed retries of non-idempotent calls, lock release, the subscription budget, stream reclaim and the queue's defaults and bounds (D-035 to D-038). |
| 2.3 | `springboard-http` | ✅ Done (2026-12-28) | `RestClient` on a Reactor Netty pool per provider, chosen over `WebClient` by measurement (D-039). Delivered: `ApiClientFactory`/`ApiClientBuilder`, `HttpEndpointConfig` yaml blocks, `ApiClient`/`ApiRequest` (URI templates, per-call timeout, `ApiErrorMapper`), fail-fast defaults, a 10 MB response cap, no redirects, 502/504 mapping (D-040), `CustomHeaders` from MDC, TLS through Spring Boot SSL bundles, `http.client.requests` tagged by client and template with a histogram, pool metrics (D-041), DEBUG logs with credentials redacted. A review (2026-12-30) then fixed failures mid-body, how a response is closed, the error-body limit, a request-write timeout and the per-call timeout's scope and cost; a second review made the per-call timeout cover writes, a TLS handshake timeout a 504, and checks header values before sending (D-042). |
| 2.4 | `springboard-kafka` | ✅ Done (2026-12-31) | On Boot's Kafka auto-configuration and `spring.kafka.*` (D-043). Delivered: `KafkaProducerRegistry` with per-topic `KafkaProducerBuilder` templates sharing one idempotent producer per distinct config, `KafkaMessage<T>`, `KafkaListenerFactories` with `KafkaConsumerBuilder` (record and batch listeners, virtual threads, container commits, unreadable records kept from batch listeners), JSON values with type headers through `DefaultObjectMapper` and `ErrorHandlingDeserializer`, 4 deliveries then `<topic>-dlt` with the received bytes, validation and decode failures skipping retries, and a failed dead-letter publish redelivering (D-044, D-045, D-048), `CustomHeaders` both ways with a minted `X-Req-Id` and checked values, fail-fast send defaults checked at startup and timer histograms (D-046, D-048), retry and dead-letter counters; Testcontainers integration tests. Review fixes to retries, dead-letter fidelity, batch listeners and defaults (D-048, 2026-12-31). One shared virtual-thread scheduler for consumer checks and client-metrics refreshes (D-049, 2026-12-31). Second review fixes to batch failures, the raw-value header, failure metrics, MDC cost, dead-letter drain speed and 500 records a poll (D-050, 2026-12-31). Low-severity review fixes: type mapping, acks check, listener type from yaml, MDC for unreadable records, fixed listener-timer buckets (D-051, 2026-12-31). Moved ahead of 2.3.1 and 2.3.2 with the owner's agreement (2026-12-31). |
| 2.3.1 | HTTP circuit breaker + dashboard | Next | Opt-in per provider: circuit breaker, retry and time limiter around `ApiClient` calls (Resilience4j is the likely engine); an open circuit fails fast with a `SpringboardException` (503). Breaker state, call outcomes and latency exported to Prometheus, plus a Grafana dashboard shipped as JSON in this repo (state per provider, error rate, latency, rejected calls). No in-app UI (D-019). |
| 2.3.2 | HTTP adaptive concurrency | Planned (agreed 2026-12-29; after 2.3.1) | Opt-in per provider: an in-flight limit on `ApiClient` calls that adapts to observed latency (gradient/AIMD, as in Netflix's concurrency-limits), below the fixed pool size. When latency rises above the provider's baseline the limit drops and excess calls fail at once with a `SpringboardException` (503) instead of queuing for a connection; when the provider is healthy the limit grows back. Limit, in-flight and rejected calls exported per provider and added to the 2.3.1 dashboard. Decide with 2.3.1 how it composes with the circuit breaker. |
| 2.4.1 | Kafka transactional outbox (optional) | Planned (after 2.1 and 2.4; Mongo store after 2.5) | Two ways to publish, chosen per call: **direct** (fire and forget, today's producer) and **outbox** (the event is written in the caller's DB transaction; a relay publishes it to Kafka and marks it sent, so an event is never lost or sent for a rolled-back write). Works for Postgres and MongoDB services: an outbox store contract in core, with a Postgres store in `springboard-jpa` and a Mongo store in `springboard-mongo`; the relay lives in `springboard-kafka`. Relay with batching, retries, ordering per key and safe claiming across instances; `CustomHeaders`/MDC carried with the event; cleanup of sent events; lag and failure metrics. A service that never uses the outbox carries no table/collection and no relay. Mongo needs a replica set for transactions (D-020). |
| 2.5 | `springboard-mongo` | Planned | Spring Data MongoDB; `BaseMongoEntity<ID>` (Spring Data `@Id`, `@CreatedDate`/`@LastModifiedDate` with auditing turned on by the module, `@Version Integer`; same field names as `BaseDto`, usually `String` ids); MDC-aware defaults; integration tests against the local `rs0` replica set (D-029). |
| 2.6 | `springboard-grpc` | Planned | Built on Spring gRPC (D-021); first confirm its Spring Boot 4.2 support. Optional on both sides. **Server**: expose gRPC services next to (or instead of) HTTP, on their own port. **Client**: channels per target with deadlines, pools and TLS. Request/response (unary) calls only; streaming is out of scope until a service needs it. Interceptors that carry `CustomHeaders` and MDC as gRPC metadata, map `SpringboardException` to and from gRPC `Status`, and record metrics; health and reflection services; protobuf code generation through the Maven build. |
| 2.7 | Distributed tracing | Planned (agreed 2026-12-28) | W3C `traceparent` propagation and spans through Micrometer Tracing (OpenTelemetry bridge and exporter), across springboard-web, springboard-http, Kafka and gRPC. `RestClient` and Spring MVC pick it up through the `ObservationRegistry`; trace and span ids join the MDC and the log pattern. Sampling and the exporter endpoint are per environment. |

## 3. Release and CI

| # | Item | Status | Scope |
|---|---|---|---|
| 3.1 | Artifact repository | Blocked (owner to choose: CodeArtifact, GitHub Packages, Nexus) | `<distributionManagement>`, the service-side `settings.xml` bootstrap, docs in `getting-started.md`. |
| 3.2 | CI build | Planned | `./mvnw clean install` on every PR, with service containers for infrastructure-gated tests. |
| 3.3 | Release workflow | Blocked (3.1) | Tag-driven semver release, post-release version bump. |

## 4. Open questions

| Question | Affects |
|---|---|
| Keep the device/location headers in `CustomHeaders` as they are? | core, web |
| Which trusted header the edge (load balancer / CDN) sets for the client IP (D-016) | web |
| The token-type / principal model (D-017) | web, a future auth module |
| Names: keep the `*AutoConfiguration` suffix? (`SpringboardException` settled in D-024) | all modules |
