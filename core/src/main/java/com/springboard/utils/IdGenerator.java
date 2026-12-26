package com.springboard.utils;

import java.util.concurrent.ThreadLocalRandom;

import com.github.f4b6a3.ulid.Ulid;

/**
 * Mints request ids as ULIDs: 26-char Crockford base32, sortable by creation millisecond.
 * A bean rather than a static call so tests can pin the value.
 *
 * <p>Bits come from the clock and {@link ThreadLocalRandom}, with no shared state, so
 * concurrent callers never contend. {@code UlidCreator.getUlid()} is not used because it
 * takes one global lock per id. Not monotonic within a millisecond, and the 80 random bits
 * are not cryptographically secure: these are trace ids, not secrets or tokens.
 */
public class IdGenerator {

	private static final long RANDOM_HIGH_BITS_MASK = 0xFFFFL;

	public String generateId() {
		ThreadLocalRandom random = ThreadLocalRandom.current();
		long timeAndRandomHigh = (System.currentTimeMillis() << 16) | (random.nextLong() & RANDOM_HIGH_BITS_MASK);
		return new Ulid(timeAndRandomHigh, random.nextLong()).toString();
	}
}
