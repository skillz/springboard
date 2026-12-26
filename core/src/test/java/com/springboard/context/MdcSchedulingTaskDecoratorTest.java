package com.springboard.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import com.springboard.utils.IdGenerator;

class MdcSchedulingTaskDecoratorTest {

	private static final String KEY = CustomHeaders.REQUEST_ID_HEADER.getKey();

	private final IdGenerator idGenerator = mock(IdGenerator.class);
	private final MdcSchedulingTaskDecorator decorator = new MdcSchedulingTaskDecorator(idGenerator);

	@AfterEach
	void clearMdc() {
		MDC.clear();
	}

	@Test
	void mintsFreshIdPerExecution_andClearsAfterwards() {
		when(idGenerator.generateRandomUUID()).thenReturn("tick-1", "tick-2");
		List<String> seen = new ArrayList<>();
		Runnable decorated = decorator.decorate(() -> seen.add(MDC.get(KEY)));

		decorated.run();
		decorated.run();

		assertThat(seen).containsExactly("tick-1", "tick-2");
		assertThat(MDC.get(KEY)).isNull();
	}

	@Test
	void existingId_isKept_andNotCleared() {
		MDC.put(KEY, "caller");
		List<String> seen = new ArrayList<>();

		decorator.decorate(() -> seen.add(MDC.get(KEY))).run();

		assertThat(seen).containsExactly("caller");
		assertThat(MDC.get(KEY)).isEqualTo("caller");
	}

	@Test
	void mdcIsClearedEvenWhenTaskThrows() {
		when(idGenerator.generateRandomUUID()).thenReturn("tick-1");
		Runnable decorated = decorator.decorate(() -> {
			throw new IllegalStateException("boom");
		});

		try {
			decorated.run();
		} catch (IllegalStateException expected) {
			// the scheduler sees the exception; MDC must still be clean
		}

		assertThat(MDC.get(KEY)).isNull();
	}
}
