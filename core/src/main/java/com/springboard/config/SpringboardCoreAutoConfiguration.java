package com.springboard.config;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.task.SimpleAsyncTaskSchedulerCustomizer;
import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ConcurrentTaskExecutor;

import com.springboard.context.MDCContext;
import com.springboard.context.MdcSchedulingTaskDecorator;
import com.springboard.metrics.MetricsClient;
import com.springboard.utils.IdGenerator;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Beans every service gets from springboard-core. Registered through
 * {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports};
 * services need no {@code @ComponentScan} of springboard packages.
 *
 * <p>Beans are declared explicitly rather than component-scanned so that each springboard
 * module wires only its own classes: the modules share the {@code com.springboard}
 * package root, and a scan from here would pick up the classes of every other module on the
 * classpath, bypassing that module's own conditions.
 */
@AutoConfiguration
@EnableAsync
public class SpringboardCoreAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean
	public IdGenerator idGenerator() {
		return new IdGenerator();
	}

	@Bean
	@ConditionalOnMissingBean
	public MetricsClient metricsClient(MeterRegistry meterRegistry) {
		return new MetricsClient(meterRegistry);
	}

	/** Target for {@code @Async("virtualThreadExecutor")}: a virtual thread per task, carrying the caller's MDC. */
	@Bean(name = "virtualThreadExecutor")
	@ConditionalOnMissingBean(name = "virtualThreadExecutor")
	public Executor virtualThreadExecutor() {
		ExecutorService executor = Executors.newThreadPerTaskExecutor(
				Thread.ofVirtual().name("virtual-thread").factory());
		return new ConcurrentTaskExecutor(command -> executor.submit(MDCContext.wrap(command)));
	}

	/**
	 * Gives every {@code @Scheduled} run an {@code X-Req-Id}. Spring Boot builds a
	 * {@code SimpleAsyncTaskScheduler} when {@code spring.threads.virtual.enabled=true} and a
	 * {@code ThreadPoolTaskScheduler} otherwise, so both are customized. Neither applies in a
	 * service without scheduling: Boot then builds no scheduler.
	 */
	@Bean
	public SimpleAsyncTaskSchedulerCustomizer mdcSimpleAsyncTaskSchedulerCustomizer(IdGenerator idGenerator) {
		MdcSchedulingTaskDecorator decorator = new MdcSchedulingTaskDecorator(idGenerator);
		return scheduler -> scheduler.setTaskDecorator(decorator);
	}

	@Bean
	public ThreadPoolTaskSchedulerCustomizer mdcThreadPoolTaskSchedulerCustomizer(IdGenerator idGenerator) {
		MdcSchedulingTaskDecorator decorator = new MdcSchedulingTaskDecorator(idGenerator);
		return scheduler -> scheduler.setTaskDecorator(decorator);
	}
}
