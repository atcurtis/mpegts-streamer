package org.taktik.mpegts.sources;

import java.util.Map;

import com.google.common.collect.Maps;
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
	private final Map<Integer, Integer> lastCountersOfCurrentSource = Maps.newHashMap();
	private final Map<Integer, Integer> lastCountersOfPreviousSource = Maps.newHashMap();
	private final Map<Integer, Integer> continuityFixes = Maps.newHashMap();
	private boolean firstSource = true;

	/**
	 * Signals the {@link org.taktik.mpegts.sources.ContinuityFixer} that the following
	 * packet will be from another source.
	 *
	 * Call this method after the last packet of the current source and before the first packet of the next source.
	 */
	public void nextSource() {
		lastCountersOfPreviousSource.clear();
		lastCountersOfPreviousSource.putAll(lastCountersOfCurrentSource);
		lastCountersOfCurrentSource.clear();
		continuityFixes.clear();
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
			Integer fix = continuityFixes.get(pid);
			if (fix == null) {
				Integer last = lastCountersOfPreviousSource.get(pid);
				fix = last == null ? 0 : last - tsPacket.getContinuityCounter();
				if (tsPacket.isContainsPayload()) {
					fix++;
				}
				continuityFixes.put(pid, fix);
			}
			tsPacket.setContinuityCounter(Math.floorMod(tsPacket.getContinuityCounter() + fix, 16));
		}
		lastCountersOfCurrentSource.put(pid, tsPacket.getContinuityCounter());
	}
}
