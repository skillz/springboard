package com.springboard.web.it;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

import com.github.f4b6a3.ulid.Ulid;
import com.springboard.utils.DefaultObjectMapper;

import tools.jackson.databind.JsonNode;

/**
 * Boots a real service on Jetty with springboard-web auto-configured, and drives it over HTTP,
 * so the filter order, request scope, error envelope and projection wiring are tested together
 * as a service would see them.
 */
@SpringBootTest(classes = TestServiceApplication.class, webEnvironment = WebEnvironment.RANDOM_PORT)
class SpringboardWebIntegrationTest {

	private final HttpClient http = HttpClient.newHttpClient();

	@Autowired
	private WebServerApplicationContext context;

	private HttpResponse<String> get(String path, String... headers) throws IOException, InterruptedException {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + context.getWebServer().getPort() + path)).GET();
		if (headers.length > 0) {
			request.headers(headers);
		}
		return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> post(String path, String body) throws IOException, InterruptedException {
		return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + context.getWebServer().getPort() + path))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body))
				.build(), HttpResponse.BodyHandlers.ofString());
	}

	private JsonNode json(HttpResponse<String> response) {
		return DefaultObjectMapper.getInstance().readTree(response.body());
	}

	@Test
	void runsOnJetty() {
		assertThat(context.getWebServer().getClass().getSimpleName()).startsWith("Jetty");
	}

	@Test
	void requestContext_isFilledFromHeaders_andRequestIdEchoed() throws Exception {
		HttpResponse<String> response = get("/test/context",
				"X-Req-Id", "trace-1", "X-User-Id", "42", "X-Tenant-Id", "7", "X-Platform", "android");

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.headers().firstValue("X-Req-Id")).contains("trace-1");
		JsonNode body = json(response);
		assertThat(body.get("requestId").asString()).isEqualTo("trace-1");
		assertThat(body.get("userId").asString()).isEqualTo("42");
		assertThat(body.get("tenantId").asString()).isEqualTo("7");
		assertThat(body.get("platform").asString()).isEqualTo("android");
	}

	@Test
	void requestId_isMinted_whenCallerSendsNone() throws Exception {
		HttpResponse<String> response = get("/test/context");

		assertThat(response.headers().firstValue("X-Req-Id")).hasValueSatisfying(id -> assertThat(Ulid.isValid(id)).isTrue());
	}

	@Test
	void missingIdentity_is403WithEnvelope() throws Exception {
		HttpResponse<String> response = get("/test/me");

		assertThat(response.statusCode()).isEqualTo(403);
		assertThat(json(response).get("s").asInt()).isZero();
		assertThat(json(response).get("m").asString()).contains("signed in");
	}

	@Test
	void springboardExceptions_mapToTheStatusTheyCarry() throws Exception {
		HttpResponse<String> notFound = get("/test/missing");
		HttpResponse<String> conflict = get("/test/conflict");

		assertThat(notFound.statusCode()).isEqualTo(404);
		assertThat(json(notFound).get("m").asString()).isEqualTo("We couldn't find that item.");
		assertThat(conflict.statusCode()).isEqualTo(409);
		assertThat(json(conflict).get("m").asString()).isEqualTo("That item changed meanwhile.");
	}

	@Test
	void unexpectedException_is500_withoutLeakingDetails() throws Exception {
		HttpResponse<String> response = get("/test/boom");

		assertThat(response.statusCode()).isEqualTo(500);
		assertThat(response.body()).doesNotContain("hunter2");
		assertThat(json(response).get("s").asInt()).isZero();
	}

	@Test
	void asyncFailure_isAnsweredWithTheEnvelope_andTheRequestId() throws Exception {
		HttpResponse<String> response = get("/test/async-boom");

		assertThat(response.statusCode()).isEqualTo(500);
		assertThat(response.headers().firstValue("X-Req-Id")).isPresent();
		assertThat(json(response).get("s").asInt()).isZero();
	}

	@Test
	void framework5xx_keepsItsStatus() throws Exception {
		HttpResponse<String> response = get("/test/unavailable");

		assertThat(response.statusCode()).isEqualTo(503);
		assertThat(response.body()).doesNotContain("maintenance");
	}

	@Test
	void frameworkErrors_keepTheirStatus() throws Exception {
		assertThat(get("/no/such/path").statusCode()).isEqualTo(404);
		assertThat(post("/test/context", "{}").statusCode()).isEqualTo(405);
	}

	@Test
	void invalidBody_is400_namingTheField() throws Exception {
		HttpResponse<String> response = post("/test/items", "{\"b\":{\"name\":\"\"}}");

		assertThat(response.statusCode()).isEqualTo(400);
		assertThat(json(response).get("m").asString()).startsWith("body.name:");
	}

	@Test
	void pageLargerThanTheMaximum_is400() throws Exception {
		HttpResponse<String> response = post("/test/items", "{\"b\":{\"name\":\"ball\"},\"l\":500}");

		assertThat(response.statusCode()).isEqualTo(400);
		assertThat(json(response).get("m").asString()).isEqualTo("limit: must be less than or equal to 100");
	}

	@Test
	void malformedJson_is400() throws Exception {
		HttpResponse<String> response = post("/test/items", "{not json");

		assertThat(response.statusCode()).isEqualTo(400);
		assertThat(json(response).get("s").asInt()).isZero();
	}

	@Test
	void projection_trimsDtoToRequestedKeys() throws Exception {
		HttpResponse<String> response = post("/test/items",
				"{\"b\":{\"name\":\"ball\",\"colour\":\"red\"},\"p\":[\"name\"]}");

		JsonNode data = json(response).get("d");
		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(data.propertyNames()).containsExactly("name");
	}

	@Test
	void noProjection_returnsFullDto() throws Exception {
		HttpResponse<String> response = post("/test/items", "{\"b\":{\"name\":\"ball\",\"colour\":\"red\"}}");

		JsonNode data = json(response).get("d");
		assertThat(data.propertyNames()).containsExactlyInAnyOrder("id", "name", "colour");
	}

	@Test
	void openApi_documentsHeadersAndErrorEnvelope() throws Exception {
		HttpResponse<String> response = get("/v3/api-docs");

		assertThat(response.statusCode()).isEqualTo(200);
		JsonNode spec = json(response);
		assertThat(spec.at("/components/securitySchemes/userId/name").asString()).isEqualTo("X-User-Id");
		assertThat(spec.at("/components/schemas/Response").isMissingNode()).isFalse();
		assertThat(spec.at("/paths/~1test~1me/get/responses/404").isMissingNode()).isFalse();
		assertThat(response.body()).contains("X-Idempotency-Key", "X-Device-Id");
	}

	@Test
	void openApi_anyAcceptLanguage_getsTheSameSpec() throws Exception {
		HttpResponse<String> english = get("/v3/api-docs", "Accept-Language", "en");
		HttpResponse<String> other = get("/v3/api-docs", "Accept-Language", "xx-YY");

		assertThat(other.statusCode()).isEqualTo(200);
		assertThat(json(other)).isEqualTo(json(english));
	}

	@Test
	void prometheusEndpoint_isExposedByDefault() throws Exception {
		assertThat(get("/actuator/prometheus").statusCode()).isEqualTo(200);
		assertThat(get("/actuator/health").statusCode()).isEqualTo(200);
	}
}
