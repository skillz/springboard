package com.springboard.utils;

import java.util.Currency;

import lombok.Getter;

/** Currencies springboard converts between minor and major units. Add an entry when a service needs one. */
@Getter
public enum SupportedCurrency {

	USD;

	/** Digits after the decimal point, from ISO 4217 (USD: 2). */
	private final int fractionDigits;

	SupportedCurrency() {
		this.fractionDigits = Currency.getInstance(name()).getDefaultFractionDigits();
	}
}
