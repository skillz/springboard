package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class HeaderValueRulesTest {

	private final HeaderValueRules rules = new HeaderValueRules();

	@Test
	void value_upTo256PrintableCharacters_isAcceptable() {
		assertThat(rules.isAcceptable("a".repeat(256))).isTrue();
		assertThat(rules.isAcceptable("")).isTrue();
		assertThat(rules.isAcceptable("São Paulo")).isTrue();
	}

	@Test
	void value_tooLongOrWithControlCharacters_isNot() {
		assertThat(rules.isAcceptable("a".repeat(257))).isFalse();
		assertThat(rules.isAcceptable("a\nb")).isFalse();
		assertThat(rules.isAcceptable("a\u0000")).isFalse();
	}

	@Test
	void requestId_followsSpringboardWebRules() {
		assertThat(rules.isAcceptableRequestId("01HZX3K9Q4W5ZJ8M0V2C6B7N1D")).isTrue();
		assertThat(rules.isAcceptableRequestId("gw:abc-123.x_y")).isTrue();
		assertThat(rules.isAcceptableRequestId(null)).isFalse();
		assertThat(rules.isAcceptableRequestId("")).isFalse();
		assertThat(rules.isAcceptableRequestId("a".repeat(65))).isFalse();
		assertThat(rules.isAcceptableRequestId("has space")).isFalse();
	}

	@Test
	void requestId_ofUpTo64AllowedCharacters_isAcceptable_andAnyOtherCharacterIsNot() {
		assertThat(rules.isAcceptableRequestId("AZaz09._:-")).isTrue();
		assertThat(rules.isAcceptableRequestId("a".repeat(64))).isTrue();
		for (String value : List.of("a/b", "a@b", "a+b", "é", "a\nb", "a\u0000", "[x]", "a`b", "a{b")) {
			assertThat(rules.isAcceptableRequestId(value)).as(value).isFalse();
		}
	}
}
