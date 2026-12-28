package com.springboard.redis;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;

import lombok.RequiredArgsConstructor;

/**
 * Picks the {@link RedissonClient} each {@link RedisArea} runs on: the bean named for the area if the
 * service declared one, otherwise the main client. The main client is the only {@code RedissonClient}
 * bean not named for an area or, when there are several, the {@code @Primary} one. An area with neither
 * fails at startup rather than borrowing another area's endpoint.
 */
@RequiredArgsConstructor
public class RedissonClients {

	private static final Set<String> AREA_BEAN_NAMES =
			Arrays.stream(RedisArea.values()).map(RedisArea::getBeanName).collect(Collectors.toUnmodifiableSet());

	private final ListableBeanFactory beanFactory;

	public RedissonClient forArea(RedisArea area) {
		if (beanFactory.containsBean(area.getBeanName())) {
			return beanFactory.getBean(area.getBeanName(), RedissonClient.class);
		}
		return main(area);
	}

	private RedissonClient main(RedisArea area) {
		List<String> unnamed = Arrays.stream(beanFactory.getBeanNamesForType(RedissonClient.class))
				.filter(this::isNotAreaBean)
				.toList();
		if (unnamed.size() == 1) {
			return beanFactory.getBean(unnamed.getFirst(), RedissonClient.class);
		}
		if (unnamed.isEmpty()) {
			throw new IllegalStateException("springboard-redis has no RedissonClient for the " + area + " area: every"
					+ " client bean is named for another area. Declare a main client, or name a bean "
					+ area.getBeanName() + ".");
		}
		try {
			return beanFactory.getBeanProvider(RedissonClient.class).getObject();
		} catch (NoUniqueBeanDefinitionException e) {
			throw new IllegalStateException("springboard-redis can't tell which RedissonClient the " + area
					+ " area uses: beans " + unnamed + " and none is @Primary. Mark the main client @Primary,"
					+ " or name a bean " + area.getBeanName() + ".", e);
		}
	}

	private boolean isNotAreaBean(String beanName) {
		return Stream.concat(Stream.of(beanName), Arrays.stream(beanFactory.getAliases(beanName)))
				.noneMatch(AREA_BEAN_NAMES::contains);
	}
}
