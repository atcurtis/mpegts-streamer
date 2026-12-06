package org.taktik.mpegts.sinks.hls;

import java.util.Arrays;

import org.taktik.mpegts.Constants;
import org.taktik.mpegts.Crc32Mpeg2;

/** Builds the PAT written at the start of each segment: one TS packet listing a single program. */
final class PatPacket {
	private PatPacket() {
	}

	/**
	 * @param continuityCounter only its low 4 bits are used
	 * @return one TS packet ({@link Constants#MPEGTS_PACKET_SIZE} bytes): PID 0, payload unit start, payload only, pointer field 0, then the section
	 */
	static byte[] build(int transportStreamId, int programNumber, int pmtPid, int continuityCounter) {
		byte[] p = new byte[Constants.MPEGTS_PACKET_SIZE];
		Arrays.fill(p, (byte) 0xff);
		p[0] = Constants.TS_MARKER;
		p[1] = 0x40;
		p[2] = 0x00;
		p[3] = (byte) (0x10 | (continuityCounter & 0x0f));
		p[4] = 0; // pointer_field
		int s = 5;
		int sectionLength = 5 + 4 + 4; // header after section_length, one program, CRC
		p[s] = 0x00; // table_id
		p[s + 1] = (byte) (0xb0 | (sectionLength >> 8)); // section_syntax_indicator, '0', reserved
		p[s + 2] = (byte) sectionLength;
		p[s + 3] = (byte) (transportStreamId >> 8);
		p[s + 4] = (byte) transportStreamId;
		p[s + 5] = (byte) 0xc1; // reserved, version 0, current_next_indicator 1
		p[s + 6] = 0; // section_number
		p[s + 7] = 0; // last_section_number
		p[s + 8] = (byte) (programNumber >> 8);
		p[s + 9] = (byte) programNumber;
		p[s + 10] = (byte) (0xe0 | ((pmtPid >> 8) & 0x1f));
		p[s + 11] = (byte) pmtPid;
		int crc = Crc32Mpeg2.compute(p, s, 12);
		p[s + 12] = (byte) (crc >>> 24);
		p[s + 13] = (byte) (crc >>> 16);
		p[s + 14] = (byte) (crc >>> 8);
		p[s + 15] = (byte) crc;
		return p;
	}
}
