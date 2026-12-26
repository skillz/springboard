package com.springboard.web.openapi;

import java.util.EnumMap;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.customizers.OperationCustomizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;

import com.springboard.context.CustomHeaders;
import com.springboard.data.Response;

import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.core.converter.ResolvedSchema;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;

/**
 * Swagger UI at {@code /docs} and the spec at {@code /v3/api-docs} for every service that adds
 * springboard-web. It documents the identity and tracing headers as "Authorize" schemes, the
 * optional context headers as parameters on every operation, and the standard 400/404/500
 * error envelope, so controllers declare only what is specific to them.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(OpenAPI.class)
@EnableConfigurationProperties(OpenApiConfig.class)
public class SpringboardOpenApiAutoConfiguration {

	static final String USER_ID_SCHEME = "skillzUserId";
	static final String REQUEST_ID_SCHEME = "skillzRequestId";

	private static final String RESPONSE_SCHEMA_NAME = "Response";
	private static final String RESPONSE_SCHEMA_REF = "#/components/schemas/" + RESPONSE_SCHEMA_NAME;

	@Bean
	@ConditionalOnMissingBean
	public OpenAPI springboardOpenApi(OpenApiConfig config,
			@Value("${spring.application.name:skillz-service}") String appName,
			@Value("${app.version:0.0.0}") String version) {
		Info info = new Info()
				.title(StringUtils.defaultIfBlank(config.getTitle(), appName))
				.version(version)
				.description(config.getDescription());
		if (StringUtils.isNotBlank(config.getContactName()) || StringUtils.isNotBlank(config.getContactEmail())) {
			info.contact(new Contact().name(config.getContactName()).email(config.getContactEmail()));
		}
		if (StringUtils.isNotBlank(config.getLicenseName())) {
			info.license(new License().name(config.getLicenseName()).url(config.getLicenseUrl()));
		}

		OpenAPI openApi = new OpenAPI()
				.info(info)
				.components(new Components()
						.addSecuritySchemes(USER_ID_SCHEME, headerScheme(CustomHeaders.USER_ID_HEADER,
								"Caller identity. Required by endpoints that need to know who is calling."))
						.addSecuritySchemes(REQUEST_ID_SCHEME, headerScheme(CustomHeaders.REQUEST_ID_HEADER,
								"Correlation id for tracing. Optional: minted when absent and echoed on the response.")))
				.addSecurityItem(new SecurityRequirement().addList(USER_ID_SCHEME).addList(REQUEST_ID_SCHEME));

		config.getServers().stream()
				.filter(server -> StringUtils.isNotBlank(server.getUrl()))
				.map(server -> new Server().url(server.getUrl()).description(server.getDescription()))
				.forEach(openApi::addServersItem);
		return openApi;
	}

	/** Registers the {@code Response} schema so the default error responses can {@code $ref} it. */
	@Bean
	public OpenApiCustomizer springboardResponseSchemaRegistrar() {
		return openApi -> {
			if (openApi.getComponents() == null) {
				openApi.setComponents(new Components());
			}
			Components components = openApi.getComponents();
			if (components.getSchemas() != null && components.getSchemas().containsKey(RESPONSE_SCHEMA_NAME)) {
				return;
			}
			ResolvedSchema resolved = ModelConverters.getInstance()
					.resolveAsResolvedSchema(new AnnotatedType(Response.class));
			if (resolved == null || resolved.schema == null) {
				return;
			}
			components.addSchemas(RESPONSE_SCHEMA_NAME, resolved.schema);
			if (resolved.referencedSchemas != null) {
				resolved.referencedSchemas.forEach(components::addSchemas);
			}
		};
	}

	/** Adds 400/404/500 to every operation; a code the operation already declares is left alone. */
	@Bean
	public OperationCustomizer springboardDefaultErrorResponses() {
		return (operation, handlerMethod) -> {
			ApiResponses responses = operation.getResponses() != null ? operation.getResponses() : new ApiResponses();
			addDefaultResponse(responses, "400", "Bad request: validation or input parsing failed.");
			addDefaultResponse(responses, "404", "Resource not found.");
			addDefaultResponse(responses, "500", "Internal server error.");
			operation.setResponses(responses);
			return operation;
		};
	}

	/** Documents the optional context headers on every operation so "Try it out" can send them. */
	@Bean
	public OperationCustomizer springboardContextHeaders() {
		Map<CustomHeaders, String[]> documented = new EnumMap<>(CustomHeaders.class);
		documented.put(CustomHeaders.TENANT_ID_HEADER, new String[] {"Tenant the caller acts for (numeric).", "7"});
		documented.put(CustomHeaders.IDEMPOTENCY_KEY, new String[] {
				"Idempotency key for safe retries; only meaningful on writes.", "550e8400-e29b-41d4-a716-446655440000"});
		documented.put(CustomHeaders.PLATFORM_HEADER, new String[] {"Client platform.", "ios"});
		documented.put(CustomHeaders.APP_VERSION_HEADER, new String[] {"Client application version.", "1.4.0"});
		documented.put(CustomHeaders.BUILD_NUMBER_HEADER, new String[] {"Client native build number.", "412"});
		documented.put(CustomHeaders.OS_VERSION_HEADER, new String[] {"Device OS version.", "18.2"});
		documented.put(CustomHeaders.DEVICE_MODEL_HEADER, new String[] {"Device model name.", "iPhone 16"});
		documented.put(CustomHeaders.DEVICE_ID_HEADER, new String[] {
				"Stable per-vendor device id.", "550e8400-e29b-41d4-a716-446655440000"});
		documented.put(CustomHeaders.COUNTRY_CODE_HEADER, new String[] {"Client country (ISO 3166-1 alpha-2).", "US"});
		documented.put(CustomHeaders.COUNTRY_HEADER, new String[] {"Client country name.", "United States"});
		documented.put(CustomHeaders.REGION_HEADER, new String[] {"Client region or state code.", "CA"});
		documented.put(CustomHeaders.CITY_HEADER, new String[] {"Client city.", "San Francisco"});
		documented.put(CustomHeaders.LOCATION_HEADER, new String[] {"Client coordinates as lat,long.", "37.77,-122.41"});
		return (operation, handlerMethod) -> {
			documented.forEach((header, doc) -> addHeaderParameter(operation, header.getKey(), doc[0], doc[1]));
			return operation;
		};
	}

	private SecurityScheme headerScheme(CustomHeaders header, String description) {
		return new SecurityScheme()
				.type(SecurityScheme.Type.APIKEY)
				.in(SecurityScheme.In.HEADER)
				.name(header.getKey())
				.description(description);
	}

	private void addDefaultResponse(ApiResponses responses, String code, String description) {
		if (responses.containsKey(code)) {
			return;
		}
		Content content = new Content().addMediaType(MediaType.APPLICATION_JSON_VALUE,
				new io.swagger.v3.oas.models.media.MediaType().schema(new Schema<>().$ref(RESPONSE_SCHEMA_REF)));
		responses.addApiResponse(code, new ApiResponse().description(description).content(content));
	}

	private void addHeaderParameter(Operation operation, String name, String description, String example) {
		boolean declared = operation.getParameters() != null && operation.getParameters().stream()
				.anyMatch(parameter -> name.equals(parameter.getName()) && "header".equals(parameter.getIn()));
		if (declared) {
			return;
		}
		operation.addParametersItem(new Parameter()
				.in("header")
				.name(name)
				.required(false)
				.description(description)
				.schema(new StringSchema().example(example)));
	}
}
