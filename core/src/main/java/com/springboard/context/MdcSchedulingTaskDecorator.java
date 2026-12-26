package com.springboard.context;

import org.slf4j.MDC;
import org.springframework.core.task.TaskDecorator;

import com.springboard.utils.IdGenerator;

import lombok.RequiredArgsConstructor;

/**
 * Gives every {@code @Scheduled} run its own {@code X-Req-Id}, so scheduler log lines carry
 * a correlation id that also flows into whatever the job fans out or publishes. A fresh id is
 * minted per execution only when none is present, and MDC is cleared afterwards so nothing
 * leaks onto the reused scheduler thread.
 */
@RequiredArgsConstructor
public final class MdcSchedulingTaskDecorator implements TaskDecorator {

	private final IdGenerator idGenerator;

	@Override
	public Runnable decorate(Runnable runnable) {
		return () -> {
			String key = CustomHeaders.REQUEST_ID_HEADER.getKey();
			boolean owns = MDC.get(key) == null;
			if (owns) {
				MDC.put(key, idGenerator.generateRandomUUID());
			}
			try {
				runnable.run();
			} finally {
				if (owns) {
					MDC.clear();
				}
			}
		};
	}
}
