package com.springboard.config;

import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.task.SimpleAsyncTaskSchedulerCustomizer;
import org.springframework.boot.task.ThreadPoolTaskSchedulerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.core.task.TaskDecorator;
import org.springframework.core.task.support.CompositeTaskDecorator;
import org.springframework.scheduling.annotation.EnableAsync;

import com.springboard.context.MdcSchedulingTaskDecorator;
import com.springboard.context.MdcTaskDecorator;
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

	static final String VIRTUAL_THREAD_EXECUTOR = "virtualThreadExecutor";

	/**
	 * MDC for every task on Spring Boot's {@code applicationTaskExecutor}: {@code @Async}, Spring MVC
	 * async requests and anything a service submits to it. Boot composes it with any other
	 * {@code TaskDecorator} beans.
	 *
	 * <p>springboard declares no {@code Executor} bean of its own: Boot builds
	 * {@code applicationTaskExecutor} only when none exists, and on virtual threads that is a
	 * virtual-thread executor honouring {@code spring.task.execution.*}.
	 */
	@Bean
	@ConditionalOnMissingBean(MdcTaskDecorator.class)
	public MdcTaskDecorator mdcTaskDecorator() {
		return new MdcTaskDecorator();
	}

	/**
	 * Keeps {@code @Async("virtualThreadExecutor")} working: the name becomes an alias of
	 * {@code applicationTaskExecutor}. An alias, not a bean, because a second {@code Executor} bean
	 * would stop Boot from building {@code applicationTaskExecutor}. Static, as a registry
	 * post-processor must be.
	 */
	@Bean
	public static BeanDefinitionRegistryPostProcessor virtualThreadExecutorAlias() {
		return registry -> {
			String target = TaskExecutionAutoConfiguration.APPLICATION_TASK_EXECUTOR_BEAN_NAME;
			if (registry.containsBeanDefinition(target) && !registry.containsBeanDefinition(VIRTUAL_THREAD_EXECUTOR)
					&& !registry.isAlias(VIRTUAL_THREAD_EXECUTOR)) {
				registry.registerAlias(target, VIRTUAL_THREAD_EXECUTOR);
			}
		};
	}

	/**
	 * Gives every {@code @Scheduled} run an {@code X-Req-Id}. Spring Boot builds a
	 * {@code SimpleAsyncTaskScheduler} when {@code spring.threads.virtual.enabled=true} and a
	 * {@code ThreadPoolTaskScheduler} otherwise, so both are customized. Neither applies in a
	 * service without scheduling: Boot then builds no scheduler.
	 *
	 * <p>A customizer runs after Boot has set the scheduler's decorator from the {@code TaskDecorator}
	 * beans, and replaces it, so the beans are composed in again here (a service's tracing decorator
	 * keeps working on {@code @Scheduled} jobs).
	 */
	@Bean
	public SimpleAsyncTaskSchedulerCustomizer mdcSimpleAsyncTaskSchedulerCustomizer(IdGenerator idGenerator,
			ObjectProvider<TaskDecorator> taskDecorators) {
		return scheduler -> scheduler.setTaskDecorator(schedulingTaskDecorator(idGenerator, taskDecorators));
	}

	@Bean
	public ThreadPoolTaskSchedulerCustomizer mdcThreadPoolTaskSchedulerCustomizer(IdGenerator idGenerator,
			ObjectProvider<TaskDecorator> taskDecorators) {
		return scheduler -> scheduler.setTaskDecorator(schedulingTaskDecorator(idGenerator, taskDecorators));
	}

	/**
	 * The request-id decorator goes first, so it wraps innermost: {@link MdcTaskDecorator} restores the
	 * MDC captured when the job was scheduled (empty) and would otherwise wipe the id.
	 */
	private TaskDecorator schedulingTaskDecorator(IdGenerator idGenerator, ObjectProvider<TaskDecorator> taskDecorators) {
		List<TaskDecorator> decorators = new ArrayList<>();
		decorators.add(new MdcSchedulingTaskDecorator(idGenerator));
		taskDecorators.orderedStream().forEach(decorators::add);
		return new CompositeTaskDecorator(decorators);
	}
}
