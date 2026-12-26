package com.springboard.utils;

import java.util.UUID;

/** Mints request ids. A bean rather than a static call so tests can pin the value. */
public class IdGenerator {

	public String generateRandomUUID() {
		return UUID.randomUUID().toString();
	}
}
