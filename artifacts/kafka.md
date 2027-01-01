# springboard-kafka

Opt-in Kafka on top of Spring Boot's own Kafka auto-configuration. It adds:

- a per-topic producer builder and a registry, with one shared Kafka producer;
- a listener-factory builder for `@KafkaListener`;
- the `KafkaMessage<T>` envelope, read and written as JSON with a type header;
- `CustomHeaders` carried from the producer's MDC to the consumer's MDC;
- bounded retries, then a dead-letter topic;
- retry and dead-letter counters, next to Boot's client metrics;
- fail-fast client defaults that a service overrides in yaml.

```xml
<dependency>
  <groupId>com.springboard</groupId>
  <artifactId>springboard-kafka</artifactId>
</dependency>
```

## The connection is Boot's

Boot owns the connection and its settings (`spring.kafka.*`): bootstrap servers, TLS through an SSL bundle, SASL, client ids. It also provides the client metrics and the virtual-thread consumer threads. springboard creates no connection of its own. Its builders start from what Boot binds, so one block in `application.yaml` configures every producer and consumer ([D-043](DECISIONS.md)).

```yaml
spring:
  kafka:
    bootstrap-servers: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}
    # On MSK with TLS:
    # security:
    #   protocol: SSL
```

A Kafka client doesn't connect until it sends or polls. A service that adds the module but never registers a producer or a listener opens no connection.

## The message type

Every topic's message extends `KafkaMessage<T>`. The topic's payload goes in `data`, and the caller's `requestId` and `userId` ride along. The type is this service's own wire type, so it lives in `data/message/`:

```java
package com.example.cashier.data.message;

@Data
@SuperBuilder
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class DepositMessage extends KafkaMessage<DepositMessage.Deposit> {

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Deposit {
        private Long walletId;
        private BigDecimal amount;
        private String currency;
    }
}
```

The same context also travels as record headers ([Context headers](#context-headers)). That copy is what fills the consumer's MDC; the fields are for code that reads the payload.

## Producing

`KafkaProducerRegistry` builds one `KafkaTemplate<String, T>` per topic on the first `register` and keeps it for the life of the application. The service's `KafkaConfig` declares it as a bean, and the feature's `*Producer` is the only class that uses it:

```java
@Configuration
public class KafkaConfig {

    @Bean
    public KafkaTemplate<String, DepositMessage> depositsKafkaTemplate(KafkaProducerRegistry kafkaProducers) {
        return kafkaProducers.register(KafkaProducerBuilder.<DepositMessage>builder().topic("cashier.deposits"));
    }
}
```

```java
@Component
@RequiredArgsConstructor
public class DepositProducer {

    private final KafkaTemplate<String, DepositMessage> depositsKafkaTemplate;

    public CompletableFuture<SendResult<String, DepositMessage>> publish(DepositDto deposit) {
        return depositsKafkaTemplate.sendDefault(String.valueOf(deposit.getWalletId()), DepositMessage.builder()
                .data(new DepositMessage.Deposit(deposit.getWalletId(), deposit.getAmount(), deposit.getCurrency()))
                .build());
    }
}
```

- **Key every record** by what must stay in order (a wallet id, an order id). Records with one key go to one partition and are consumed in order.
- **One producer for all topics.** Templates whose settings come out the same share one producer factory, so they share one Kafka producer: its connections, its I/O thread and its send buffer. That is Kafka's own advice, and it batches across topics. A topic with settings of its own (`.lingerMs(50)`, `.idempotence(false).acks("1")`) gets a producer of its own.
- **The first registration of a topic decides its settings.** A later `register` for the same topic returns the existing template and ignores the builder. `get(topic)` returns the template, or `null` if there is none.
- **`sendDefault` returns at once.** The future completes when the broker acknowledges the record, or fails after the delivery timeout (30 s). When a broker can't be reached at all, `send` blocks for at most `max.block.ms` (5 s), then fails ([Defaults](#defaults)). To wait in a request, call `.get(timeout, unit)` on the future.

| Builder | Default (from `spring.kafka.*`) | What it does |
|---|---|---|
| `topic(String)` | required | The template's default topic and the registry key |
| `idempotence(boolean)` | `true` | The broker drops duplicates from the producer's own retries and keeps their order |
| `acks(String)` | `all` | Anything else needs idempotence off, with `idempotence(false)` or in yaml, or `register` throws Kafka's `ConfigException` |
| `retries(int)`, `retryBackoffMs(int)` | Kafka's (unbounded within the delivery timeout, 100 ms) | The producer's own resends |
| `lingerMs(int)`, `batchSize(int)`, `bufferMemory(long)`, `compressionType(String)` | 10 ms, 32 KB, 32 MB, none | Batching and compression |
| `micrometerEnabled(boolean)` | `true` | The `spring.kafka.template` timer for this topic |
| `properties(Map)` | none | Raw Kafka producer settings for this topic; named settings win over them |

A producer setting Kafka would reject (`acks=1` or `retries=0` with idempotence on) fails at startup or at `register`, not at the first send. Kafka's check logs the producer's settings, so each producer factory's settings appear once more in the startup log.

A service that exposes a template as a `@Bean` (to inject it by name into its `*Producer`) replaces Boot's own `KafkaTemplate` bean, which is conditional on there being none. The template's timer keeps the topic as its `name`.

## Consuming

`KafkaListenerFactories` builds a listener container factory from a `KafkaConsumerBuilder`. The service declares it as a bean next to its templates, and the feature's `*Consumer` names it in `@KafkaListener`:

```java
@Bean
public ConcurrentKafkaListenerContainerFactory<String, DepositMessage> depositsListenerFactory(
        KafkaListenerFactories kafkaListenerFactories) {
    return kafkaListenerFactories.create(KafkaConsumerBuilder.<DepositMessage>builder()
            .groupId("cashier-deposits")
            .clazz(DepositMessage.class)
            .concurrency(3));
}
```

```java
@Component
@RequiredArgsConstructor
public class DepositConsumer {

    private final LedgerService ledgerService;

    @KafkaListener(topics = "cashier.deposits", containerFactory = "depositsListenerFactory")
    public void onDeposit(DepositMessage message) {
        ledgerService.record(message.getData());
    }
}
```

- **Return means done; throw means retry.** The container commits a poll's offsets once the listener has returned for each of its records. If the listener throws (a database insert failed, say), the record is delivered again, and after the last attempt it goes to its dead-letter topic ([Errors](#errors-retries-and-dead-letters)). A listener never takes an `Acknowledgment`, and Kafka's auto-commit is off ([D-045](DECISIONS.md)).
- **Delivery is at least once.** A crash or a rebalance between handling a record and committing it delivers the record again, so a listener must be idempotent. Key its writes on what identifies the record (an id in the payload).
- **Concurrency.** Each consumer is a virtual thread (Boot does this when `spring.threads.virtual.enabled` is on, as it is by default). `concurrency(3)` runs three consumers in the group on this pod. A consumer beyond the topic's partition count gets no partitions and sits idle. Order holds per partition, so per key.
- **Threads.** Listener code runs on virtual threads. Each consumer also keeps Kafka's own heartbeat thread, a platform thread the Kafka client starts, and the producer has one I/O thread for all its topics. Spring Kafka's check that a consumer still polls (every 30 s) and the refresh of each client's Kafka metrics (every 60 s) would each start a platform thread per consumer and per producer. springboard runs them all on one shared scheduler instead, whose threads are virtual ([D-049](DECISIONS.md)). A factory given a scheduler of its own (`getContainerProperties().setScheduler(...)`) keeps it.
- **One factory per group and type.** Several `@KafkaListener` methods can share a factory.

The factory goes through Boot's configurer first, so it gets everything Boot's own factory gets: the `spring.kafka.listener.*` settings, virtual threads, springboard's error handler and MDC interceptor, and the client metrics. The builder's settings come last.

| Builder | Default (from `spring.kafka.*`) | What it does |
|---|---|---|
| `groupId(String)` | required | The consumer group |
| `clazz(Class)` | required | The type a value is read into when the record names none |
| `trustedPackages(String...)` | `spring.kafka.consumer.properties.spring.json.trusted.packages`, else none beyond `clazz`'s package | Packages a `__TypeId__` header may name, besides `clazz`'s package and its sub-packages ([Serialization](#serialization)) |
| `concurrency(int)` | `spring.kafka.listener.concurrency`, else 1 | Consumers per listener on this pod |
| `autoOffsetReset(String)` | `earliest` | Where a new group starts |
| `maxPollRecords(int)`, `fetchMinBytes(int)`, `fetchMaxWaitMs(int)` | 500, 1, 500 ms | Records per poll; how long a fetch waits for data |
| `maxPollIntervalMs(int)` | 5 min | Longest gap between polls before the group takes the partitions away; raise it for slow handlers |
| `sessionTimeoutMs(int)`, `heartbeatIntervalMs(int)` | 45 s, 3 s | Group membership |
| `batchListener(boolean)` | `spring.kafka.listener.type`, else record | [Batch listeners](#batch-listeners) |
| `micrometerEnabled(boolean)` | `true` | The `spring.kafka.listener` timer |
| `properties(Map)` | none | Raw Kafka consumer settings; named settings win, and `group.id` and `enable.auto.commit=false` always do |
| `errorHandler(CommonErrorHandler)` | springboard's | Replaces the retry-then-dead-letter handler for this factory only |

### Batch listeners

`batchListener(true)` hands the listener a `List` per poll (up to `maxPollRecords`). To say which record failed, the listener throws `BatchListenerFailedException` with its index. The records before it are committed, the failed one is retried and then dead-lettered like any other, and the rest are delivered again after it. Any other exception retries the whole batch, then dead-letters each of its records. A batch listener's MDC is not filled from headers, because a batch has many records.

A record that can't be read is never handed to a batch listener. The listener gets only the records before it, and once it returns they are committed, the unreadable record goes to the dead-letter topic, and the listener is called again with the records after it. If the listener throws `BatchListenerFailedException` for one of the records before, that record is retried and dead-lettered as above. If it throws anything else, the first of them is. So a listener written as a plain loop, or one that saves the whole list at once, neither handles a record twice nor loses one because of a record it never saw. This holds however the listener became a batch listener (the builder, `spring.kafka.listener.type: batch`, or the `@KafkaListener`), and also when the service sets a container customizer on the factory. A listener that takes the whole poll (`ConsumerRecords`) or is wired by hand gets every record as Spring Kafka delivers it.

```java
@KafkaListener(topics = "cashier.deposits", containerFactory = "depositsBatchListenerFactory")
public void onDeposits(List<DepositMessage> messages) {
    for (int i = 0; i < messages.size(); i++) {
        try {
            ledgerService.record(messages.get(i).getData());
        } catch (RuntimeException e) {
            throw new BatchListenerFailedException("deposit failed", e, i);
        }
    }
}
```

## Serialization

Keys are strings. Values are JSON written with `DefaultObjectMapper`'s settings: null fields are left out, unknown fields are ignored on read, and dates are ISO-8601. Each record carries a `__TypeId__` header with the producer's class name, as in the previous framework. A header naming the consumer's `clazz` is mapped to it directly (`spring.json.type.mapping`) rather than looked up by name for every record. A mapping the service sets in yaml is kept, and wins for the same name. A `String`, `byte[]` or other Kafka type (`Long`, `Integer`, `UUID`, `Bytes`) is written as Kafka's own serializer writes it, not as JSON, whether it is a key or a value.

On the consumer, a value is read into the class the header names if that class is in a trusted package, and into `clazz` when there is no header. So a producer and a consumer in different services must agree on the class. Either they share it (the same fully qualified name on both classpaths), or the consumer trusts the producer's package (`trustedPackages(...)`, or `spring.json.trusted.packages` under `spring.kafka.consumer.properties` for every factory) and has that class. A header naming a class that isn't trusted or isn't present fails the record, which goes to the dead-letter topic. Never trust `"*"` on a topic written from outside the organisation.

A record that can't be read at all, such as a JSON error or a plain string on a JSON topic, never reaches the listener. It goes straight to the dead-letter topic as the bytes that arrived, without retries, and the partition moves on.

## Errors, retries and dead letters

springboard's error handler is a bean. Boot puts it on every listener container factory, including those that `KafkaListenerFactories` builds and Boot's own default ([D-044](DECISIONS.md), [D-048](DECISIONS.md), [D-050](DECISIONS.md)).

| The listener... | Then |
|---|---|
| returns | The offset is committed |
| throws, and a later delivery succeeds | Delivered again in place, up to 4 times in all (waiting 1 s, 2 s, 4 s); the partition waits, so order holds |
| keeps throwing | After the 4th delivery the record is published to `<topic>-dlt` and its offset committed |
| throws a `jakarta.validation.ValidationException` (anywhere in the cause chain) | Straight to `<topic>-dlt`: the record itself is wrong, and delivering it again gives the same answer |
| never sees it, because the value or key couldn't be read | Straight to `<topic>-dlt`, as the raw bytes |

- **Every `SpringboardException` is retried**, whatever its status. Its status says how an HTTP caller should be answered, not whether the next delivery could succeed: a 409 from a lock that was busy (springboard-redis's `LockAcquireException`) or a 404 from a row another consumer hasn't written yet often succeeds a second later.
- **Retries happen in place.** The consumer waits between deliveries, about 7 s in all with the defaults, so order holds. While it waits it fetches nothing, so every partition that consumer owns waits too, not only the retried record's. More consumers (`concurrency`) spread the partitions thinner.
- **The rest of the poll stays in memory after a failure** rather than being fetched from the broker again, so a run of failing or unreadable records moves at the speed of the dead-letter publishes: about 430 unreadable records a second across 6 consumers on a local broker ([D-050](DECISIONS.md)).
- **The dead-letter record** has the same key, the same partition number, the original headers (including the context headers and `__TypeId__`), and Spring Kafka's `kafka_dlt-*` headers: the original topic, partition, offset and timestamp, plus the exception's class, message and stack trace. Its value is the bytes the record arrived with, unchanged, including fields the consumer's class doesn't have. To have them, springboard keeps each value's bytes in an internal header, `springboard_raw_value`, which a listener sees among a record's headers. springboard's producers drop it, so a listener that sends a record's headers on doesn't send the value twice. A consumer holds these bytes, as well as the decoded value, until it is done with the poll. With values of hundreds of KB, lower `maxPollRecords`.
- **Dead-letter topics must exist.** Kafka on MSK doesn't auto-create topics, and springboard doesn't create them, so provision `<topic>-dlt` together with `<topic>`, with the same partition count. A dead-letter topic with fewer partitions still gets the record, on a partition Kafka picks from the key, and Spring Kafka logs a warning.
- **A service that composes error handlers** with Spring's `CommonDelegatingErrorHandler` must call `setSeekAfterError(false)` on each `DefaultErrorHandler` it adds to springboard's: Spring requires them all to agree, and fails startup otherwise.
- **A failed dead-letter publish loses nothing.** If the publish fails (the topic is missing, or the broker is down), the offset is not committed, and the record goes through its deliveries and the publish again. The partition stays stuck until the publish succeeds, and the ERROR log and the stalled `records-lag` show it.

Retries are set under `springboard.kafka.consumer.retry`:

| Key | Default | Meaning |
|---|---|---|
| `initial-interval` | `1s` | Wait before the first retry |
| `multiplier` | `2.0` | Each wait is the previous one times this (at least 1.0) |
| `max-interval` | `8s` | Longest wait |
| `max-attempts` | `4` | Deliveries in all, the first included; `1` dead-letters on the first failure |

A bad value fails startup. To replace the policy for the whole service, declare a `CommonErrorHandler` bean and springboard's steps aside. To replace it for one factory, use `.errorHandler(...)` on its builder.

## Context headers

**Producing.** Every `CustomHeaders` entry in the sending thread's MDC is added to the record as a header: `X-Req-Id`, `X-User-Id`, `X-Tenant-Id`, `X-Idempotency-Key`, and the device and location headers. In a request served by springboard-web, that is what the inbound request carried. A header the caller put on the record wins and is sent once. A key with no MDC value is not sent. A value longer than 256 characters or holding a control character is not sent either, and a warning names it. This applies to every producer in the service, including Boot's `KafkaTemplate`.

**Consuming.** Before a record listener runs, every context header on the record is put into MDC, under the same limits. Every log line of the listener, and anything it calls, carries them, and so does springboard-http's `ApiClient`, which sends them on. A record without an acceptable `X-Req-Id` gets a fresh ULID, as an inbound HTTP request does. The MDC is put back as it was when the record is done, after the retries and dead-letter handling, so those log lines carry the record's ids too. Keys the listener put in MDC go too, so they don't reach the next record. A record that can't be read never reaches the listener, but springboard's error handler fills MDC from its headers in the same way while it dead-letters it.

A service that wants a `RecordInterceptor` of its own declares a `CompositeRecordInterceptor` bean that includes `MdcRecordInterceptor`. A bean of its own alone replaces springboard's, and MDC stays empty.

**The idempotency key.** A record carries the `X-Idempotency-Key` of the request that produced it. A consumer making several writes to a provider for one record derives a key per write from the record's identity ([http.md](http.md#setting-a-context-header-yourself)).

## Defaults

springboard seeds these `spring.kafka.*` values at the lowest precedence ([D-046](DECISIONS.md), [D-048](DECISIONS.md), [D-050](DECISIONS.md)). A service's yaml wins key by key, and a builder setting wins for one topic or consumer.

| Property | springboard | Kafka's | Why |
|---|---|---|---|
| `spring.kafka.producer.properties.max.block.ms` | `5000` | 60 s | How long `send` waits for metadata or buffer space. Under virtual threads a broker that is down doesn't exhaust a pool; it holds every request that sends |
| `spring.kafka.producer.properties.request.timeout.ms` | `10000` | 30 s | One produce request |
| `spring.kafka.producer.properties.delivery.timeout.ms` | `30000` | 120 s | When the future fails; must stay at least `linger.ms` + `request.timeout.ms` |
| `spring.kafka.producer.acks`, `properties.enable.idempotence` | `all`, `true` | same | No duplicates or reordering from the producer's own retries; stated explicitly |
| `spring.kafka.producer.properties.linger.ms` | `10` | 5 | Fuller batches |
| `spring.kafka.producer.batch-size` | `32KB` | 16 KB | |
| `spring.kafka.consumer.auto-offset-reset` | `earliest` | latest | A new group reads what was written before it started instead of skipping it |
| `spring.kafka.consumer.max-poll-records` | `500` | 500 | Stated explicitly. The container commits synchronously once per poll, and a Kafka 4 broker holds each commit at least 5 ms (`group.coordinator.append.linger.ms`), so this bounds throughput per consumer: about 14,000 records/s at 100 ([D-050](DECISIONS.md)). A crash or rebalance redelivers up to one poll per partition. Lower it for handlers slow enough that a poll's records approach `max.poll.interval.ms` |
| `management.metrics.distribution.percentiles-histogram.spring.kafka.template` | `true` | off | p99 of sends across pods, as for `http.client.requests` |
| `management.metrics.distribution.slo.spring.kafka.listener` | `5ms,10ms,25ms,50ms,100ms,250ms,500ms,1s,2500ms,10s` | none | Listener-run percentiles across pods from ten buckets. The timer is tagged per consumer, and a full histogram is about 70 series per consumer ([D-051](DECISIONS.md)). Set `percentiles-histogram.spring.kafka.listener: true` for the full one |

Everything else is Kafka's or Boot's default (`buffer.memory` 32 MB, no compression, `fetch.max.wait.ms` 500 ms, `max.poll.interval.ms` 5 min, `session.timeout.ms` 45 s, Boot's `BATCH` ack mode, which commits after each poll's records are handled). A topic with large, repetitive payloads can turn on compression with `compressionType("lz4")` or `"zstd"`.

## Metrics

| Meter | From | Tags |
|---|---|---|
| `kafka.producer.*`, `kafka.consumer.*` (Prometheus `kafka_producer_*`, `kafka_consumer_*`) | Kafka's client metrics through Boot, on every producer and consumer | `client.id`, `kafka.version`, plus `topic` / `partition` where Kafka has them |
| `spring.kafka.template` (timer) | each registered template, also when it is a `@Bean` | `name` (the topic), `result`, `exception` |
| `spring.kafka.listener` (timer) | each consumer of each listener container | `name` (`<listener id>-<n>`, one per consumer), `result`, `exception` |
| `springboard.kafka.retry.attempts` (counter) | each failed delivery of a record; a batch that fails as a whole counts once per record it held | `topic`, `attempt` (1 for the first delivery), `exception` (simple name) |
| `springboard.kafka.dlt.records` (counter) | each record the broker acknowledged on a dead-letter topic | `topic` (the original), `exception` |

The `exception` tag of both counters is the listener's own exception: Spring's `ListenerExecutionFailedException` and a batch listener's `BatchListenerFailedException` are looked through. With `max-attempts` 1 each record that goes to the dead-letter topic still counts one failed delivery.

The client metrics refresh on springboard's shared scheduler: springboard swaps the `MicrometerConsumerListener` and `MicrometerProducerListener` that Boot adds to each client factory for ones that use it. A metrics listener of a class of its own that a service adds is left alone.

The send timer publishes a full latency histogram by default, and the listener timer the ten buckets above. The listener's `name` tag is its container id followed by the consumer's index. Give a `@KafkaListener` an `id` for a readable tag, together with `idIsGroup = false`, so the id doesn't replace the group.

```promql
# consumer lag per group's partitions: the first sign a consumer can't keep up or is stuck
max by (client_id, topic, partition) (kafka_consumer_fetch_manager_records_lag_max)
# retries, then give-ups, per topic
sum by (topic, exception) (rate(springboard_kafka_retry_attempts_total[5m]))
sum by (topic, exception) (rate(springboard_kafka_dlt_records_total[5m]))
# p99 time to an acknowledged send per topic
histogram_quantile(0.99, sum by (le, name) (rate(spring_kafka_template_seconds_bucket[5m])))
```

## Not here

- **Transactions and exactly-once.** The producer is idempotent but not transactional. Writing to the database and publishing together, with neither lost, is the transactional outbox (roadmap item 2.4.1).
- **Avro, Protobuf and a schema registry.** JSON only.
- **Retry topics** (non-blocking retries on `-retry-n` topics). Retries are in place, which keeps order.
- **Kafka Streams.**
- **A second cluster.** Everything uses `spring.kafka.*`. A service that needs another cluster builds its factories by hand.
- **Creating topics**, the dead-letter ones included.
- **Distributed tracing** (W3C `traceparent` in record headers) is roadmap item 2.7.
