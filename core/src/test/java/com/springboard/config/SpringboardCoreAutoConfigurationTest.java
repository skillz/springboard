package com.springboard.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.task.SimpleAsyncTaskSchedulerCustomizer;
import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import com.springboard.context.CustomHeaders;
import com.springboard.metrics.MetricsClient;
import com.springboard.utils.IdGenerator;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class SpringboardCoreAutoConfigurationTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(SpringboardCoreAutoConfiguration.class,
					TaskExecutionAutoConfiguration.class, TaskSchedulingAutoConfiguration.class))
			.withPropertyValues("spring.threads.virtual.enabled=true")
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
			public String generateId() {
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
	void springBootsApplicationTaskExecutorIsKept_andVirtualThreadExecutorNamesIt() {
		runner.run(context -> {
			assertThat(context).hasBean(TaskExecutionAutoConfiguration.APPLICATION_TASK_EXECUTOR_BEAN_NAME);
			Object applicationTaskExecutor = context.getBean(TaskExecutionAutoConfiguration.APPLICATION_TASK_EXECUTOR_BEAN_NAME);
			assertThat(applicationTaskExecutor).isInstanceOf(SimpleAsyncTaskExecutor.class);
			assertThat(context.getBean("virtualThreadExecutor")).isSameAs(applicationTaskExecutor);
		});
	}

	@Test
	void plainAsync_runsOnVirtualThreadsWithCallerMdc_evenWithASchedulerPresent() {
		runner.withUserConfiguration(AsyncWithSchedulingConfig.class).run(context -> {
			MDC.put("X-Req-Id", "req-2");

			String seen = context.getBean(AsyncWork.class).run().get(5, TimeUnit.SECONDS);

			assertThat(seen).isEqualTo("true:req-2");
		});
	}

	@Test
	void serviceTaskDecorator_isComposedWithTheMdcDecorator() {
		TaskDecorator marking = task -> () -> {
			MDC.put("decorated", "yes");
			task.run();
		};
		runner.withBean("serviceTaskDecorator", TaskDecorator.class, () -> marking).run(context -> {
			Executor executor = context.getBean("virtualThreadExecutor", Executor.class);
			CompletableFuture<String> seen = new CompletableFuture<>();
			MDC.put("X-Req-Id", "req-3");

			executor.execute(() -> seen.complete(MDC.get("X-Req-Id") + ":" + MDC.get("decorated")));

			assertThat(seen.get(5, TimeUnit.SECONDS)).isEqualTo("req-3:yes");
		});
	}

	@Test
	void closingTheContext_waitsForRunningAsyncWork_whenAwaitTerminationIsOn() {
		AtomicBoolean finished = new AtomicBoolean();
		CountDownLatch started = new CountDownLatch(1);
		runner.withPropertyValues("spring.task.execution.shutdown.await-termination=true",
				"spring.task.execution.shutdown.await-termination-period=5s")
				.run(context -> {
					context.getBean("virtualThreadExecutor", Executor.class).execute(() -> {
						started.countDown();
						sleep(300);
						finished.set(true);
					});
					assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
				});

		assertThat(finished).isTrue();
	}

	@Test
	void serviceOwnVirtualThreadExecutorBean_isLeftAlone() {
		Executor own = Runnable::run;
		runner.withBean("virtualThreadExecutor", Executor.class, () -> own)
				.run(context -> assertThat(context.getBean("virtualThreadExecutor")).isSameAs(own));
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

	@Test
	void scheduledJobs_getTheServicesTaskDecorator_andARequestId() {
		TaskDecorator marking = task -> () -> {
			MDC.put("decorated", "yes");
			task.run();
		};
		runner.withUserConfiguration(AsyncWithSchedulingConfig.class)
				.withBean("serviceTaskDecorator", TaskDecorator.class, () -> marking)
				.run(context -> {
					Executor scheduler = context.getBean("taskScheduler", Executor.class);
					CompletableFuture<String> seen = new CompletableFuture<>();

					scheduler.execute(() -> seen.complete(
							MDC.get("decorated") + ":" + (MDC.get(CustomHeaders.REQUEST_ID_HEADER.getKey()) != null)));

					assertThat(seen.get(5, TimeUnit.SECONDS)).isEqualTo("yes:true");
				});
	}

	private void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private String requestIdSeenBy(Executor scheduler) throws Exception {
		CompletableFuture<String> seen = new CompletableFuture<>();
		scheduler.execute(() -> seen.complete(String.valueOf(MDC.get(CustomHeaders.REQUEST_ID_HEADER.getKey()))));
		String value = seen.get(5, TimeUnit.SECONDS);
		return "null".equals(value) ? null : value;
	}

	@Configuration(proxyBeanMethods = false)
	@EnableScheduling
	static class AsyncWithSchedulingConfig {

		@Bean
		AsyncWork asyncWork() {
			return new AsyncWork();
		}
	}

	static class AsyncWork {

		@Async
		public CompletableFuture<String> run() {
			return CompletableFuture.completedFuture(Thread.currentThread().isVirtual() + ":" + MDC.get("X-Req-Id"));
		}
	}
}
