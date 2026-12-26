package com.springboard.data;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(Include.NON_NULL)
@Schema(description = "Pagination metadata returned on list endpoints.")
public class Pagination {

	@JsonProperty("t")
	@Schema(description = "Total number of matching rows across all pages.", example = "137")
	private Integer total;

	@JsonProperty("o")
	@Schema(description = "Offset of this page, 0-indexed (echoes the request).", example = "0")
	private Integer offset;

	@JsonProperty("l")
	@Schema(description = "Page size (echoes the request).", example = "20")
	private Integer limit;
}
