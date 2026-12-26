# springboard-web

The opt-in HTTP stack. A service that serves HTTP adds:

```xml
<dependency>
  <groupId>com.springboard</groupId>
  <artifactId>springboard-web</artifactId>
</dependency>
```

It brings Spring MVC on **Jetty** (Tomcat is excluded and banned), springdoc/Swagger UI, and the pieces below. Workers that serve no HTTP leave it out. Everything activates only in a servlet web application. Package root: `com.springboard.web`.

## Request context — `web.context.RequestContext`

Request-scoped, filled before any controller runs. Inject it wherever caller identity is needed.

| Getter | Source | When absent |
|---|---|---|
| `getRequestId()` | `X-Req-Id`, kept only when at most 64 chars of `A-Z a-z 0-9 . _ : -` | Minted as a ULID by `IdGenerator` (also when the sent value is rejected) and echoed on the response |
| `getUserId()` | `X-User-Id`, parsed as `Long` | `null` (also when not numeric or out of `Long` range) |
| `getTenantId()` | `X-Tenant-Id`, parsed as `Long` | `null` (also when not numeric or out of `Long` range) |
| `getIdempotencyKey()` | `X-Idempotency-Key`, trimmed | `null` (also when blank) |
| `getIpAddress()` | `Forwarded: for=` (RFC 7239), else the transport address | `null` |
| `getPlatform()`, `getAppVersion()`, `getBuildNumber()`, `getOsVersion()`, `getDeviceModel()`, `getDeviceId()` | Device headers | `null` |
| `getCountryCode()`, `getCountry()`, `getRegion()`, `getCity()`, `getLocation()` | Location headers | `null` |
| `getProjections()` | `"p"` in a `BaseRequest` body | `null` |

Endpoints that need a value call the throwing accessor instead of null-checking:

```java
Long userId = requestContext.requireUserId();            // MissingUserIdException → 403
String key = requestContext.requireIdempotencyKey();     // MissingIdempotencyKeyException → 400
```

`RequestContext` only works on the request thread. Read what you need before fanning out; MDC, which does propagate, carries the tracing headers.

## Request filter — `web.interceptor.RequestInterceptor`

Registered at `Ordered.HIGHEST_PRECEDENCE + 10`, after Spring's `RequestContextFilter` at `+ 5` (which springboard registers itself, because Spring Boot 4 no longer does and the request-scoped `RequestContext` can't resolve without it). A service filter that reads `RequestContext` must use an order greater than `+ 10`.

Per request it:

1. Fills `RequestContext` from the headers above.
2. Puts `X-Req-Id`, `X-User-Id`, `X-Tenant-Id`, `X-Idempotency-Key`, `clientIp` and every present device/location header into MDC. MDC lands in every log line of the request, so each value is cut to 256 characters there; `RequestContext` keeps the full value.
3. Sets `X-Req-Id` on the response.
4. Clears MDC when the request ends, even on failure.

Async redispatches (a controller returning `CompletableFuture`, `DeferredResult`, `Callable`) and error dispatches (`/error` after `sendError` or a filter failure) run with the same MDC as the request, so their log lines carry its `X-Req-Id`. An error dispatch of a request the filter never saw gets its own id.

The client IP deliberately ignores `X-Forwarded-For`: behind a load balancer it can carry an internal hop rather than the client. Quoting, IPv6 brackets and an IPv4 port are stripped; `for=unknown` / `for=_hidden` fall back to the transport address.

At `DEBUG` the filter also logs `Incoming request: METHOD URI | Body: …` (64 KB cap; `/actuator/**`, `/health`, `/ready` skipped). Bodies carry personal data: keep this at DEBUG. At INFO the request isn't buffered at all.

## Error envelope — `web.interceptor.GlobalExceptionInterceptor`

Every failure returns `{"s":0,"m":"<message>"}`.

| Exception | Status | `m` |
|---|---|---|
| Any `SpringboardException` | The status it carries | `userMessage()` of its `ErrorCode` |
| `MethodArgumentNotValidException` (`@Valid`) | 400 | `field: reason` of the first error, e.g. `body.name: must not be blank` |
| `HttpMessageNotReadableException` (malformed JSON) | 400 | Fixed text |
| Spring MVC 4xx errors (unknown path, wrong method, unsupported media type), `ResponseStatusException` 4xx | Their own status | Spring's detail |
| Spring MVC 5xx errors (async request timeout → 503), `ResponseStatusException` 5xx | Their own status | Generic text |
| Client disconnected mid-response (broken pipe, connection reset) | Nothing is written | — |
| Anything else | 500 | Generic text; the exception is logged, never returned |

Any status code works, including ones outside Spring's `HttpStatus` enum (e.g. a `SpringboardException` with 499). 4xx are logged at WARN; framework 5xx at ERROR without the stack trace; anything else at ERROR with it; a client disconnect at DEBUG.

The interceptor has the lowest precedence. A service that needs a different body shape for its own exception declares a `@RestControllerAdvice` with `@Order(Ordered.HIGHEST_PRECEDENCE)` that handles only that type. It must not declare `@ExceptionHandler(Exception.class)`; that is springboard's catch-all.

## Response projections — `web.projection`

A client that sends `"p": ["id","bal"]` in any `BaseRequest` body gets every `BaseDto` in the response trimmed to those wire keys.

- Include-only and exact: nothing is force-included (ask for `id` to get it), unknown keys are ignored, an empty or absent list returns the full DTO.
- The same projection applies to every `BaseDto` in the response, nested ones included.
- It trims the wire payload only; the data is still loaded in full.
- The filter is attached to `BaseDto` through a Jackson mix-in on the HTTP mapper only, so `DefaultObjectMapper` and other mappers serialize DTOs unfiltered.

## OpenAPI / Swagger UI — `web.openapi`

- Swagger UI at `GET /docs`, the spec at `GET /v3/api-docs`.
- "Authorize" offers `X-User-Id` and `X-Req-Id`.
- Every operation documents the device/location headers, `X-Tenant-Id` and `X-Idempotency-Key` as optional header parameters, and 400/404/500 responses using the `Response` schema.
- Title defaults to `spring.application.name`, version to `app.version`. Override in `application.yaml`:

```yaml
springboard:
  openapi:
    title: Cashier Service API
    description: Deposits, withdrawals and balances.
    contact-name: Payments
    contact-email: payments@example.com
    servers:
      - url: http://localhost:8080
        description: Local
```

Controller conventions: `@Tag(name, description)` per controller, `@Operation(summary, description)` per handler, `@Schema(description, example)` on DTO fields. Declare `@ApiResponse` only for something specific to the endpoint (e.g. a 402); the defaults are added already. To hide the docs in an environment, set both `springdoc.api-docs.enabled: false` (the spec at `/v3/api-docs`) and `springdoc.swagger-ui.enabled: false` (the UI) there; the UI flag alone leaves the spec served.

## Endpoint logging — `web.APIEndpointLogger`

Logs every registered `METHOD /path`, sorted, at INFO on startup.

## Defaults

Seeded at the lowest precedence by `SpringboardWebDefaultsEnvironmentPostProcessor`.

| Property | Value |
|---|---|
| `springdoc.swagger-ui.path` | `/docs` |
| `springdoc.swagger-ui.tags-sorter` / `operations-sorter` | `alpha` / `method` |
| `springdoc.swagger-ui.try-it-out-enabled`, `display-request-duration`, `persist-authorization`, `filter`, `deep-linking` | `true` |
| `springdoc.show-actuator` | `false` |
| `springdoc.paths-to-exclude` | `/error` |
| `springdoc.allowed-locales` | `en`: the spec is built and cached once, whatever `Accept-Language` a caller sends |
| `management.metrics.distribution.percentiles-histogram.http.server.requests` | `true` |
