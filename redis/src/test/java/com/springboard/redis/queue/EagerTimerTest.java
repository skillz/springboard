package com.springboard.redis.queue;


import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Behavioral tests for {@link EagerTimer}, using a {@link FakeClock} (start = 10, maxDelay = 500).
 *
 * <p>Note: the separate "on undefined" and "on NaN" cases collapse into the null case here,
 * because Java's {@code long} cannot represent those; they are exercised by {@link #maxDelayOnNull()}.
 */
class EagerTimerTest {

	private static final long START = 10;
	private static final long MAX_DELAY = 500;

	private FakeClock clock;
	private EagerTimer timer;
	private AtomicInteger triggers;

	@BeforeEach
	void setUp() {
		clock = new FakeClock(START);
		triggers = new AtomicInteger();
		timer = new EagerTimer(MAX_DELAY, clock, triggers::incrementAndGet);
	}

	@Test
	@DisplayName("should trigger in the future")
	void triggerInTheFuture() {
		timer.schedule(START + 200);
		assertThat(triggers.get()).isEqualTo(0);
		assertThat(clock.next()).isEqualTo(START + 200);
		assertThat(triggers.get()).isEqualTo(1);
	}

	@Test
	@DisplayName("should not trigger after the maximum delay")
	void notTriggerAfterMaxDelay() {
		timer.schedule(START + 600);
		assertThat(triggers.get()).isEqualTo(0);
		assertThat(clock.next()).isEqualTo(START + 500);
		assertThat(triggers.get()).isEqualTo(1);
	}

	@Test
	@DisplayName("should trigger again")
	void triggerAgain() {
		timer.schedule(START + 600);
		assertThat(clock.next()).isEqualTo(START + 500);
		assertThat(triggers.get()).isEqualTo(1);
		assertThat(clock.next()).isEqualTo(START + 1000);
		assertThat(triggers.get()).isEqualTo(2);
	}

	@Test
	@DisplayName("should overwrite a later timer")
	void overwriteLaterTimer() {
		timer.schedule(START + 300);
		timer.schedule(START + 200);
		assertThat(clock.next()).isEqualTo(START + 200);
		assertThat(triggers.get()).isEqualTo(1);
		assertThat(clock.next()).isNotEqualTo(START + 500);
	}

	@Test
	@DisplayName("should overwrite a later timer after a delay")
	void overwriteLaterTimerAfterDelay() {
		timer.schedule(START + 300);
		clock.tick(5);
		timer.schedule(START + 200);
		assertThat(triggers.get()).isEqualTo(0);
		assertThat(clock.next()).isEqualTo(START + 200);
		assertThat(triggers.get()).isEqualTo(1);
		assertThat(clock.next()).isEqualTo(START + 700);
	}

	@Test
	@DisplayName("should not overwrite an earlier timer")
	void notOverwriteEarlierTimer() {
		timer.schedule(START + 20);
		timer.schedule(START + 300);
		assertThat(clock.next()).isEqualTo(START + 20);
		assertThat(triggers.get()).isEqualTo(1);
		assertThat(clock.next()).isNotEqualTo(START + 300);
	}

	@Test
	@DisplayName("should not overwrite an earlier timer with the maximum delay")
	void notOverwriteEarlierTimerWithMaxDelay() {
		timer.schedule(START + 20);
		timer.schedule(START + 1000);
		assertThat(clock.next()).isEqualTo(START + 20);
		assertThat(triggers.get()).isEqualTo(1);
		assertThat(clock.next()).isNotEqualTo(START + 1000);
	}

	@Test
	@DisplayName("should trigger after the maximum delay for negative times")
	void maxDelayForNegative() {
		timer.schedule(-1);
		assertThat(clock.next()).isEqualTo(START + 500);
		assertThat(triggers.get()).isEqualTo(1);
	}

	@Test
	@DisplayName("should trigger after the maximum delay on null")
	void maxDelayOnNull() {
		timer.schedule((Long) null);
		assertThat(clock.next()).isEqualTo(START + 500);
		assertThat(triggers.get()).isEqualTo(1);
	}

	@Test
	@DisplayName("should not overwrite an earlier timer on null")
	void notOverwriteEarlierOnNull() {
		timer.schedule(START + 20);
		timer.schedule((Long) null);
		assertThat(triggers.get()).isEqualTo(0);
		assertThat(clock.next()).isEqualTo(START + 20);
		assertThat(triggers.get()).isEqualTo(1);
	}

	@Test
	@DisplayName("should trigger immediately for passed timestamps")
	void triggerImmediatelyForPast() {
		timer.schedule(START - 5);
		assertThat(triggers.get()).isEqualTo(1);
		assertThat(clock.next()).isEqualTo(START + 500);
	}

	@Test
	@DisplayName("should not trigger after stopping")
	void notTriggerAfterStopping() {
		timer.schedule(START + 50);
		clock.tick(25);
		timer.stop();
		assertThat(clock.next()).isEqualTo(clock.now());
		assertThat(triggers.get()).isEqualTo(0);
	}

	@Test
	@DisplayName("should not schedule immediately after stopping")
	void notScheduleImmediatelyAfterStopping() {
		timer.schedule(START + 50);
		clock.tick(25);
		timer.stop();
		timer.schedule(START + 25);
		assertThat(clock.next()).isEqualTo(clock.now());
		assertThat(triggers.get()).isEqualTo(0);
	}

	@Test
	@DisplayName("should not schedule later after stopping")
	void notScheduleLaterAfterStopping() {
		timer.schedule(START + 50);
		clock.tick(25);
		timer.stop();
		timer.schedule(START + 50);
		assertThat(clock.next()).isEqualTo(clock.now());
		assertThat(triggers.get()).isEqualTo(0);
	}

	@Test
	@DisplayName("should fail on invalid maximum delays")
	void failOnInvalidMaxDelay() {
		// JS also rejects NaN/Infinity/1.5; those are not representable as a Java long.
		assertThatThrownBy(() -> new EagerTimer(-1, clock, () -> { })).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new EagerTimer(0, clock, () -> { })).isInstanceOf(IllegalArgumentException.class);
	}
}
