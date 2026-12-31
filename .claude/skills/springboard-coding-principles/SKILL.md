---
name: springboard-coding-principles
description: Coding principles for springboard and every service built on it — OO basics (encapsulation, composition over inheritance, single responsibility), pragmatic SOLID (no interfaces without a real second implementation), clean code (names, small functions, why-not-what comments, no dead code, fail fast at boundaries, Lombok, constructor injection, no synchronized, no private static methods), the scalability and performance checklist (stateless services, virtual threads + Promise, pagination, bulk operations, pool sizing and outbound backpressure, bounded metric tags, JPA discipline, transactions, indexes matching query patterns, cache-aside with TTLs), design patterns to pick from, and reuse before build. Use when writing new classes or services, reviewing code, proposing refactors, or making architecture trade-offs in springboard or any service built on it.
---

# Coding principles

Applies to springboard and to every service built on it. Use it when writing new classes, reviewing code, proposing refactors or making architecture trade-offs.

## Object-oriented basics

- **Encapsulation**: state is exposed through accessors (Lombok), never public fields. State changes go through service methods, not direct mutation from controllers.
- **Composition over inheritance**: inherit only where it's established (entities, DTOs, mappers, exceptions extending the springboard bases). Compose everything else through constructor injection (`@RequiredArgsConstructor`).
- **Single responsibility per class**: controller does HTTP shape, service does orchestration and transaction boundaries, Dao does persistence, mapper does entity↔DTO. Business rules don't leak into controllers; persistence chatter doesn't leak into services.

## SOLID, pragmatically

- **S**: a 300-line service doing six unrelated workflows is a smell; split it.
- **O**: extend behaviour through composition or strategy beans, not new `if/else` branches. A new OTP channel implements the sender interface and registers as a qualified bean; it doesn't fork `OtpService.issue`.
- **L**: subclasses honour the parent's contract.
- **I + D**: add an interface only when polymorphism is real: a strategy with several implementations, a port/adapter boundary, or a published API. Daos and services have one implementation each, so they have no interfaces. When an interface is warranted, keep it to what callers use.

## Clean code

- **Names communicate intent**: `findActiveByCountryCode`, not `query1`; `referralCode`, not `rc`. Abbreviate only the universal (`id`, `url`).
- **Small functions that do one thing.** A method that needs section comments wants those sections extracted.
- **Comments explain why, not what.** Default to none.
- **No dead code**, no `// TODO: figure out later`, no commented-out blocks. Remove imports and methods your change left unused.
- **Fail fast at boundaries** (validation in controllers, constraints in the schema). Trust internal callers: no defensive null checks for arguments they always provide.
- **Lombok over boilerplate**: `@Data`, `@Builder`/`@SuperBuilder`, `@RequiredArgsConstructor`, `@Slf4j`.
- **Constructor injection only**; never `@Autowired` on fields.
- **No `synchronized`** (it pins virtual threads); use `ReentrantLock`.
- **No `private static` methods**; utility classes expose `public static` and a private constructor.

## Scalability and performance

- **Stateless services**, horizontally scalable without sticky sessions. The only request-scoped state is `RequestContext`; everything else is a thread-safe singleton.
- **Virtual threads**: on by default via springboard (`spring.threads.virtual.enabled=true`); don't turn them off without a reason. New async paths use `Promise.runAsync` / `Promise.all` (virtual threads + MDC), never `Executors.newFixedThreadPool`.
- **Pagination is mandatory** on list endpoints (`o`/`l` in, `t` out).
- **Bulk beats per-row loops**: `saveAll(list)` over a loop of `save`; batched Redis commands over single ones.
- **Async logging** is configured; never `System.out.println`.
- **Pools and outbound backpressure** (HikariCP, Redisson, each `ApiClient`'s Reactor Netty pool: max connections, acquire timeouts) are configured per environment in `application.yaml`, never hard-coded.
- **Metric tags are bounded** (currency, outcome, provider). Never user ids or request ids.

Apply these as the matching springboard modules land:

- **JPA**: no N+1 (fetch joins or `@BatchSize`); projections when you need a few columns of a wide entity; `@Transactional(readOnly = true)` on read paths; map entities to DTOs immediately, inside the Dao.
- **Transactions**: the service owns the `@Transactional` boundary; any method with two or more writes needs one. It is ignored on private/protected/package-private/final methods and on self-invocation. Spring rolls back on unchecked exceptions only. Keep remote calls outside the transaction.
- **Indexes match query patterns**: every `findByX` implies an index led by `X`. Extend an existing composite index whose leading columns match before adding a new one; equality columns first, range/sort columns last. New indexes go in a new non-transactional `V*__` migration with `CREATE INDEX CONCURRENTLY`; never edit an applied migration.
- **Caching**: cache-aside for hot reads, TTLs that encode staleness tolerance (profile: minutes; OTP: the TTL is the expiry), evict on writes the TTL can't absorb, keys namespaced per domain through a `CacheKeys` enum.

## Design before code

For any non-trivial feature, decide what varies and what stays fixed, then pick a pattern only if it removes real branching or duplication now:

| Situation | Pattern |
|---|---|
| Varying provider or algorithm | Strategy (+ a map of beans to select it) |
| Fixed flow, varying steps | Template Method |
| Lifecycle with transitions (orders, payouts, KYC) | State machine |
| Ordered checks | Chain of Responsibility |
| Wrapping an external API | Adapter |
| Cross-cutting behaviour (caching, retries, metrics) | Decorator / Proxy |
| Side effects after a state change | Domain events |

Before building, look for an existing implementation to reuse or extend. Copying more than ~20% of an existing file is the signal to extract a shared abstraction instead.

## When in doubt

- Smaller is better than bigger: commits, classes, methods, interfaces.
- Boring is better than clever.
- The pattern already in the codebase wins over the one you read about yesterday.
