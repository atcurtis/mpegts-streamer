package org.taktik.mpegts.sources;

/**
 * One PCR clock (27 MHz ticks) and its map onto the output's elapsed-time line.
 *
 * <p>The clock only observes PCRs and maps between source time and elapsed time. It never decides
 * when to anchor; that belongs to {@link ReDubSource}. Wrap-around of the PCR is not handled:
 * values are plain longs.
 */
final class ReDubClock {

	/** A PCR further ahead of the previous one than this (one second) is a jump. */
	static final long JUMP_TICKS = 27_000_000L;

	enum Pcr { FIRST, CONTINUES, JUMP }

	private boolean observed;
	private long lastPcr;
	private long lastInterval = 1;
	private boolean anchored;
	private long offset;

	/** Records a PCR (27 MHz) and says what it is; flagged = source start or discontinuity_indicator. */
	Pcr observe(long pcr27, boolean flagged) {
		Pcr result;
		if (!observed) {
			result = Pcr.FIRST;
		} else {
			long delta = pcr27 - lastPcr;
			if (flagged || delta < 0 || delta > JUMP_TICKS) {
				result = Pcr.JUMP;
			} else {
				result = Pcr.CONTINUES;
				lastInterval = delta;
			}
		}
		observed = true;
		lastPcr = pcr27;
		return result;
	}

	boolean anchored() {
		return anchored;
	}

	/** Maps source time {@code source27} onto elapsed time {@code elapsed27}: offset = elapsed - source. */
	void anchor(long source27, long elapsed27) {
		offset = elapsed27 - source27;
		anchored = true;
	}

	/** Moves the map {@code ticks} later in elapsed time. Requires {@link #anchored()}. */
	void shift(long ticks) {
		offset += ticks;
	}

	/** Drops the offset but keeps the observed PCR history. */
	void unanchor() {
		anchored = false;
	}

	/** Requires {@link #anchored()}. */
	long toElapsed(long source27) {
		return source27 + offset;
	}

	long toSource(long elapsed27) {
		return elapsed27 - offset;
	}

	/** Elapsed time of the latest PCR observed while anchored, or Long.MIN_VALUE. */
	long latestElapsed() {
		return anchored && observed ? toElapsed(lastPcr) : Long.MIN_VALUE;
	}

	/** The last interval between two PCRs observed without a jump, or 1 if none yet. */
	long lastInterval() {
		return lastInterval;
	}

	void reset() {
		observed = false;
		lastPcr = 0;
		lastInterval = 1;
		anchored = false;
		offset = 0;
	}
}
