# springboard-redis

Opt-in Redis on Redisson: a client builder with fail-fast defaults, `RedisClient` (buckets, hashes, sorted sets, counters, bitmaps, scripts, batches), `CacheKeyFormatter`, distributed locks, pub/sub, streams and a job queue.

```xml
<dependency>
  <groupId>com.springboard</groupId>
  <artifactId>springboard-redis</artifactId>
</dependency>
```

## The client is the service's

springboard doesn't create a `RedissonClient`. The service declares one, built with `RedissonClientBuilder`, and everything in this module switches on only when that bean exists (`@ConditionalOnBean(RedissonClient.class)`). A service that pulls the module in but declares no client gets no Redis beans and doesn't try to connect.

```java
@Configuration
public class RedisConfig {

    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(@Value("${cache.uri}") String uri,
            @Value("${spring.application.name}") String name) {
        return RedissonClientBuilder.builder().uri(uri).applicationName(name).build();
    }
}
```

Plain Redisson is used, not its Spring Boot starter ([D-032](DECISIONS.md)).

### Endpoints in `application.yaml`

`RedisEndpointConfig` is one endpoint as a yaml block: `mode`, `uri`, `connection-pool-size`, `connection-minimum-idle-size`, `subscription-connection-pool-size`, `subscriptions-per-connection`, `timeout-ms`, `connect-timeout-ms`, `retry-attempts`, `retry-interval-ms`, `idle-connection-timeout-ms`, `read-mode`. Only `uri` is required; what a block leaves out keeps the builder's default. Every key, with what it does, is in [Configuration reference](#configuration-reference). The service picks the prefix and binds it on a `@Bean` method; a missing `uri`, an unknown mode or a pool below 1 fails startup ([D-034](DECISIONS.md)).

```yaml
cache:
  uri: ${CACHE_URI:redis://localhost:6379}
```

```java
@Bean
@ConfigurationProperties("cache")
public RedisEndpointConfig cacheEndpoint() {
    return new RedisEndpointConfig();
}

@Bean(destroyMethod = "shutdown")
public RedissonClient redissonClient(RedisEndpointConfig cacheEndpoint,
        @Value("${spring.application.name}") String name) {
    return RedissonClientBuilder.from(cacheEndpoint).applicationName(name).build();
}
```

### One Redis or several

By default one client serves everything. A service can move any area to its own Redis by declaring a `RedissonClient` bean with the area's name ([D-033](DECISIONS.md)):

| Area (`RedisArea`) | Bean name | Beans that use it |
|---|---|---|
| `CACHE` | `cacheRedissonClient` | `RedisClient` |
| `LOCK` | `lockRedissonClient` | `DistributedLockClient` |
| `MESSAGING` | `messagingRedissonClient` | `RedisPubSubClient`, `RedisStreamClient` |
| `QUEUE` | `queueRedissonClient` | `QueueFactory` |

An area with no bean of its own uses the main client: the only `RedissonClient` not named for an area or, when there are several, the `@Primary` one. Areas share an endpoint through one bean with several names. If no main client can be found, the service fails at startup with a message naming the bean to add.

Every area falls back the same way. Without a `lockRedissonClient`, locks run on the main client; without a `messagingRedissonClient`, pub/sub and streams do; without a `queueRedissonClient`, the job queue does. The two setups below differ only in config. The code that uses Redis is the same in both: it injects the springboard clients with no qualifier.

#### Setup 1: just a cache Redis

Everything runs on one Redis: the cache, locks, pub/sub, streams and the job queue.

```yaml
cache:
  uri: ${CACHE_URI:redis://localhost:6379}
```

```java
package com.example.live.config;

import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.springboard.redis.cache.RedisEndpointConfig;
import com.springboard.redis.cache.RedissonClientBuilder;

@Configuration
public class RedisConfig {

    @Bean
    @ConfigurationProperties("cache")
    public RedisEndpointConfig cacheEndpoint() {
        return new RedisEndpointConfig();
    }

    // The only client: the cache, locks, pub/sub, streams and the job queue all run on it.
    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(RedisEndpointConfig cacheEndpoint,
            @Value("${spring.application.name}") String applicationName) {
        return RedissonClientBuilder.from(cacheEndpoint).applicationName(applicationName).build();
    }
}
```

#### Setup 2: a cache Redis and a separate messaging Redis

For a service whose real-time traffic shouldn't compete with its cache. Pub/sub and streams move to the messaging Redis; the cache, locks and the job queue stay on the cache Redis. Locally both URIs default to the same server, and each environment points `MESSAGING_REDIS_URI` at its own.

```yaml
cache:
  uri: ${CACHE_URI:redis://localhost:6379}
messaging:
  uri: ${MESSAGING_REDIS_URI:redis://localhost:6379}
  connection-pool-size: ${MESSAGING_REDIS_CONNECTION_POOL_SIZE:16}
```

```java
package com.example.live.config;

import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.springboard.redis.cache.RedisEndpointConfig;
import com.springboard.redis.cache.RedissonClientBuilder;

@Configuration
public class RedisConfig {

    @Bean
    @ConfigurationProperties("cache")
    public RedisEndpointConfig cacheEndpoint() {
        return new RedisEndpointConfig();
    }

    @Bean
    @ConfigurationProperties("messaging")
    public RedisEndpointConfig messagingEndpoint() {
        return new RedisEndpointConfig();
    }

    // The main client: the cache, locks and the job queue.
    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(RedisEndpointConfig cacheEndpoint,
            @Value("${spring.application.name}") String applicationName) {
        return RedissonClientBuilder.from(cacheEndpoint).applicationName(applicationName).build();
    }

    // The bean name moves pub/sub and streams here. Name it {"messagingRedissonClient",
    // "queueRedissonClient"} to move the job queue too.
    @Bean(destroyMethod = "shutdown")
    public RedissonClient messagingRedissonClient(RedisEndpointConfig messagingEndpoint,
            @Value("${spring.application.name}") String applicationName) {
        return RedissonClientBuilder.from(messagingEndpoint).applicationName(applicationName + "-messaging").build();
    }
}
```

#### The code, the same in both setups

```java
package com.example.live.domain.auction.service;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;

import com.springboard.redis.cache.CacheKeyFormatter;
import com.springboard.redis.cache.RedisClient;
import com.springboard.redis.lock.DistributedLockClient;
import com.springboard.redis.messaging.pubsub.RedisPubSubClient;
import com.springboard.redis.messaging.stream.RedisStreamClient;
import com.example.live.domain.auction.model.BidPlaced;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AuctionService {

    private static final String AUCTION = "Auction:%{auctionId}";    // a CacheKeys entry in a real service

    private final RedisClient redisClient;              // cache Redis
    private final DistributedLockClient lockClient;     // cache Redis
    private final RedisPubSubClient pubSubClient;       // messaging Redis if declared, else cache Redis
    private final RedisStreamClient streamClient;       // messaging Redis if declared, else cache Redis

    public void placeBid(Long auctionId, Long userId, long amount) {
        String auction = auctionId.toString();
        lockClient.runWithLock(CacheKeyFormatter.getLockKey(AUCTION, auction), 2, TimeUnit.SECONDS, () ->
                redisClient.addToSortedSetWithScore(CacheKeyFormatter.getDataKey(AUCTION, auction), userId, (double) amount));

        pubSubClient.publish("auction:" + auction, new BidPlaced(auctionId, userId, amount));       // every pod's sockets
        streamClient.add("auction-bids", Map.of("auctionId", auction, "userId", userId.toString(),
                "amount", Long.toString(amount)), 100_000);                                        // one consumer per group
    }
}
```

In Setup 1 the sorted set and the `auction-bids` stream are both on the cache Redis. In Setup 2 the sorted set and the lock stay there, while the stream and the published message go to the messaging Redis. With two clients, a class that needs a raw `RedissonClient` injects it by name: `RedissonClient messagingRedissonClient`.


Only these four areas can be moved. A lock and the data it guards are on different servers once `CACHE` and `LOCK` are split, which is fine: the lock is only coordination. Each client has its own pools, so a second endpoint doubles the connections a pod opens.

### `RedissonClientBuilder` — `com.springboard.redis.cache`

| Setting | Default | Notes |
|---|---|---|
| `mode` | `standalone` | `cluster` or `replicated`: `uri` is then comma-separated nodes |
| `timeoutMs` | 1000 | How long a command waits for Redis |
| `retryAttempts` / `retryIntervalMs` | 1 / 500 | One retry after a fixed 500 ms |
| `connectTimeoutMs` | 1000 | Redisson's own default is 10 s |
| `connectionPoolSize` / `connectionMinimumIdleSize` | 64 / 24 | Per node; master and replica pools in cluster/replicated mode. Minimum idle left unset is 24 or the pool size, whichever is smaller, so a pool of 10 needs no idle setting |
| `subscriptionConnectionPoolSize` / `subscriptionsPerConnection` | 50 / 50 | 2,500 subscriptions per client, shared by pub/sub channels, lock waiters and each queue's channels |
| `idleConnectionTimeoutMs` | 10000 | |
| `readMode` | `MASTER` | `SLAVE` spreads reads to replicas, where stale reads are acceptable |
| `applicationName` | none | Sent as `CLIENT SETNAME`; shows in `CLIENT LIST` |

A command against a Redis that stops answering fails in about 2.5 s (1 s, 500 ms, 1 s), measured by `RedisFailFastIntegrationTest` against a paused container; the client recovers when Redis answers again. Raise `timeoutMs` for a service that runs slow scripts.

A command waiting for a free pooled connection waits at most `retryIntervalMs × (retryAttempts + 1)` (1 s with the defaults), then fails with `RedisTimeoutException: Unable to acquire connection`, whatever the pool size. `timeoutMs` doesn't apply to that wait. Under a burst that empties the pool, raise `retryIntervalMs` (and the pool), not `timeoutMs`.

Every lock wait, pub/sub channel and queue channel takes one subscription on its client. Past the 2,500, a lock wait fails early with a 409 and a subscribe throws `RedisTimeoutException`.

The client connects when built, so a service whose Redis is unreachable fails at startup.

Values are JSON through Redisson's `TypedJsonJackson3Codec` on a copy of `DefaultObjectMapper`. The codec decodes untyped and reads a JSON decimal as `BigDecimal`, so a money amount keeps every digit and its scale (`123456789012345678.90` round-trips exactly; through `double` it came back as `1.2345678901234568E+17`). `getFromBucket(key, Object.class)` therefore hands back a `BigDecimal`, not a `Double`, for a decimal.

## `RedisClient` — `com.springboard.redis.cache`

Every read takes the class to convert to and returns `Optional.empty()` for a missing key. Every `*Async` method returns a `RedisCommand` instead of running; `execute(List<RedisCommand>)` sends them all in one `RBatch` round-trip. An `*Async` read returns a `RedisResult<T>`, a `RedisCommand` whose `get()` gives its reply once the batch has run. TTLs are `Duration`s.

| Area | Methods |
|---|---|
| Buckets | `existsInBucket`, `setInBucket`, `setInBucketWithTTL`, `setInBucketIfAbsent` (`SET NX`, optional TTL: dedup and idempotency keys), `setInBucketKeepTtl`, `getFromBucket`, `getAllFromBuckets` (one `MGET`, missing keys left out), `getAndDeleteFromBucket` (atomic consume-once), `getAndSetInBucket`, `getFromBucketAndExpire` (sliding expiry), `deleteBucket` |
| Keys | `getTtl` (empty for a missing key or one with no TTL), `expire`, `persist`, `deleteKeys`, `countExisting` |
| Hashes | `existsInMap`, `existsHashInMap`, `putInMap`, `putInMapIfAbsent`, `incrementInMap`, `putAllInMap` / `putAllInMapWithTTL` (one script; a `null` property removes its field), `getAllFromMap` (all fields, or a projection), `getValueFromMap`, `removeFromMap`, `deleteMap` |
| Sorted sets | add: `addToSortedSet` (score = now), `addToSortedSetWithScore`, `addAllToSortedSet`, `addToSortedSetIfAbsent`, `addToSortedSetIfGreater`, `incrementScore`. Read: `getAllFromSortedSetAscending` / `Descending`, `getValuesWithScoresAscending` / `Descending` (`ScoredValue<T>`), `getRangeByScore` / `Descending` / `WithScores` / `WithScoresDescending` (inclusive, paged by offset and count), `getScore`, `getScores`, `getRank`, `getReverseRank`, `getSortedSetSize`, `countInScoreRange`. Remove: `removeFromSortedSet`, `removeRangeByRank`, `removeRangeByScore`, `trimSortedSetToTop` (keep the top N), `popLowest`, `popHighest`, `deleteSortedSet` |
| Sets | `addToSet`, `addAllToSet`, `removeFromSet`, `isMemberOfSet`, `getMembersPresentInSet`, `getAllFromSet`, `getSetSize`, `deleteSet` |
| Counters | `getCounter`, `incrementCounter`, `incrementCounterBy`, `decrementCounter`, `incrementCounterWithTTL` (TTL pinned on the first increment, or on a counter found without one, atomically: the fixed-window rate-limit primitive) |
| Bitmaps | `getBit`, `getBits`, `setBit`, `setBitIfExists`, `replaceBitsWithTTL`, `populateBitsIfAbsentWithTTL`, `deleteBitSet` |
| Scripts, batches | `executeScript`, `execute(List<RedisCommand>)` |

Every `*WithTTL` method rejects a TTL under 1 ms or over a century before touching Redis: `PEXPIRE` with zero deletes the key, and an overflowing one fails after the write has landed, leaving a key that never expires. Bit offsets are checked against `SETBIT`'s range, 0 to 2³²−1.

**Retries.** The client retries a command whose reply timed out, and Redis may have run the first attempt. A plain write keeps that retry, since running it twice changes nothing. A call that a second run would change is sent once instead, and on a timeout throws with its outcome unknown: Lua scripts (`executeScript`, `incrementCounterWithTTL`, `populateBitsIfAbsentWithTTL`), batches, `getAndDeleteFromBucket`, `getAndSetInBucket`, pops, `deleteKeys`, and every add or remove that reports whether it changed something. Redisson never retries increments itself. Before this, a stall of 1 to 2 s ran up to one call per pooled connection twice, each reported to the caller as a single success. The same rule covers `RedisPubSubClient.publish`/`publishRaw` (a re-sent PUBLISH reaches every subscriber twice) and the job queue's scripts and `saveAll` pipeline (a re-sent `addJob` enqueues the job twice, a re-sent `finishJob` requeues a retry twice).

`execute` pipelines the commands; it isn't a transaction, so another client's commands can land between them.

Members of sets and sorted sets, map fields and script arguments go through the JSON codec, so a lookup matches only a value of the same Java shape that was written: the String `"42"` and the Long `42` are different members.

```java
String profileKey = CacheKeyFormatter.getDataKey("User:%{userId}:Profile", userId);
redisClient.setInBucketWithTTL(profileKey, profile, Duration.ofMinutes(5));

RedisResult<Long> hits = redisClient.incrementCounterWithTTLAsync(rateKey, Duration.ofMinutes(1));
redisClient.execute(List.of(redisClient.setInBucketAsync(profileKey, profile), hits));
long count = hits.get();
```

## `CacheKeyFormatter` — `com.springboard.redis.cache`

Keys come from `%{name}` templates in a service's `cache/CacheKeys` enum, under one of four prefixes: `getConfigKey` (`Config:`), `getDataKey` (`Data:`), `getLockKey` (`Lock:`), `getQueueKey` (`Queue:`). One template can serve a data key and a lock key.

```java
CacheKeyFormatter.getDataKey("User:%{userId}:Profile", "42");   // Data:User:42:Profile
CacheKeyFormatter.getLockKey("User:%{userId}:Profile", "42");   // Lock:User:42:Profile
```

Arguments bind by position; the placeholder names only document the order. A wrong count or a null/blank argument throws `IllegalArgumentException`. Each template is parsed once per JVM and cached, up to 10,000 templates; past that they're parsed on every call. Templates must be constants: build the variable part as an argument, never into the template. An argument containing `:` can make two keys collide (`a:b` + `c` and `a` + `b:c`).

## `DistributedLockClient` — `com.springboard.redis.lock`

| Method | Behaviour |
|---|---|
| `lock(key, wait, unit)` | Waits up to `wait`; the lease is renewed by Redisson's watchdog while the JVM lives and expires ~30 s after it dies |
| `lock(key, wait, lease, unit)` | Explicit lease, no watchdog: released after `lease` whatever the holder is doing |
| `unlock(key)` | Releases if this thread holds it, otherwise does nothing; releases even when the thread is interrupted |
| `runWithLock` / `callWithLock` | Lock, run, unlock in `finally` |

A lock that isn't acquired in time, or an interrupt before or during the wait, throws `LockAcquireException` (HTTP 409, `RedisErrorCode.LOCK_ACQUIRE_ERROR`) with the interrupt flag kept. A thread already interrupted is refused before Redis is asked. An interrupt during the wait cancels the attempt rather than releasing the lock: if the attempt still takes the lock afterwards, Redisson releases that one hold, so a hold the thread already had on the same (reentrant) lock is kept. A lock belongs to the thread that took it: work handed to `Promise.runAsync` can't release it. Prefer `runWithLock`/`callWithLock`.

A release that fails (Redis stalls past the timeout) throws from `unlock`, but the watchdog stops renewing first, so the lock expires within 30 s instead of being held for as long as the pod lives. `runWithLock`/`callWithLock` don't throw it after the action succeeded: they log a WARN and return the result, because the action's work is done and an exception would invite a retry that does it twice. When the action threw, the action's exception is what you get, with the release failure added as suppressed.

Each waiting `lock` call takes one subscription on its client until it gets the lock or gives up ([`RedissonClientBuilder`](#redissonclientbuilder--comspringboardrediscache)).

```java
lockClient.runWithLock(CacheKeyFormatter.getLockKey("Wallet:%{walletId}", walletId), 2, TimeUnit.SECONDS,
        () -> walletService.debit(walletId, amount));
```

## Pub/sub — `com.springboard.redis.messaging.pubsub`

`RedisPubSubClient`: `publish(channel, payload)` serializes to JSON, `publishRaw` sends a string as is; `subscribe(channel, type, handler)` and `subscribeRaw` return a `RedisPubSubSubscription` to `close()`. `onSubscribed(channel, action)` runs on every (re)subscribe; register it before `subscribe`.

Fire-and-forget: every subscriber gets a copy, nothing is stored, and messages published while a subscriber is disconnected are lost. Topics use `StringCodec`, so non-Java subscribers read plain JSON. A message that fails to parse, or a handler that throws, is logged and skipped.

Each subscription runs its handler on a virtual thread of its own, in arrival order, so a slow handler delays only its own channel, not other channels, lock releases or the job queue. Messages wait in a backlog of 10,000 per subscription; past that they're dropped with a WARN at most every 10 s, rather than filling the heap. `close()` stops the handler thread and drops what's still waiting.

Every subscription takes one of the client's 2,500 subscriptions ([`RedissonClientBuilder`](#redissonclientbuilder--comspringboardrediscache)). Prefer a few channels carrying a discriminated payload over a channel per entity. Redis disconnects a subscriber whose unread output passes `client-output-buffer-limit pubsub` (32 MB, or 8 MB for 60 s), for example during a long GC pause on a busy channel; Redisson re-subscribes and the messages in between are lost. Send ids, not whole documents.

## Streams — `com.springboard.redis.messaging.stream`

`RedisStreamClient`: `add(stream, fields, maxLen)` (approximate `MAXLEN ~` trimming), `createGroup` (idempotent, starts at the end), `createGroupFromStart`, `readGroup`, `ack`, `autoClaim` (one page of the pending list from a cursor: pass `ClaimedEntries.nextId()` back until `isLast()`). Durable, and each entry goes to one consumer in a group: use streams when exactly one pod should act, pub/sub to fan out.

`RedisStreamConsumer` runs the loop for you: one virtual thread reads and handles entries, acking a batch's handled entries in one `XACK` after the batch; another reclaims entries a dead consumer left unacked, sweeping the whole pending list every `reclaimInterval`, a page of `batchSize` at a time, so entries that keep failing don't hide the ones behind them. A page is claimed all at once, so `batchSize` × the slowest handler must stay well under `reclaimIdle`, or another pod claims the page's tail and runs it at the same time. `close()` lets the entry being handled finish and leaves the rest of its batch pending for reclaim. Both recreate the group if the stream was deleted, at the start of the new stream, so entries written before the group came back are still delivered. A group deleted on its own (`XGROUP DESTROY`) while its stream stays is recreated at the start too, so every entry still in the stream is delivered again: one more reason handlers must be idempotent.

```java
RedisStreamConsumer consumer = RedisStreamConsumer.builder()
        .streamClient(streamClient)
        .stream("orders").group("billing").consumer(podName)   // unique per pod
        .handler(fields -> billingService.charge(fields))
        .build();
consumer.start();      // after the context is up
consumer.close();      // on shutdown: drains, interrupts only past blockTimeout + closeTimeout
```

| Builder setting | Default |
|---|---|
| `batchSize` (entries per read and per `XAUTOCLAIM` page) | 10 |
| `blockTimeout` (`close()` waits out a read in progress, and Spring closes consumers one after another) | 1 s |
| `errorBackoff` | 5 s |
| `reclaimIdle` (how long an entry sits unacked before another consumer may take it) | 60 s |
| `reclaimInterval` | 30 s |
| `closeTimeout` | 5 s |

Delivery is at-least-once, so handlers must be idempotent. A handler that throws leaves its entry pending, to be reclaimed and retried.

## Job queue — `com.springboard.redis.queue`

A Redis-backed job queue with delayed jobs, retries with backoff, stall recovery and per-job events. The keys live under `Queue:<name>:*`; the work is done by Lua scripts loaded once per connection (`springboard/redis/queue/lua/`).

`QueueFactory` (a bean when a `RedissonClient` exists) owns one `Queue<T>` per name and closes them on shutdown:

```java
Queue<Email> emails = queueFactory.queue("emails", Email.class);

emails.createJob(new Email(to, subject)).retries(3).backoff("exponential", 1_000).delayFor(Duration.ofMinutes(5)).save();

emails.newWorker()
        .concurrency(4)
        .handler(job -> mailClient.send(job.getData()))
        .onFailed((job, error) -> log.warn("email {} failed", job.getId(), error))
        .start();
```

- **Jobs**: `retries(n)`, `backoff("immediate" | "fixed" | "exponential", delayMs)`, `timeout(...)`, `delayUntil(...)` / `delayFor(...)`, `save()` / `saveAsync()`; `Queue.saveAll` writes in chunks of `save-all-chunk-size`.
- **Inspection**: `getJob`, `getJobs(JobState, start, end)`, `checkHealth()` (counts per state), `removeJob`, `retryJob`.
- **Events**: a `QueueListener` gets local callbacks (`onSucceeded`, `onRetrying`, `onFailed`, `onStalled`, ...) and, with `get-events`, the `onJob*` events from every pod. Listener callbacks are dispatched on one thread through a bounded queue; when it is full, events are dropped and counted (`droppedEvents()`), never blocking a worker. This pod's failure outcomes (`onRetrying`, `onFailed`, `onFailedFatal`) are the exception: they go through a second thread that never drops, and the worker waits when its queue is full. A listener can be called on both threads at once, so it must be thread-safe.
- **Correlation**: the producer's `X-Req-Id` is stored with the job and restored into MDC while the handler runs.
- **Stalls**: a job whose worker died is detected by the stall check (`stall-interval`) and put back in `waiting`.
- **Delayed jobs** are promoted to `waiting` by instances with `activate-delayed-jobs: true` (the default).
- **Timeouts**: a timed-out job is finished as failed at once, but a handler that ignores the interrupt keeps running and keeps its concurrency slot until it returns, so `concurrency` bounds the handlers actually running. A handler whose thread hadn't started when the timeout fired never runs.
- **Connections**: each worker fetcher holds a pooled connection for its whole blocking pop, idle or not. When the workers of every queue on a client would leave fewer than a quarter of its pool (at least 8) free, `process` logs a WARN: the cache, locks and the queue's own `finishJob` on that client would wait for a connection. Raise `connection-pool-size`, lower concurrency, or give the queue its own client.
- **Job cache** (`store-jobs`): a job that finishes is evicted even when its event arrives before the save that cached it returned; `getJob` doesn't cache a job that has already finished.

Properties go under `springboard.redis.queue` and are validated at startup; every one is listed, with its default and what it does, in [Configuration reference](#configuration-reference).

Each queue owns a few threads for its lifetime: workers and fetchers on virtual threads, plus an event-dispatch thread, a failure-callback thread, a two-thread stall monitor and, with delayed activation, a timer thread. `close()` drains them. It doesn't interrupt a fetcher mid-pop, since that throws away the id it was popping and strands the job in `active`; it waits for the pop to finish (at most `poll-timeout`) and puts whatever it returned back in `waiting` for another worker, since the queue may already have stopped draining. `close-timeout` can be shorter than `poll-timeout`.

## Configuration reference

Everything springboard-redis reads from `application.yaml`. There are two kinds of setting:

- **Endpoint blocks:** one per Redis server, under prefixes the service chooses.
- **Queue settings:** fixed under `springboard.redis.queue`.

Both are validated at startup: a bad value fails the service before it takes traffic.

Not in yaml, set in code instead:

- `applicationName` on `RedissonClientBuilder`. The examples pass `spring.application.name`.
- Each stream consumer's builder settings (see [Streams](#streams--comspringboardredismessagingstream)).
- Per-job and per-worker options such as `retries`, `backoff` and `concurrency`.

### Endpoint blocks (`RedisEndpointConfig`)

Each Redis server gets one block. The cache, locks, messaging and the job queue all take the same keys. A service declares only the blocks it needs: an area without its own block and bean shares the main client ([One Redis or several](#one-redis-or-several)). Each block is bound by a `@Bean @ConfigurationProperties("<prefix>") RedisEndpointConfig` method in the service. Only `uri` is required.

**Every key, with its default.** A key left out takes the default, which is `RedissonClientBuilder`'s.

| Key | Default | What it does |
|---|---|---|
| `mode` | `standalone` | `standalone`, `cluster` or `replicated`; anything else fails startup |
| `uri` | none (required) | One `redis://host:port` (`rediss://` for TLS); comma-separated nodes in cluster or replicated mode |
| `connection-pool-size` | `64` | Command connections per node (master and each replica in cluster/replicated mode). At least 1 |
| `connection-minimum-idle-size` | `24`, or the pool size if smaller | Connections opened at startup and kept open; above the pool size fails startup |
| `subscription-connection-pool-size` | `50` | Connections for pub/sub subscriptions |
| `subscriptions-per-connection` | `50` | Subscriptions sharing one subscription connection. With the pool, 2,500 per client, shared by pub/sub channels, lock waiters and queue channels |
| `timeout-ms` | `1000` | How long a command waits for the reply before it fails or is retried |
| `connect-timeout-ms` | `1000` | How long opening a connection may take (Redisson's own default is 10 s) |
| `retry-attempts` | `1` | Retries after a timeout or a lost connection; `0` disables them |
| `retry-interval-ms` | `500` | Fixed pause before each retry. With the defaults, a call to a dead Redis fails in about 2.5 s. Also paces the wait for a free pooled connection: at most `retry-interval-ms × (retry-attempts + 1)`, then `Unable to acquire connection` |
| `idle-connection-timeout-ms` | `10000` | A connection idle this long is closed, down to the minimum idle |
| `read-mode` | `MASTER` | Cluster/replicated only. `MASTER`: reads on the master. `SLAVE`: reads on replicas, which may lag a write. `MASTER_SLAVE`: both |

**All four endpoints in one file.** Only `cache` is needed: with it alone, the main client serves the cache, locks, messaging and the queue. The other three blocks (with their beans) exist only to move that area to a different Redis, so most services declare none of them, or just `messaging` and `queue`. Every block shows all its keys at their defaults; drop any you don't change. The comments say what each area uses its connections for. Bean names are in [One Redis or several](#one-redis-or-several).

```yaml
# Cache: RedisClient (buckets, maps, sorted sets, counters, scripts, batches). Required.
# Bean: redissonClient, the main client: every area without its own block below runs here too.
cache:
  mode: ${CACHE_MODE:standalone}
  uri: ${CACHE_URI:redis://localhost:6379}
  connection-pool-size: ${CACHE_CONNECTION_POOL_SIZE:64}                 # one per command in flight
  connection-minimum-idle-size: ${CACHE_CONNECTION_MIN_IDLE_SIZE:24}
  subscription-connection-pool-size: ${CACHE_SUBSCRIPTION_POOL_SIZE:50}  # lock waits, plus pub/sub and queue channels of areas sharing this client
  subscriptions-per-connection: ${CACHE_SUBSCRIPTIONS_PER_CONNECTION:50}
  timeout-ms: ${CACHE_TIMEOUT:1000}                                      # raise for slow scripts
  connect-timeout-ms: ${CACHE_CONNECT_TIMEOUT:1000}
  retry-attempts: ${CACHE_RETRY_ATTEMPTS:1}
  retry-interval-ms: ${CACHE_RETRY_INTERVAL:500}
  idle-connection-timeout-ms: ${CACHE_IDLE_CONNECTION_TIMEOUT:10000}
  read-mode: ${CACHE_READ_MODE:MASTER}                                   # SLAVE only if stale reads are fine

# Locks: DistributedLockClient. Optional: only to put locks on a different Redis from the cache.
# A lock wait listens on a pub/sub channel for the release, so subscription connections matter
# here too. Bean: lockRedissonClient.
lock:
  mode: ${LOCK_REDIS_MODE:standalone}
  uri: ${LOCK_REDIS_URI:redis://localhost:6379}
  connection-pool-size: ${LOCK_REDIS_CONNECTION_POOL_SIZE:64}
  connection-minimum-idle-size: ${LOCK_REDIS_CONNECTION_MIN_IDLE_SIZE:24}
  subscription-connection-pool-size: ${LOCK_REDIS_SUBSCRIPTION_POOL_SIZE:50}
  subscriptions-per-connection: ${LOCK_REDIS_SUBSCRIPTIONS_PER_CONNECTION:50}
  timeout-ms: ${LOCK_REDIS_TIMEOUT:1000}
  connect-timeout-ms: ${LOCK_REDIS_CONNECT_TIMEOUT:1000}
  retry-attempts: ${LOCK_REDIS_RETRY_ATTEMPTS:1}
  retry-interval-ms: ${LOCK_REDIS_RETRY_INTERVAL:500}
  idle-connection-timeout-ms: ${LOCK_REDIS_IDLE_CONNECTION_TIMEOUT:10000}
  read-mode: ${LOCK_REDIS_READ_MODE:MASTER}                              # keep MASTER: lock state must be current

# Messaging: RedisPubSubClient and RedisStreamClient / RedisStreamConsumer. Optional.
# Bean: messagingRedissonClient.
messaging:
  mode: ${MESSAGING_REDIS_MODE:standalone}
  uri: ${MESSAGING_REDIS_URI:redis://localhost:6379}
  # Publishes and stream commands. Each running RedisStreamConsumer holds one connection for its
  # blocking read (up to blockTimeout, 1 s), plus one while it reclaims.
  connection-pool-size: ${MESSAGING_REDIS_CONNECTION_POOL_SIZE:64}
  connection-minimum-idle-size: ${MESSAGING_REDIS_CONNECTION_MIN_IDLE_SIZE:24}
  # Pub/sub: each subscribed channel takes a slot. 50 connections x 50 = 2,500 per pod.
  subscription-connection-pool-size: ${MESSAGING_REDIS_SUBSCRIPTION_POOL_SIZE:50}
  subscriptions-per-connection: ${MESSAGING_REDIS_SUBSCRIPTIONS_PER_CONNECTION:50}
  timeout-ms: ${MESSAGING_REDIS_TIMEOUT:1000}
  connect-timeout-ms: ${MESSAGING_REDIS_CONNECT_TIMEOUT:1000}
  retry-attempts: ${MESSAGING_REDIS_RETRY_ATTEMPTS:1}
  retry-interval-ms: ${MESSAGING_REDIS_RETRY_INTERVAL:500}
  idle-connection-timeout-ms: ${MESSAGING_REDIS_IDLE_CONNECTION_TIMEOUT:10000}
  read-mode: ${MESSAGING_REDIS_READ_MODE:MASTER}

# Job queue: QueueFactory (jobs, delayed jobs, events). Optional. Its behaviour settings are
# under springboard.redis.queue (next section). Bean: queueRedissonClient.
queue:
  mode: ${QUEUE_REDIS_MODE:standalone}
  uri: ${QUEUE_REDIS_URI:redis://localhost:6379}
  # Each worker holds one connection for its blocking pop (up to poll-timeout, 1 s), so size it
  # above the total worker concurrency of every queue on this endpoint, plus room for saves and
  # finishJob. Startup logs a WARN when workers leave less than a quarter (at least 8) free.
  connection-pool-size: ${QUEUE_REDIS_CONNECTION_POOL_SIZE:64}
  connection-minimum-idle-size: ${QUEUE_REDIS_CONNECTION_MIN_IDLE_SIZE:24}
  # Per queue: one subscription for its events channel (get-events), one more with activate-delayed-jobs.
  subscription-connection-pool-size: ${QUEUE_REDIS_SUBSCRIPTION_POOL_SIZE:50}
  subscriptions-per-connection: ${QUEUE_REDIS_SUBSCRIPTIONS_PER_CONNECTION:50}
  timeout-ms: ${QUEUE_REDIS_TIMEOUT:1000}
  connect-timeout-ms: ${QUEUE_REDIS_CONNECT_TIMEOUT:1000}
  retry-attempts: ${QUEUE_REDIS_RETRY_ATTEMPTS:1}
  retry-interval-ms: ${QUEUE_REDIS_RETRY_INTERVAL:500}
  idle-connection-timeout-ms: ${QUEUE_REDIS_IDLE_CONNECTION_TIMEOUT:10000}
  read-mode: ${QUEUE_REDIS_READ_MODE:MASTER}                             # keep MASTER: workers write what they read
```

Messaging has no yaml settings beyond its endpoint. Stream consumer options (`batchSize` 10, `blockTimeout` 1 s, `errorBackoff` 5 s, `reclaimIdle` 60 s, `reclaimInterval` 30 s, `closeTimeout` 5 s) are set on `RedisStreamConsumer.builder()` in code ([Streams](#streams--comspringboardredismessagingstream)). Pub/sub has none.

### Job queue (`springboard.redis.queue`)

These apply to every queue the `QueueFactory` creates. Every value shown is the default, so set only the ones you change. Durations take Spring's format (`500ms`, `5s`, `20m`) and must be above zero: zero would make the loop spin, not mean "no delay".

```yaml
springboard:
  redis:
    queue:
      # false: no QueueFactory bean; the rest of springboard-redis is unaffected.
      enabled: true

      # Workers per queue for queue.process(handler) and newWorker() when the code doesn't set
      # concurrency(n). Each worker holds one connection of its endpoint's pool while it waits.
      default-concurrency: 1

      # How often the stall check runs. A worker reports each active job once per interval; a job
      # not reported within one (its worker died or hung) goes back to waiting and runs again.
      # So a crashed pod's jobs wait one to two intervals before another pod picks them up.
      stall-interval: 5s

      # Longest an instance waits between checks for due delayed jobs. A new delayed job that is
      # sooner than the next check pulls it forward (over pub/sub), so this only matters when that
      # message is missed: a delayed job can then run up to this late.
      near-term-window: 20m

      # Delayed jobs due within this window of each other are promoted together, in one run.
      # Saves wake-ups when many fall due together; the earliest can start up to this late.
      delayed-debounce: 1s

      # How long a worker's blocking pop waits for a job before it times out and checks whether
      # the queue is closing. Bounds how long close() waits for an idle worker to notice.
      poll-timeout: 1s

      # First wait after a Redis failure in a worker or the delayed-job timer. Doubles on each
      # failure in a row, up to a cap, and resets on success.
      initial-redis-failure-retry-delay: 1s

      # On shutdown, how long close() waits for in-flight jobs to finish before interrupting them.
      close-timeout: 5s

      # Receive job events (succeeded, failed, retrying, progress) published by every pod and pass
      # them to QueueListener.onJob* callbacks. false: only this pod's local callbacks fire.
      get-events: true

      # Publish an event when a job finishes, so get-events listeners on other pods see it.
      # false saves one publish per job when nothing listens.
      send-events: true

      # Keep a local map of the Job objects this instance saved and refresh their progress and
      # retries from events. Off: processing reads jobs from Redis, and a long-delay producer
      # would hold every job it saved in memory.
      store-jobs: false

      # Whether this instance promotes delayed jobs (and retry backoffs) to waiting when they fall
      # due. At least one running instance needs it, or delayed jobs never run; several may have it.
      # Each instance with it on runs a timer and holds one more subscription per queue.
      activate-delayed-jobs: true

      # Delete a job's data from Redis when it succeeds. false keeps every succeeded job in the jobs
      # hash and the succeeded set until removeJob or destroy: about 300 bytes per job, forever.
      remove-on-success: true

      # The same for jobs that fail for good (retries used up). Kept by default for inspection.
      remove-on-failure: false

      # COUNT hint for the SSCAN that getJobs reads succeeded / failed sets with.
      redis-scan-count: 100

      # Most delayed jobs promoted by one script run. A larger due backlog drains in back-to-back
      # runs, so one huge burst doesn't block Redis for every other client.
      max-delayed-raise-per-run: 10000

      # Size of the in-memory queue that feeds listener callbacks. When a listener can't keep up
      # and it fills, further events are dropped and counted (Queue.droppedEvents()); workers
      # never block on it. Also the size of the failure-callback queue, which never drops: when it
      # is full, the worker waits.
      event-dispatch-queue-capacity: 10000

      # Queue.saveAll sends jobs to Redis in batches of this many, so a large list doesn't sit
      # serialized in memory all at once.
      save-all-chunk-size: 2000

      # Most saveAsync calls in flight per queue; past this, saveAsync blocks the caller until one
      # finishes, rather than holding unbounded jobs in memory.
      max-in-flight-async-saves: 1000
```

## Testing

Integration tests run Redis in Testcontainers (`redis:7.4-alpine`) and are skipped where Docker is absent. In this repo, `TestRedis` holds one container for the whole module; a service can copy the pattern.
