package com.springboard.http;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.restclient.autoconfigure.RestClientAutoConfiguration;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.web.client.RestClient;

/**
 * {@link ApiClientFactory}, from which a service builds one {@link ApiClient} per provider. springboard
 * creates no client itself: which upstreams a service calls is its own configuration.
 */
@AutoConfiguration(after = RestClientAutoConfiguration.class)
public class SpringboardHttpAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean
	public ApiClientFactory apiClientFactory(ObjectProvider<RestClient.Builder> restClientBuilders,
			ObjectProvider<SslBundles> sslBundles) {
		return new ApiClientFactory(restClientBuilders, sslBundles);
	}
}
