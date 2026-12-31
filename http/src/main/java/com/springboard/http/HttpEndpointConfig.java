package com.springboard.http;

import java.time.Duration;

import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import lombok.Data;

/**
 * One upstream as a service writes it in {@code application.yaml}, under a prefix the service picks.
 * The service binds it with {@code @ConfigurationProperties} on a {@code @Bean} method and builds the
 * client with {@link ApiClientFactory#create(String, HttpEndpointConfig)}. Only {@code base-url} is
 * required; a setting left out keeps {@link ApiClientBuilder}'s default.
 *
 * <pre>{@code
 * @Bean
 * @ConfigurationProperties("clients.payments")
 * public HttpEndpointConfig paymentsEndpoint() {
 *     return new HttpEndpointConfig();
 * }
 * }</pre>
 */
@Data
@Validated
public class HttpEndpointConfig {

	@NotBlank
	private String baseUrl;

	private Duration connectTimeout;

	private Duration responseTimeout;

	@Positive
	private Integer maxConnections;

	private Duration pendingAcquireTimeout;

	@Positive
	private Integer pendingAcquireMaxCount;

	private Duration maxIdleTime;

	private Duration maxLifeTime;

	private DataSize maxResponseSize;

	/** Name of a Spring Boot SSL bundle ({@code spring.ssl.bundle.*}) to trust, and present a key from. */
	private String sslBundle;
}
