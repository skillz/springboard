package com.springboard.redis.queue;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import com.springboard.exception.ObjectParserException;
import com.springboard.utils.DefaultObjectMapper;
import lombok.Data;

/**
 * Serializes a {@link Job} to/from the {@code {data, options, status, progress}} JSON stored in the
 * {@code jobs} hash. Binds directly to a typed {@link JobEnvelope} DTO (faster and lower-allocation
 * than the {@code JsonNode} tree model).
 * The {@code data} payload is bound to a caller-supplied type.
 */
public final class JobCodec<T> {

	private final ObjectMapper mapper;
	private final JavaType envelopeType;

	public JobCodec(ObjectMapper mapper, JavaType dataType) {
		this.mapper = mapper;
		this.envelopeType = mapper.getTypeFactory().constructParametricType(JobEnvelope.class, dataType);
	}

	public static <T> JobCodec<T> forType(Class<T> type) {
		ObjectMapper mapper = DefaultObjectMapper.getInstance();
		return new JobCodec<>(mapper, mapper.constructType(type));
	}

	/** Serialize a job to its stored JSON form. */
	public String toJson(Job<T> job) {
		JobEnvelope<T> envelope = new JobEnvelope<>();
		envelope.setData(job.getData());
		envelope.setOptions(job.getOptions());
		envelope.setStatus(job.getStatus());
		envelope.setProgress(job.getProgress());
		try {
			return mapper.writeValueAsString(envelope);
		} catch (JacksonException e) {
			throw new ObjectParserException("failed to serialize job " + job.getId(), e);
		}
	}

	/** Rebuild a job from its stored JSON, attaching it to the given queue. */
	public Job<T> fromJson(Queue<T> queue, String id, String json) {
		JobEnvelope<T> envelope;
		try {
			envelope = mapper.readValue(json, envelopeType);
		} catch (JacksonException e) {
			throw new ObjectParserException("failed to parse job " + id, e);
		}
		return Job.restored(queue, id, envelope.getData(), envelope.getOptions(), envelope.getStatus(), envelope.getProgress());
	}

	/** DTO for the stored job JSON. */
	@Data
	static final class JobEnvelope<T> {
		private T data;
		private JobOptions options;
		private JobStatus status;
		private Object progress;
	}
}
