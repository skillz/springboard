package com.springboard.utils;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Converts amounts between minor units (cents, stored as {@code Long}) and major units
 * ({@code BigDecimal}). {@code BigDecimal} rather than {@code double}, so sums and comparisons
 * of major amounts stay exact. A {@code null} amount converts to {@code null}.
 */
public final class CurrencyUtil {

	private static final SupportedCurrency DEFAULT_CURRENCY = SupportedCurrency.USD;

	private CurrencyUtil() {
	}

	/** Minor to major units in USD, e.g. {@code 1999} → {@code 19.99}. */
	public static BigDecimal toMajor(Long minor) {
		return toMajor(minor, DEFAULT_CURRENCY);
	}

	/** Minor to major units, scaled to the currency's fraction digits; always exact. */
	public static BigDecimal toMajor(Long minor, SupportedCurrency currency) {
		return minor == null ? null : BigDecimal.valueOf(minor, currency.getFractionDigits());
	}

	/** Major to minor units in USD, e.g. {@code 19.99} → {@code 1999}. */
	public static Long toMinor(BigDecimal major) {
		return toMinor(major, DEFAULT_CURRENCY);
	}

	/**
	 * Major to minor units. Digits beyond the currency's fraction digits are rounded half-up
	 * ({@code 19.995} → {@code 2000}); a result outside {@code Long} range throws
	 * {@link ArithmeticException}.
	 */
	public static Long toMinor(BigDecimal major, SupportedCurrency currency) {
		if (major == null) {
			return null;
		}
		return major.movePointRight(currency.getFractionDigits())
				.setScale(0, RoundingMode.HALF_UP)
				.longValueExact();
	}
}
