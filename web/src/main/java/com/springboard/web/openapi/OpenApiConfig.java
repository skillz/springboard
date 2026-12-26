package com.springboard.web.openapi;

import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

import lombok.Data;

/**
 * Optional metadata for the Swagger UI page. The title defaults to {@code spring.application.name}
 * and the version to {@code app.version}.
 *
 * <pre>
 * springboard:
 *   openapi:
 *     title: Wallet Service API
 *     description: Balances and transfers.
 *     servers:
 *       - url: http://localhost:8080
 *         description: Local
 * </pre>
 */
@Data
@ConfigurationProperties(prefix = "springboard.openapi")
public class OpenApiConfig {

	private String title;
	private String description;
	private String contactName;
	private String contactEmail;
	private String licenseName;
	private String licenseUrl;
	private List<Server> servers = new ArrayList<>();

	@Data
	public static class Server {
		private String url;
		private String description;
	}
}
