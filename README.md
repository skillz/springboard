# Springboard

The base framework for Spring Boot services. A service parents on one POM and gets a standard stack (Java 25, Spring Boot 4, Log4j 2, Jetty, Jackson 3, Lombok, MapStruct), the shared error model and request/response envelope, MDC propagation, metrics and build rules. Everything else is opt-in, one module at a time. A single version bump moves the whole fleet.

## Use it

```xml
<parent>
  <groupId>com.springboard.boot</groupId>
  <artifactId>springboard-parent</artifactId>
  <version>1.0.0-SNAPSHOT</version>
  <relativePath/>
</parent>

<dependencies>
  <!-- only for services that serve HTTP -->
  <dependency>
    <groupId>com.springboard</groupId>
    <artifactId>springboard-web</artifactId>
  </dependency>
</dependencies>
```

That is the whole setup: no versions, no exclusions, no `@ComponentScan`. Step by step: [artifacts/getting-started.md](artifacts/getting-started.md).

## Modules

| Artifact | How a service gets it | What it brings |
|---|---|---|
| `springboard-parent` | `<parent>` | Pins, compiler + Lombok/MapStruct processors, Logback/Tomcat ban, JaCoCo, test stack, and `springboard-core` |
| `springboard-core` | Automatically, from the parent | Log4j 2, actuator + Prometheus, validation, Jackson 3, Guava, Apache Commons; `SpringboardException` + `ErrorCode`, `Response`/`BaseRequest` envelope, `BaseDto`/`BaseMapper`, `Promise`, `CurrencyUtil`, `MetricsClient`, MDC propagation — [artifacts/core.md](artifacts/core.md) |
| `springboard-web` | Version-less dependency | Spring MVC on Jetty, Swagger UI at `/docs`, `RequestContext`, standard error envelope, response projections — [artifacts/web.md](artifacts/web.md) |
| `springboard-jpa` | Version-less dependency | Spring Data JPA, Postgres driver, Flyway, `BaseJpaEntity`, optional reader/writer routing, Hibernate/Hikari defaults — [artifacts/jpa.md](artifacts/jpa.md) |
| `springboard-redis` | Version-less dependency | Redisson with a fail-fast client builder, `RedisClient` (buckets, keys, hashes, sorted sets, sets, counters, bitmaps, scripts, batches), `CacheKeyFormatter`, distributed locks, pub/sub, streams, job queue; the service declares its own `RedissonClient` — [artifacts/redis.md](artifacts/redis.md) |
| `springboard-http` | Version-less dependency | `ApiClient`: `RestClient` on a Reactor Netty pool per provider with fail-fast timeouts, per-call timeout, response size cap, `CustomHeaders` propagation, 502/504 error mapping, TLS through SSL bundles, request and pool metrics; the service declares one client per provider — [artifacts/http.md](artifacts/http.md) |

| `springboard-kafka` | Version-less dependency | On Boot's Kafka auto-configuration: per-topic producer builder and registry on one shared producer, listener-factory builder, `KafkaMessage<T>` envelope as JSON, `CustomHeaders` through MDC from producer to consumer, bounded retries then a dead-letter topic, retry and dead-letter metrics, fail-fast send defaults — [artifacts/kafka.md](artifacts/kafka.md) |

Planned: `springboard-mongo`, `springboard-grpc`.

## Develop

Requires JDK 25.

```bash
./mvnw clean install
```

Builds every module, runs the tests, prints coverage per module, and installs the artifacts to `~/.m2` so local services resolve them.

## Documentation

| Page | Covers |
|---|---|
| [artifacts/getting-started.md](artifacts/getting-started.md) | Service `pom.xml`, `application.yaml`, upgrading, overriding a version, package layout |
| [artifacts/example-service.md](artifacts/example-service.md) | A complete `cashier-service` feature, with imports |
| [service conventions](.claude/skills/springboard-service-conventions/SKILL.md) | Service package layout, class suffixes, layering, envelopes, errors, tests |
| [coding principles](.claude/skills/springboard-coding-principles/SKILL.md) | OO, SOLID, clean code, scalability and performance checklist |
| [artifacts/core.md](artifacts/core.md) | Error model, envelope, DTOs/mappers, MDC, `Promise`, `MetricsClient`, logging, defaults |
| [artifacts/web.md](artifacts/web.md) | `RequestContext`, request filter, error mapping, projections, OpenAPI |
| [artifacts/architecture.md](artifacts/architecture.md) | Module layout, parent chain, properties and plugins, bean wiring |
| [new-module checklist](.claude/skills/springboard-new-module/SKILL.md) | Checklist for a new opt-in module |
| [artifacts/DECISIONS.md](artifacts/DECISIONS.md) | Dated decision log: what was chosen, the alternatives, why |
| [artifacts/ROADMAP.md](artifacts/ROADMAP.md) | Build order: done, next, blocked |
