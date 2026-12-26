package com.springboard.data;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

@Data
@NoArgsConstructor
@SuperBuilder
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(Include.NON_NULL)
@Schema(description = "Standard Skillz response envelope. The short JSON keys (s/m/d/p) are intentional for wire size; their meanings are described per-field.")
public abstract class BaseResponse<D> {

	@JsonProperty("s")
	@Schema(description = "Status indicator: 0 = FAILED, 1 = SUCCESS.", example = "1")
	private ResponseStatus status;

	@JsonProperty("m")
	@Schema(description = "Human-readable message. Populated on failures and for some successes.", example = "OK")
	private String message;

	@JsonProperty("d")
	@Schema(description = "Response payload. Shape varies per endpoint.")
	private D data;

	@JsonProperty("p")
	@Schema(description = "Pagination metadata. Present on list endpoints.")
	private Pagination pagination;
}
