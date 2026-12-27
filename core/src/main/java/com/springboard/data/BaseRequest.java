package com.springboard.data;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.Data;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(Include.NON_NULL)
@Schema(description = "Standard request envelope. The short JSON keys (f/b/p/o/l) are intentional for wire size; their meanings are described per-field.")
public abstract class BaseRequest<F, B> {

	/** The largest page a client may ask for; a larger {@code l} is a 400 when the request is {@code @Valid}. */
	public static final int MAX_LIMIT = 100;

	@JsonProperty("f")
	@Valid
	@Schema(description = "Filter object. Per-endpoint shape; typically a nested static class on the concrete *Request.")
	private F filters;

	@JsonProperty("b")
	@Valid
	@Schema(description = "Mutating body payload (for create/update operations).")
	private B body;

	@JsonProperty("p")
	@Schema(description = "Projection: list of wire field keys (the @JsonProperty values) to include on each BaseDto in the response. Null/empty returns the full DTO. Applied automatically by springboard's ProjectionResponseBodyAdvice via the request-scoped RequestContext.", example = "[\"id\",\"un\"]")
	private List<String> projections;

	@JsonProperty("o")
	@PositiveOrZero
	@Schema(description = "Pagination offset, 0-indexed. Used together with limit on list endpoints.", example = "0")
	private Integer offset;

	@JsonProperty("l")
	@Positive
	@Max(MAX_LIMIT)
	@Schema(description = "Page size for list endpoints, 1 to 100.", example = "20")
	private Integer limit;
}
