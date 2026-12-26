package com.springboard.jpa.datasource;

import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;

/**
 * Matches when {@code springboard.datasource.reader.url} has text. {@code @ConditionalOnProperty} would
 * also match a blank value, so {@code url: ${DB_READER_URL:}} in an environment without a replica would
 * turn routing on with no reader to route to.
 */
class OnReaderUrlCondition extends SpringBootCondition {

	static final String PROPERTY = ReaderDataSourceConfig.PREFIX + ".url";

	@Override
	public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
		if (StringUtils.hasText(context.getEnvironment().getProperty(PROPERTY))) {
			return ConditionOutcome.match(PROPERTY + " is set");
		}
		return ConditionOutcome.noMatch(PROPERTY + " is not set or blank");
	}
}
