# Example: cashier-service

A wallet feature written against `springboard-core`, `springboard-web` and `springboard-jpa`, with imports: Postgres with a read replica, a Dao that keeps entities to itself, a bulk insert, and a test. Everything here was compiled and run against the local Docker stack (the `local` repository next to this one) and Testcontainers. Module details: [core.md](core.md), [web.md](web.md), [jpa.md](jpa.md).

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
server:
  jetty:
    max-connections: 4000   # about 4 per MB of max heap; this is for a 1 GB heap
springboard:
  datasource:
    reader:
      url: jdbc:postgresql://localhost:5433/springboard?reWriteBatchedInserts=true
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

Only the Dao touches the repository, and only DTOs cross it. `saveAndFlush` matters inside a transaction: Hibernate bumps `version` and `updatedAt` when it flushes, so mapping after a plain `save` would return the old values.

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

import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Limit;
import org.springframework.data.domain.ScrollPosition;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.example.cashier.domain.wallet.model.WalletDto;
import com.example.cashier.domain.wallet.model.WalletMapper;
import com.example.cashier.domain.wallet.repository.WalletJpaRepository;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class WalletDao {

    private static final int INSERT_BATCH_SIZE = 500;

    private final WalletJpaRepository walletJpaRepository;
    private final WalletMapper walletMapper;
    private final JdbcTemplate jdbcTemplate;

    public Optional<WalletDto> findByUserIdAndCurrency(Long userId, String currency) {
        return walletJpaRepository.findByUserIdAndCurrency(userId, currency).map(walletMapper::fromEntity);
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

```java
package com.example.cashier.domain.wallet.service;

import java.util.List;
import java.util.Objects;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.springboard.exception.NotFoundException;
import com.springboard.metrics.MetricsClient;
import com.springboard.utils.Promise;
import com.example.cashier.data.request.WalletRequest;
import com.example.cashier.domain.wallet.dao.WalletDao;
import com.example.cashier.domain.wallet.model.WalletDto;
import com.example.cashier.exception.CashierErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class WalletService {

    private static final int DEFAULT_LIMIT = 20;    // l above BaseRequest.MAX_LIMIT is already a 400

    private final WalletDao walletDao;
    private final TransactionTemplate transactionTemplate;
    private final MetricsClient metricsClient;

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

    public WalletDto deposit(Long userId, String idempotencyKey, WalletDto body) {
        // Remote checks run in parallel on virtual threads, before the transaction opens, so no
        // DB connection is held across them. Log lines inside carry the caller's X-Req-Id / X-User-Id.
        Promise.all(List.of(
                () -> limitsFor(userId),
                () -> riskScore(userId)));

        // Read and write in one read-write transaction: the read goes to the writer (no replica lag),
        // and @Version rejects the update if another deposit changed the wallet in between.
        WalletDto wallet = transactionTemplate.execute(status -> {
            WalletDto current = walletDao.findByUserIdAndCurrency(userId, body.getCurrency())
                    .orElseThrow(() -> new NotFoundException(CashierErrorCode.WALLET_NOT_FOUND, userId, body.getCurrency()));
            current.setBalance(current.getBalance() + body.getBalance());
            return walletDao.save(current);
        });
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

JUnit 5, Mockito, AssertJ and Spring's test support come with the parent. For Postgres, add Testcontainers (the Spring Boot BOM manages the versions):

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
```

`@ServiceConnection` points the writer and Flyway at the container. The reader URL from `application.yaml` must be overridden too, or reads would go to the configured replica.

```java
package com.example.cashier.domain.wallet.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.LongStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.springboard.exception.NotFoundException;
import com.example.cashier.data.request.WalletRequest;
import com.example.cashier.domain.wallet.model.WalletDto;

@Testcontainers
@SpringBootTest
class WalletServiceTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    // application.yaml points the reader at a replica; in the test, read from the same container.
    @DynamicPropertySource
    static void reader(DynamicPropertyRegistry registry) {
        registry.add("springboard.datasource.reader.url", postgres::getJdbcUrl);
    }

    @Autowired
    WalletService walletService;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @BeforeEach
    void emptyTable() {
        jdbcTemplate.execute("TRUNCATE wallet");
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
| `JpaRepository`, `Limit`, `ScrollPosition`, `Window` | `org.springframework.data.jpa.repository.*`, `org.springframework.data.domain.*` |
| `@Transactional`, `TransactionTemplate` | `org.springframework.transaction.annotation.Transactional`, `org.springframework.transaction.support.TransactionTemplate` |
| Jackson annotations (`@JsonProperty`, …) | `com.fasterxml.jackson.annotation.*` |
| Jackson types (`JsonMapper`, `JsonNode`, `TypeReference`) | `tools.jackson.databind.*`, `tools.jackson.core.type.TypeReference` |
| Swagger annotations | `io.swagger.v3.oas.annotations.*` |
