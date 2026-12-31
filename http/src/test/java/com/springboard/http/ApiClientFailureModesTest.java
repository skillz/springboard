package com.springboard.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.Socket;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.util.unit.DataSize;
import org.springframework.web.client.RestClient;

/**
 * Upstreams that misbehave below HTTP: a body that stalls, stops or never ends, a header that doesn't
 * parse, a peer that never reads. Every outcome must still be a 502 or 504, in bounded time.
 */
@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ApiClientFailureModesTest {

	private RawUpstream raw;
	private StubUpstream stub;
	private ApiClient client;

	@AfterEach
	void stop() throws Exception {
		if (client != null) {
			client.close();
		}
		if (raw != null) {
			raw.close();
		}
		if (stub != null) {
			stub.close();
		}
	}

	private ApiClientBuilder builder(String baseUrl) {
		return new ApiClientBuilder("payments", RestClient.builder(), null).baseUrl(baseUrl)
				.responseTimeout(Duration.ofMillis(500));
	}

	private void startRaw(RawUpstream.Script script) throws Exception {
		raw = new RawUpstream(script);
		client = builder(raw.baseUrl()).build();
	}

	private long millisSince(long start) {
		return (System.nanoTime() - start) / 1_000_000;
	}

	private void sendHalfABody(Socket socket, int status) throws Exception {
		RawUpstream.readHead(socket);
		RawUpstream.write(socket, "HTTP/1.1 " + status + " X\r\nContent-Type: application/json\r\nContent-Length: 1000\r\n\r\n{\"a\":\"");
	}

	@ParameterizedTest
	@ValueSource(ints = {200, 500})
	void bodyThatStallsHalfway_isA504(int status) throws Exception {
		startRaw(socket -> {
			sendHalfABody(socket, status);
			Thread.sleep(10_000);
		});
		long start = System.nanoTime();

		assertThatThrownBy(() -> client.get("/charges/{id}", 1).retrieve(Map.class))
				.isInstanceOf(ApiTimeoutException.class)
				.hasMessageContaining("payments GET /charges/{id} timed out");
		assertThat(millisSince(start)).isLessThan(3_000);
	}

	@ParameterizedTest
	@ValueSource(ints = {200, 500})
	void connectionClosedHalfwayThroughTheBody_isA502(int status) throws Exception {
		startRaw(socket -> sendHalfABody(socket, status));

		assertThatThrownBy(() -> client.get("/charges/{id}", 1).retrieve(Map.class))
				.isInstanceOfSatisfying(ApiClientException.class, e -> assertThat(e.getHttpStatus()).isEqualTo(502))
				.hasMessageContaining("payments GET /charges/{id} failed");
	}

	@Test
	void successBodyThatDoesNotParse_failsAtOnce_evenIfTheUpstreamThenStalls() throws Exception {
		startRaw(socket -> {
			RawUpstream.readHead(socket);
			RawUpstream.write(socket, "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n");
			RawUpstream.chunk(socket, ("{\"a\":\"" + "\u0001".repeat(12_000)).getBytes());
			Thread.sleep(10_000);
		});
		long start = System.nanoTime();

		assertThatThrownBy(() -> client.get("/charges").retrieve(Map.class)).isInstanceOf(ApiClientException.class);
		assertThat(millisSince(start)).isLessThan(400);
	}

	@Test
	void errorBodyPastTheLimit_failsAtOnce_evenIfTheUpstreamThenStalls() throws Exception {
		startRaw(socket -> {
			RawUpstream.readHead(socket);
			RawUpstream.write(socket, "HTTP/1.1 500 X\r\nContent-Type: text/html\r\nContent-Length: 1000000\r\n\r\n");
			socket.getOutputStream().write(new byte[ApiClientBuilder.MAX_ERROR_BODY_BYTES + 1]);
			socket.getOutputStream().flush();
			Thread.sleep(10_000);
		});
		long start = System.nanoTime();

		assertThatThrownBy(() -> client.get("/charges").send())
				.isInstanceOfSatisfying(ApiClientException.class, e -> assertThat(e.getUpstreamStatus()).isEqualTo(500));
		assertThat(millisSince(start)).isLessThan(400);
	}

	@Test
	void declaredLengthOverTheCap_failsAtOnce_withoutDownloadingTheBody() throws Exception {
		raw = new RawUpstream(socket -> {
			RawUpstream.readHead(socket);
			RawUpstream.write(socket, "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 1000000000\r\n\r\n");
			while (true) {
				socket.getOutputStream().write(new byte[1024]);
				Thread.sleep(100);
			}
		});
		client = builder(raw.baseUrl()).maxResponseSize(DataSize.ofKilobytes(4)).build();
		long start = System.nanoTime();

		assertThatThrownBy(() -> client.get("/export").retrieve(Map.class))
				.isInstanceOf(ApiClientException.class)
				.hasMessageContaining("response body exceeds 4096 bytes");
		assertThat(millisSince(start)).isLessThan(3_000);
	}

	@Test
	void endlessChunkedBody_failsAtTheCap_withoutDownloadingTheRest() throws Exception {
		raw = new RawUpstream(socket -> {
			RawUpstream.readHead(socket);
			RawUpstream.write(socket, "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n");
			RawUpstream.chunk(socket, "[".getBytes());
			while (true) {
				RawUpstream.chunk(socket, "0,".repeat(512).getBytes());
				Thread.sleep(50);
			}
		});
		client = builder(raw.baseUrl()).maxResponseSize(DataSize.ofKilobytes(4)).build();
		long start = System.nanoTime();

		assertThatThrownBy(() -> client.get("/export").retrieve(Map.class))
				.isInstanceOf(ApiClientException.class)
				.hasMessageContaining("response body exceeds 4096 bytes");
		assertThat(millisSince(start)).isLessThan(3_000);
	}

	@Test
	void send_onAnEndlessBody_failsAtTheCap() throws Exception {
		raw = new RawUpstream(socket -> {
			RawUpstream.readHead(socket);
			RawUpstream.write(socket, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n");
			while (true) {
				RawUpstream.chunk(socket, new byte[1024]);
				Thread.sleep(50);
			}
		});
		client = builder(raw.baseUrl()).maxResponseSize(DataSize.ofKilobytes(4)).build();
		long start = System.nanoTime();

		assertThatThrownBy(() -> client.post("/jobs").send())
				.isInstanceOf(ApiClientException.class)
				.hasMessageContaining("response body exceeds 4096 bytes");
		assertThat(millisSince(start)).isLessThan(3_000);
	}

	@Test
	void invalidCharsetOnAnErrorResponse_stillReachesTheMapper_asUtf8() throws Exception {
		startRaw(socket -> {
			RawUpstream.readHead(socket);
			RawUpstream.write(socket, "HTTP/1.1 409 Conflict\r\nContent-Type: text/plain; charset=bogus-cs\r\nContent-Length: 9\r\n\r\nduplicate");
		});
		AtomicReference<String> seen = new AtomicReference<>();

		assertThatThrownBy(() -> client.post("/charges").errorMapper((status, body) -> {
			seen.set(body);
			return null;
		}).send())
				.isInstanceOfSatisfying(ApiClientException.class, e -> assertThat(e.getUpstreamStatus()).isEqualTo(409));
		assertThat(seen).hasValue("duplicate");
	}

	@Test
	void invalidContentTypeOnASuccess_isA502() throws Exception {
		startRaw(socket -> {
			RawUpstream.readHead(socket);
			RawUpstream.write(socket, "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=bogus-cs\r\nContent-Length: 2\r\n\r\n{}");
		});

		assertThatThrownBy(() -> client.get("/charges").retrieve(Map.class))
				.isInstanceOfSatisfying(ApiClientException.class, e -> assertThat(e.getHttpStatus()).isEqualTo(502));
	}

	@Test
	void errorBodyLargerThanTheCap_keepsTheUpstreamStatus() throws Exception {
		stub = StubUpstream.http();
		stub.json("/charges", 503, "x".repeat(20_000));
		client = builder(stub.baseUrl()).maxResponseSize(DataSize.ofKilobytes(4)).build();
		AtomicInteger seenLength = new AtomicInteger();

		assertThatThrownBy(() -> client.get("/charges").errorMapper((status, body) -> {
			seenLength.set(body.length());
			return null;
		}).send())
				.isInstanceOfSatisfying(ApiClientException.class, e -> assertThat(e.getUpstreamStatus()).isEqualTo(503));
		assertThat(seenLength).hasValue(4096);
	}

	@Test
	void errorBody_isReadUpTo64Kb() throws Exception {
		stub = StubUpstream.http();
		stub.json("/charges", 500, "x".repeat(1_000_000));
		client = builder(stub.baseUrl()).build();
		AtomicInteger seenLength = new AtomicInteger();

		assertThatThrownBy(() -> client.get("/charges").errorMapper((status, body) -> {
			seenLength.set(body.length());
			return null;
		}).send())
				.isInstanceOfSatisfying(ApiClientException.class, e -> {
					assertThat(e.getUpstreamStatus()).isEqualTo(500);
					assertThat(e.getMessage()).contains("…(truncated, 65536 chars)");
				});
		assertThat(seenLength).hasValue(65_536);
	}

	@Test
	void head_withALargeDeclaredLength_succeeds() throws Exception {
		startRaw(socket -> {
			RawUpstream.readHead(socket);
			RawUpstream.write(socket, "HTTP/1.1 200 OK\r\nContent-Length: 1000000000\r\n\r\n");
			Thread.sleep(1_000);
		});

		client.request(HttpMethod.HEAD, "/exports/{id}", 1).send();
	}

	@Test
	void connections_areReused_acrossRetrieveSendAndErrorCalls() throws Exception {
		stub = StubUpstream.http();
		stub.json("/items/1", 200, "{\"id\":1,\"name\":\"one\"}");
		stub.json("/items", 201, "{\"id\":2,\"name\":\"two\"}");
		stub.json("/missing", 404, "{\"error\":\"not found\"}");
		client = builder(stub.baseUrl()).build();

		for (int i = 0; i < 5; i++) {
			client.get("/items/{id}", 1).retrieve(Map.class);
			client.post("/items").body(Map.of("name", "two")).send();
			assertThatThrownBy(() -> client.get("/missing").send()).isInstanceOf(ApiClientException.class);
		}

		assertThat(stub.clientPorts).hasSize(1);
	}

	@Test
	void upstreamThatNeverReadsTheRequest_isA504() throws Exception {
		startRaw(socket -> Thread.sleep(10_000));
		byte[] upload = new byte[64 * 1024 * 1024];
		long start = System.nanoTime();

		assertThatThrownBy(() -> client.post("/uploads").header("Content-Type", "application/octet-stream")
				.body(upload).send())
				.isInstanceOf(ApiTimeoutException.class);
		assertThat(millisSince(start)).isLessThan(5_000);
	}

	@Test
	void perCallTimeout_alsoBoundsTheRequestWrite() throws Exception {
		byte[] upload = new byte[32 * 1024 * 1024];
		startRaw(socket -> {
			RawUpstream.readHead(socket);
			Thread.sleep(1_500);
			socket.getInputStream().readNBytes(upload.length);
			RawUpstream.write(socket, "HTTP/1.1 204 No Content\r\n\r\n");
		});

		client.post("/uploads").header("Content-Type", "application/octet-stream")
				.timeout(Duration.ofSeconds(5)).body(upload).send();
	}

	@Test
	void perCallTimeout_doesNotLeakIntoACallMadeInsideTheMapper() throws Exception {
		stub = StubUpstream.http();
		stub.json("/charges", 404, "{}");
		stub.reply("/slow", new StubUpstream.Reply(200, "{}", Map.of("Content-Type", "application/json"),
				Duration.ofMillis(400), false));
		client = new ApiClientBuilder("payments", RestClient.builder(), null).baseUrl(stub.baseUrl()).build();

		assertThatThrownBy(() -> client.get("/charges").timeout(Duration.ofMillis(200))
				.errorMapper((status, body) -> new IllegalStateException(String.valueOf(client.get("/slow").retrieve(Map.class))))
				.send())
				.isInstanceOf(IllegalStateException.class)
				.hasMessage("{}");
	}
}
