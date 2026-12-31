# springboard-http

Opt-in outbound HTTP. `ApiClient` is a blocking `RestClient`, run on virtual threads, over a Reactor Netty connection pool that each upstream provider gets to itself. It comes with:

- fail-fast timeouts and a per-call timeout;
- `CustomHeaders` propagation from MDC;
- a cap on response size;
- failures mapped to 502/504 `SpringboardException`s;
- request metrics tagged by URI template, and pool metrics.

```xml
<dependency>
  <groupId>com.springboard</groupId>
  <artifactId>springboard-http</artifactId>
</dependency>
```

## One client per provider

springboard creates no client: which upstreams a service calls is the service's configuration. It auto-configures `ApiClientFactory`, and the service's `*ClientConfig` declares one `ApiClient` bean per provider from a yaml block bound to `HttpEndpointConfig`. Only `base-url` is required; everything else keeps the defaults in [Timeouts and the pool](#timeouts-and-the-pool).

```yaml
clients:
  payments:
    base-url: ${PAYMENTS_URL:http://localhost:8081}
    response-timeout: 2s          # anything left out keeps springboard's default
```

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

    // The name is the pool's name and the client.name tag on every metric.
    @Bean
    public ApiClient paymentsApiClient(ApiClientFactory apiClients, HttpEndpointConfig paymentsEndpoint) {
        return apiClients.create("payments", paymentsEndpoint);
    }
}
```

With several providers, each `HttpEndpointConfig` and `ApiClient` bean is injected by its parameter name, as above. A setting that isn't in yaml goes on the builder: `apiClients.builder("payments").endpoint(paymentsEndpoint).maxConnections(100).build()`.

The factory starts every client from Spring Boot's `RestClient.Builder`, so the application's Jackson mapper and message converters, its `ObservationRegistry` and any `RestClientCustomizer` bean the service declares all apply. Boot's `spring.http.clients.*` settings don't: each client has its own request factory, built from its block. Spring closes each `ApiClient` on shutdown, which closes its pool.

## Calling

The service's `*Client` (in `client/<api>/`, wire types in `client/<api>/dto/`) is the only class that uses the provider's `ApiClient`:

```java
@Component
@RequiredArgsConstructor
public class PaymentsClient {

    private final ApiClient paymentsApiClient;

    public ChargeResponse charge(ChargeRequest request) {
        return paymentsApiClient.post("/charges")
                .body(request)
                .errorMapper((status, body) -> status.value() == 402 ? new CardDeclinedException(body) : null)
                .retrieve(ChargeResponse.class);
    }

    public ChargeResponse getCharge(String chargeId) {
        return paymentsApiClient.get("/charges/{id}", chargeId)
                .timeout(Duration.ofMillis(500))
                .retrieve(ChargeResponse.class);
    }
}
```

| Call | Does |
|---|---|
| `get` / `post` / `put` / `patch` / `delete(uriTemplate, vars...)`, `request(HttpMethod, uriTemplate, vars...)` | Starts an `ApiRequest`. One per call; not reusable, not thread-safe. |
| `.header(name, value)`, `.headers(map)` | Request headers. A `CustomHeaders` entry set here replaces the MDC value. A name or value HTTP doesn't allow (a line break, a control character) throws `IllegalArgumentException` here, before anything is sent. |
| `.body(object)` | Written as JSON unless a `Content-Type` header says otherwise. |
| `.timeout(Duration)` | This call's response timeout, shorter or longer than the client's; it also bounds each write of the request. At least 1 ms. |
| `.errorMapper((status, body) -> exception or null)` | Chooses the exception for a status that isn't 2xx; `null` falls back to the default. |
| `.retrieve(Class)`, `.retrieve(ParameterizedTypeReference)` | Runs the call and reads a 2xx body; `null` for an empty body. |
| `.send()` | Runs the call and discards a 2xx body (read through, up to `maxResponseSize`, so the connection is reused). |

**Always pass a URI template and its variables** (`get("/charges/{id}", chargeId)`), never a path built by concatenation. The template becomes the `uri` tag on `http.client.requests`. An expanded path would give every id its own time series, and Spring Boot stops recording `uri` values after the first 100 (`management.metrics.web.client.max-uri-tags`). The template is also what failure messages show, so ids stay out of them.

For calls in parallel, run each on a virtual thread with `Promise.runAsync`, which carries the MDC and therefore the propagated headers.

## Outcomes

| What happened | Thrown | Status |
|---|---|---|
| 2xx | nothing; the body is returned | |
| Any other status, and an `errorMapper` returned an exception | that exception | the exception's |
| Any other status, no mapper or the mapper returned `null` | `ApiClientException`, with `getUpstreamStatus()` and the first 512 characters of the body in its message; an error body over `maxResponseSize` still keeps its status | 502 |
| 3xx | as above: redirects are not followed | 502 |
| Connect timeout, TLS handshake timeout (10 s), wait for a pooled connection (`pendingAcquireTimeout`), response timeout (including a body that stalls halfway), a request write that doesn't finish within the response timeout | `ApiTimeoutException` | 504 |
| Connection refused, reset or closed halfway through the body, TLS failure, pending queue full, 2xx body over `maxResponseSize`, body or `Content-Type` that doesn't parse | `ApiClientException`, `getUpstreamStatus()` `null` | 502 |

Both exceptions are `SpringboardException`s, so springboard-web returns them in the standard envelope with their user message, and carry `getClientName()`. Their debug message names the client, the method and the URI template ([D-040](DECISIONS.md)): `payments GET /charges/{id} failed: 503 {"error":"…"}`. A 4xx that is itself the answer (a declined card, a rejected address) belongs in an `errorMapper`, which sees the status and the raw body, up to 64 KB (or `maxResponseSize`, if smaller). The body is decoded with the response's charset, or UTF-8 when it names none or one that doesn't parse.

## Context headers

Every `CustomHeaders` entry in the calling thread's MDC is sent: `X-Req-Id`, `X-User-Id`, `X-Tenant-Id`, `X-Idempotency-Key`, and the device and location headers. In a request served by springboard-web, MDC holds what the inbound request carried (values capped at 256 characters). A header the caller set on the request wins and is sent once; a header with no MDC value isn't sent, and neither is one whose MDC value HTTP doesn't allow in a header (a warning names it). No other inbound header is forwarded: not `Authorization`, `Cookie` or anything outside `CustomHeaders`. A new `CustomHeaders` entry flows with no change here.

### Setting a context header yourself

Usually there's nothing to set. When one inbound request makes one call to a provider, the inbound `X-Idempotency-Key` is the right key for it: a client that retries its request retries the outbound call with the same key, and the provider answers it once. Set a header with `.header(...)` only when the inbound value is wrong for the call:

- **One inbound request, several writes to the same provider** (a charge and then a refund, two transfers). Every call would carry the same key, and the provider would treat the second as a retry of the first and return the first result. Give each call its own key, derived so that a retry of the inbound request derives the same one again: `inboundKey + ":refund"`, not a random UUID.
- **No inbound request.** A scheduled job, a queue worker or a Kafka consumer has no key in MDC, so none is sent. Build a key from what identifies the work (the job or record id), so a rerun of the same work sends the same key.
- **The provider has its own rules for the key**: a format, a length limit, or a scope (per merchant, per account) that the inbound key doesn't meet.
- **The provider expects a different value for any other context header**, for example its own tenant id instead of yours.

A header set on the request replaces the MDC value for that call only and is sent once.

## Timeouts and the pool

Each client has its own Reactor Netty pool, so a slow provider uses up its own connections and nobody else's. The defaults fail fast. Under virtual threads a stuck upstream doesn't exhaust a thread pool. It piles up requests in memory, holding each one's Jetty slot ([D-022](DECISIONS.md), [D-040](DECISIONS.md)). Every value can be changed per client in its yaml block.

| Setting | Default | Why |
|---|---|---|
| `connect-timeout` | `1s` | A reachable host in the same region connects in milliseconds |
| `response-timeout` | `5s` | The longest wait for the response to start, between reads of it, and for each write of the request |
| `max-connections` | `50` | Connections to this provider; the bulkhead |
| `pending-acquire-timeout` | `2s` | How long a call waits for a free connection before a 504 |
| `pending-acquire-max-count` | twice `max-connections` | Calls allowed to wait; past it a call fails at once (502) |
| `max-idle-time` | `30s` | Closes idle connections before the other side does: under an AWS load balancer's 60 s idle timeout and Jetty's 65 s keep-alive. Set it lower for an upstream that closes sooner (Node.js closes after 5 s) |
| `max-life-time` | `5m` | Reconnects periodically, so DNS changes and new upstream instances are picked up |
| `max-response-size` | `10MB` | Larger bodies fail with a 502 instead of filling the heap; error bodies are read only up to 64 KB |

Idle and expired connections are evicted every 30 s. The response timeout is a gap between reads, not a deadline for the whole call: an upstream that keeps trickling bytes keeps the call alive, up to `max-response-size`. A total deadline per call comes with roadmap item 2.3.1's time limiter.

**`max-idle-time` must be below the upstream's own idle timeout**, whichever side of the connection that is: the load balancer's when there is one, otherwise the upstream server's keep-alive. A connection the upstream has already closed fails the next call on it with a 502, and the call isn't retried, since a write must never be sent twice.

`.timeout(Duration)` replaces the response timeout for one call, including the limit on each write of its request, so a longer one suits a large upload. It shares the client's pool and connect timeout, and applies to that call only, never to a call made inside it (from an `errorMapper`, say).

**How the cap and connection reuse work.** A 2xx response that declares a `Content-Length` over `max-response-size` fails before any of it is read, and the connection is dropped. Any other body fails as soon as the cap is passed. When a call ends, a body with at most 8 KB left is read out so the connection goes back to the pool. Anything longer is cut, and so is the body of a call that failed, so a slow, endless or stalled body never holds the caller. Spring's own close would read it to the end.

**Request bodies are buffered.** The body is serialized in full before it is sent, so the request carries a `Content-Length`, which some upstreams require. For JSON-sized bodies that is also the faster path: 87k against 71k calls/s for a 1 KB body streamed in chunks. An upload costs two to three times its size in heap while it's sent ([D-042](DECISIONS.md)). Bodies are written on virtual threads. Spring's default is Reactor's bounded elastic pool, which caps concurrent writes at ten per core.

## TLS

The scheme of `base-url` decides: `http://` is plain TCP with no TLS, which suits an internal service inside a VPC (the context headers then travel unencrypted too). An `https://` base URL is validated against the JDK trust store, with hostname verification. For a private CA, or a self-signed upstream, name a Spring Boot SSL bundle. If the bundle also holds a key, the client presents it (mutual TLS).

```yaml
spring:
  ssl:
    bundle:
      pem:
        payments-ca:
          truststore:
            certificate: classpath:tls/payments-ca.crt
clients:
  payments:
    base-url: https://payments.internal
    ssl-bundle: payments-ca
```

A bundle name that doesn't exist fails startup. Validation is never turned off.

## Metrics

**Requests.** `http.client.requests` (Prometheus: `http_client_requests_seconds_*`) has a timer per client and call, with a latency histogram turned on by default (`management.metrics.distribution.percentiles-histogram.http.client.requests`). Tags:

| Tag | Value |
|---|---|
| `client.name` | The client's name (`payments`), not the upstream host |
| `uri` | The URI template (`/charges/{id}`) |
| `method`, `status` | `GET`, `200`; `IO_ERROR` when there was no response |
| `outcome` | `SUCCESS`, `CLIENT_ERROR`, `SERVER_ERROR`, `REDIRECTION`, `UNKNOWN` |
| `exception` | The exception's simple name, or `none` |

**Pool**, per client (`name` tag) and upstream address (`remote.address`), published by Reactor Netty:

| Meter | Meaning |
|---|---|
| `reactor.netty.connection.provider.active.connections` | Connections in use |
| `reactor.netty.connection.provider.idle.connections` | Open and free |
| `reactor.netty.connection.provider.pending.connections` | Calls waiting for a connection: the early warning before 504s |
| `reactor.netty.connection.provider.total.connections`, `.max.connections`, `.max.pending.connections` | Size and limits |
| `reactor.netty.connection.provider.pending.connections.time` | How long calls waited for a connection |

Examples:

```promql
# p99 latency per provider and endpoint
histogram_quantile(0.99, sum by (le, client_name, uri) (rate(http_client_requests_seconds_bucket[5m])))
# share of calls failing per provider
sum by (client_name) (rate(http_client_requests_seconds_count{outcome!="SUCCESS"}[5m]))
  / sum by (client_name) (rate(http_client_requests_seconds_count[5m]))
# pool saturation
reactor_netty_connection_provider_active_connections / reactor_netty_connection_provider_max_connections
```

The pool meters reach the service's registry through Micrometer's global registry, which Spring Boot joins by default (`management.metrics.use-global-registry`).

## Logging

Each call is logged at DEBUG on `com.springboard.http.ApiRequest`: client, method, URI template, status or exception, time taken, and the request headers. `Authorization`, `Proxy-Authorization`, `Cookie`, `Set-Cookie`, `X-Api-Key`, `Api-Key`, `X-Auth-Token` and `Token` show as `<redacted>`. Bodies are never logged.

Nothing is logged at INFO or above: a failure is the exception the caller gets, and springboard-web logs a 5xx once, while the metrics count every call. An upstream error body in an exception message is cut to 512 characters and marked `…(truncated, N chars)`.

## Configuration reference (`HttpEndpointConfig`)

Each provider gets one block under a prefix the service picks, bound by a `@Bean @ConfigurationProperties("<prefix>") HttpEndpointConfig` method. Durations take Spring's forms (`500ms`, `2s`, `5m`), sizes `64KB` or `10MB`. A missing `base-url`, a non-positive count or a duration under 1 ms fails startup.

| Key | Default | What it does |
|---|---|---|
| `base-url` | none (required) | Scheme, host, port and any base path; call templates are relative to it |
| `connect-timeout` | `1s` | Wait for the TCP connection (the TLS handshake has Reactor Netty's own 10 s limit, then a 504) |
| `response-timeout` | `5s` | Wait for the response, between reads of it, and for each write of the request |
| `max-connections` | `50` | Pool size |
| `pending-acquire-timeout` | `2s` | Wait for a pooled connection |
| `pending-acquire-max-count` | 2 × `max-connections` | Calls allowed to wait for a connection |
| `max-idle-time` | `30s` | Idle connections are closed after this; keep it below the upstream's idle timeout |
| `max-life-time` | `5m` | A connection older than this is closed when it is next released or evicted |
| `max-response-size` | `10MB` | Largest response body read; error bodies are read up to 64 KB or this, if smaller |
| `ssl-bundle` | none (JDK trust store) | Spring Boot SSL bundle to trust and, if it has a key, to present |

## Not here yet

- **Retries, circuit breaker, time limiter** are roadmap item 2.3.1. Until it ships, a call runs once.
- **Adaptive concurrency** (an in-flight limit that shrinks as upstream latency rises and sheds the excess) is roadmap item 2.3.2. Until then the fixed `max-connections` and `pending-acquire-*` settings are the only bound.
- **Distributed tracing** (W3C `traceparent`, spans) is a roadmap item of its own. `RestClient` will pick it up through the `ObservationRegistry` once a tracer is on the classpath.

## Why `RestClient` and not `WebClient`

Measured on the same Reactor Netty pool ([D-039](DECISIONS.md)). Against an upstream with 20 ms latency, the two were within 1–2% on throughput, latency, CPU and heap, at 256 callers and again at 2,000 callers queued on 100 connections. With no upstream latency at all, `WebClient` async was about 7% faster, at about 135k calls/s per process. `RestClient` allocated about 60% more per call, but GC time stayed under 1%. Performance doesn't separate them, so the choice came down to `RestClient` fitting virtual threads: MDC is always on the calling thread, there's no Reactor context to carry, and exceptions and stack traces are plain.
