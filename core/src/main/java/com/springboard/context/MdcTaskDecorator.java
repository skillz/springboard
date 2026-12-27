package com.springboard.context;

import org.springframework.core.task.TaskDecorator;

/**
 * Carries the submitting thread's MDC onto the thread that runs the task. Registered as a bean,
 * so Spring Boot applies it to {@code applicationTaskExecutor}, alongside any other
 * {@code TaskDecorator} beans a service declares.
 */
public final class MdcTaskDecorator implements TaskDecorator {

	@Override
	public Runnable decorate(Runnable runnable) {
		return MDCContext.wrap(runnable);
	}
}
