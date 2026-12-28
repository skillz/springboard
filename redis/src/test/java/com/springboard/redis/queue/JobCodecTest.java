package com.springboard.redis.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import tools.jackson.databind.ObjectMapper;
import com.springboard.exception.ObjectParserException;
import com.springboard.utils.DefaultObjectMapper;
import java.util.List;
import java.util.Map;
import lombok.Data;
import org.junit.jupiter.api.Test;

/**
 * Round-trips the stored job JSON through {@link JobCodec}.
 *
 * <p>Written because {@code constructParametricType(JobEnvelope.class, dataType)} was only ever
 * exercised with {@code String.class}, where erasure cannot bite: a {@code String} payload
 * deserializes correctly even if the parametric type were wrong, so the one thing that call exists
 * to do went unverified. A payload that is a POJO, or itself generic, is where a mis-constructed
 * type shows up — as a {@code LinkedHashMap} handed to code expecting the declared type, i.e. a
 * {@code ClassCastException} at the call site rather than an error here.
 *
 * <p>The wire format matters beyond this JVM: another pod, possibly on an older version, reads the
 * same {@code jobs} hash. So the shape is asserted as text too, not only through a round trip.
 *
 * <p>Ungated — no Redis. {@code fromJson} takes the queue only to hand it to the rebuilt job, so a
 * null is a legitimate argument here and keeps the test free of a live {@code Queue}.
 */
class JobCodecTest {

	private final ObjectMapper mapper = DefaultObjectMapper.getInstance();

	/** A payload with nesting and a collection — the case a wrong parametric type turns into a Map. */
	@Data
	static final class Payload {
		private String name;
		private int attempt;
		private List<String> tags;
		private Nested nested;

		@Data
		static final class Nested {
			private long amountMinor;
			private boolean flagged;
		}
	}

	private Payload payload() {
		Payload.Nested nested = new Payload.Nested();
		nested.setAmountMinor(1_299L);
		nested.setFlagged(true);
		Payload payload = new Payload();
		payload.setName("reminder");
		payload.setAttempt(2);
		payload.setTags(List.of("sms", "retryable"));
		payload.setNested(nested);
		return payload;
	}

	private Job<Payload> job(JobCodec<Payload> codec, JobStatus status, Object progress) {
		JobOptions options = new JobOptions();
		options.setTimestamp(1_700_000_000_000L);
		options.setRetries(3);
		options.setDelay(5_000L);
		options.setReqId("req-abc");
		return Job.restored(null, "job-1", payload(), options, status, progress);
	}

	@Test
	void roundTripsAPojoPayloadRatherThanAMap() {
		JobCodec<Payload> codec = JobCodec.forType(Payload.class);

		Job<Payload> restored = codec.fromJson(null, "job-1",
				codec.toJson(job(codec, JobStatus.RETRYING, 40)));

		// isExactlyInstanceOf, not isEqualTo: a mis-constructed parametric type still round-trips
		// *values* through a Map, so identity of the bound type is the assertion that has teeth.
		assertThat(restored.getData()).isExactlyInstanceOf(Payload.class);
		assertThat(restored.getData()).isEqualTo(payload());
		assertThat(restored.getData().getNested().getAmountMinor()).isEqualTo(1_299L);
		assertThat(restored.getData().getTags()).containsExactly("sms", "retryable");
	}

	@Test
	void roundTripsEveryJobStatus() {
		JobCodec<Payload> codec = JobCodec.forType(Payload.class);

		for (JobStatus status : JobStatus.values()) {
			Job<Payload> restored = codec.fromJson(null, "job-1",
					codec.toJson(job(codec, status, 0)));
			assertThat(restored.getStatus()).as("status %s", status).isEqualTo(status);
		}
	}

	@Test
	void carriesTheOptionsAndProgressThrough() {
		JobCodec<Payload> codec = JobCodec.forType(Payload.class);

		Job<Payload> restored = codec.fromJson(null, "job-1",
				codec.toJson(job(codec, JobStatus.CREATED, 75)));

		assertThat(restored.getOptions().getTimestamp()).isEqualTo(1_700_000_000_000L);
		assertThat(restored.getOptions().getRetries()).isEqualTo(3);
		assertThat(restored.getOptions().getDelay()).isEqualTo(5_000L);
		assertThat(restored.getOptions().getReqId()).isEqualTo("req-abc");
		assertThat(restored.getProgress()).isEqualTo(75);
	}

	/**
	 * {@code reqId} is documented as additive: {@link JobOptions} is {@code NON_NULL}, so a job
	 * written by a version that predates correlation ids has no such field at all. Reading one must
	 * not fail, and must not invent a value.
	 */
	@Test
	void readsADocumentWrittenWithoutAReqId() {
		JobCodec<Payload> codec = JobCodec.forType(Payload.class);
		String json = """
				{"data":{"name":"reminder","attempt":2,"tags":["sms"],\
				"nested":{"amountMinor":1299,"flagged":true}},\
				"options":{"timestamp":1700000000000,"retries":3},\
				"status":"created","progress":0}""";

		Job<Payload> restored = codec.fromJson(null, "job-1", json);

		assertThat(restored.getOptions().getReqId()).isNull();
		assertThat(restored.getData().getName()).isEqualTo("reminder");
	}

	/** A reqId that is absent must stay absent on the way out, not serialize as an explicit null. */
	@Test
	void omitsAnAbsentReqIdOnTheWayOut() {
		JobCodec<Payload> codec = JobCodec.forType(Payload.class);
		JobOptions options = new JobOptions();
		options.setTimestamp(1L);

		String json = codec.toJson(
				Job.restored(null, "job-1", payload(), options, JobStatus.CREATED, 0));

		assertThat(json).doesNotContain("reqId");
	}

	/** The generic-payload case {@code forType(Class)} cannot express, and the reason the ctor is public. */
	@Test
	void bindsAGenericPayloadViaTheJavaTypeConstructor() {
		JobCodec<Map<String, List<Integer>>> codec = new JobCodec<>(mapper,
				mapper.getTypeFactory().constructMapType(
						java.util.LinkedHashMap.class,
						mapper.constructType(String.class),
						mapper.getTypeFactory().constructCollectionType(List.class, Integer.class)));
		Map<String, List<Integer>> data = Map.of("buckets", List.of(1, 2, 3));

		Job<Map<String, List<Integer>>> restored = codec.fromJson(null, "job-1", codec.toJson(
				Job.restored(null, "job-1", data, new JobOptions(), JobStatus.CREATED, 0)));

		// Integer, not String: the collection's element type has to survive, which is exactly what
		// a nested constructParametricType is for.
		assertThat(restored.getData().get("buckets")).containsExactly(1, 2, 3);
		assertThat(restored.getData().get("buckets").getFirst()).isInstanceOf(Integer.class);
	}

	@Test
	void wrapsMalformedStoredJsonAsAParserException() {
		JobCodec<Payload> codec = JobCodec.forType(Payload.class);

		assertThatThrownBy(() -> codec.fromJson(null, "job-1", "{not json"))
				.isInstanceOf(ObjectParserException.class)
				.hasMessageContaining("job-1");
	}
}
