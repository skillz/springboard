package com.springboard.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.Test;

class InterceptorClassesTest {

	private static final String MDC = MdcKafkaProducerInterceptor.class.getName();

	private final InterceptorClasses interceptorClasses = new InterceptorClasses();

	@Test
	void noneConfigured_givesJustTheMdcInterceptor() {
		assertThat(interceptorClasses.withMdc(Map.of())).containsExactly(MDC);
	}

	@Test
	void commaSeparatedString_isKept() {
		assertThat(interceptorClasses.withMdc(config("com.a.One, com.b.Two,"))).containsExactly("com.a.One", "com.b.Two", MDC);
	}

	@Test
	void classesAndStringsInAList_areKept() {
		assertThat(interceptorClasses.withMdc(config(List.of(String.class, "com.a.One"))))
				.containsExactly("java.lang.String", "com.a.One", MDC);
	}

	@Test
	void singleClass_isKept() {
		assertThat(interceptorClasses.withMdc(config(String.class))).containsExactly("java.lang.String", MDC);
	}

	@Test
	void mdcInterceptorAlreadyThere_isNotAddedTwice() {
		assertThat(interceptorClasses.withMdc(config(List.of(MDC, "com.a.One")))).containsExactly(MDC, "com.a.One");
	}

	private Map<String, Object> config(Object value) {
		Map<String, Object> config = new HashMap<>();
		config.put(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG, value);
		return config;
	}
}
