package org.taktik.mpegts.sources;

import java.util.Arrays;

import org.taktik.mpegts.Constants;
import org.taktik.mpegts.IntArrays;
import org.taktik.mpegts.MTSPacket;


/**
 * Rewrites continuity counters so that they continue from one source to the next
 * when sources are spliced together.
 *
 * Timestamps (PCR, PTS, DTS) are not changed here: {@link org.taktik.mpegts.Streamer}
 * maps them onto its output clock when it sends each packet.
 *
 * Code using this class should call {@link #fixContinuity(org.taktik.mpegts.MTSPacket)} for each source packet,
 * then {@link #nextSource()} after the last packet of the current source and before the first packet of the next source.
 */
public class ContinuityFixer {
	// Only continuity counters are kept, never packets: packets are rewritten in place downstream.
	// Each is indexed by PID; NONE marks a PID not seen.
	private static final int NONE = -1;
	private final int[] lastCountersOfCurrentSource = IntArrays.filled(Constants.PID_COUNT, NONE);
	private final int[] lastCountersOfPreviousSource = IntArrays.filled(Constants.PID_COUNT, NONE);
	/** The amount added to each PID's counters in the current source; NONE until its first packet. */
	private final int[] continuityFixes = IntArrays.filled(Constants.PID_COUNT, NONE);
	private boolean firstSource = true;

	/**
	 * Signals the {@link org.taktik.mpegts.sources.ContinuityFixer} that the following
	 * packet will be from another source.
	 *
	 * Call this method after the last packet of the current source and before the first packet of the next source.
	 */
	public void nextSource() {
		System.arraycopy(lastCountersOfCurrentSource, 0, lastCountersOfPreviousSource, 0, Constants.PID_COUNT);
		Arrays.fill(lastCountersOfCurrentSource, NONE);
		Arrays.fill(continuityFixes, NONE);
		firstSource = false;
	}

	/**
	 * Fix the continuity of the packet.
	 *
	 * Call this method for each source packet, in order.
	 *
	 * @param tsPacket The packet to fix.
	 */
	public void fixContinuity(MTSPacket tsPacket) {
		int pid = tsPacket.getPid();
		if (!firstSource) {
			int fix = continuityFixes[pid];
			if (fix == NONE) {
				int last = lastCountersOfPreviousSource[pid];
				// Kept in 0..15, so it can't be mistaken for NONE.
				fix = last == NONE ? 0 : last - tsPacket.getContinuityCounter();
				if (tsPacket.isContainsPayload()) {
					fix++;
				}
				fix = Math.floorMod(fix, 16);
				continuityFixes[pid] = fix;
			}
			tsPacket.setContinuityCounter(Math.floorMod(tsPacket.getContinuityCounter() + fix, 16));
		}
		lastCountersOfCurrentSource[pid] = tsPacket.getContinuityCounter();
	}
}
