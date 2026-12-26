package com.springboard.jpa.datasource;

import org.springframework.boot.context.properties.ConfigurationProperties;

import lombok.Data;

/**
 * {@code springboard.datasource.reader.*}: the read replica. Setting {@code url} turns routing
 * on. {@code username} and {@code password} default to the writer's; pool settings default to
 * the writer's and can be overridden under {@code springboard.datasource.reader.hikari.*}.
 */
@Data
@ConfigurationProperties(ReaderDataSourceConfig.PREFIX)
public class ReaderDataSourceConfig {

	static final String PREFIX = "springboard.datasource.reader";

	private String url;

	private String username;

	private String password;
}
