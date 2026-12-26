package com.springboard.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;

class CurrencyUtilTest {

	@Test
	void usd_hasTwoFractionDigits() {
		assertThat(SupportedCurrency.USD.getFractionDigits()).isEqualTo(2);
	}

	@Test
	void toMajor_scalesToTheCurrencysFractionDigits() {
		assertThat(CurrencyUtil.toMajor(1999L)).isEqualTo(new BigDecimal("19.99"));
		assertThat(CurrencyUtil.toMajor(2000L, SupportedCurrency.USD)).isEqualTo(new BigDecimal("20.00"));
		assertThat(CurrencyUtil.toMajor(0L)).isEqualTo(new BigDecimal("0.00"));
		assertThat(CurrencyUtil.toMajor(-1999L)).isEqualTo(new BigDecimal("-19.99"));
	}

	@Test
	void toMajor_isExact_soSumsDontDrift() {
		BigDecimal sum = CurrencyUtil.toMajor(10L).add(CurrencyUtil.toMajor(20L));

		assertThat(sum).isEqualTo(new BigDecimal("0.30"));
	}

	@Test
	void toMinor_convertsMajorToMinor() {
		assertThat(CurrencyUtil.toMinor(new BigDecimal("19.99"))).isEqualTo(1999L);
		assertThat(CurrencyUtil.toMinor(new BigDecimal("20"), SupportedCurrency.USD)).isEqualTo(2000L);
		assertThat(CurrencyUtil.toMinor(new BigDecimal("-19.99"))).isEqualTo(-1999L);
		assertThat(CurrencyUtil.toMinor(BigDecimal.ZERO)).isZero();
	}

	@Test
	void toMinor_roundsExtraDigitsHalfUp_awayFromZero() {
		assertThat(CurrencyUtil.toMinor(new BigDecimal("19.995"))).isEqualTo(2000L);
		assertThat(CurrencyUtil.toMinor(new BigDecimal("19.994"))).isEqualTo(1999L);
		assertThat(CurrencyUtil.toMinor(new BigDecimal("-19.995"))).isEqualTo(-2000L);
	}

	@Test
	void toMinor_outsideLongRange_throws() {
		BigDecimal tooLarge = new BigDecimal(Long.MAX_VALUE).add(BigDecimal.ONE);

		assertThatThrownBy(() -> CurrencyUtil.toMinor(tooLarge)).isInstanceOf(ArithmeticException.class);
	}

	@Test
	void roundTrip_minorToMajorToMinor_isLossless() {
		for (long minor : new long[] { 1L, 99L, 1999L, -5L, Long.MAX_VALUE, Long.MIN_VALUE }) {
			assertThat(CurrencyUtil.toMinor(CurrencyUtil.toMajor(minor))).isEqualTo(minor);
		}
	}

	@Test
	void nullAmount_convertsToNull() {
		assertThat(CurrencyUtil.toMajor(null)).isNull();
		assertThat(CurrencyUtil.toMajor(null, SupportedCurrency.USD)).isNull();
		assertThat(CurrencyUtil.toMinor(null)).isNull();
		assertThat(CurrencyUtil.toMinor(null, SupportedCurrency.USD)).isNull();
	}
}
