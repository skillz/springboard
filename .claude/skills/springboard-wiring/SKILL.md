---
name: springboard-wiring
description: How springboard's shipped components behave and are wired — springboard-core (SpringboardException, ErrorCode, GlobalErrorCode, ValidationException/ForbiddenException/NotFoundException/ObjectParserException, BaseRequest/BaseResponse/Response/Pagination envelope and its wire keys, BaseDto/BaseMapper, CustomHeaders, MDCContext, MdcTaskDecorator, MdcSchedulingTaskDecorator, Promise, @Async on applicationTaskExecutor and the virtualThreadExecutor alias, DefaultObjectMapper, CurrencyUtil/SupportedCurrency, MetricsClient, log4j2 config and MDC pattern, property defaults), springboard-web (RequestContext, RequestInterceptor and filter order, client IP from Forwarded, GlobalExceptionInterceptor error mapping, response projections, OpenAPI/Swagger UI and OpenApiConfig, APIEndpointLogger, web defaults), and the build (springboard-build parent chain, version properties, dependencyManagement, compiler/enforcer/JaCoCo plugins, auto-configuration and EnvironmentPostProcessor registration). Use when changing or debugging any springboard class, using these components from a service, or working out why a service isn't picking up a springboard bean, property or behaviour.
---

# Springboard wiring

The reference lives in `artifacts/` so people and Claude read the same text. Read the page for the area before changing or using it:

| Area | Page |
|---|---|
| Error model, envelope, DTO/mapper, context headers + MDC, async, JSON, metrics, logging, core defaults, libraries to reach for | [artifacts/core.md](../../../artifacts/core.md) |
| `RequestContext`, request filter and its order, error envelope, projections, OpenAPI, web defaults | [artifacts/web.md](../../../artifacts/web.md) |
| `BaseJpaEntity`, bulk JDBC writes, reader/writer routing, JPA/Hikari defaults | [artifacts/jpa.md](../../../artifacts/jpa.md) |
| `RedissonClientBuilder` defaults, `RedisClient`, `CacheKeyFormatter`, locks, pub/sub, streams, job queue | [artifacts/redis.md](../../../artifacts/redis.md) |
| `ApiClientFactory`, `ApiClient`/`ApiRequest`, `HttpEndpointConfig`, outbound timeouts and pool, 502/504 mapping, header propagation, client metrics | [artifacts/http.md](../../../artifacts/http.md) |
| `KafkaProducerRegistry`/`KafkaProducerBuilder`, `KafkaListenerFactories`/`KafkaConsumerBuilder`, `KafkaMessage`, MDC interceptors, retry and dead-letter handling, `spring.kafka.*` defaults, Kafka metrics | [artifacts/kafka.md](../../../artifacts/kafka.md) |
| Modules, parent chain, properties, plugins, coverage, packages, bean wiring | [artifacts/architecture.md](../../../artifacts/architecture.md) |
| Why something is the way it is | [artifacts/DECISIONS.md](../../../artifacts/DECISIONS.md) |

Rules that hold everywhere:

- Beans are `@Bean` methods in a module's `@AutoConfiguration`, listed in `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`. No `@ComponentScan`, no `@Component` on library classes.
- Service-overridable beans are `@ConditionalOnMissingBean`; property defaults come from the module's `*DefaultsEnvironmentPostProcessor` at the lowest precedence, so a service's `application.yaml` always wins.
- New failures are `SpringboardException` subclasses carrying their HTTP status; `GlobalExceptionInterceptor` never gets a per-type handler.
- Header names come from `CustomHeaders`; propagation iterates the enum.
- Jackson 3 types (`tools.jackson.*`), Jackson 2 annotation package (`com.fasterxml.jackson.annotation.*`).
- A change in behaviour a service can see updates the matching `artifacts/` page in the same change.
