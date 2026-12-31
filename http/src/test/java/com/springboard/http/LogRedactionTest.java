package com.springboard.http;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

class LogRedactionTest {

	@Test
	void credentialHeaders_areRedacted_whateverTheirCase_andOthersKept() {
		HttpHeaders headers = new HttpHeaders();
		headers.set("Authorization", "Bearer secret");
		headers.set("x-API-key", "k");
		headers.set("Cookie", "s=1");
		headers.set("X-Trace", "t");

		assertThat(LogRedaction.headers(headers))
				.containsEntry("Authorization", "<redacted>")
				.containsEntry("x-API-key", "<redacted>")
				.containsEntry("Cookie", "<redacted>")
				.containsEntry("X-Trace", "t");
	}

	@Test
	void multiValuedHeader_isJoined() {
		HttpHeaders headers = new HttpHeaders();
		headers.add("Accept", "a");
		headers.add("Accept", "b");

		assertThat(LogRedaction.headers(headers)).containsEntry("Accept", "a,b");
	}

	@Test
	void shortBody_isKeptWhole() {
		assertThat(LogRedaction.truncate("x".repeat(512))).hasSize(512);
	}

	@Test
	void longBody_isCut_andMarked() {
		assertThat(LogRedaction.truncate("x".repeat(600)))
				.startsWith("x".repeat(512))
				.endsWith("…(truncated, 600 chars)")
				.hasSize(512 + "…(truncated, 600 chars)".length());
	}
}
