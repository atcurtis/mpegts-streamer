package org.taktik.mpegts.sinks.hls;

import java.util.Map;

import org.taktik.mpegts.Constants;
import org.taktik.mpegts.PsiPackets;

/** Builds the PAT written at the start of each segment: one TS packet listing a single program. */
final class PatPacket {
	private PatPacket() {
	}

	/**
	 * @param continuityCounter only its low 4 bits are used
	 * @return one TS packet ({@link Constants#MPEGTS_PACKET_SIZE} bytes): PID 0, payload unit start, payload only, pointer field 0, then the section
	 */
	static byte[] build(int transportStreamId, int programNumber, int pmtPid, int continuityCounter) {
		return PsiPackets.packets(0, PsiPackets.patSection(transportStreamId, 0, Map.of(programNumber, pmtPid)),
				continuityCounter).get(0);
	}
}
