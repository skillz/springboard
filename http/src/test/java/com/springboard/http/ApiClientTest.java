package com.springboard.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.util.unit.DataSize;
import org.springframework.web.client.RestClient;

import com.springboard.context.CustomHeaders;

class ApiClientTest {

	record Item(long id, String name) {
	}

	record NewItem(String name) {
	}

	static class ItemGoneException extends RuntimeException {
		ItemGoneException(String body) {
			super(body);
		}
	}

	private StubUpstream upstream;
	private ApiClient client;

	@BeforeEach
	void start() throws Exception {
		upstream = StubUpstream.http();
		client = builder().build();
	}

	@AfterEach
	void stop() {
		client.close();
		upstream.close();
		MDC.clear();
	}

	private ApiClientBuilder builder() {
		return new ApiClientBuilder("payments", RestClient.builder(), null).baseUrl(upstream.baseUrl());
	}

	private StubUpstream.Reply slowJson(String body, Duration delay) {
		return new StubUpstream.Reply(200, body, Map.of("Content-Type", "application/json"), delay, false);
	}

	@Test
	void get_expandsTheTemplate_andReadsTheJsonBody() {
		upstream.json("/items/7", 200, "{\"id\":7,\"name\":\"seven\"}");

		Item item = client.get("/items/{id}", 7).retrieve(Item.class);

		assertThat(item).isEqualTo(new Item(7, "seven"));
	}

	@Test
	void post_writesTheBodyAsJson() {
		upstream.json("/items", 201, "{\"id\":1,\"name\":\"new\"}");

		Item created = client.post("/items").body(new NewItem("new")).retrieve(Item.class);

		assertThat(created).isEqualTo(new Item(1, "new"));
		assertThat(upstream.lastBody).isEqualTo("{\"name\":\"new\"}");
		assertThat(upstream.lastHeaders.getFirst("Content-Type")).startsWith("application/json");
	}

	@Test
	void post_writesALargeBody() {
		upstream.json("/items", 201, "{\"id\":1,\"name\":\"big\"}");
		String name = "x".repeat(2_000_000);

		client.post("/items").body(new NewItem(name)).send();

		assertThat(upstream.lastBody).hasSize(name.length() + "{\"name\":\"\"}".length());
	}

	@Test
	void retrieve_readsAGenericType() {
		upstream.json("/items", 200, "[{\"id\":1,\"name\":\"a\"},{\"id\":2,\"name\":\"b\"}]");

		List<Item> items = client.get("/items").retrieve(new ParameterizedTypeReference<List<Item>>() {
		});

		assertThat(items).containsExactly(new Item(1, "a"), new Item(2, "b"));
	}

	@Test
	void retrieve_returnsNull_onAnEmptyBody() {
		upstream.json("/items/1", 204, "");

		assertThat(client.delete("/items/{id}", 1).retrieve(Item.class)).isNull();
	}

	@Test
	void customHeaders_flowFromMdc_toTheUpstream() {
		upstream.json("/items/1", 200, "{\"id\":1}");
		MDC.put(CustomHeaders.REQUEST_ID_HEADER.getKey(), "req-1");
		MDC.put(CustomHeaders.USER_ID_HEADER.getKey(), "42");
		MDC.put(CustomHeaders.PLATFORM_HEADER.getKey(), "ios");

		client.get("/items/{id}", 1).send();

		assertThat(upstream.lastHeaders.getFirst("X-Req-Id")).isEqualTo("req-1");
		assertThat(upstream.lastHeaders.getFirst("X-User-Id")).isEqualTo("42");
		assertThat(upstream.lastHeaders.getFirst("X-Platform")).isEqualTo("ios");
		assertThat(upstream.lastHeaders.containsKey("X-Tenant-Id")).isFalse();
	}

	@Test
	void customHeaders_setByTheCaller_winOverMdc_andAreSentOnce() {
		upstream.json("/items/1", 200, "{\"id\":1}");
		MDC.put(CustomHeaders.IDEMPOTENCY_KEY.getKey(), "from-mdc");

		client.post("/items/{id}", 1).header("X-Idempotency-Key", "from-caller").send();

		assertThat(upstream.lastHeaders.get("X-Idempotency-Key")).containsExactly("from-caller");
	}

	@Test
	void headerValueWithALineBreak_isRejectedAtTheCall_andNothingIsSent() {
		upstream.json("/items/1", 200, "{\"id\":1}");

		assertThatThrownBy(() -> client.get("/items/{id}", 1).header("X-Note", "a\r\nX-Injected: 1"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessage("header X-Note has a character HTTP doesn't allow in a header");
		assertThatThrownBy(() -> client.get("/items/{id}", 1).headers(Map.of("X Note", "a")))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessage("header X Note has a character HTTP doesn't allow in a header");
		assertThat(upstream.lastHeaders).isNull();
	}

	@Test
	void mdcValueThatIsNotAValidHeader_isNotSent_andTheCallStillRuns() {
		upstream.json("/items/1", 200, "{\"id\":1}");
		MDC.put(CustomHeaders.CITY_HEADER.getKey(), "Paris\r\nX-Injected: 2");
		MDC.put(CustomHeaders.REQUEST_ID_HEADER.getKey(), "req-1");

		client.get("/items/{id}", 1).send();

		assertThat(upstream.lastHeaders.containsKey("X-City")).isFalse();
		assertThat(upstream.lastHeaders.containsKey("X-Injected")).isFalse();
		assertThat(upstream.lastHeaders.getFirst("X-Req-Id")).isEqualTo("req-1");
	}

	@Test
	void customHeaders_areNotInvented_whenMdcIsEmpty() {
		upstream.json("/items/1", 200, "{\"id\":1}");

		client.get("/items/{id}", 1).send();

		for (CustomHeaders header : CustomHeaders.values()) {
			assertThat(upstream.lastHeaders.containsKey(header.getKey())).as(header.getKey()).isFalse();
		}
	}

	@Test
	void upstream5xx_isA502_withTheUpstreamStatus_andTheTemplateNotTheExpandedPath() {
		upstream.json("/items/123456", 503, "{\"error\":\"" + "e".repeat(2_000) + "\"}");

		assertThatThrownBy(() -> client.get("/items/{id}", 123456).retrieve(Item.class))
				.isInstanceOfSatisfying(ApiClientException.class, e -> {
					assertThat(e.getHttpStatus()).isEqualTo(502);
					assertThat(e.getUpstreamStatus()).isEqualTo(503);
					assertThat(e.getClientName()).isEqualTo("payments");
					assertThat(e.getMessage()).startsWith("payments GET /items/{id} failed: 503 {\"error\"")
							.contains("(truncated, 2012 chars)")
							.doesNotContain("123456");
					assertThat(e.getMessage().length()).isLessThan(700);
				});
	}

	@Test
	void upstream4xx_withoutAMapper_isA502() {
		upstream.json("/items/1", 404, "");

		assertThatThrownBy(() -> client.get("/items/{id}", 1).retrieve(Item.class))
				.isInstanceOfSatisfying(ApiClientException.class, e -> {
					assertThat(e.getUpstreamStatus()).isEqualTo(404);
					assertThat(e.getMessage()).endsWith("failed: 404 ");
				});
	}

	@Test
	void errorMapper_turnsAStatusIntoTheCallersException_withTheRawBody() {
		upstream.json("/items/1", 404, "{\"reason\":\"gone\"}");

		assertThatThrownBy(() -> client.get("/items/{id}", 1)
				.errorMapper((status, body) -> status.value() == 404 ? new ItemGoneException(body) : null)
				.retrieve(Item.class))
				.isInstanceOf(ItemGoneException.class)
				.hasMessageContaining("{\"reason\":\"gone\"}");
	}

	@Test
	void errorMapper_returningNull_fallsBackTo502() {
		upstream.json("/items/1", 500, "boom");

		assertThatThrownBy(() -> client.get("/items/{id}", 1)
				.errorMapper((status, body) -> status == HttpStatus.NOT_FOUND ? new ItemGoneException(body) : null)
				.retrieve(Item.class))
				.isInstanceOfSatisfying(ApiClientException.class, e -> assertThat(e.getUpstreamStatus()).isEqualTo(500));
	}

	@Test
	void redirects_areNotFollowed() {
		upstream.reply("/old", new StubUpstream.Reply(302, "", Map.of("Location", upstream.baseUrl() + "/new"),
				Duration.ZERO, false));
		upstream.json("/new", 200, "{\"id\":1}");

		assertThatThrownBy(() -> client.get("/old").retrieve(Item.class))
				.isInstanceOfSatisfying(ApiClientException.class, e -> assertThat(e.getUpstreamStatus()).isEqualTo(302));
	}

	@Test
	void slowUpstream_isA504_afterTheResponseTimeout() {
		upstream.reply("/slow", slowJson("{\"id\":1}", Duration.ofSeconds(3)));
		ApiClient fast = builder().responseTimeout(Duration.ofMillis(300)).build();

		long start = System.nanoTime();
		assertThatThrownBy(() -> fast.get("/slow").retrieve(Item.class))
				.isInstanceOfSatisfying(ApiTimeoutException.class, e -> {
					assertThat(e.getHttpStatus()).isEqualTo(504);
					assertThat(e.getMessage()).startsWith("payments GET /slow timed out: ReadTimeoutException");
				});
		assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
		fast.close();
	}

	@Test
	void perCallTimeout_shorterThanTheClients_failsThatCallOnly() {
		upstream.reply("/slow", slowJson("{\"id\":1}", Duration.ofMillis(800)));

		assertThatThrownBy(() -> client.get("/slow").timeout(Duration.ofMillis(200)).retrieve(Item.class))
				.isInstanceOf(ApiTimeoutException.class);
		assertThat(client.get("/slow").retrieve(Item.class)).isEqualTo(new Item(1, null));
	}

	@Test
	void perCallTimeout_longerThanTheClients_letsASlowCallFinish() {
		upstream.reply("/slow", slowJson("{\"id\":1}", Duration.ofMillis(600)));
		ApiClient fast = builder().responseTimeout(Duration.ofMillis(200)).build();

		assertThat(fast.get("/slow").timeout(Duration.ofSeconds(3)).retrieve(Item.class)).isEqualTo(new Item(1, null));
		assertThatThrownBy(() -> fast.get("/slow").retrieve(Item.class)).isInstanceOf(ApiTimeoutException.class);
		fast.close();
	}

	@Test
	void timeout_belowOneMillisecond_isRejected() {
		assertThatThrownBy(() -> client.get("/x").timeout(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> client.get("/x").timeout(null)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void fullPool_isA504_afterThePendingAcquireTimeout() throws Exception {
		upstream.reply("/slow", slowJson("{\"id\":1}", Duration.ofSeconds(2)));
		ApiClient oneConnection = builder().maxConnections(1).pendingAcquireTimeout(Duration.ofMillis(200)).build();
		try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
			CompletableFuture<Item> holder = CompletableFuture.supplyAsync(
					() -> oneConnection.get("/slow").retrieve(Item.class), threads);
			Thread.sleep(300);

			long start = System.nanoTime();
			assertThatThrownBy(() -> oneConnection.get("/slow").retrieve(Item.class))
					.isInstanceOfSatisfying(ApiTimeoutException.class,
							e -> assertThat(e.getMessage()).contains("PoolAcquireTimeoutException"));
			assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
			assertThat(holder.get(5, TimeUnit.SECONDS)).isEqualTo(new Item(1, null));
		}
		oneConnection.close();
	}

	@Test
	void fullPendingQueue_isA502_atOnce() throws Exception {
		upstream.reply("/slow", slowJson("{\"id\":1}", Duration.ofSeconds(2)));
		ApiClient tiny = builder().maxConnections(1).pendingAcquireMaxCount(1).build();
		try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
			CompletableFuture.runAsync(() -> tiny.get("/slow").send(), threads);
			Thread.sleep(200);
			CompletableFuture.runAsync(() -> tiny.get("/slow").send(), threads);
			Thread.sleep(200);

			assertThatThrownBy(() -> tiny.get("/slow").send())
					.isInstanceOfSatisfying(ApiClientException.class, e -> {
						assertThat(e.getUpstreamStatus()).isNull();
						assertThat(e.getMessage()).contains("PoolAcquirePendingLimitException")
								.doesNotContain("localhost");
					});
		}
		tiny.close();
	}

	@Test
	void responseOverTheCap_isA502_whenContentLengthSaysSo() {
		upstream.json("/big", 200, "{\"name\":\"" + "x".repeat(2_000) + "\"}");
		ApiClient capped = builder().maxResponseSize(DataSize.ofBytes(1_000)).build();

		assertThatThrownBy(() -> capped.get("/big").retrieve(Item.class))
				.isInstanceOfSatisfying(ApiClientException.class,
						e -> assertThat(e.getMessage()).endsWith("failed: response body exceeds 1000 bytes"));
		capped.close();
	}

	@Test
	void responseOverTheCap_isA502_whenChunked() {
		upstream.reply("/big", new StubUpstream.Reply(200, "{\"name\":\"" + "x".repeat(2_000) + "\"}",
				Map.of("Content-Type", "application/json"), Duration.ZERO, true));
		ApiClient capped = builder().maxResponseSize(DataSize.ofBytes(1_000)).build();

		assertThatThrownBy(() -> capped.get("/big").retrieve(Item.class))
				.isInstanceOfSatisfying(ApiClientException.class,
						e -> assertThat(e.getMessage()).endsWith("failed: response body exceeds 1000 bytes"));
		capped.close();
	}

	@Test
	void errorBodyOverTheCap_isA502_withTheUpstreamStatus_andTheBodyUpToTheCap() {
		upstream.json("/big", 500, "x".repeat(2_000));
		ApiClient capped = builder().maxResponseSize(DataSize.ofBytes(1_000)).build();

		assertThatThrownBy(() -> capped.get("/big").retrieve(Item.class))
				.isInstanceOfSatisfying(ApiClientException.class, e -> {
					assertThat(e.getUpstreamStatus()).isEqualTo(500);
					assertThat(e.getMessage()).endsWith("…(truncated, 1000 chars)");
				});
		capped.close();
	}

	@Test
	void responseUnderTheCap_isRead() {
		upstream.reply("/small", new StubUpstream.Reply(200, "{\"id\":3,\"name\":\"ok\"}",
				Map.of("Content-Type", "application/json"), Duration.ZERO, true));
		ApiClient capped = builder().maxResponseSize(DataSize.ofBytes(1_000)).build();

		assertThat(capped.get("/small").retrieve(Item.class)).isEqualTo(new Item(3, "ok"));
		capped.close();
	}

	@Test
	void unreadableBody_isA502() {
		upstream.json("/items/1", 200, "{not json");

		assertThatThrownBy(() -> client.get("/items/{id}", 1).retrieve(Item.class))
				.isInstanceOfSatisfying(ApiClientException.class, e -> assertThat(e.getUpstreamStatus()).isNull());
	}

	@Test
	void refusedConnection_isA502() {
		String baseUrl = upstream.baseUrl();
		upstream.close();
		ApiClient down = new ApiClientBuilder("down", RestClient.builder(), null).baseUrl(baseUrl).build();

		assertThatThrownBy(() -> down.get("/items").send())
				.isInstanceOfSatisfying(ApiClientException.class, e -> {
					assertThat(e.getUpstreamStatus()).isNull();
					assertThat(e.getMessage()).startsWith("down GET /items failed:");
				});
		down.close();
	}

	@Test
	void close_disposesTheConnectionPool() {
		upstream.json("/items/1", 200, "{\"id\":1}");
		client.get("/items/{id}", 1).send();

		client.close();

		assertThat(client.getConnectionProvider().isDisposed()).isTrue();
	}

	@Test
	void request_supportsEveryMethod() {
		upstream.json("/items/1", 200, "{\"id\":1}");

		client.put("/items/{id}", 1).body(new NewItem("p")).send();
		client.patch("/items/{id}", 1).headers(Map.of("X-Trace", "t")).body(new NewItem("q")).send();

		assertThat(upstream.lastBody).isEqualTo("{\"name\":\"q\"}");
		assertThat(upstream.lastHeaders.getFirst("X-Trace")).isEqualTo("t");
		assertThat(client.getName()).isEqualTo("payments");
	}
}
