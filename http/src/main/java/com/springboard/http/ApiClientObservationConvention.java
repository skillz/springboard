package com.springboard.http;

import org.springframework.http.client.observation.ClientHttpObservationDocumentation.LowCardinalityKeyNames;
import org.springframework.http.client.observation.ClientRequestObservationContext;
import org.springframework.http.client.observation.DefaultClientRequestObservationConvention;

import io.micrometer.common.KeyValue;

/**
 * Spring's {@code http.client.requests} tags with {@code client.name} set to the client's name instead
 * of the upstream host, so dashboards group by provider. {@code uri} stays Spring's: the URI template
 * the call was made with ({@code /wallets/{id}}), never the expanded path.
 */
class ApiClientObservationConvention extends DefaultClientRequestObservationConvention {

	private final KeyValue clientName;

	ApiClientObservationConvention(String clientName) {
		this.clientName = KeyValue.of(LowCardinalityKeyNames.CLIENT_NAME, clientName);
	}

	@Override
	protected KeyValue clientName(ClientRequestObservationContext context) {
		return clientName;
	}
}
