---
name: springboard-service-conventions
description: How a service built on springboard is organised — package layout (infra, config, cache, exception, client/<api>, data/request, data/response, domain/<feature>/{controller,service,dao,repository,model}), class suffixes that must match their package (*Controller, *Service, *Dao, *JpaRepository/*MongoRepository/*OpenSearchRepository, *Entity/*Dto/*Mapper, *Request/*Response, *Client, *Config), layering (only a Dao touches a repository, entities never leave their Dao, clients are leaves), one Request/Response envelope per feature with nested filters, mandatory pagination, the ErrorCode enum and SpringboardException throw pattern, controller OpenAPI annotations, and test expectations. Use when scaffolding a new service or feature, adding a class to a service, naming or placing a class, or reviewing a service for layering and naming.
---

# Service conventions

How a service built on springboard is organised and named. Package root: `com.example.<service>` (use your own organisation prefix).

## Package layout

```
com.example.<service>
├── <Service>Application.java     @SpringBootApplication entry point
├── infra/                        cross-cutting endpoints (e.g. HealthController for /health + /ready)
├── config/                       @Bean wiring the service needs (*Config, *ClientConfig)
├── cache/                        service-local CacheKeys enum of %{name} key templates (springboard-redis CacheKeyFormatter)
├── exception/                    <Service>ErrorCode enum, service exceptions, service @RestControllerAdvice
├── client/<api>/                 *Client per external provider; its wire types in client/<api>/dto/
├── data/
│   ├── request/                  *Request envelopes, one per feature (extend BaseRequest<F, B>)
│   └── response/                 *Response envelopes, one per feature (extend BaseResponse<D>)
└── domain/<feature>/             vertical slice per feature
    ├── controller/               *Controller: HTTP shape only
    ├── service/                  *Service: orchestration, transaction boundaries
    ├── dao/                      *Dao: the only class that touches a repository
    ├── repository/               *JpaRepository / *MongoRepository / *OpenSearchRepository
    └── model/                    *Entity (extends BaseJpaEntity / BaseMongoEntity), *Dto (extends BaseDto), *Mapper (extends BaseMapper)
```

Resources (`src/main/resources/`):

```
application.yaml                  service config (overrides springboard's defaults)
banner.txt                        optional startup banner
db/migration/V<n>__<desc>.sql     Flyway migrations (springboard-jpa)
```

Don't add a `log4j2-spring.xml` unless you mean to replace springboard's logging entirely ([core.md](../../../artifacts/core.md#logging)).

## Naming

The class suffix declares the layer, and the package and suffix must agree (a class in `*/service/` ends in `Service`). Don't invent new suffixes.

| Suffix | Role |
|---|---|
| `*Controller` | HTTP routing and envelope binding |
| `*Service` | Business logic, transaction boundary |
| `*Dao` | Persistence; the only caller of a repository |
| `*JpaRepository` / `*MongoRepository` / `*OpenSearchRepository` | Spring Data repository; the suffix names the store. Never a bare `*Repository`. |
| `*Entity` / `*Dto` / `*Mapper` | Persistence type / API and internal type / MapStruct mapper |
| `*Request` / `*Response` | Envelopes in `data/request` and `data/response` |
| `*Client` | One per external provider under `client/<api>/`; a stateless caller over that provider's `ApiClient` bean (springboard-http), always with URI templates. Not `*Notifier`, `*Sender`. |
| `*Config` | `@Configuration` and `@ConfigurationProperties` classes; `*ClientConfig` builds a provider's client. Never `*Properties`. |

## Layering

`Controller` / consumer → `Service` → `Dao` → repository.

- **Only a `*Dao` touches a repository.** A service needing a repository method gets a pass-through on the Dao.
- **An `*Entity` never leaves its Dao.** The Dao injects the mapper and its public methods take and return DTOs: `mapper.fromEntity(repo.saveAndFlush(mapper.toEntity(dto)))` (flush before mapping, or inside a transaction the DTO carries the pre-update `version`/`updatedAt`). An entity in a service or controller signature is a layering violation.
- **Clients are leaves.** A service or Dao may call a client; a client never calls a Dao, service or repository. Cache-aside (read cache → miss → remote → write cache) lives in the Dao.
- **Types live by origin**: provider wire types in `client/<api>/dto/`; this service's envelopes in `data/`; entities, DTOs and internal value types in `domain/<feature>/model/`.
- No interfaces for Daos or services: each has exactly one implementation.

## Envelopes

- One `*Request` and one `*Response` per feature, reused across its endpoints (GET, POST, search). Not one per operation.
- Filters are a nested static class on the request:

  ```java
  public class WalletRequest extends BaseRequest<WalletRequest.WalletFilters, WalletDto> {
      @Data
      public static class WalletFilters { private String currency; }
  }
  ```

- List endpoints are always paginated: read `o`/`l` from the request, return `Pagination` with `t`. Never return a whole table.
- DTO fields use `@JsonProperty` only when the wire key differs from the field name.

## Errors

- One `<Service>ErrorCode` enum implementing `ErrorCode`; throw springboard's exceptions or your own `SpringboardException` subclasses with the code and raw args. See [core.md](../../../artifacts/core.md#error-model--exception).
- Never `new NotFoundException("wallet " + id)`: there is no string constructor; pass the code and the args.
- A service `@RestControllerAdvice` is only for a different response body shape. It is `@Order(Ordered.HIGHEST_PRECEDENCE)`, handles only the service's own types, and never declares `@ExceptionHandler(Exception.class)`. See [web.md](../../../artifacts/web.md#error-envelope--webinterceptorglobalexceptioninterceptor).

## Controllers and OpenAPI

- `@Tag(name, description)` per controller (one per feature), `@Operation(summary, description)` per handler, `@Schema(description, example)` on DTO fields.
- `@ApiResponse` only for endpoint-specific codes; 400/404/500 are documented already.
- Caller identity: `requestContext.requireUserId()`; writes that need safe retries: `requestContext.requireIdempotencyKey()`. Never hand-roll the null check.

## Tests

- Every change ships with unit tests covering the happy path, edge cases and failure paths; test behaviour, not implementation.
- Every new wire DTO or message payload gets a (de)serialization round-trip test.
- A `<Service>ApplicationTests` context-load test is the floor.
- Test dependencies come from the parent; don't declare them.
