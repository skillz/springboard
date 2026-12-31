package com.springboard.http;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.web.client.RestClient;

import lombok.RequiredArgsConstructor;

/**
 * Hands out {@link ApiClientBuilder}s that start from Spring Boot's {@code RestClient.Builder}, so every
 * client uses the application's JSON mapper and message converters, its observation registry and any
 * {@code RestClientCustomizer} the service declares. A service's {@code *ClientConfig} declares one
 * {@link ApiClient} bean per provider:
 *
 * <pre>{@code
 * @Bean
 * public ApiClient paymentsApiClient(ApiClientFactory apiClients, HttpEndpointConfig paymentsEndpoint) {
 *     return apiClients.create("payments", paymentsEndpoint);
 * }
 * }</pre>
 */
@RequiredArgsConstructor
public class ApiClientFactory {

	private final ObjectProvider<RestClient.Builder> restClientBuilders;
	private final ObjectProvider<SslBundles> sslBundles;

	/** A builder for the provider {@code name}, with springboard's defaults. */
	public ApiClientBuilder builder(String name) {
		return new ApiClientBuilder(name, restClientBuilders.getIfAvailable(RestClient::builder),
				sslBundles.getIfAvailable());
	}

	/** The client for the provider {@code name}, configured from its yaml block. */
	public ApiClient create(String name, HttpEndpointConfig endpoint) {
		return builder(name).endpoint(endpoint).build();
	}
}
