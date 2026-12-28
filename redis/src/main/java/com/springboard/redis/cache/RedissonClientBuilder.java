package com.springboard.redis.cache;

import java.time.Duration;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.codec.TypedJsonJackson3Codec;
import org.redisson.config.BaseConfig;
import org.redisson.config.BaseMasterSlaveServersConfig;
import org.redisson.config.Config;
import org.redisson.config.ConstantDelay;
import org.redisson.config.ReadMode;

import com.google.common.base.Preconditions;
import com.springboard.utils.DefaultObjectMapper;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds a {@link RedissonClient}. A service that uses Redis declares it as a bean; springboard's
 * {@code RedisClient}, {@code DistributedLockClient}, pub/sub, streams and queue then use it.
 *
 * <p>Defaults suit a busy service and fail fast: 64 pooled connections per node; a command times
 * out after 1 s and is retried once after 500 ms; a new connection gets 1 s. So a call against a dead
 * or hung Redis gives up in about 2.5 s instead of holding the request (and, with virtual threads,
 * piling up more of them). A command that finds every pooled connection busy waits for one for at
 * most {@code retryIntervalMs x (retryAttempts + 1)}, 1 s with the defaults, then fails with
 * "Unable to acquire connection" whatever the pool size or {@code timeoutMs}: under a burst, raise
 * {@code retryIntervalMs} (and the pool) rather than {@code timeoutMs}. Values go through a Jackson 3 codec on {@code DefaultObjectMapper}, so
 * Redis sees the same JSON as the rest of the service. The codec decodes untyped, so it reads a JSON
 * decimal as {@link java.math.BigDecimal}, not {@code double}: a money amount keeps every digit and
 * its scale.
 *
 * <p>{@code uri} is one {@code redis://host:port} in {@code standalone} mode, and comma-separated
 * nodes in {@code cluster} or {@code replicated} mode. The client connects when built: a service
 * whose Redis is unreachable fails to start.
 *
 * <pre>{@code
 * @Bean(destroyMethod = "shutdown")
 * public RedissonClient redissonClient(@Value("${cache.uri}") String uri,
 *         @Value("${spring.application.name}") String name) {
 *     return RedissonClientBuilder.builder().uri(uri).applicationName(name).build();
 * }
 * }</pre>
 *
 * <p>Or from a {@link RedisEndpointConfig} bound from {@code application.yaml}:
 * {@code RedissonClientBuilder.from(endpoint).applicationName(name).build()}.
 */
public class RedissonClientBuilder {

	private static final JsonMapper CODEC_MAPPER = DefaultObjectMapper.getInstance().rebuild()
			.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
			.build();

	public static Builder builder() {
		return new Builder();
	}

	/** A builder holding the endpoint's settings; what the endpoint leaves out keeps the default. */
	public static Builder from(RedisEndpointConfig endpoint) {
		Builder builder = builder().uri(endpoint.getUri());
		Optional.ofNullable(endpoint.getMode()).ifPresent(builder::mode);
		Optional.ofNullable(endpoint.getConnectionPoolSize()).ifPresent(builder::connectionPoolSize);
		Optional.ofNullable(endpoint.getConnectionMinimumIdleSize()).ifPresent(builder::connectionMinimumIdleSize);
		Optional.ofNullable(endpoint.getSubscriptionConnectionPoolSize()).ifPresent(builder::subscriptionConnectionPoolSize);
		Optional.ofNullable(endpoint.getSubscriptionsPerConnection()).ifPresent(builder::subscriptionsPerConnection);
		Optional.ofNullable(endpoint.getTimeoutMs()).ifPresent(builder::timeoutMs);
		Optional.ofNullable(endpoint.getConnectTimeoutMs()).ifPresent(builder::connectTimeoutMs);
		Optional.ofNullable(endpoint.getRetryAttempts()).ifPresent(builder::retryAttempts);
		Optional.ofNullable(endpoint.getRetryIntervalMs()).ifPresent(builder::retryIntervalMs);
		Optional.ofNullable(endpoint.getIdleConnectionTimeoutMs()).ifPresent(builder::idleConnectionTimeoutMs);
		Optional.ofNullable(endpoint.getReadMode()).ifPresent(builder::readMode);
		return builder;
	}

	public static class Builder {

		private String mode = "standalone";
		private String uri;
		private String applicationName;

		private int connectionPoolSize = 64;
		private Integer connectionMinimumIdleSize;    // unset: 24, or the pool size if that is smaller
		private int subscriptionConnectionPoolSize = 50;
		private int subscriptionsPerConnection = 50;

		private int timeoutMs = 1_000;
		private int connectTimeoutMs = 1_000;
		private int retryAttempts = 1;
		private int retryIntervalMs = 500;
		private int idleConnectionTimeoutMs = 10_000;

		private ReadMode readMode = ReadMode.MASTER;

		/** {@code standalone} (default), {@code cluster} or {@code replicated}. */
		public Builder mode(String mode) {
			this.mode = mode;
			return this;
		}

		/** Standalone: {@code redis://host:port}. Cluster or replicated: {@code redis://node1:port,redis://node2:port}. */
		public Builder uri(String uri) {
			this.uri = uri;
			return this;
		}

		/** Sent as {@code CLIENT SETNAME}, shown in {@code CLIENT LIST}. Usually {@code spring.application.name}. */
		public Builder applicationName(String applicationName) {
			this.applicationName = applicationName;
			return this;
		}

		public Builder connectionPoolSize(int connectionPoolSize) {
			this.connectionPoolSize = connectionPoolSize;
			return this;
		}

		public Builder connectionMinimumIdleSize(int connectionMinimumIdleSize) {
			this.connectionMinimumIdleSize = connectionMinimumIdleSize;
			return this;
		}

		/**
		 * Connections for subscriptions. Default 50. Subscriptions per client are capped at this times
		 * {@link #subscriptionsPerConnection}, shared by pub/sub channels, lock waiters (each waiter
		 * subscribes to its lock's channel) and the job queue's events.
		 */
		public Builder subscriptionConnectionPoolSize(int subscriptionConnectionPoolSize) {
			this.subscriptionConnectionPoolSize = subscriptionConnectionPoolSize;
			return this;
		}

		/**
		 * Channels per subscription connection. Default 50 (Redisson: 5), so a client holds 2,500
		 * subscriptions: at 250, more than 250 threads waiting on distinct locks failed early.
		 */
		public Builder subscriptionsPerConnection(int subscriptionsPerConnection) {
			this.subscriptionsPerConnection = subscriptionsPerConnection;
			return this;
		}

		/** How long a command waits for Redis to answer. Default 1 s. */
		public Builder timeoutMs(int timeoutMs) {
			this.timeoutMs = timeoutMs;
			return this;
		}

		/** How long opening a connection may take. Default 1 s (Redisson: 10 s). */
		public Builder connectTimeoutMs(int connectTimeoutMs) {
			this.connectTimeoutMs = connectTimeoutMs;
			return this;
		}

		/** Retries after a command times out or its connection fails. Default 1. */
		public Builder retryAttempts(int retryAttempts) {
			this.retryAttempts = retryAttempts;
			return this;
		}

		/**
		 * Fixed delay before each retry. Default 500 ms. Also sets how long a command waits for a busy
		 * pool: {@code retryIntervalMs x (retryAttempts + 1)}.
		 */
		public Builder retryIntervalMs(int retryIntervalMs) {
			this.retryIntervalMs = retryIntervalMs;
			return this;
		}

		public Builder idleConnectionTimeoutMs(int idleConnectionTimeoutMs) {
			this.idleConnectionTimeoutMs = idleConnectionTimeoutMs;
			return this;
		}

		/**
		 * {@code MASTER} (default) or {@code SLAVE}; cluster and replicated modes only. {@code SLAVE}
		 * spreads read traffic when stale reads are acceptable.
		 */
		public Builder readMode(ReadMode readMode) {
			this.readMode = readMode;
			return this;
		}

		public RedissonClient build() {
			return Redisson.create(config());
		}

		Config config() {
			Preconditions.checkArgument(StringUtils.isNotBlank(uri), "uri cannot be blank");
			Config config = new Config();
			config.setCodec(new TypedJsonJackson3Codec(Object.class, CODEC_MAPPER));
			if ("cluster".equalsIgnoreCase(mode)) {
				applyMasterReplica(config.useClusterServers().addNodeAddress(uri.split(",")));
			} else if ("replicated".equalsIgnoreCase(mode)) {
				applyMasterReplica(config.useReplicatedServers().addNodeAddress(uri.split(",")));
			} else {
				applyCommon(config.useSingleServer()
						.setAddress(uri)
						.setConnectionPoolSize(connectionPoolSize)
						.setConnectionMinimumIdleSize(minimumIdleSize())
						.setSubscriptionConnectionPoolSize(subscriptionConnectionPoolSize));
			}
			return config;
		}

		private int minimumIdleSize() {
			return connectionMinimumIdleSize != null ? connectionMinimumIdleSize : Math.min(24, connectionPoolSize);
		}

		private void applyMasterReplica(BaseMasterSlaveServersConfig<?> servers) {
			applyCommon(servers
					.setReadMode(readMode)
					.setMasterConnectionPoolSize(connectionPoolSize)
					.setMasterConnectionMinimumIdleSize(minimumIdleSize())
					.setSlaveConnectionPoolSize(connectionPoolSize)
					.setSlaveConnectionMinimumIdleSize(minimumIdleSize())
					.setSubscriptionConnectionPoolSize(subscriptionConnectionPoolSize));
		}

		private void applyCommon(BaseConfig<?> servers) {
			servers.setSubscriptionsPerConnection(subscriptionsPerConnection)
					.setTimeout(timeoutMs)
					.setConnectTimeout(connectTimeoutMs)
					.setRetryAttempts(retryAttempts)
					.setRetryDelay(new ConstantDelay(Duration.ofMillis(retryIntervalMs)))
					.setIdleConnectionTimeout(idleConnectionTimeoutMs);
			if (StringUtils.isNotBlank(applicationName)) {
				servers.setClientName(applicationName);
			}
		}
	}
}
