package com.springboard.redis.cache;

import org.redisson.config.ReadMode;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.Data;

/**
 * One Redis endpoint as a service writes it in {@code application.yaml}, under a prefix the service
 * picks. The service binds it with {@code @ConfigurationProperties} on a {@code @Bean} method and builds
 * the client with {@link RedissonClientBuilder#from(RedisEndpointConfig)}. Only {@code uri} is
 * required; a setting left out keeps {@link RedissonClientBuilder}'s default.
 *
 * <pre>{@code
 * @Bean
 * @ConfigurationProperties("messaging")
 * public RedisEndpointConfig messagingEndpoint() {
 *     return new RedisEndpointConfig();
 * }
 * }</pre>
 */
@Data
@Validated
public class RedisEndpointConfig {

	@Pattern(regexp = "standalone|cluster|replicated")
	private String mode;

	/** One {@code redis://host:port}, or comma-separated nodes in cluster or replicated mode. */
	@NotBlank
	private String uri;

	@Positive
	private Integer connectionPoolSize;

	@PositiveOrZero
	private Integer connectionMinimumIdleSize;

	@Positive
	private Integer subscriptionConnectionPoolSize;

	@Positive
	private Integer subscriptionsPerConnection;

	@Positive
	private Integer timeoutMs;

	@Positive
	private Integer connectTimeoutMs;

	@PositiveOrZero
	private Integer retryAttempts;

	@PositiveOrZero
	private Integer retryIntervalMs;

	@Positive
	private Integer idleConnectionTimeoutMs;

	private ReadMode readMode;
}
