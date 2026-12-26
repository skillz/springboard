package com.springboard.exception;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import lombok.RequiredArgsConstructor;

class SpringboardExceptionTest {

	@RequiredArgsConstructor
	enum TestErrorCode implements ErrorCode {
		WALLET_NOT_FOUND("wallet not found: %d", "We couldn't find that wallet."),
		CONFLICT("conflict on %s", "Someone else changed this.");

		private final String template;
		private final String userMessage;

		@Override
		public String format(Object... args) {
			return args.length == 0 ? template : String.format(template, args);
		}

		@Override
		public String userMessage() {
			return userMessage;
		}
	}

	/** A service-defined status: no handler needed, the status travels with the exception. */
	static class ConflictException extends SpringboardException {
		ConflictException(ErrorCode errorCode, Object... args) {
			super(409, errorCode, args);
		}
	}

	static class ServerException extends SpringboardException {
		ServerException(ErrorCode errorCode, Object... args) {
			super(502, errorCode, args);
		}
	}

	@Test
	void messageIsDebugTemplate_userMessageIsClientCopy() {
		NotFoundException e = new NotFoundException(TestErrorCode.WALLET_NOT_FOUND, 42L);

		assertThat(e.getMessage()).isEqualTo("wallet not found: 42");
		assertThat(e.userMessage()).isEqualTo("We couldn't find that wallet.");
		assertThat(e.getErrorCode()).isEqualTo(TestErrorCode.WALLET_NOT_FOUND);
	}

	@Test
	void eachTypeCarriesItsStatus() {
		assertThat(new ValidationException(TestErrorCode.CONFLICT, "x").getHttpStatus()).isEqualTo(400);
		assertThat(new ForbiddenException(TestErrorCode.CONFLICT, "x").getHttpStatus()).isEqualTo(403);
		assertThat(new NotFoundException(TestErrorCode.CONFLICT, "x").getHttpStatus()).isEqualTo(404);
		assertThat(new ConflictException(TestErrorCode.CONFLICT, "x").getHttpStatus()).isEqualTo(409);
	}

	@Test
	void missingHeaderExceptions_mapThroughTheirParents() {
		MissingUserIdException missingUser = new MissingUserIdException();
		MissingIdempotencyKeyException missingKey = new MissingIdempotencyKeyException();

		assertThat(missingUser).isInstanceOf(ForbiddenException.class);
		assertThat(missingUser.getHttpStatus()).isEqualTo(403);
		assertThat(missingKey).isInstanceOf(ValidationException.class);
		assertThat(missingKey.getHttpStatus()).isEqualTo(400);
	}

	@Test
	void objectParserException_keepsCause() {
		IllegalStateException cause = new IllegalStateException("bad token");

		ObjectParserException e = new ObjectParserException("bad token", cause);

		assertThat(e.getCause()).isSameAs(cause);
		assertThat(e.getMessage()).isEqualTo("object parser error: bad token");
		assertThat(e.getHttpStatus()).isEqualTo(500);
	}

	@Test
	void clientError_skipsTheStackTrace_serverErrorKeepsIt() {
		assertThat(new NotFoundException(TestErrorCode.WALLET_NOT_FOUND, 7L).getStackTrace()).isEmpty();
		assertThat(new ConflictException(TestErrorCode.CONFLICT, "row").getStackTrace()).isEmpty();
		assertThat(new ServerException(TestErrorCode.CONFLICT, "row").getStackTrace()).isNotEmpty();
	}

	@Test
	void clientError_stillCarriesItsCause_withTheCausesTrace() {
		IllegalStateException cause = new IllegalStateException("root");

		SpringboardException e = new SpringboardException(422, TestErrorCode.CONFLICT, cause, "row") {
		};

		assertThat(e.getStackTrace()).isEmpty();
		assertThat(e.getCause()).isSameAs(cause);
		assertThat(e.getCause().getStackTrace()).isNotEmpty();
	}

	@Test
	void templateThatDoesNotFitTheArgs_fallsBackToCodeAndArgs_insteadOfThrowing() {
		NotFoundException e = new NotFoundException(TestErrorCode.WALLET_NOT_FOUND, "not-a-number");

		assertThat(e.getHttpStatus()).isEqualTo(404);
		assertThat(e.getMessage()).isEqualTo("WALLET_NOT_FOUND [not-a-number]");
		assertThat(e.userMessage()).isEqualTo("We couldn't find that wallet.");
	}

	@Test
	void globalErrorCode_withoutArgs_returnsTemplateVerbatim() {
		assertThat(GlobalErrorCode.MISSING_USER_ID_ERROR.format()).isEqualTo("X-User-Id header missing on request");
		assertThat(GlobalErrorCode.OBJECT_PARSER_ERROR.format((Object[]) null)).isEqualTo("object parser error: %s");
	}
}
