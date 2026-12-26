package com.springboard.exception;

/**
 * Contract for a service's error-code enum. Each constant pairs a debug template, which is
 * logged and never sent to the client, with a user message, which is returned in the
 * response {@code m} field.
 *
 * <pre>{@code
 * public enum WalletErrorCode implements ErrorCode {
 *     WALLET_NOT_FOUND("wallet not found: %d", "We couldn't find that wallet.");
 *     ...
 * }
 * }</pre>
 */
public interface ErrorCode {

	/** The debug string for logs, with {@code args} applied to the template. */
	String format(Object... args);

	/** The clean, user-facing message. */
	String userMessage();
}
