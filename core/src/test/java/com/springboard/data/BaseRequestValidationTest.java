package com.springboard.data;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;

class BaseRequestValidationTest {

	private static final ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();
	private final Validator validator = FACTORY.getValidator();

	static class ListRequest extends BaseRequest<Void, Void> {
	}

	@AfterAll
	static void closeFactory() {
		FACTORY.close();
	}

	@ParameterizedTest
	@CsvSource(nullValues = "null", value = {
			"null, null, ''",
			"0, 1, ''",
			"40, 100, ''",
			"0, 101, limit",
			"0, 0, limit",
			"-1, 20, offset" })
	void paging_isBounded(Integer offset, Integer limit, String invalidField) {
		ListRequest request = new ListRequest();
		request.setOffset(offset);
		request.setLimit(limit);

		Set<ConstraintViolation<ListRequest>> violations = validator.validate(request);

		assertThat(violations).extracting(v -> v.getPropertyPath().toString())
				.isEqualTo(invalidField.isEmpty() ? List.of() : List.of(invalidField));
	}
}
