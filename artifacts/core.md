# springboard-core

Always on a service's classpath. Nothing in it needs a web server. Package root: `com.springboard`.

## Error model — `exception/`

Every exception a service throws on purpose extends `SpringboardException`, which carries an `ErrorCode` and the HTTP status it maps to. springboard-web turns any subclass into the error envelope with that status, so a new status needs a subclass, not a handler.

| Class | Status | Thrown by |
|---|---|---|
| `ValidationException(ErrorCode, Object...)` | 400 | Services: well-formed but semantically rejected request |
| `ForbiddenException(ErrorCode, Object...)` | 403 | Services: caller missing or not allowed |
| `NotFoundException(ErrorCode, Object...)` | 404 | Services: row missing or belongs to someone else |
| `MissingUserIdException` | 403 | `RequestContext.requireUserId()` only |
| `MissingIdempotencyKeyException` | 400 | `RequestContext.requireIdempotencyKey()` only |
| `ObjectParserException` | 500 | `DefaultObjectMapper` only; propagate it |

### A service's error codes

One enum per service, implementing `ErrorCode`. Each constant pairs a **debug template** (logged, never sent) with a **user message** (returned in `m`).

```java
@RequiredArgsConstructor
public enum CashierErrorCode implements ErrorCode {
    WALLET_NOT_FOUND("wallet not found: userId=%d currency=%s", "We couldn't find that wallet."),
    BALANCE_LOW("insufficient balance: available=%d required=%d", "You don't have enough balance.");

    private final String debugTemplate;
    private final String userMessage;

    @Override
    public String format(Object... args) {
        return args == null || args.length == 0 ? debugTemplate : String.format(debugTemplate, args);
    }

    @Override
    public String userMessage() {
        return userMessage;
    }
}
```

Throw with the code and the raw arguments, never a pre-formatted string:

```java
throw new NotFoundException(CashierErrorCode.WALLET_NOT_FOUND, userId, currency);
```

A status springboard doesn't ship is a subclass:

```java
public class InsufficientBalanceException extends SpringboardException {
    public InsufficientBalanceException(long available, long required) {
        super(402, CashierErrorCode.BALANCE_LOW, available, required);
    }
}
```

`GlobalErrorCode` holds springboard's own codes; services don't reference it.

- A 4xx exception doesn't capture a stack trace: it describes the request, not a bug, and the web layer logs it without one. A 5xx keeps its trace. A cause passed in keeps its own trace either way.
- If a template doesn't fit its arguments (`%d` given a string, too few args), the message falls back to `CODE_NAME [args]` instead of the constructor throwing, which would have turned your 4xx into a 500.

## Request/response envelope — `data/`

The short JSON keys are the wire contract.

| Type | Keys |
|---|---|
| `BaseRequest<F, B>` | `f` filters, `b` body, `p` projections (`List<String>`), `o` offset (0 or more), `l` limit (1 to `BaseRequest.MAX_LIMIT`, 100) |
| `BaseResponse<D>` / `Response<T>` | `s` status, `m` message, `d` data, `p` pagination |
| `Pagination` | `t` total, `o` offset, `l` limit |
| `ResponseStatus` | `0` FAILED, `1` SUCCESS |

`o` and `l` are bean-validated: on a `@Valid` request a negative offset, or a limit below 1 or above 100, is a 400 (`limit: must be less than or equal to 100`). Both may be absent; default them in the service.

- One `*Request` / `*Response` per feature, reused across its endpoints. Filters are a nested static class on the request: `class WalletRequest extends BaseRequest<WalletRequest.WalletFilters, WalletDto>`.
- `Response<T>` is the concrete envelope; use it directly or extend `BaseResponse<D>` for a named response type.
- Null fields are omitted. Unknown fields are ignored on read.
- Jackson 3 writes keys in alphabetical order by default. Key order carries no meaning; don't assert on it.

## DTOs and mappers — `domain/`

- `BaseDto<ID>`: `id`, `crat` (createdAt), `upat` (updatedAt), `v` (version). Serializable; null fields omitted.
- `BaseMapper<Dto extends BaseDto<?>, Entity>`: MapStruct contract with `toEntity`, `fromEntity`, and `patch(patch, target)`, which copies only non-null fields (null means "leave unchanged", so a field can't be cleared through it). `patch` never copies the base fields (`id`, `version`, `createdAt`, `updatedAt`): they stay as loaded, so a body carrying another `id` or a chosen `v` can't retarget the update or defeat optimistic locking. To check a client's `v`, compare it in the Dao before patching.
- The persistent base class comes with the store module and is named after the store: `BaseJpaEntity<ID>` in `springboard-jpa` ([jpa.md](jpa.md)), `BaseMongoEntity<ID>` in `springboard-mongo` (planned). Both have the same Java fields as `BaseDto` (`id`, `createdAt`, `updatedAt`, `version`), so one `BaseMapper` maps either with no `@Mapping`. A service's persistent classes are `*Entity` in both stores (`WalletEntity extends BaseJpaEntity<Long>`, `LedgerEntity extends BaseMongoEntity<String>`).

```java
@Mapper(componentModel = "spring")
public interface WalletMapper extends BaseMapper<WalletDto, WalletEntity> { }
```

## Context headers and MDC — `context/`

`CustomHeaders` is the single list of context headers. The wire name and the MDC key are the same string.

| Group | Headers |
|---|---|
| `IDENTITY` (typed fields) | `X-Req-Id`, `X-User-Id`, `X-Tenant-Id`, `X-Idempotency-Key` |
| `DEVICE` | `X-Platform`, `X-App-Version`, `X-Build-Number`, `X-OS-Version`, `X-Device-Model`, `X-Device-Id` |
| `LOCATION` | `X-Country-Code`, `X-Country`, `X-Region`, `X-City`, `X-Location` |

Inbound, springboard-web reads every entry. Outbound, springboard-http's `ApiClient` sends every entry found in MDC ([http.md](http.md#context-headers)), and springboard-kafka writes them to record headers and reads them back into the consumer's MDC ([kafka.md](kafka.md#context-headers)). Both iterate the same enum, so a new entry flows end to end.

- `MDCContext.wrap(Runnable | Callable)` snapshots the caller's MDC **at wrap time** and restores it on the running thread, then clears it. A wrapped `Runnable` logs and swallows its exception (nothing awaits it); a `Callable` propagates it.
- `MdcTaskDecorator` (a bean) carries the submitting thread's MDC onto Spring Boot's `applicationTaskExecutor`: `@Async`, Spring MVC async requests, and anything submitted to it. Boot composes it with any `TaskDecorator` beans a service adds.
- `MdcSchedulingTaskDecorator` gives every `@Scheduled` run a fresh `X-Req-Id` when none is set. It is applied to both `SimpleAsyncTaskScheduler` (used when `spring.threads.virtual.enabled=true`) and `ThreadPoolTaskScheduler`, composed with every `TaskDecorator` bean, so a service's own decorator (tracing, security context) also runs on `@Scheduled` jobs.

## Async — `utils/Promise`, `@Async`

```java
Promise.runAsync(() -> notify(userId));                 // fire and forget, new virtual thread
List<?> results = Promise.all(List.of(() -> a(), () -> b()));   // parallel, results in input order
List<?> results = Promise.all(List.of(() -> a(), () -> b()), Duration.ofSeconds(2));   // same, with a deadline
```

Both carry the caller's MDC. `Promise.all` fails fast: the first task to fail ends the call, the other tasks are interrupted (not awaited), and the failure is rethrown as is if it's a `RuntimeException` or `Error` (so a `SpringboardException` keeps its status), wrapped in `RuntimeException` if it's checked. With a timeout, tasks still running at the deadline are interrupted and a `RuntimeException` caused by `TimeoutException` is thrown. `Promise.runAsync` threads aren't tracked: work still running at shutdown is not drained; use `@Async` for work that must finish.

Virtual threads are on by default (`spring.threads.virtual.enabled=true`, see Defaults), so Spring's own executors use them too. Don't use `synchronized` around blocking calls: it pins the carrier thread; use `ReentrantLock`.

`@EnableAsync` is on. Plain `@Async` runs on Spring Boot's `applicationTaskExecutor`: a virtual thread per task with virtual threads on, carrying the caller's MDC, configured by `spring.task.execution.*` (e.g. `simple.concurrency-limit`), and drained for up to 30 s on shutdown. `virtualThreadExecutor` is an alias of it, so `@Async("virtualThreadExecutor")` keeps working. springboard declares no `Executor` bean, because any `Executor` bean stops Boot from building `applicationTaskExecutor`; a service that declares its own `Executor` loses it (and the alias). Never create fixed thread pools for this.

## Ids — `utils/IdGenerator`

A bean that mints ULIDs (26-char Crockford base32, e.g. `01KDC3V8Z6Q4M0X9T7R2N5B1HJ`): request ids for `X-Req-Id` and `@Scheduled` runs. They sort by creation millisecond, so logs and traces order by time.

```java
String id = idGenerator.generateId();
```

- Thread-safe without locks: each id is the clock plus `ThreadLocalRandom`, so virtual threads never contend. `ulid-creator`'s `Ulid` type does the encoding; its `UlidCreator.getUlid()` takes a global lock per id and isn't used.
- Not monotonic within one millisecond, and the random part is not cryptographically secure. Use it for trace and correlation ids, never for tokens or secrets.
- To parse or validate one: `com.github.f4b6a3.ulid.Ulid.from(id)`, `Ulid.isValid(id)`, `Ulid.from(id).getInstant()`.
- Tests can replace the bean (`@ConditionalOnMissingBean`) or mock it to pin the value.

## JSON outside Spring MVC — `utils/DefaultObjectMapper`

A shared Jackson 3 `JsonMapper`: nulls omitted, unknown fields ignored, ISO-8601 dates. Failures become `ObjectParserException`.

```java
String json = DefaultObjectMapper.convertObjectToJsonString(dto);
WalletDto dto = DefaultObjectMapper.convertJsonStringToObject(json, WalletDto.class);
List<WalletDto> list = DefaultObjectMapper.convertJsonStringToObject(json, new TypeReference<List<WalletDto>>() { });
WalletDto fromMap = DefaultObjectMapper.convertValue(map, WalletDto.class);
JsonNode tree = DefaultObjectMapper.getInstance().readTree(json);
```

Where a Spring bean can be injected, prefer the `JsonMapper` bean.

## Money — `utils/CurrencyUtil`, `utils/SupportedCurrency`

Store amounts as `Long` minor units (cents). Convert to and from `BigDecimal` major units at the edges (display, provider APIs):

```java
BigDecimal major = CurrencyUtil.toMajor(1999L);                        // 19.99 (USD by default)
Long minor = CurrencyUtil.toMinor(new BigDecimal("19.99"), SupportedCurrency.USD);   // 1999
```

- `BigDecimal`, never `double`: sums and comparisons stay exact. `toMajor` is always exact, scaled to the currency's fraction digits (`2000` → `20.00`).
- `toMinor` rounds digits beyond the fraction digits half-up, away from zero (`19.995` → `2000`, `-19.995` → `-2000`); a result outside `Long` range throws `ArithmeticException`.
- A `null` amount converts to `null`.
- `SupportedCurrency` lists USD only; fraction digits come from ISO 4217. Add an entry when a service needs one.

## Metrics — `metrics/MetricsClient`

Facade over Micrometer for business metrics. JVM, HTTP, pool and client metrics are already instrumented by Spring Boot.

```java
metricsClient.incrementCounter("cashier.deposit", "currency", "USD", "outcome", "ok");
metricsClient.timeSupplier("cashier.psp.latency", () -> psp.charge(req), "psp", "stripe");
metricsClient.recordDistribution("cashier.batch.size", batch.size());
metricsClient.registerGauge("cashier.pending", pendingQueue, Queue::size);
```

Tags are `k, v, k, v`; an odd count throws. A null value is recorded as `none` instead of throwing in your business code. **Tag values must be bounded** (currency, outcome, provider). Never tag with user ids, request ids or other unbounded strings.

## Logging

`log4j2-spring.xml` and `log4j2.component.properties` ship in the jar.

- Profiles `prod` or `dev`: ECS JSON lines on stdout, with `service.name` / `service.version` from `spring.application.name` / `app.version` and every MDC entry as a top-level field (`trace_id`, `span_id`, `X-Req-Id`, …), each once.
- Any other profile: coloured text, `[time] [LEVEL] [thread] [X-Req-Id] [trace_id] [X-User-Id] logger - message`. Empty MDC slots print `[--]`.
- All loggers are async (Disruptor), garbage-free mode is on, message lookups (Log4Shell) are off.
- The async ring buffer holds 64K events: about 14 MB of heap at startup and about 40 MB once every slot has been used (measured). If it fills, INFO/DEBUG/TRACE are dropped rather than stalling request threads (`log4j2.asyncQueueFullPolicy=Discard`, `log4j2.discardThreshold=INFO`). WARN and ERROR can be lost too: the first one waits for a slot, but Log4j 2.26 then reads the buffer as over capacity and drops every level until it drains. With stdout blocked, 58–90% of WARN lines were lost in measurement, so errors survive only while stdout keeps up.
- Levels: `logging.level.<package>` in `application.yaml`. A different layout: ship your own `log4j2-spring.xml`; it replaces this one entirely.
- In the pattern use `%equals{%X{key}}{}{--}`, never `%X{key:-default}`: Log4j 2 splits hyphenated keys at the wrong dash and prints nothing.
- Never promote `X-Req-Id` / `X-User-Id` to log labels or indexed keys; they are high-cardinality.

## Defaults

Seeded at the lowest precedence by `SpringboardCoreDefaultsEnvironmentPostProcessor`; a service's config wins.

| Property | Value |
|---|---|
| JVM default time zone, `spring.jackson.time-zone` | UTC |
| `spring.threads.virtual.enabled` | `true`: Jetty requests, Spring's default `@Async` executor and `@Scheduled` run on virtual threads. Set `false` to opt out. |
| `spring.task.execution.shutdown.await-termination` / `await-termination-period` | `true` / `30s`: on shutdown, `@Async` work still running gets up to 30 s to finish before pools close |
| `management.endpoints.web.exposure.include` | `health,info,prometheus` |
| `management.endpoint.health.show-details` | `when-authorized` |
| `management.prometheus.metrics.export.enabled` | `true` |
| `management.metrics.tags.service` | `${spring.application.name:unknown-service}` |

## Libraries to reach for

Already on the classpath from `springboard-core`; use them before hand-rolling.

- **`org.apache.commons.lang3`**: `StringUtils` (`isBlank`, `isNumeric`, `defaultIfBlank`, `abbreviate`, `substringBetween`), `ObjectUtils.defaultIfNull` / `firstNonNull`, `ExceptionUtils.getStackTrace`, `BooleanUtils`, `ArrayUtils`, `Validate.notNull` / `notBlank`. Write `StringUtils.isBlank(s)`, not `s == null || s.trim().isEmpty()`.
- **`org.apache.commons.collections4`**: `CollectionUtils.isEmpty` / `emptyIfNull` / `union` / `intersection`, `MapUtils.isEmpty` / `getObject`, `ListUtils.partition`, `SetUtils`. Write `CollectionUtils.isEmpty(c)`, not `c == null || c.isEmpty()`.
- **Guava (`com.google.common.*`)**: `Preconditions.checkArgument` / `checkState`, `ImmutableList` / `ImmutableSet` / `ImmutableMap`, `Lists.partition`, `Maps.uniqueIndex`, `Sets.difference`, `Splitter` / `Joiner`, `Stopwatch`, `Throwables.getRootCause`; multimaps and bimaps when you really need them.
- **Springboard**: `CurrencyUtil` for minor ↔ major money conversion instead of hand-rolled `/ 100.0`; `DefaultObjectMapper` for ad-hoc JSON (failures become `ObjectParserException`; `getInstance()` for `readTree` / node mutation); `Promise.runAsync` / `Promise.all` for virtual-thread fan-out instead of `CompletableFuture.supplyAsync`; `MetricsClient` instead of `Counter.builder(...).register(registry)` scattered through the code; `MDCContext.wrap` for a task handed to your own executor.

Order of preference:

1. A springboard utility, built for this stack.
2. Apache Commons or Guava.
3. The JDK, for trivial cases.
4. Hand-rolled, only when none of the above fit.
