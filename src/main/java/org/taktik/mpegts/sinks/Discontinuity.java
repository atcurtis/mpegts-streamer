package org.taktik.mpegts.sinks;

import java.time.Duration;

/**
 * What a sink is told when the output timebase is (re-)anchored.
 *
 * @param timestampGap null when the timestamps after it don't follow on from those before (at the
 *                     start, when streams are new, or when it can't be told); otherwise the largest
 *                     gap any stream was left with, beyond one PES step after its last timestamp
 */
public record Discontinuity(Duration timestampGap) {
	/** Timestamps after it don't follow on from those before. */
	public static final Discontinuity BREAK = new Discontinuity(null);

	/** Whether every stream's timestamps follow on, with at most {@link #timestampGap()} missing. */
	public boolean timestampsContinue() {
		return timestampGap != null;
	}
}
