package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.sources.ReDubClock.Pcr;

public class ReDubClockTest {

	@Test
	public void firstPcrIsFirst() {
		ReDubClock clock = new ReDubClock();
		assertEquals(Pcr.FIRST, clock.observe(123, false));
		assertEquals(1, clock.lastInterval());
	}

	@Test
	public void steadyPcrsContinue() {
		ReDubClock clock = new ReDubClock();
		assertEquals(Pcr.FIRST, clock.observe(0, false));
		assertEquals(Pcr.CONTINUES, clock.observe(2_700_000, false));
		assertEquals(Pcr.CONTINUES, clock.observe(5_400_000, false));
		assertEquals(2_700_000, clock.lastInterval());
	}

	@Test
	public void shiftMovesTheMapLater() {
		ReDubClock clock = new ReDubClock();
		clock.observe(1_000, false);
		clock.anchor(1_000, 50);
		clock.shift(7);
		assertEquals(57, clock.toElapsed(1_000));
		assertEquals(1_000, clock.toSource(57));
		assertEquals(57, clock.latestElapsed());
	}

	@Test
	public void backwardsIsAJump() {
		ReDubClock clock = new ReDubClock();
		clock.observe(5_000_000, false);
		assertEquals(Pcr.JUMP, clock.observe(4_999_999, false));
	}

	@Test
	public void leapOverASecondIsAJump() {
		ReDubClock clock = new ReDubClock();
		clock.observe(0, false);
		assertEquals(Pcr.JUMP, clock.observe(ReDubClock.JUMP_TICKS + 1, false));
		assertEquals(Pcr.CONTINUES, clock.observe(2 * ReDubClock.JUMP_TICKS + 1, false));
		assertEquals(ReDubClock.JUMP_TICKS, clock.lastInterval());
	}

	@Test
	public void flaggedIsAJump() {
		ReDubClock clock = new ReDubClock();
		clock.observe(0, false);
		assertEquals(Pcr.JUMP, clock.observe(1000, true));
		assertEquals(1, clock.lastInterval());
	}

	@Test
	public void mapsBothWays() {
		ReDubClock clock = new ReDubClock();
		assertFalse(clock.anchored());
		clock.anchor(1000, 50);
		assertTrue(clock.anchored());
		assertEquals(150, clock.toElapsed(1100));
		assertEquals(1100, clock.toSource(150));
	}

	@Test
	public void latestElapsedFollowsPcrs() {
		ReDubClock clock = new ReDubClock();
		assertEquals(Long.MIN_VALUE, clock.latestElapsed());
		clock.observe(1000, false);
		assertEquals(Long.MIN_VALUE, clock.latestElapsed());
		clock.anchor(1000, 50);
		assertEquals(50, clock.latestElapsed());
		clock.observe(1500, false);
		assertEquals(550, clock.latestElapsed());
		clock.unanchor();
		assertFalse(clock.anchored());
		assertEquals(Long.MIN_VALUE, clock.latestElapsed());
		assertEquals(Pcr.CONTINUES, clock.observe(2000, false));
	}

	@Test
	public void resetForgetsEverything() {
		ReDubClock clock = new ReDubClock();
		clock.observe(0, false);
		clock.observe(2_700_000, false);
		clock.anchor(0, 0);
		clock.reset();
		assertFalse(clock.anchored());
		assertEquals(Long.MIN_VALUE, clock.latestElapsed());
		assertEquals(1, clock.lastInterval());
		assertEquals(Pcr.FIRST, clock.observe(9, false));
	}
}
