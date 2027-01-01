# CLAUDE.md

Springboard: the base framework every service built on it parents on. Detail lives in `artifacts/`; this file holds only what's needed to work in the repo safely.

## Build & verify

```bash
./mvnw clean install                      # all modules, tests, coverage; installs to ~/.m2
./mvnw -pl web -am test                   # one module plus what it depends on
./mvnw -pl web dependency:tree            # check what a module pulls in
./mvnw versions:display-property-updates  # pinned versions vs latest
./mvnw versions:display-dependency-updates
```

JDK 25: `JAVA_HOME=$HOME/.sdkman/candidates/java/current`. Done = `./mvnw clean install` green, with the change covered by tests. Each module prints `Code Coverage: X% (covered/total)`; the report is in `<module>/target/site/jacoco/`. There is no separate lint step.

## Shape

| Path | Artifact | Role |
|---|---|---|
| `pom.xml` | `springboard-parent` | What services parent on; brings `springboard-core`; reactor aggregator |
| `build/pom.xml` | `springboard-build` | Parent of the root and every module: **all version properties, depMgmt, plugins, enforcer, test stack** |
| `core/` | `springboard-core` | Always on a service's classpath; no web server |
| `web/` | `springboard-web` | Opt-in HTTP stack (Jetty) |
| `jpa/` | `springboard-jpa` | Opt-in Postgres persistence (JPA, Flyway, reader routing) |
| `redis/` | `springboard-redis` | Opt-in Redis (Redisson: cache, locks, pub/sub, streams, job queue); the service declares the client |
| `http/` | `springboard-http` | Opt-in outbound HTTP (`ApiClient`: `RestClient` on a Reactor Netty pool per provider); the service declares one client per provider |
| `kafka/` | `springboard-kafka` | Opt-in Kafka on Boot's Kafka auto-configuration (`spring.kafka.*`): producer registry, listener factories, MDC propagation, retry then dead-letter |

Every module (`core`, `web`, `jpa`, `redis`, `http`, `kafka`) parents on `springboard-build`, not on the root: the root depends on `core`, so inheriting from it would be a cycle. Full picture: `artifacts/architecture.md`.

## Start every session here

- **`artifacts/ROADMAP.md`**: the build order. Work the first `Next` item unless told otherwise; when something ships, mark it `✅ Done` with the date. Reordering or adding items needs the owner's agreement.
- **`artifacts/DECISIONS.md`**: dated log of every architecture decision with the alternatives weighed and the rationale. Read it before changing anything structural, and don't deviate from an `Accepted` entry silently. A new decision is appended at the bottom (next number, today's date); an old entry is never rewritten, only superseded by a new one.

## Rules for this repo

- **Never `@ComponentScan` and no `@Component` on library classes.** Declare beans with `@Bean` in the module's `@AutoConfiguration`, listed in `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`. Modules share the `com.springboard` root, so a scan would cross modules.
- **Every Spring Boot starter in a module pom repeats the `spring-boot-starter-logging` exclusion**; web starters also exclude Tomcat. The enforcer fails the build otherwise; don't weaken the enforcer rule to make a build pass.
- **Modules depend on `core` only**, never on a sibling.
- **Version pins go in `build/pom.xml`** as a property + depMgmt entry. Module poms declare dependencies without versions. New modules are added to depMgmt with `${springboard.version}` (never `${project.version}`: it resolves to the consumer's version).
- Property defaults: the module's `*DefaultsEnvironmentPostProcessor`, added with `addLast` (lowest precedence), registered in `META-INF/spring.factories`.
- **Exceptions extend `SpringboardException` and pass their HTTP status**; never add a per-type handler to `GlobalExceptionInterceptor`.
- Header names come from `CustomHeaders`; propagation code iterates the enum.
- **Jackson 3 only**: `tools.jackson.*` for types, `com.fasterxml.jackson.annotation.*` for annotations. Never add `com.fasterxml.jackson.core:jackson-databind`. Jackson 3 sorts keys alphabetically; tests compare JSON trees, not strings.
- Wire types (envelope, DTOs) get a (de)serialization round-trip test.
- No `private static` methods; `public static` only on utility classes (`Promise`, `DefaultObjectMapper`, `CurrencyUtil`).
- Changing behaviour a service sees means updating the matching `artifacts/` page in the same change; a structural choice also gets a `DECISIONS.md` entry, and finished roadmap items are marked `✅ Done`.

## Where things are documented

Project skills in `.claude/skills/` load on demand when the task matches:

| Working on... | Skill |
|---|---|
| Writing new classes, review, refactors, OO/SOLID/clean-code, scalability | `springboard-coding-principles` |
| Scaffolding or reviewing a consumer service: packages, suffixes, layering, envelopes | `springboard-service-conventions` |
| Changing, using or debugging any core/web component, the build, or bean wiring | `springboard-wiring` |
| Creating a new module or auto-configured feature | `springboard-new-module` |

Workflows in `.claude/workflows/` (run by asking Claude to run them by name):

| Workflow | What it does |
|---|---|
| `springboard-perf-review` | Measured review of performance, memory, GC, thread safety and inherited defaults: five area reviewers, each finding reproduced by an independent verifier. Keep its `handled` / `declined` / `open` lists current (defaults in the script, or pass them as `args`). |

Everything else: read the matching page before working on the topic.

| Working on... | Read |
|---|---|
| A service's pom, `application.yaml`, upgrading, overriding a version | `artifacts/getting-started.md` |
| End-to-end usage with imports | `artifacts/example-service.md` |
| Exceptions + `ErrorCode`, envelope, `BaseDto`/`BaseMapper`, MDC, `Promise`, `DefaultObjectMapper`, `CurrencyUtil`, `MetricsClient`, logging, libraries to reach for | `artifacts/core.md` |
| `RequestContext`, request filter, error mapping, projections, OpenAPI | `artifacts/web.md` |
| `BaseJpaEntity`, bulk JDBC writes, reader/writer routing, JPA defaults | `artifacts/jpa.md` |
| `RedissonClientBuilder`, `RedisClient`, `CacheKeyFormatter`, locks, pub/sub, streams, job queue | `artifacts/redis.md` |
| `ApiClientFactory`, `ApiClient`, `HttpEndpointConfig`, outbound timeouts, error mapping, client metrics | `artifacts/http.md` |
| `KafkaProducerRegistry`, `KafkaListenerFactories`, `KafkaMessage`, retries and dead letters, Kafka defaults and metrics | `artifacts/kafka.md` |
| Parent chain, properties, plugins, coverage, package rules, bean wiring | `artifacts/architecture.md` |
| Why something is built this way | `artifacts/DECISIONS.md` |

## Things that look wrong but aren't

- `tomcat-embed-el` in `dependency:tree`: Hibernate Validator's EL implementation, not the server. Allowed by the enforcer.
- `sun.misc.Unsafe` warnings from Lombok during compile on JDK 25: harmless.
- No `spring-boot-maven-plugin` anywhere: springboard is a library; services add it.
