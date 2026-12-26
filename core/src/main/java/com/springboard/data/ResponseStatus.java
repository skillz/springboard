package com.springboard.data;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Response status indicator. 0 = FAILED, 1 = SUCCESS.", type = "integer", allowableValues = {"0", "1"}, example = "1")
public enum ResponseStatus {
	FAILED(0),
	SUCCESS(1);

	private final int code;

	ResponseStatus(int code) {
		this.code = code;
	}

	@JsonValue
	public int getCode() {
		return code;
	}

	@JsonCreator
	public static ResponseStatus fromValue(int code) {
		for (ResponseStatus status : values()) {
			if (status.code == code) {
				return status;
			}
		}
		throw new IllegalArgumentException("Invalid Response Status code: " + code);
	}
}
