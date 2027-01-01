package com.springboard.kafka.it;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The broker the integration tests use. By default one Kafka in Docker, started on first use and
 * shared by every test, with topic auto-creation off as on MSK. With
 * {@code -Dspringboard.it.local-stack=true} the local Docker stack's broker instead
 * ({@code localhost:9092}, or {@code -Dspringboard.it.kafka.bootstrap-servers=…}). Tests make their
 * own uniquely named topics.
 */
public final class TestKafka {

	private static final String BOOTSTRAP_SERVERS = start();

	private TestKafka() {
	}

	public static String bootstrapServers() {
		return BOOTSTRAP_SERVERS;
	}

	public static String uniqueName(String prefix) {
		return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
	}

	/** Creates each topic with one partition, and its {@code -dlt} topic unless told not to. */
	public static void createTopics(boolean withDeadLetterTopics, String... topics) throws Exception {
		List<NewTopic> newTopics = new ArrayList<>();
		for (String topic : topics) {
			newTopics.add(new NewTopic(topic, 1, (short) 1));
			if (withDeadLetterTopics) {
				newTopics.add(new NewTopic(topic + "-dlt", 1, (short) 1));
			}
		}
		try (Admin admin = admin()) {
			admin.createTopics(newTopics).all().get(30, TimeUnit.SECONDS);
		}
	}

	public static boolean autoCreatesTopics() throws Exception {
		try (Admin admin = admin()) {
			String brokerId = String.valueOf(admin.describeCluster().nodes().get(30, TimeUnit.SECONDS).iterator().next().id());
			ConfigResource broker = new ConfigResource(ConfigResource.Type.BROKER, brokerId);
			return Boolean.parseBoolean(admin.describeConfigs(Set.of(broker)).all().get(30, TimeUnit.SECONDS)
					.get(broker).get("auto.create.topics.enable").value());
		}
	}

	public static long committedOffset(String groupId, String topic) throws ExecutionException, InterruptedException {
		try (Admin admin = admin()) {
			var offset = admin.listConsumerGroupOffsets(groupId).partitionsToOffsetAndMetadata().get()
					.get(new TopicPartition(topic, 0));
			return offset == null ? -1 : offset.offset();
		}
	}

	/** Every record on {@code topic} that arrives within {@code wait}, values as raw bytes. */
	public static List<ConsumerRecord<String, byte[]>> readAll(String topic, Duration wait) {
		try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(Map.of(
				ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, BOOTSTRAP_SERVERS,
				ConsumerConfig.GROUP_ID_CONFIG, uniqueName("reader"),
				ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest"), new StringDeserializer(), new ByteArrayDeserializer())) {
			consumer.subscribe(List.of(topic));
			List<ConsumerRecord<String, byte[]>> records = new ArrayList<>();
			long deadline = System.nanoTime() + wait.toNanos();
			while (System.nanoTime() < deadline) {
				consumer.poll(Duration.ofMillis(200)).forEach(records::add);
			}
			return records;
		}
	}

	private static Admin admin() {
		return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, BOOTSTRAP_SERVERS));
	}

	private static String start() {
		if (Boolean.getBoolean("springboard.it.local-stack")) {
			return System.getProperty("springboard.it.kafka.bootstrap-servers", "localhost:9092");
		}
		KafkaContainer kafka = new KafkaContainer(DockerImageName.parse("apache/kafka:4.1.1"))
				.withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");
		kafka.start();
		return kafka.getBootstrapServers();
	}
}
