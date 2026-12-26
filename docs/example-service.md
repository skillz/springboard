# Example: cashier-service

A wallet feature written against `springboard-core` and `springboard-web`, with imports. Persistence is left out until `springboard-jpa` exists; `WalletService` stands in for it.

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

## DTO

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

    @Schema(description = "ISO 4217 currency", example = "USD")
    private String currency;

    @JsonProperty("bal")      // only because the wire key differs from the field name
    @Schema(description = "Balance in minor units", example = "12500")
    private Long balance;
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
                        .total(walletService.count(userId, request))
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

```java
package com.example.cashier.domain.wallet.service;

import java.util.List;

import org.springframework.stereotype.Service;

import com.springboard.exception.NotFoundException;
import com.springboard.metrics.MetricsClient;
import com.springboard.utils.Promise;
import com.example.cashier.domain.wallet.model.WalletDto;
import com.example.cashier.exception.CashierErrorCode;
import com.example.cashier.exception.InsufficientBalanceException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class WalletService {

    private final MetricsClient metricsClient;

    public WalletDto deposit(Long userId, String idempotencyKey, WalletDto body) {
        // Parallel on virtual threads; log lines inside carry the caller's X-Req-Id / X-User-Id.
        List<?> checks = Promise.all(List.of(
                () -> limitsFor(userId),
                () -> riskScore(userId)));

        WalletDto wallet = credit(userId, body);
        metricsClient.incrementCounter("cashier.deposit", "currency", body.getCurrency(), "outcome", "ok");
        return wallet;
    }

    // search, count, limitsFor, riskScore, credit: the service's own logic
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

No test dependency to declare; the parent brings JUnit 5, Mockito, AssertJ and Spring's test support.

```java
package com.example.cashier;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class CashierApplicationTests {

    @Test
    void contextLoads() {
    }
}
```

## On the wire

```bash
curl -s -X POST localhost:8080/wallets/search \
  -H 'Content-Type: application/json' -H 'X-User-Id: 42' \
  -d '{"f":{"currency":"USD"},"p":["id","bal"],"o":0,"l":20}'
```

```json
{"s":1,"d":[{"id":7,"bal":12500}],"p":{"t":1,"o":0,"l":20}}
```

A failure, e.g. no `X-User-Id`:

```json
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
| Jackson annotations (`@JsonProperty`, …) | `com.fasterxml.jackson.annotation.*` |
| Jackson types (`JsonMapper`, `JsonNode`, `TypeReference`) | `tools.jackson.databind.*`, `tools.jackson.core.type.TypeReference` |
| Swagger annotations | `io.swagger.v3.oas.annotations.*` |
