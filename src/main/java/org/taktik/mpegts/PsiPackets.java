package org.taktik.mpegts;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Writes PAT and PMT sections, and splits a section into TS packets. Every section written has
 * {@code current_next_indicator} 1 and is section 0 of 0.
 */
public final class PsiPackets {
	private static final int PAT_TABLE_ID = 0x00;
	private static final int PAYLOAD_SIZE = Constants.MPEGTS_PACKET_SIZE - 4;

	private PsiPackets() {
	}

	/** A whole PAT section, CRC included. {@code programs}: program_number to PMT PID, in that order. */
	public static byte[] patSection(int transportStreamId, int version, Map<Integer, Integer> programs) {
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		for (Map.Entry<Integer, Integer> program : programs.entrySet()) {
			writeShort(body, program.getKey());
			writeShort(body, 0xe000 | (program.getValue() & 0x1fff));
		}
		return section(PAT_TABLE_ID, transportStreamId, version, body.toByteArray());
	}

	/** A whole PMT section, CRC included. Descriptors and stream types are copied as given. */
	public static byte[] pmtSection(int programNumber, int version, int pcrPid,
			List<PMTSection.Descriptor> programDescriptors, List<PMTSection.PMTStream> streams) {
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		writeShort(body, 0xe000 | (pcrPid & 0x1fff));
		byte[] info = descriptors(programDescriptors);
		writeShort(body, 0xf000 | info.length);
		body.writeBytes(info);
		for (PMTSection.PMTStream stream : streams) {
			body.write(stream.getStreamTypeTag());
			writeShort(body, 0xe000 | (stream.getPid() & 0x1fff));
			byte[] es = descriptors(stream.getDescriptors());
			writeShort(body, 0xf000 | es.length);
			body.writeBytes(es);
		}
		return section(PMTSection.TABLE_ID, programNumber, version, body.toByteArray());
	}

	/**
	 * The section split into TS packets on {@code pid}: the first has payload_unit_start and
	 * pointer_field 0; payload only; continuity counters from {@code firstContinuityCounter}, mod 16;
	 * the rest of the last packet stuffed with 0xff.
	 */
	public static List<byte[]> packets(int pid, byte[] section, int firstContinuityCounter) {
		List<byte[]> packets = new ArrayList<>();
		byte[] payload = new byte[section.length + 1]; // pointer_field 0, then the section
		System.arraycopy(section, 0, payload, 1, section.length);
		for (int offset = 0, cc = firstContinuityCounter; offset < payload.length; offset += PAYLOAD_SIZE, cc++) {
			byte[] p = new byte[Constants.MPEGTS_PACKET_SIZE];
			Arrays.fill(p, (byte) 0xff);
			p[0] = Constants.TS_MARKER;
			p[1] = (byte) ((offset == 0 ? 0x40 : 0) | ((pid >> 8) & 0x1f));
			p[2] = (byte) pid;
			p[3] = (byte) (0x10 | (cc & 0x0f));
			System.arraycopy(payload, offset, p, 4, Math.min(PAYLOAD_SIZE, payload.length - offset));
			packets.add(p);
		}
		return packets;
	}

	private static byte[] section(int tableId, int tableIdExtension, int version, byte[] body) {
		int sectionLength = 5 + body.length + 4;
		byte[] s = new byte[3 + sectionLength];
		s[0] = (byte) tableId;
		s[1] = (byte) (0xb0 | ((sectionLength >> 8) & 0x0f)); // section_syntax_indicator, '0', reserved
		s[2] = (byte) sectionLength;
		s[3] = (byte) (tableIdExtension >> 8);
		s[4] = (byte) tableIdExtension;
		s[5] = (byte) (0xc1 | ((version & 0x1f) << 1)); // reserved, version, current_next_indicator 1
		s[6] = 0; // section_number
		s[7] = 0; // last_section_number
		System.arraycopy(body, 0, s, 8, body.length);
		int crc = Crc32Mpeg2.compute(s, 0, s.length - 4);
		s[s.length - 4] = (byte) (crc >>> 24);
		s[s.length - 3] = (byte) (crc >>> 16);
		s[s.length - 2] = (byte) (crc >>> 8);
		s[s.length - 1] = (byte) crc;
		return s;
	}

	private static byte[] descriptors(List<PMTSection.Descriptor> descriptors) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		for (PMTSection.Descriptor d : descriptors) {
			out.write(d.tag());
			out.write(d.data().length);
			out.writeBytes(d.data());
		}
		return out.toByteArray();
	}

	private static void writeShort(ByteArrayOutputStream out, int value) {
		out.write(value >> 8);
		out.write(value);
	}
}
