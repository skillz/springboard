package com.springboard.kafka;

/**
 * Which context-header values are carried between MDC and record headers. Both land in every log
 * line of the work they belong to, so the limits match springboard-web's for inbound requests.
 */
final class HeaderValueRules {

	/** MDC lands in every log line, so a longer value is not carried. */
	static final int MAX_VALUE_LENGTH = 256;
	/** Fits UUIDs, ULIDs and typical gateway ids; anything else is replaced with a fresh id. */
	static final int MAX_REQUEST_ID_LENGTH = 64;

	/** Loops rather than a stream or a regex: this runs for every header of every record sent and received. */
	boolean isAcceptable(String value) {
		if (value.length() > MAX_VALUE_LENGTH) {
			return false;
		}
		for (int i = 0; i < value.length(); i++) {
			if (Character.isISOControl(value.charAt(i))) {
				return false;
			}
		}
		return true;
	}

	/** {@code [A-Za-z0-9._:-]+}, up to 64 characters. */
	boolean isAcceptableRequestId(String value) {
		if (value == null || value.isEmpty() || value.length() > MAX_REQUEST_ID_LENGTH) {
			return false;
		}
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			boolean allowed = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
					|| c == '.' || c == '_' || c == ':' || c == '-';
			if (!allowed) {
				return false;
			}
		}
		return true;
	}
}
