# Architecture

How springboard is laid out, how its dependencies reach a service, and how its beans get wired.

## Modules

```
springboard/
├── pom.xml        com.springboard.boot:springboard-parent  packaging pom  — what services parent on; reactor aggregator
├── build/pom.xml  com.springboard:springboard-build        packaging pom  — pins, plugins, enforcer, test stack
├── core/          com.springboard:springboard-core         jar            — always on a service's classpath
├── web/           com.springboard:springboard-web          jar            — opt-in HTTP stack
├── jpa/           com.springboard:springboard-jpa          jar            — opt-in Postgres persistence
├── redis/         com.springboard:springboard-redis        jar            — opt-in Redis
├── http/          com.springboard:springboard-http         jar            — opt-in outbound HTTP
└── kafka/         com.springboard:springboard-kafka        jar            — opt-in Kafka
```

| Module | On the classpath | Contents |
|---|---|---|
| `springboard-core` | Always (inherited from the parent) | Log4j 2, actuator + Prometheus, validation, Jackson 3, Lombok, MapStruct, Guava, Apache Commons; error model, envelope, `BaseDto`/`BaseMapper`, MDC propagation, `Promise`, `MetricsClient`, defaults. See [core.md](core.md). |
| `springboard-web` | When the service declares it | Spring MVC on Jetty, springdoc/Swagger UI, `RequestContext` + request filter, error envelope, response projections. See [web.md](web.md). |
| `springboard-jpa` | When the service declares it | Spring Data JPA, Postgres driver, Flyway, `BaseJpaEntity`, optional reader/writer routing, Hibernate/Hikari defaults. See [jpa.md](jpa.md). |
| `springboard-redis` | When the service declares it | Redisson, `RedissonClientBuilder`, `RedisClient`, `CacheKeyFormatter`, `DistributedLockClient`, pub/sub, streams, job queue; active only when the service declares a `RedissonClient`. See [redis.md](redis.md). |
| `springboard-http` | When the service declares it | `RestClient` on a Reactor Netty pool per provider: `ApiClientFactory`, `ApiClient`, `HttpEndpointConfig`, fail-fast timeouts, `CustomHeaders` propagation, 502/504 mapping, request and pool metrics; the service declares one `ApiClient` per provider. See [http.md](http.md). |
| `springboard-kafka` | When the service declares it | Spring Kafka and Boot's Kafka auto-configuration (`spring.kafka.*`), `KafkaProducerRegistry` (one shared producer), `KafkaListenerFactories`, `KafkaMessage<T>` as JSON, `CustomHeaders` through MDC both ways, retry then dead-letter, retry and dead-letter counters, fail-fast send defaults. See [kafka.md](kafka.md). |

Planned modules (not built yet): `springboard-mongo`, `springboard-grpc`. Each follows the [new-module checklist](../.claude/skills/springboard-new-module/SKILL.md).

## The parent chain

```
cashier-service ──parent──▶ springboard-parent ──parent──▶ springboard-build ──parent──▶ spring-boot-starter-parent
                                 │
                                 └── <dependencies> springboard-core   (inherited by every service)

springboard-core ──parent──▶ springboard-build
springboard-web  ──parent──▶ springboard-build
springboard-jpa  ──parent──▶ springboard-build
springboard-redis ──parent──▶ springboard-build
springboard-http ──parent──▶ springboard-build
springboard-kafka ──parent──▶ springboard-build
```

- **Why the root can't hold code:** a POM used as `<parent>` must be `packaging=pom`, and a pom-packaged project never compiles its `src/`. The code lives in modules.
- **Why `springboard-build` exists:** the root `springboard-parent` pom depends on `springboard-core` so services get it without declaring it. If `core` also parented on the root, Maven would see a cycle. So both the root and every module parent on `springboard-build`, which holds everything they share.
- **Aggregation is separate from inheritance.** The root lists `build`, `core` and `web` as `<modules>` and also depends on `core`; Maven sorts the reactor as build → core → web → springboard-parent.

## How dependencies reach a service

| What | Mechanism |
|---|---|
| `springboard-core` and its stack | Root `springboard-parent` `<dependencies>`: inherited by every child |
| Test stack (`spring-boot-starter-test`, Logback excluded) | `springboard-build` `<dependencies>` at `test` scope: inherited, never on the production classpath |
| Versions of springboard modules | `springboard-build` `<dependencyManagement>`, using the `springboard.version` property |
| Versions of third-party libraries | `springboard-build` properties and `<dependencyManagement>`, then the Spring Boot BOM |
| Compiler, enforcer, JaCoCo, coverage summary | `springboard-build` `<build><plugins>` |
| Logback/Tomcat exclusions | Declared once in each module's pom; they travel with the module |

`springboard.version` is a property rather than `${project.version}` because `<dependencyManagement>` is evaluated in the consumer's project, where `${project.version}` is the service's own version.

### Properties

All version pins are in `build/pom.xml` `<properties>`. A property appears only when springboard needs a version different from the Spring Boot BOM (`commons-lang3.version`) or Boot doesn't manage the library (`guava.version`, `mapstruct.version`, `springdoc.version`, …). Lombok and Jackson come straight from the Boot BOM.

A service can override any of them in its own `<properties>`, e.g. to take a CVE fix before springboard releases. Treat that as an escape hatch and fix it in springboard afterwards.

### Plugins

| Plugin | Purpose |
|---|---|
| `maven-compiler-plugin` | Annotation processors in order: Lombok → `lombok-mapstruct-binding` → MapStruct (MapStruct must see Lombok's accessors). `-parameters` and the Java release come from the Boot parent. |
| `maven-enforcer-plugin` | Fails the build if `ch.qos.logback:*`, `spring-boot-starter-logging`, `spring-boot-starter-tomcat`, `spring-boot-tomcat`, `tomcat-embed-core` or `tomcat-embed-websocket` reaches the classpath. `tomcat-embed-el` is allowed: it is Hibernate Validator's EL implementation, not the server. |
| `jacoco-maven-plugin` | Coverage agent for tests; report at `prepare-package`, so `package`/`verify`/`install` produce it. |
| `exec-maven-plugin` | Prints `Code Coverage: X% (covered/total)` after the report. |

### Coverage

- The report goes to `<module>/target/site/jacoco/` (HTML, XML, CSV) and inherits into every service.
- Lombok-generated code is excluded because `lombok.config` sets `lombok.addLombokGeneratedAnnotation = true` and JaCoCo skips `@Generated`. **Each service needs its own `lombok.config`** at its repo root for the same exclusion.
- The report is bound to `prepare-package`, which runs before `integration-test`. Failsafe `*IT.java` tests would not be counted; name integration tests `*Test.java` so surefire runs them.

`spring-boot-maven-plugin` is deliberately absent: springboard is a library. Each service adds it to its own `<build>` for an executable jar.

## Packages

Root package `com.springboard`; each module owns a sub-tree (`web` → `com.springboard.web`). Inside a module, packages are **flat by capability** (`exception/`, `data/`, `context/`, `utils/`): no `base/` / `impl/` splits.

The one sanctioned nesting is a transport with genuinely separate capabilities: the `redis` module nests `redis.cache`, `redis.lock`, `redis.queue` and `redis.messaging` because they are different contracts on one connection, not layers of one thing. Don't generalise it to split a single capability.

## Bean wiring

- Each module registers its auto-configurations in `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`. Services need no `@ComponentScan` or `@Import`.
- **Beans are declared with `@Bean`, never component-scanned.** All modules share the `com.springboard` package root; a scan from one module would pick up every other module's classes on the classpath and bypass their conditions.
- Defaults that a service may override use `@ConditionalOnMissingBean`.
- Each module seeds its own property defaults through an `EnvironmentPostProcessor` registered in `META-INF/spring.factories` (the `.imports` file is for auto-configurations only). The defaults are added last, at the lowest precedence, so a service's config always wins.

| Module | Auto-configuration | Defaults processor |
|---|---|---|
| core | `config.SpringboardCoreAutoConfiguration` | `config.SpringboardCoreDefaultsEnvironmentPostProcessor` |
| web | `web.SpringboardWebAutoConfiguration`, `web.openapi.SpringboardOpenApiAutoConfiguration` | `web.SpringboardWebDefaultsEnvironmentPostProcessor` |
| jpa | `jpa.datasource.SpringboardReaderDataSourceAutoConfiguration`, `jpa.flyway.SpringboardFlywayAutoConfiguration` | `jpa.SpringboardJpaDefaultsEnvironmentPostProcessor` |
| redis | `redis.SpringboardRedisAutoConfiguration`, `redis.queue.SpringboardQueueAutoConfiguration` (both need a service `RedissonClient` bean) | none: the builder and `springboard.redis.queue.*` carry the defaults |
| http | `http.SpringboardHttpAutoConfiguration` (`ApiClientFactory`; the service builds its clients) | `http.SpringboardHttpDefaultsEnvironmentPostProcessor` |
| kafka | `kafka.SpringboardKafkaAutoConfiguration`, after Boot's `KafkaAutoConfiguration` (registry, listener factories, error handler, MDC interceptors) | `kafka.SpringboardKafkaDefaultsEnvironmentPostProcessor` (seeds `spring.kafka.*`) |

## Stack choices

| Concern | Choice | Not |
|---|---|---|
| Servlet container | Jetty | Tomcat (excluded and banned) |
| Logging | Log4j 2, async via LMAX Disruptor | Logback (excluded and banned) |
| JSON | Jackson 3 (`tools.jackson.*`); annotations stay `com.fasterxml.jackson.annotation` | Jackson 2 |
| Async | Virtual threads (`Promise`, `@Async` on Spring Boot's `applicationTaskExecutor`) | Fixed thread pools |
| Outbound HTTP | `RestClient` (blocking, on virtual threads) over a Reactor Netty pool per provider | `WebClient` (measured equal, D-039), `RestTemplate` |
