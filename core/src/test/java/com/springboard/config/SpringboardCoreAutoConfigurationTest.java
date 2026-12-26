package com.springboard.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.task.SimpleAsyncTaskSchedulerCustomizer;
import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import com.springboard.context.CustomHeaders;
import com.springboard.metrics.MetricsClient;
import com.springboard.utils.IdGenerator;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class SpringboardCoreAutoConfigurationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(SpringboardCoreAutoConfiguration.class))
			.withBean(MeterRegistry.class, SimpleMeterRegistry::new);

	@AfterEach
	void clearMdc() {
		MDC.clear();
	}

	@Test
	void registersCoreBeans() {
		runner.run(context -> {
			assertThat(context).hasSingleBean(IdGenerator.class);
			assertThat(context).hasSingleBean(MetricsClient.class);
			assertThat(context).hasBean("virtualThreadExecutor");
		});
	}

	@Test
	void serviceBeansWin() {
		IdGenerator fixed = new IdGenerator() {
			@Override
			public String generateRandomUUID() {
				return "fixed";
			}
		};
		runner.withBean(IdGenerator.class, () -> fixed)
				.run(context -> assertThat(context.getBean(IdGenerator.class)).isSameAs(fixed));
	}

	@Test
	void virtualThreadExecutor_carriesCallerMdc() {
		runner.run(context -> {
			Executor executor = context.getBean("virtualThreadExecutor", Executor.class);
			CompletableFuture<String> seen = new CompletableFuture<>();
			MDC.put("X-Req-Id", "req-1");

			executor.execute(() -> seen.complete(Thread.currentThread().isVirtual() + ":" + MDC.get("X-Req-Id")));

			assertThat(seen.get(5, TimeUnit.SECONDS)).isEqualTo("true:req-1");
		});
	}

	@Test
	void bothSchedulerFlavours_getTheMdcDecorator() {
		runner.run(context -> {
			SimpleAsyncTaskScheduler virtualScheduler = new SimpleAsyncTaskScheduler();
			context.getBean(SimpleAsyncTaskSchedulerCustomizer.class).customize(virtualScheduler);
			ThreadPoolTaskScheduler poolScheduler = new ThreadPoolTaskScheduler();
			context.getBean(ThreadPoolTaskSchedulerCustomizer.class).customize(poolScheduler);
			poolScheduler.initialize();
			try {
				assertThat(requestIdSeenBy(virtualScheduler)).isNotBlank();
				assertThat(requestIdSeenBy(poolScheduler)).isNotBlank();
			} finally {
				virtualScheduler.close();
				poolScheduler.shutdown();
			}
		});
	}

	private String requestIdSeenBy(Executor scheduler) throws Exception {
		CompletableFuture<String> seen = new CompletableFuture<>();
		scheduler.execute(() -> seen.complete(String.valueOf(MDC.get(CustomHeaders.REQUEST_ID_HEADER.getKey()))));
		String value = seen.get(5, TimeUnit.SECONDS);
		return "null".equals(value) ? null : value;
	}
}
