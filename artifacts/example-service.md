# Example: cashier-service

A wallet feature written against `springboard-core`, `springboard-web`, `springboard-jpa`, `springboard-redis`, `springboard-http` and `springboard-kafka`, with imports: Postgres with a read replica, a Dao that keeps entities to itself, a bulk insert, a Redis cache, rate limit, lock and background job, a call to a payments provider, a deposit event over Kafka, and a test. Everything here was compiled and run against the local Docker stack (the `local` repository next to this one) and Testcontainers. Module details: [core.md](core.md), [web.md](web.md), [jpa.md](jpa.md), [redis.md](redis.md), [http.md](http.md), [kafka.md](kafka.md).

## Dependencies and configuration

```xml
<dependencies>
  <dependency>
    <groupId>com.springboard</groupId>
    <artifactId>springboard-web</artifactId>
  </dependency>
  <dependency>
    <groupId>com.springboard</groupId>
    <artifactId>springboard-jpa</artifactId>
  </dependency>
  <dependency>
    <groupId>com.springboard</groupId>
    <artifactId>springboard-redis</artifactId>
  </dependency>
  <dependency>
    <groupId>com.springboard</groupId>
    <artifactId>springboard-http</artifactId>
  </dependency>
  <dependency>
    <groupId>com.springboard</groupId>
    <artifactId>springboard-kafka</artifactId>
  </dependency>
</dependencies>
```

```yaml
spring:
  application:
    name: cashier-service
  datasource:
    url: jdbc:postgresql://localhost:5432/springboard?reWriteBatchedInserts=true
    username: springboard
    password: ${DB_PASSWORD:springboard}
    hikari:
      maximum-pool-size: 10
  kafka:                                # every producer and consumer; springboard seeds fail-fast defaults
    bootstrap-servers: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}
server:
  jetty:
    max-connections: 4000   # about 4 per MB of max heap; this is for a 1 GB heap
springboard:
  datasource:
    reader:
      url: jdbc:postgresql://localhost:5433/springboard?reWriteBatchedInserts=true
# One block per Redis endpoint, bound to RedisEndpointConfig. Only uri is required; anything left out
# keeps RedissonClientBuilder's default (1 s timeout, 1 retry, 64 connections).
cache:                                  # cache, rate limit, locks
  uri: ${CACHE_URI:redis://localhost:6379}
queue:                                  # deposit receipts; its own server in production, the same one locally
  uri: ${QUEUE_REDIS_URI:redis://localhost:6379}
  connection-pool-size: ${QUEUE_REDIS_CONNECTION_POOL_SIZE:16}
# One block per upstream provider, bound to HttpEndpointConfig. Only base-url is required; anything left
# out keeps ApiClientBuilder's default (1 s connect, 5 s response, 50 connections, 2 s pool wait).
clients:
  payments:
    base-url: ${PAYMENTS_URL:http://localhost:8081}
    response-timeout: 2s
```

Leave out `springboard.datasource.reader` and every query goes to the primary, as in an environment with no replica. `url: ${DB_READER_URL:}` keeps one config for both: a blank reader URL leaves routing off. On AWS Aurora, the writer URL is the cluster endpoint and the reader URL is the `cluster-ro` endpoint; [jpa.md](jpa.md#aws-aurora-and-rds) has the details.

## Error code and exception

```java
package com.example.cashier.exception;

import com.springboard.exception.ErrorCode;

import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public enum CashierErrorCode implements ErrorCode {
    WALLET_NOT_FOUND("wallet not found: userId=%d currency=%s", "We couldn't find that wallet."),
    CURRENCY_MISMATCH("currency mismatch: wallet=%s request=%s", "That currency isn't supported for this wallet."),
    BALANCE_LOW("insufficient balance: available=%d required=%d", "You don't have enough balance."),
    DEPOSIT_RATE_LIMITED("too many deposits: userId=%d count=%d", "You're depositing too fast. Please wait a minute and try again."),
    CARD_DECLINED("card declined by the payments provider: %s", "Your card was declined. Please try another one.");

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

```java
package com.example.cashier.exception;

import com.springboard.exception.SpringboardException;

public class InsufficientBalanceException extends SpringboardException {
    public InsufficientBalanceException(long available, long required) {
        super(402, CashierErrorCode.BALANCE_LOW, available, required);
    }
}
```

## Migration

`src/main/resources/db/migration/V1__create_wallet.sql`. The unique `(user_id, currency)` index also serves every lookup that leads with `user_id`.

```sql
CREATE TABLE wallet (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id    BIGINT      NOT NULL,
    currency   VARCHAR(3)  NOT NULL,
    balance    BIGINT      NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    version    INTEGER     NOT NULL DEFAULT 0,
    CONSTRAINT uq_wallet_user_currency UNIQUE (user_id, currency)
);
```

## Entity, DTO and mapper

All three live in `domain/wallet/model/`. The base fields (`id`, `createdAt`, `updatedAt`, `version`) come from `BaseJpaEntity` and `BaseDto` and map by name, so the mapper is empty.

```java
package com.example.cashier.domain.wallet.model;

import com.springboard.jpa.domain.BaseJpaEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

@Entity
@Table(name = "wallet")
@Getter
@Setter
@SuperBuilder
@NoArgsConstructor
public class WalletEntity extends BaseJpaEntity<Long> {

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(nullable = false, length = 3)
    private String currency;

    @Column(nullable = false)
    private Long balance;
}
```

```java
package com.example.cashier.domain.wallet.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.springboard.domain.BaseDto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

@Data
@SuperBuilder
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class WalletDto extends BaseDto<Long> {

    @JsonProperty("uid")
    @Schema(description = "Owner", example = "42")
    private Long userId;

    @Schema(description = "ISO 4217 currency", example = "USD")
    private String currency;

    @JsonProperty("bal")      // only because the wire key differs from the field name
    @Schema(description = "Balance in minor units", example = "12500")
    private Long balance;
}
```

```java
package com.example.cashier.domain.wallet.model;

import org.mapstruct.Mapper;

import com.springboard.domain.BaseMapper;

@Mapper(componentModel = "spring")
public interface WalletMapper extends BaseMapper<WalletDto, WalletEntity> {
}
```

## Repository and Dao

Only the Dao touches the repository, and only DTOs cross it. `saveAndFlush` matters inside a transaction: Hibernate bumps `version` and `updatedAt` when it flushes, so mapping after a plain `save` would return the old values. Cache-aside lives here too: `findCachedByUserIdAndCurrency` reads Redis first and the database on a miss. The uncached `findByUserIdAndCurrency` stays for writes, which must see the row as it is.

```java
package com.example.cashier.domain.wallet.repository;

import java.util.Optional;

import org.springframework.data.domain.Limit;
import org.springframework.data.domain.ScrollPosition;
import org.springframework.data.domain.Window;
import org.springframework.data.jpa.repository.JpaRepository;

import com.example.cashier.domain.wallet.model.WalletEntity;

// Both lookups lead with user_id, so the (user_id, currency) unique index serves all of them.
public interface WalletJpaRepository extends JpaRepository<WalletEntity, Long> {

    Optional<WalletEntity> findByUserIdAndCurrency(Long userId, String currency);

    Window<WalletEntity> findByUserIdOrderByIdAsc(Long userId, ScrollPosition position, Limit limit);

    long countByUserId(Long userId);
}
```

```java
package com.example.cashier.domain.wallet.dao;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Limit;
import org.springframework.data.domain.ScrollPosition;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.springboard.redis.cache.CacheKeyFormatter;
import com.springboard.redis.cache.RedisClient;
import com.example.cashier.cache.CacheKeys;
import com.example.cashier.domain.wallet.model.WalletDto;
import com.example.cashier.domain.wallet.model.WalletMapper;
import com.example.cashier.domain.wallet.repository.WalletJpaRepository;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class WalletDao {

    private static final int INSERT_BATCH_SIZE = 500;
    private static final Duration WALLET_CACHE_TTL = Duration.ofSeconds(30);

    private final WalletJpaRepository walletJpaRepository;
    private final WalletMapper walletMapper;
    private final JdbcTemplate jdbcTemplate;
    private final RedisClient redisClient;

    public Optional<WalletDto> findByUserIdAndCurrency(Long userId, String currency) {
        return walletJpaRepository.findByUserIdAndCurrency(userId, currency).map(walletMapper::fromEntity);
    }

    /** Cache-aside: Redis first, the database on a miss, then cached for 30 s. */
    public Optional<WalletDto> findCachedByUserIdAndCurrency(Long userId, String currency) {
        String key = walletKey(userId, currency);
        return redisClient.getFromBucket(key, WalletDto.class)
                .or(() -> findByUserIdAndCurrency(userId, currency)
                        .map(wallet -> {
                            redisClient.setInBucketWithTTL(key, wallet, WALLET_CACHE_TTL);
                            return wallet;
                        }));
    }

    public void evictCached(Long userId, String currency) {
        redisClient.deleteBucket(walletKey(userId, currency));
    }

    public List<WalletDto> findByUserId(Long userId, int offset, int limit) {
        // ScrollPosition.offset(n) means "n was the last row seen", so the page starts after it.
        ScrollPosition position = offset == 0 ? ScrollPosition.offset() : ScrollPosition.offset(offset - 1);
        return walletJpaRepository.findByUserIdOrderByIdAsc(userId, position, Limit.of(limit))
                .stream().map(walletMapper::fromEntity).toList();
    }

    public long countByUserId(Long userId) {
        return walletJpaRepository.countByUserId(userId);
    }

    /** Flushes before mapping, so the returned DTO carries the new version and updatedAt. */
    public WalletDto save(WalletDto wallet) {
        return walletMapper.fromEntity(walletJpaRepository.saveAndFlush(walletMapper.toEntity(wallet)));
    }

    /** Bulk insert through JDBC; id, timestamps and version come from the column defaults. */
    public void insertAll(List<WalletDto> wallets) {
        jdbcTemplate.batchUpdate("INSERT INTO wallet (user_id, currency, balance) VALUES (?, ?, ?)",
                wallets, INSERT_BATCH_SIZE, (ps, wallet) -> {
                    ps.setLong(1, wallet.getUserId());
                    ps.setString(2, wallet.getCurrency());
                    ps.setLong(3, wallet.getBalance());
                });
    }

    private String walletKey(Long userId, String currency) {
        return CacheKeyFormatter.getDataKey(CacheKeys.WALLET.getTemplate(), userId.toString(), currency);
    }
}
```

## Envelopes

```java
package com.example.cashier.data.request;

import com.springboard.data.BaseRequest;
import com.example.cashier.domain.wallet.model.WalletDto;

import lombok.Data;

public class WalletRequest extends BaseRequest<WalletRequest.WalletFilters, WalletDto> {

    @Data
    public static class WalletFilters {
        private String currency;
    }
}
```

```java
package com.example.cashier.data.response;

import java.util.List;

import com.springboard.data.BaseResponse;
import com.example.cashier.domain.wallet.model.WalletDto;

import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@NoArgsConstructor
public class WalletResponse extends BaseResponse<List<WalletDto>> {
}
```

## Controller

```java
package com.example.cashier.domain.wallet.controller;

import java.util.List;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.springboard.data.Pagination;
import com.springboard.data.Response;
import com.springboard.data.ResponseStatus;
import com.springboard.web.context.RequestContext;
import com.example.cashier.data.request.WalletRequest;
import com.example.cashier.data.response.WalletResponse;
import com.example.cashier.domain.wallet.model.WalletDto;
import com.example.cashier.domain.wallet.service.WalletService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/wallets")
@RequiredArgsConstructor
@Tag(name = "Wallets", description = "Balances per currency")
public class WalletController {

    private final RequestContext requestContext;
    private final WalletService walletService;

    @PostMapping("/search")
    @Operation(summary = "List the caller's wallets")
    public WalletResponse search(@Valid @RequestBody WalletRequest request) {
        Long userId = requestContext.requireUserId();                    // 403 without X-User-Id
        List<WalletDto> wallets = walletService.search(userId, request);
        return WalletResponse.builder()
                .status(ResponseStatus.SUCCESS)
                .data(wallets)
                .pagination(Pagination.builder()
                        .total(walletService.count(userId))
                        .offset(request.getOffset())
                        .limit(request.getLimit())
                        .build())
                .build();
    }

    @PostMapping("/balance")
    @Operation(summary = "One of the caller's wallets, by currency")
    public Response<WalletDto> balance(@Valid @RequestBody WalletRequest request) {
        Long userId = requestContext.requireUserId();
        WalletDto wallet = walletService.get(userId, request.getFilters().getCurrency());
        return Response.<WalletDto>builder().status(ResponseStatus.SUCCESS).data(wallet).build();
    }

    @PostMapping("/deposit")
    @Operation(summary = "Credit the caller's wallet")
    public Response<WalletDto> deposit(@Valid @RequestBody WalletRequest request) {
        Long userId = requestContext.requireUserId();
        String idempotencyKey = requestContext.requireIdempotencyKey();  // 400 without X-Idempotency-Key
        WalletDto wallet = walletService.deposit(userId, idempotencyKey, request.getBody());
        return Response.<WalletDto>builder().status(ResponseStatus.SUCCESS).data(wallet).build();
    }
}
```

## Service

The service owns the transactions. Reads are `@Transactional(readOnly = true)`, so they go to the replica. `deposit` makes its remote calls first and then opens a read-write transaction with `TransactionTemplate`, so no connection is held across a network call. An annotated private method would also be self-invocation, which Spring ignores.

Redis in `deposit`, in order: a per-user rate limit (`incrementCounterWithTTL`, a fixed one-minute window), a lock per wallet around the transaction, eviction of the cached wallet once the transaction has committed, and a receipt job on a queue. Between the last two, the deposit is published to Kafka ([below](#kafka-deposit-events)).

```java
package com.example.cashier.domain.wallet.service;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.springboard.exception.NotFoundException;
import com.springboard.metrics.MetricsClient;
import com.springboard.redis.cache.CacheKeyFormatter;
import com.springboard.redis.cache.RedisClient;
import com.springboard.redis.lock.DistributedLockClient;
import com.springboard.redis.queue.QueueFactory;
import com.springboard.utils.Promise;
import com.example.cashier.cache.CacheKeys;
import com.example.cashier.data.request.WalletRequest;
import com.example.cashier.domain.wallet.dao.WalletDao;
import com.example.cashier.domain.wallet.model.DepositReceipt;
import com.example.cashier.domain.wallet.model.WalletDto;
import com.example.cashier.domain.wallet.producer.DepositProducer;
import com.example.cashier.exception.CashierErrorCode;
import com.example.cashier.exception.TooManyRequestsException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class WalletService {

    private static final int DEFAULT_LIMIT = 20;    // l above BaseRequest.MAX_LIMIT is already a 400
    private static final long MAX_DEPOSITS_PER_MINUTE = 10;

    private final WalletDao walletDao;
    private final TransactionTemplate transactionTemplate;
    private final MetricsClient metricsClient;
    private final RedisClient redisClient;
    private final DistributedLockClient lockClient;
    private final QueueFactory queueFactory;
    private final DepositProducer depositProducer;

    @Transactional(readOnly = true)     // runs on the reader when one is configured
    public List<WalletDto> search(Long userId, WalletRequest request) {
        int offset = Objects.requireNonNullElse(request.getOffset(), 0);
        int limit = Objects.requireNonNullElse(request.getLimit(), DEFAULT_LIMIT);
        return walletDao.findByUserId(userId, offset, limit);
    }

    @Transactional(readOnly = true)
    public int count(Long userId) {
        return Math.toIntExact(walletDao.countByUserId(userId));
    }

    @Transactional(readOnly = true)
    public WalletDto get(Long userId, String currency) {
        return walletDao.findCachedByUserIdAndCurrency(userId, currency)
                .orElseThrow(() -> new NotFoundException(CashierErrorCode.WALLET_NOT_FOUND, userId, currency));
    }

    public WalletDto deposit(Long userId, String idempotencyKey, WalletDto body) {
        // Fixed one-minute window: the counter's TTL is pinned by the first deposit in the window.
        String rateKey = CacheKeyFormatter.getDataKey(CacheKeys.DEPOSIT_RATE.getTemplate(), userId.toString());
        long recent = redisClient.incrementCounterWithTTL(rateKey, Duration.ofMinutes(1));
        if (recent > MAX_DEPOSITS_PER_MINUTE) {
            throw new TooManyRequestsException(CashierErrorCode.DEPOSIT_RATE_LIMITED, userId, recent);    // 429
        }

        // Remote checks run in parallel on virtual threads, before the transaction opens, so no
        // DB connection is held across them. Log lines inside carry the caller's X-Req-Id / X-User-Id.
        Promise.all(List.of(
                () -> limitsFor(userId),
                () -> riskScore(userId)));

        // The lock queues concurrent deposits to one wallet instead of failing all but one on @Version.
        // Same template as the cache key, under the Lock: prefix. Not free in 2 s: 409.
        String walletLock = CacheKeyFormatter.getLockKey(CacheKeys.WALLET.getTemplate(), userId.toString(), body.getCurrency());
        WalletDto wallet = lockClient.callWithLock(walletLock, 2, TimeUnit.SECONDS, () ->
                transactionTemplate.execute(status -> {
                    WalletDto current = walletDao.findByUserIdAndCurrency(userId, body.getCurrency())
                            .orElseThrow(() -> new NotFoundException(CashierErrorCode.WALLET_NOT_FOUND, userId, body.getCurrency()));
                    current.setBalance(current.getBalance() + body.getBalance());
                    return walletDao.save(current);
                }));

        // After commit. A read on a lagging replica can still re-cache the old balance; the 30 s TTL bounds that.
        walletDao.evictCached(userId, body.getCurrency());

        // After commit, so a rolled-back deposit is never announced. Not awaited: the template logs a failed
        // send at ERROR. An event that must never be lost waits for the transactional outbox (roadmap 2.4.1).
        depositProducer.publish(wallet, body.getBalance());

        // The receipt goes out in the background, retried with backoff if it fails.
        queueFactory.queue(DepositReceipt.QUEUE, DepositReceipt.class)
                .createJob(new DepositReceipt(userId, body.getCurrency(), body.getBalance(), wallet.getBalance()))
                .retries(3)
                .backoff("exponential", 1_000)
                .save();

        metricsClient.incrementCounter("cashier.deposit", "currency", body.getCurrency(), "outcome", "ok");
        return wallet;
    }

    /** Opens a zero-balance wallet per user in one batched insert, e.g. from a signup backfill. */
    public void openWallets(List<Long> userIds, String currency) {
        walletDao.insertAll(userIds.stream()
                .<WalletDto>map(userId -> WalletDto.builder().userId(userId).currency(currency).balance(0L).build())
                .toList());
    }

    // limitsFor, riskScore: calls to other services
}
```

## Redis: client, keys and a background job

Declaring a `RedissonClient` is what turns springboard-redis on: without the bean, no Redis beans exist and nothing connects. `RedissonClientBuilder`'s defaults fail a call against an unresponsive Redis in about 2.5 s ([redis.md](redis.md)).

Each endpoint is a top-level block in `application.yaml` (the prefix is the service's choice) bound to `RedisEndpointConfig` (mode, uri, pool sizes, timeouts, retries; only `uri` is required), and `RedissonClientBuilder.from` turns it into a client. The bean name says what an endpoint serves: `queueRedissonClient` takes the job queue, and everything else stays on `redissonClient`. Locally both blocks point at the same Redis; production sets `QUEUE_REDIS_URI` to another server. A service with one Redis keeps one block and one client. The other names are `cacheRedissonClient`, `lockRedissonClient` and `messagingRedissonClient`; one bean can carry several, as in `@Bean(name = {"messagingRedissonClient", "queueRedissonClient"})`. With two clients, inject the one you want by name (`RedissonClient queueRedissonClient`), as the test below does.

```java
package com.example.cashier.config;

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
    @ConfigurationProperties("queue")
    public RedisEndpointConfig queueEndpoint() {
        return new RedisEndpointConfig();
    }

    // The main client. Declaring it is what turns on RedisClient, DistributedLockClient and QueueFactory.
    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(RedisEndpointConfig cacheEndpoint,
            @Value("${spring.application.name}") String applicationName) {
        return RedissonClientBuilder.from(cacheEndpoint).applicationName(applicationName).build();
    }

    // The bean name moves the job queue onto this endpoint; everything else stays on redissonClient.
    @Bean(destroyMethod = "shutdown")
    public RedissonClient queueRedissonClient(RedisEndpointConfig queueEndpoint,
            @Value("${spring.application.name}") String applicationName) {
        return RedissonClientBuilder.from(queueEndpoint).applicationName(applicationName + "-queue").build();
    }
}
```

Key templates live in one enum per service. `CacheKeyFormatter` adds the prefix, so one template serves the cached wallet (`Data:Wallet:42:USD`) and its lock (`Lock:Wallet:42:USD`).

```java
package com.example.cashier.cache;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** Key templates for CacheKeyFormatter; it adds the Data: / Lock: / Queue: prefix. */
@Getter
@RequiredArgsConstructor
public enum CacheKeys {

    WALLET("Wallet:%{userId}:%{currency}"),
    DEPOSIT_RATE("Deposit:%{userId}:Rate");

    private final String template;
}
```

The rate limit needs a 429, so the service gets its own exception; the web layer maps it to the standard envelope with no handler.

```java
package com.example.cashier.exception;

import com.springboard.exception.ErrorCode;
import com.springboard.exception.SpringboardException;

public class TooManyRequestsException extends SpringboardException {

    public TooManyRequestsException(ErrorCode errorCode, Object... args) {
        super(429, errorCode, args);
    }
}
```

The receipt is a job on the `deposit-receipts` queue. Its payload is a plain record, stored as JSON.

```java
package com.example.cashier.domain.wallet.model;

/** Payload of a deposit-receipts job. */
public record DepositReceipt(Long userId, String currency, Long amount, Long balance) {

    public static final String QUEUE = "deposit-receipts";
}
```

```java
package com.example.cashier.domain.wallet.job;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.springboard.redis.queue.QueueFactory;
import com.example.cashier.domain.wallet.model.DepositReceipt;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
@RequiredArgsConstructor
public class DepositReceiptWorker {

    private final QueueFactory queueFactory;

    // Start consuming once the app is up; QueueFactory closes the queue (draining in-flight jobs) on shutdown.
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        queueFactory.queue(DepositReceipt.QUEUE, DepositReceipt.class)
                .newWorker()
                .concurrency(4)
                .handler(job -> {
                    DepositReceipt receipt = job.getData();
                    log.info("receipt: user {} deposited {} {}, balance {}",      // logs under the depositor's X-Req-Id
                            receipt.userId(), receipt.amount(), receipt.currency(), receipt.balance());
                    return null;
                })
                .onFailed((job, error) -> log.warn("receipt job {} failed for good", job.getId(), error))
                .start();
    }
}
```

Every pod that starts the worker takes jobs from the same queue, and each job runs once. A job whose worker dies mid-run is picked up again after the stall check (`springboard.redis.queue.stall-interval`, 5 s). Delayed jobs are promoted by every instance with `springboard.redis.queue.activate-delayed-jobs` on (the default), and a succeeded job is deleted from Redis (`remove-on-success`, also on by default). The four workers hold four of the queue client's pooled connections while they wait; startup warns when a client's workers leave less than a quarter of its pool free.

## Outbound HTTP: the payments provider

`springboard-http` auto-configures `ApiClientFactory`. The service declares one `ApiClient` per provider, from the `clients.payments` block above, in its `*ClientConfig`. Only the provider's `*Client` uses it. The `X-Req-Id`, `X-User-Id` and other context headers of the request being served travel with every call. A slow or failing provider surfaces as a 504 or 502 in the standard envelope, while a declined card, which is a real answer, is mapped to the service's own exception ([http.md](http.md)).

```java
package com.example.cashier.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.springboard.http.ApiClient;
import com.springboard.http.ApiClientFactory;
import com.springboard.http.HttpEndpointConfig;

@Configuration
public class PaymentsClientConfig {

    @Bean
    @ConfigurationProperties("clients.payments")
    public HttpEndpointConfig paymentsEndpoint() {
        return new HttpEndpointConfig();
    }

    // "payments" names the pool and the client.name tag on http.client.requests.
    @Bean
    public ApiClient paymentsApiClient(ApiClientFactory apiClients, HttpEndpointConfig paymentsEndpoint) {
        return apiClients.create("payments", paymentsEndpoint);
    }
}
```

```java
package com.example.cashier.client.payments.dto;

import java.math.BigDecimal;

public record ChargeRequest(long userId, BigDecimal amount, String currency, String cardToken) {
}
```

```java
package com.example.cashier.client.payments.dto;

public record ChargeResponse(String chargeId, String status) {
}
```

```java
package com.example.cashier.exception;

import com.springboard.exception.SpringboardException;

public class CardDeclinedException extends SpringboardException {
    public CardDeclinedException(String reason) {
        super(402, CashierErrorCode.CARD_DECLINED, reason);
    }
}
```

```java
package com.example.cashier.client.payments;

import java.time.Duration;

import org.springframework.stereotype.Component;

import com.example.cashier.client.payments.dto.ChargeRequest;
import com.example.cashier.client.payments.dto.ChargeResponse;
import com.example.cashier.exception.CardDeclinedException;
import com.springboard.http.ApiClient;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class PaymentsClient {

    private final ApiClient paymentsApiClient;

    // A 402 is the provider's answer, not an outage: the card was declined. Any other failure is a 502/504.
    // No headers to set: X-Req-Id, X-User-Id and the inbound X-Idempotency-Key travel from MDC.
    public ChargeResponse charge(ChargeRequest request) {
        return paymentsApiClient.post("/charges")
                .body(request)
                .errorMapper((status, body) -> status.value() == 402 ? new CardDeclinedException(body) : null)
                .retrieve(ChargeResponse.class);
    }

    // Always a template plus variables: "/charges/{id}" is the uri tag, never one series per charge.
    public ChargeResponse getCharge(String chargeId) {
        return paymentsApiClient.get("/charges/{id}", chargeId)
                .timeout(Duration.ofMillis(500))
                .retrieve(ChargeResponse.class);
    }

    // Called in the same inbound request as charge, so it can't reuse the inbound key: the provider
    // would take the refund for a retry of the charge. The caller passes a key of its own.
    public void refund(String chargeId, String idempotencyKey) {
        paymentsApiClient.post("/charges/{id}/refunds", chargeId)
                .header("X-Idempotency-Key", idempotencyKey)
                .send();
    }
}
```

A service or Dao calls `PaymentsClient`; the client never calls back into them. `charge` sets no headers: the deposit's `X-Idempotency-Key` reaches the provider from MDC, so a client retrying the deposit retries the charge with the same key and the provider answers it once. `refund` sets its own key, which replaces the MDC value for that call only; [http.md](http.md#setting-a-context-header-yourself) lists when that's needed. Calls to the provider show up as `http_client_requests_seconds{client_name="payments",uri="/charges/{id}",...}`, and its pool as `reactor_netty_connection_provider_*{name="payments"}`.

## Kafka: deposit events

`WalletService.deposit` publishes a `DepositMessage` once its transaction has committed, and the ledger feature consumes it. Both sides use the `spring.kafka` block above. The context headers of the deposit request (`X-Req-Id`, `X-User-Id`, `X-Idempotency-Key`) travel as record headers and are in the consumer's MDC while it runs. A consumer that throws is retried in place three times, then the record goes to `cashier.deposits-dlt` ([kafka.md](kafka.md)).

The message is this service's own wire type, so it lives in `data/message/`:

```java
package com.example.cashier.data.message;

import com.springboard.kafka.KafkaMessage;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

@Data
@SuperBuilder
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class DepositMessage extends KafkaMessage<DepositMessage.Deposit> {

    public static final String TOPIC = "cashier.deposits";

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Deposit {
        private Long walletId;
        private Long userId;
        private String currency;
        private Long amount;
        private Long balance;
    }
}
```

`KafkaConfig` builds the topic's template and the ledger's listener factory. Every template shares one Kafka producer, and the listener's consumers run on virtual threads:

```java
package com.example.cashier.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.KafkaTemplate;

import com.springboard.kafka.KafkaConsumerBuilder;
import com.springboard.kafka.KafkaListenerFactories;
import com.springboard.kafka.KafkaProducerBuilder;
import com.springboard.kafka.KafkaProducerRegistry;
import com.example.cashier.data.message.DepositMessage;

@Configuration
public class KafkaConfig {

    @Bean
    public KafkaTemplate<String, DepositMessage> depositsKafkaTemplate(KafkaProducerRegistry kafkaProducers) {
        return kafkaProducers.register(KafkaProducerBuilder.<DepositMessage>builder().topic(DepositMessage.TOPIC));
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, DepositMessage> depositsListenerFactory(
            KafkaListenerFactories kafkaListenerFactories) {
        return kafkaListenerFactories.create(KafkaConsumerBuilder.<DepositMessage>builder()
                .groupId("cashier-ledger")
                .clazz(DepositMessage.class)
                .concurrency(3));
    }
}
```

The producer is a leaf, like a `*Client`: the service calls it, and it never calls back. Records are keyed by wallet, so one wallet's deposits are consumed in order:

```java
package com.example.cashier.domain.wallet.producer;

import java.util.concurrent.CompletableFuture;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

import com.example.cashier.data.message.DepositMessage;
import com.example.cashier.domain.wallet.model.WalletDto;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class DepositProducer {

    private final KafkaTemplate<String, DepositMessage> depositsKafkaTemplate;

    public CompletableFuture<SendResult<String, DepositMessage>> publish(WalletDto wallet, long amount) {
        return depositsKafkaTemplate.sendDefault(String.valueOf(wallet.getId()), DepositMessage.builder()
                .data(new DepositMessage.Deposit(wallet.getId(), wallet.getUserId(), wallet.getCurrency(), amount,
                        wallet.getBalance()))
                .build());
    }
}
```

`WalletService.deposit` calls it after the cache eviction ([Service](#service)). It doesn't wait for the broker: the template logs a failed send at ERROR.

The consumer is an entry point, like a controller: it hands the record to a service and returns. Returning commits the offset; throwing (the ledger insert failed) retries the record:

```java
package com.example.cashier.domain.ledger.consumer;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.example.cashier.data.message.DepositMessage;
import com.example.cashier.domain.ledger.service.LedgerService;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class DepositConsumer {

    private final LedgerService ledgerService;

    @KafkaListener(topics = DepositMessage.TOPIC, containerFactory = "depositsListenerFactory")
    public void onDeposit(DepositMessage message) {
        ledgerService.record(message.getData());
    }
}
```

Delivery is at least once, so `LedgerService.record` writes the entry keyed on the deposit (wallet id and resulting balance) with a unique constraint, and a redelivered record writes nothing twice. Provision `cashier.deposits` and `cashier.deposits-dlt` with the same partition count; the broker on MSK doesn't create topics on first use. Sends show up as `spring_kafka_template_seconds{name="cashier.deposits",...}`, the listener as `spring_kafka_listener_seconds`, its lag as `kafka_consumer_fetch_manager_records_lag_max`, and retries and dead letters as `springboard_kafka_retry_attempts_total` and `springboard_kafka_dlt_records_total`.

## Scheduled job

```java
package com.example.cashier;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class CashierApplication {
    public static void main(String[] args) {
        SpringApplication.run(CashierApplication.class, args);
    }
}
```

```java
package com.example.cashier.domain.deposit.job;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class PendingDepositSweeper {

    @Scheduled(fixedDelay = 60_000)
    void sweep() {
        log.info("sweeping pending deposits");   // each run gets its own X-Req-Id
    }
}
```

## Test

JUnit 5, Mockito, AssertJ and Spring's test support come with the parent. For Postgres and Redis, add Testcontainers, and Awaitility to wait for the background job (the Spring Boot BOM manages the versions):

```xml
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-testcontainers</artifactId>
  <scope>test</scope>
</dependency>
<dependency>
  <groupId>org.testcontainers</groupId>
  <artifactId>testcontainers-postgresql</artifactId>
  <scope>test</scope>
</dependency>
<dependency>
  <groupId>org.testcontainers</groupId>
  <artifactId>testcontainers-junit-jupiter</artifactId>
  <scope>test</scope>
</dependency>
<dependency>
  <groupId>org.awaitility</groupId>
  <artifactId>awaitility</artifactId>
  <scope>test</scope>
</dependency>
```

`@ServiceConnection` points the writer and Flyway at the container. The reader URL from `application.yaml` must be overridden too, or reads would go to the configured replica. Redis has no service connection here (the clients are the service's own beans), so both endpoint URIs are set to the Redis container.

```java
package com.example.cashier.domain.wallet.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.stream.LongStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.springboard.exception.NotFoundException;
import com.springboard.redis.queue.QueueFactory;
import com.example.cashier.data.request.WalletRequest;
import com.example.cashier.domain.wallet.model.DepositReceipt;
import com.example.cashier.domain.wallet.model.WalletDto;
import com.example.cashier.exception.TooManyRequestsException;

@Testcontainers
@SpringBootTest
class WalletServiceTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);

    // application.yaml points the reader at a replica; in the test, read from the same container.
    @DynamicPropertySource
    static void reader(DynamicPropertyRegistry registry) {
        registry.add("springboard.datasource.reader.url", postgres::getJdbcUrl);
        registry.add("cache.uri", () -> "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379));
        registry.add("queue.uri", () -> "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379));
    }

    @Autowired
    WalletService walletService;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    RedissonClient redissonClient;

    @Autowired
    QueueFactory queueFactory;

    @BeforeEach
    void emptyStores() {
        jdbcTemplate.execute("TRUNCATE wallet");
        redissonClient.getKeys().flushall();
    }

    private WalletRequest page(int offset, int limit) {
        WalletRequest request = new WalletRequest();
        request.setOffset(offset);
        request.setLimit(limit);
        return request;
    }

    @Test
    void openWallets_bulkInserts_andSearchPagesThroughThem() {
        walletService.openWallets(List.of(42L), "USD");
        walletService.openWallets(LongStream.rangeClosed(1_000, 1_999).boxed().toList(), "EUR");

        assertThat(walletService.count(42L)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select count(*) from wallet", Long.class)).isEqualTo(1_001);
    }

    @Test
    void search_honoursOffsetAndLimit() {
        jdbcTemplate.batchUpdate("INSERT INTO wallet (user_id, currency, balance) VALUES (42, ?, ?)",
                List.of(new Object[] { "USD", 1 }, new Object[] { "EUR", 2 }, new Object[] { "INR", 3 },
                        new Object[] { "GBP", 4 }, new Object[] { "JPY", 5 }));

        assertThat(walletService.search(42L, page(0, 2))).extracting(WalletDto::getBalance).containsExactly(1L, 2L);
        assertThat(walletService.search(42L, page(2, 2))).extracting(WalletDto::getBalance).containsExactly(3L, 4L);
        assertThat(walletService.search(42L, page(4, 2))).extracting(WalletDto::getBalance).containsExactly(5L);
        assertThat(walletService.search(42L, page(5, 2))).isEmpty();
        assertThat(walletService.search(42L, new WalletRequest())).hasSize(5);
        assertThat(walletService.count(42L)).isEqualTo(5);
    }

    @Test
    void deposit_creditsTheWallet_andBumpsItsVersion() {
        walletService.openWallets(List.of(42L), "USD");

        WalletDto first = walletService.deposit(42L, "key-1", WalletDto.builder().currency("USD").balance(500L).build());
        WalletDto second = walletService.deposit(42L, "key-2", WalletDto.builder().currency("USD").balance(250L).build());

        assertThat(first.getBalance()).isEqualTo(500L);
        assertThat(first.getVersion()).isEqualTo(1);
        assertThat(second.getBalance()).isEqualTo(750L);
        assertThat(second.getVersion()).isEqualTo(2);
        assertThat(second.getUpdatedAt()).isAfter(second.getCreatedAt());
    }

    @Test
    void deposit_toMissingWallet_isNotFound() {
        assertThatThrownBy(() -> walletService.deposit(42L, "key-1", WalletDto.builder().currency("USD").balance(1L).build()))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void get_servesFromTheCache_untilADepositEvictsIt() {
        walletService.openWallets(List.of(42L), "USD");
        assertThat(walletService.get(42L, "USD").getBalance()).isEqualTo(0L);

        jdbcTemplate.update("UPDATE wallet SET balance = 999 WHERE user_id = 42");
        assertThat(walletService.get(42L, "USD").getBalance()).as("cached").isEqualTo(0L);

        walletService.deposit(42L, "key-1", WalletDto.builder().currency("USD").balance(1L).build());
        assertThat(walletService.get(42L, "USD").getBalance()).as("evicted, read again").isEqualTo(1_000L);
    }

    @Test
    void deposit_pastTenAMinute_is429() {
        walletService.openWallets(List.of(42L), "USD");
        for (int i = 0; i < 10; i++) {
            walletService.deposit(42L, "key-" + i, WalletDto.builder().currency("USD").balance(1L).build());
        }

        assertThatThrownBy(() -> walletService.deposit(42L, "key-10", WalletDto.builder().currency("USD").balance(1L).build()))
                .isInstanceOf(TooManyRequestsException.class)
                .extracting(e -> ((TooManyRequestsException) e).getHttpStatus()).isEqualTo(429);
    }

    @Test
    void deposit_sendsAReceiptInTheBackground() {
        walletService.openWallets(List.of(42L), "USD");

        walletService.deposit(42L, "key-1", WalletDto.builder().currency("USD").balance(500L).build());

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(queueFactory.queue(DepositReceipt.QUEUE, DepositReceipt.class).checkHealth().succeeded()).isEqualTo(1));
    }
}
```

With the queue endpoint on its own server, receipts go there and the cache and rate limit stay on the main one. Two Redis containers check both sides:

```java
package com.example.cashier.domain.wallet.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.example.cashier.domain.wallet.model.WalletDto;

/** Two Redis servers: receipts go to the queue's, the cache and rate limit stay on the main one. */
@Testcontainers
@SpringBootTest
class QueueOnItsOwnRedisTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);

    @Container
    static GenericContainer<?> queueRedis = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void endpoints(DynamicPropertyRegistry registry) {
        registry.add("springboard.datasource.reader.url", postgres::getJdbcUrl);
        registry.add("cache.uri", () -> "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379));
        registry.add("queue.uri", () -> "redis://" + queueRedis.getHost() + ":" + queueRedis.getMappedPort(6379));
    }

    @Autowired
    WalletService walletService;

    @Autowired
    RedissonClient redissonClient;          // the main client: the field name picks the bean

    @Autowired
    RedissonClient queueRedissonClient;

    @Test
    void receiptsGoToTheQueueRedis_cacheAndRateLimitStayOnTheMain() {
        walletService.openWallets(List.of(7L), "USD");
        walletService.get(7L, "USD");
        walletService.deposit(7L, "key-1", WalletDto.builder().currency("USD").balance(100L).build());

        await().atMost(Duration.ofSeconds(10)).until(() ->
                queueRedissonClient.getKeys().getKeysStreamByPattern("Queue:deposit-receipts:*").findAny().isPresent());
        assertThat(redissonClient.getKeys().getKeysStreamByPattern("Queue:*").count()).isZero();
        assertThat(redissonClient.getKeys().countExists("Data:Deposit:7:Rate")).isEqualTo(1);
        assertThat(queueRedissonClient.getKeys().getKeysStreamByPattern("Data:*").count()).isZero();
    }
}
```

## On the wire

Real responses from the app above. Jackson 3 sorts keys alphabetically.

```bash
curl -s -X POST localhost:8080/wallets/search \
  -H 'Content-Type: application/json' -H 'X-User-Id: 42' \
  -d '{"p":["id","bal","currency"],"o":1,"l":1}'
```

```json
{"d":[{"bal":100,"currency":"EUR","id":2}],"p":{"t":2,"o":1,"l":1},"s":1}
```

```bash
curl -s -X POST localhost:8080/wallets/deposit \
  -H 'Content-Type: application/json' -H 'X-User-Id: 42' -H 'X-Idempotency-Key: k1' \
  -d '{"b":{"currency":"USD","bal":12500}}'
```

```json
{"d":{"bal":12500,"crat":"2026-12-26T09:47:40.548317Z","currency":"USD","id":1,"uid":42,"upat":"2026-12-26T09:47:41.850417Z","v":1},"s":1}
```

One wallet, from the cache after the first read:

```bash
curl -s -X POST localhost:8080/wallets/balance \
  -H 'Content-Type: application/json' -H 'X-User-Id: 42' \
  -d '{"f":{"currency":"USD"}}'
```

```json
{"d":{"bal":0,"crat":"2026-12-27T07:44:42.476042Z","currency":"USD","id":1,"uid":42,"upat":"2026-12-27T07:44:42.476042Z","v":0},"s":1}
```

The eleventh deposit in a minute is refused with HTTP 429, and each receipt logs under the depositor's `X-Req-Id`:

```json
{"m":"You're depositing too fast. Please wait a minute and try again.","s":0}
```

```
[INFO ] [] [01MAV7AZ7CKSW6YR83CP7H0GBN] [--] [--] c.e.c.d.w.j.DepositReceiptWorker - receipt: user 42 deposited 12500 USD, balance 12500
```

Failures, e.g. a deposit to a wallet that doesn't exist, or no `X-User-Id`:

```json
{"m":"We couldn't find that wallet.","s":0}
{"s":0,"m":"You need to be signed in for this. Please log in and try again."}
```

## Import cheat sheet

| Type | Import |
|---|---|
| `ErrorCode`, `SpringboardException`, `ValidationException`, `ForbiddenException`, `NotFoundException` | `com.springboard.exception.*` |
| `BaseRequest`, `BaseResponse`, `Response`, `ResponseStatus`, `Pagination` | `com.springboard.data.*` |
| `BaseDto`, `BaseMapper` | `com.springboard.domain.*` |
| `CustomHeaders`, `MDCContext` | `com.springboard.context.*` |
| `Promise`, `DefaultObjectMapper`, `IdGenerator`, `CurrencyUtil`, `SupportedCurrency` | `com.springboard.utils.*` |
| `MetricsClient` | `com.springboard.metrics.MetricsClient` |
| `RequestContext` (springboard-web) | `com.springboard.web.context.RequestContext` |
| `BaseJpaEntity` (springboard-jpa) | `com.springboard.jpa.domain.BaseJpaEntity` |
| `RedissonClientBuilder`, `RedisEndpointConfig`, `RedisClient`, `CacheKeyFormatter` (springboard-redis) | `com.springboard.redis.cache.*` |
| `DistributedLockClient`, `LockAcquireException` (springboard-redis) | `com.springboard.redis.lock.*` |
| `QueueFactory`, `Queue`, `Job` (springboard-redis) | `com.springboard.redis.queue.*` |
| `ApiClientFactory`, `ApiClient`, `HttpEndpointConfig`, `ApiClientException`, `ApiTimeoutException` (springboard-http) | `com.springboard.http.*` |
| `RedissonClient` | `org.redisson.api.RedissonClient` |
| `JpaRepository`, `Limit`, `ScrollPosition`, `Window` | `org.springframework.data.jpa.repository.*`, `org.springframework.data.domain.*` |
| `@Transactional`, `TransactionTemplate` | `org.springframework.transaction.annotation.Transactional`, `org.springframework.transaction.support.TransactionTemplate` |
| Jackson annotations (`@JsonProperty`, …) | `com.fasterxml.jackson.annotation.*` |
| Jackson types (`JsonMapper`, `JsonNode`, `TypeReference`) | `tools.jackson.databind.*`, `tools.jackson.core.type.TypeReference` |
| Swagger annotations | `io.swagger.v3.oas.annotations.*` |
