package com.springboard.http;

import io.netty.handler.codec.http.HttpHeaderValidationUtil;

/**
 * Netty's rules for a header name and value, checked before a request is built: Netty rejects a
 * line break or other control character only while sending, which would read as a failed upstream.
 */
final class HeaderRules {

	private HeaderRules() {
	}

	static boolean isValid(String name, String value) {
		return HttpHeaderValidationUtil.validateToken(name) == -1
				&& (value == null || HttpHeaderValidationUtil.validateValidHeaderValue(value) == -1);
	}
}
