package org.taktik.mpegts.sources;

import java.nio.ByteBuffer;
import java.util.Map;

import com.google.common.collect.Maps;
import org.taktik.mpegts.MTSPacket;


/**
 * This class will attempt to fix timestamp discontinuities
 * when switching from one source to another.
 * This should allow for smoother transitions between videos.<br>
 * This class does 3 things:
 * <ol>
 * <li> Rewrite the PCR to be continuous with the previous source</li>
 * <li> Rewrite the PTS of the PES to be continuous with the previous source</li>
 * <li> Rewrite the continuity counter to be continuous with the previous source</li>
 * </ol>
 *
 * Code using this class should call {@link #fixContinuity(org.taktik.mpegts.MTSPacket)} for each source packet,
 * then {@link #nextSource()} after the last packet of the current source and before the first packet of the next source.
 */
public class ContinuityFixer {
	// Byte offsets in a PES packet header of the PTS and DTS fields, each 5 bytes long.
	private static final int PES_PTS_OFFSET = 9;
	private static final int PES_DTS_OFFSET = 14;
	private static final int PES_TIMESTAMP_LENGTH = 5;

	private Map<Integer, MTSPacket> pcrPackets;
	private Map<Integer, MTSPacket> allPackets;
	private Map<Integer, Long> ptss;
	private Map<Integer, Long> lastPTSsOfPreviousSource;
	private Map<Integer, Long> lastPCRsOfPreviousSource;
	private Map<Integer, Long> firstPCRsOfCurrentSource;
	private Map<Integer, Long> firstPTSsOfCurrentSource;

	private Map<Integer, MTSPacket> lastPacketsOfPreviousSource = Maps.newHashMap();
	private Map<Integer, MTSPacket> firstPacketsOfCurrentSource = Maps.newHashMap();
	private Map<Integer, Integer> continuityFixes = Maps.newHashMap();

	private boolean firstSource;


	public ContinuityFixer() {
		pcrPackets = Maps.newHashMap();
		allPackets = Maps.newHashMap();
		ptss = Maps.newHashMap();
		lastPTSsOfPreviousSource = Maps.newHashMap();
		lastPCRsOfPreviousSource = Maps.newHashMap();
		firstPCRsOfCurrentSource = Maps.newHashMap();
		firstPTSsOfCurrentSource = Maps.newHashMap();

		lastPacketsOfPreviousSource = Maps.newHashMap();
		firstPacketsOfCurrentSource = Maps.newHashMap();
		continuityFixes = Maps.newHashMap();
		firstSource = true;
	}

	/**
	 * Signals the {@link org.taktik.mpegts.sources.ContinuityFixer} that the following
	 * packet will be from another source.
	 *
	 * Call this method after the last packet of the current source and before the first packet of the next source.
	 */
	public void nextSource() {
		firstPCRsOfCurrentSource.clear();
		lastPCRsOfPreviousSource.clear();
		firstPTSsOfCurrentSource.clear();
		lastPTSsOfPreviousSource.clear();
		firstPacketsOfCurrentSource.clear();
		lastPacketsOfPreviousSource.clear();
		for (MTSPacket mtsPacket : pcrPackets.values()) {
			lastPCRsOfPreviousSource.put(mtsPacket.getPid(), mtsPacket.getAdaptationField().getPcr().getValue());
		}
		lastPTSsOfPreviousSource.putAll(ptss);
		lastPacketsOfPreviousSource.putAll(allPackets);
		pcrPackets.clear();
		ptss.clear();
		allPackets.clear();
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
		allPackets.put(pid, tsPacket);
		if (!firstPacketsOfCurrentSource.containsKey(pid)) {
			firstPacketsOfCurrentSource.put(pid, tsPacket);
			if (!firstSource) {
				MTSPacket lastPacketOfPreviousSource = lastPacketsOfPreviousSource.get(pid);
				int continuityFix = lastPacketOfPreviousSource == null ? 0 : lastPacketOfPreviousSource.getContinuityCounter() - tsPacket.getContinuityCounter();
				if (tsPacket.isContainsPayload()) {
					continuityFix++;
				}
				continuityFixes.put(pid, continuityFix);
			}
		}
		if (!firstSource) {
			tsPacket.setContinuityCounter((tsPacket.getContinuityCounter() + continuityFixes.get(pid)) % 16);
		}
		fixPTS(tsPacket, pid);
		fixPCR(tsPacket, pid);
	}

	private void fixPCR(MTSPacket tsPacket, int pid) {
		if (tsPacket.isAdaptationFieldExist() && tsPacket.getAdaptationField() != null) {
			if (tsPacket.getAdaptationField().isPcrFlag()) {
				if (!firstPCRsOfCurrentSource.containsKey(pid)) {
					firstPCRsOfCurrentSource.put(pid, tsPacket.getAdaptationField().getPcr().getValue());
				}
				rewritePCR(tsPacket);
				pcrPackets.put(pid, tsPacket);
			}
		}
	}

	private void fixPTS(MTSPacket tsPacket, int pid) {
		// Only a packet with payload_unit_start_indicator set begins a PES. Elsewhere, 00 00 01
		// is a start code inside the elementary stream (e.g. an MPEG-2 slice), not a PES header.
		if (tsPacket.isContainsPayload() && tsPacket.isPayloadUnitStartIndicator()) {
			ByteBuffer payload = tsPacket.getPayload();
			if (payload.limit() >= PES_PTS_OFFSET + PES_TIMESTAMP_LENGTH
					&& ((payload.get(0) & 0xff) == 0) && ((payload.get(1) & 0xff) == 0) && ((payload.get(2) & 0xff) == 1)) {
				int ptsDtsFlags = (payload.get(7) >> 6) & 0x3;
				boolean hasPts = (ptsDtsFlags & 0x2) != 0;
				boolean hasDts = ptsDtsFlags == 0x3 && payload.limit() >= PES_DTS_OFFSET + PES_TIMESTAMP_LENGTH;
				if (hasPts) {
					long pts = readTimestamp(payload, PES_PTS_OFFSET);
					if (!firstPTSsOfCurrentSource.containsKey(pid)) {
						firstPTSsOfCurrentSource.put(pid, pts);
					}
					if (!firstSource) {
						// PTS and DTS share a timeline, so both move by the same amount.
						long shift = Math.round(getTimeGap(pid) / 300.0) + 100 * ((27_000_000 / 300) / 1_000);
						pts += shift;
						writeTimestamp(payload, PES_PTS_OFFSET, pts);
						if (hasDts) {
							writeTimestamp(payload, PES_DTS_OFFSET, readTimestamp(payload, PES_DTS_OFFSET) + shift);
						}
						payload.rewind();
					}

					ptss.put(pid, pts);
				}
			}
		}
	}

	/**
	 * Reads a 33-bit PES timestamp (PTS or DTS) stored in 5 bytes as
	 * {@code '00xx' [32..30] 1 | [29..15] 1 | [14..0] 1}.
	 */
	static long readTimestamp(ByteBuffer payload, int offset) {
		return ((payload.get(offset) & 0x0EL) << 29)
				| ((payload.get(offset + 1) & 0xFFL) << 22)
				| ((payload.get(offset + 2) & 0xFEL) << 14)
				| ((payload.get(offset + 3) & 0xFFL) << 7)
				| ((payload.get(offset + 4) & 0xFEL) >> 1);
	}

	/**
	 * Writes a 33-bit PES timestamp, keeping the 4-bit prefix already in the first byte
	 * ('0010' for a lone PTS, '0011' for a PTS followed by a DTS, '0001' for a DTS).
	 */
	static void writeTimestamp(ByteBuffer payload, int offset, long timestamp) {
		int prefix = payload.get(offset) & 0xF0;
		payload.put(offset, (byte) (prefix | ((timestamp >> 29) & 0x0E) | 0x1));
		payload.put(offset + 1, (byte) (timestamp >> 22));
		payload.put(offset + 2, (byte) (((timestamp >> 14) & 0xFE) | 0x1));
		payload.put(offset + 3, (byte) (timestamp >> 7));
		payload.put(offset + 4, (byte) (((timestamp << 1) & 0xFE) | 0x1));
	}

	private long getTimeGap(int pid) {
		// Try with PCR of the same PID
		Long lastPCROfPreviousSource = lastPCRsOfPreviousSource.get(pid);
		if (lastPCROfPreviousSource == null) {
			lastPCROfPreviousSource = 0l;
		}
		Long firstPCROfCurrentSource = firstPCRsOfCurrentSource.get(pid);
		if (firstPCROfCurrentSource != null) {
			return lastPCROfPreviousSource - firstPCROfCurrentSource;
		}

		// Try with any PCR
		if (!lastPCRsOfPreviousSource.isEmpty()) {
			int pcrPid = lastPCRsOfPreviousSource.keySet().iterator().next();
			lastPCROfPreviousSource = lastPCRsOfPreviousSource.get(pcrPid);
			if (lastPCROfPreviousSource == null) {
				lastPCROfPreviousSource = 0l;
			}
			firstPCROfCurrentSource = firstPCRsOfCurrentSource.get(pcrPid);
			if (firstPCROfCurrentSource != null) {
				return lastPCROfPreviousSource - firstPCROfCurrentSource;
			}
		}

		// Try with PTS of the same PID
		Long lastPTSOfPreviousSource = lastPTSsOfPreviousSource.get(pid);
		if (lastPTSOfPreviousSource == null) {
			lastPTSOfPreviousSource = 0l;
		}

		Long firstPTSofCurrentSource = firstPTSsOfCurrentSource.get(pid);
		if (firstPTSofCurrentSource != null) {
			return (lastPTSOfPreviousSource - firstPTSofCurrentSource) * 300;
		}

		// Try with any PTS
		if (!lastPTSsOfPreviousSource.isEmpty()) {
			int randomPid = lastPTSsOfPreviousSource.keySet().iterator().next();
			lastPTSOfPreviousSource = lastPTSsOfPreviousSource.get(randomPid);
			if (lastPTSOfPreviousSource == null) {
				lastPTSOfPreviousSource = 0l;
			}

			firstPTSofCurrentSource = firstPTSsOfCurrentSource.get(randomPid);
			if (firstPTSofCurrentSource != null) {
				return (lastPTSOfPreviousSource - firstPTSofCurrentSource) * 300;
			}
		}

		return 0;
	}

	private void rewritePCR(MTSPacket tsPacket) {
		if (firstSource) {
			return;
		}
		long timeGap = getTimeGap(tsPacket.getPid());
		long pcr = tsPacket.getAdaptationField().getPcr().getValue();
		long newPcr = pcr + timeGap + 100 * ((27_000_000) / 1_000);
		tsPacket.getAdaptationField().getPcr().setValue(newPcr);
	}
}
