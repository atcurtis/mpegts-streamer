package org.taktik.mpegts;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

/** Builds synthetic 188-byte TS packets and reads PCR, PTS and DTS back from their serialized bytes. */
public final class TestPackets {

	private TestPackets() {
	}

	/** A BitSet with the given bits set, e.g. a set of PIDs. */
	public static BitSet bits(int... values) {
		BitSet bits = new BitSet();
		for (int value : values) {
			bits.set(value);
		}
		return bits;
	}

	/** A packet carrying only an adaptation field with a PCR. */
	public static MTSPacket pcr(int pid, long pcr27) {
		return pcr(pid, pcr27, false);
	}

	public static MTSPacket pcr(int pid, long pcr27, boolean discontinuityIndicator) {
		return build(pid, pcr27, discontinuityIndicator, null, null, false);
	}

	/** A packet starting a PES with the given PTS and optional DTS (90 kHz). */
	public static MTSPacket pes(int pid, long pts, Long dts) {
		return build(pid, null, false, pts, dts, false);
	}

	/** A packet with a PCR that also starts a PES. */
	public static MTSPacket pcrWithPes(int pid, long pcr27, long pts, Long dts) {
		return build(pid, pcr27, false, pts, dts, false);
	}

	/** A video packet starting a PES with {@code random_access_indicator} set: a key frame. */
	public static MTSPacket keyFrame(int pid, long pts) {
		MTSPacket packet = pcrWithPes(pid, 0, pts, null);
		byte[] p = bytes(packet);
		// Same layout as pcrWithPes, but the adaptation field carries only the flag: a 7-byte field
		// with no PCR, its remaining bytes stuffing.
		p[5] = 0x40;
		for (int i = 6; i < 12; i++) {
			p[i] = (byte) 0xff;
		}
		return new MTSPacket(ByteBuffer.wrap(p));
	}

	/** A PMT packet: unit start, pointer field 0, table_id 2, and a marker byte to tell copies apart. */
	public static MTSPacket pmt(int pid, int continuityCounter) {
		byte[] p = new byte[188];
		Arrays.fill(p, (byte) 0xff);
		p[0] = 0x47;
		p[1] = (byte) (0x40 | ((pid >> 8) & 0x1f));
		p[2] = (byte) pid;
		p[3] = (byte) (0x10 | (continuityCounter & 0x0f));
		p[4] = 0;
		p[5] = 0x02;
		p[6] = (byte) 0xb0;
		p[7] = 0x0d;
		return new MTSPacket(ByteBuffer.wrap(p));
	}

	/** Splits a section (table_id onwards, CRC appended here) into TS packets on {@code pid}: pointer_field 0, CC from 0. */
	public static List<MTSPacket> psiPackets(int pid, byte[] sectionNoCrc) {
		byte[] section = withCrc(sectionNoCrc);
		List<MTSPacket> packets = new ArrayList<>();
		int offset = 0;
		for (int cc = 0; offset < section.length; cc++) {
			byte[] p = new byte[188];
			Arrays.fill(p, (byte) 0xff);
			p[0] = 0x47;
			p[1] = (byte) ((cc == 0 ? 0x40 : 0) | ((pid >> 8) & 0x1f));
			p[2] = (byte) pid;
			p[3] = (byte) (0x10 | (cc & 0x0f));
			int start = 4;
			if (cc == 0) {
				p[4] = 0; // pointer_field
				start = 5;
			}
			int n = Math.min(188 - start, section.length - offset);
			System.arraycopy(section, offset, p, start, n);
			offset += n;
			packets.add(new MTSPacket(ByteBuffer.wrap(p)));
		}
		return packets;
	}

	public static byte[] patSection(int... programAndPmtPid) {
		int entries = programAndPmtPid.length / 2;
		int sectionLength = 5 + 4 * entries + 4;
		byte[] s = new byte[3 + sectionLength - 4];
		s[0] = 0x00;
		s[1] = (byte) (0xb0 | (sectionLength >> 8));
		s[2] = (byte) sectionLength;
		s[3] = 0x00;
		s[4] = 0x01; // transport_stream_id 1
		s[5] = (byte) 0xc1;
		for (int i = 0; i < entries; i++) {
			int o = 8 + 4 * i;
			s[o] = (byte) (programAndPmtPid[2 * i] >> 8);
			s[o + 1] = (byte) programAndPmtPid[2 * i];
			s[o + 2] = (byte) (0xe0 | (programAndPmtPid[2 * i + 1] >> 8));
			s[o + 3] = (byte) programAndPmtPid[2 * i + 1];
		}
		return s;
	}

	/** A PMT with H.264 video (PCR on it) and AAC audio, and {@code infoBytes} of program-level descriptor. */
	public static byte[] pmtSection(int programNumber, int videoPid, int audioPid, int infoBytes) {
		int programInfoLength = infoBytes == 0 ? 0 : infoBytes + 2;
		int sectionLength = 9 + programInfoLength + 2 * 5 + 4;
		byte[] s = new byte[3 + sectionLength - 4];
		s[0] = 0x02;
		s[1] = (byte) (0xb0 | (sectionLength >> 8));
		s[2] = (byte) sectionLength;
		s[3] = (byte) (programNumber >> 8);
		s[4] = (byte) programNumber;
		s[5] = (byte) 0xc1;
		s[8] = (byte) (0xe0 | (videoPid >> 8));
		s[9] = (byte) videoPid;
		s[10] = (byte) (0xf0 | (programInfoLength >> 8));
		s[11] = (byte) programInfoLength;
		int o = 12;
		if (infoBytes > 0) {
			s[o] = (byte) 0xc0; // a private descriptor, to make the section long
			s[o + 1] = (byte) infoBytes;
			Arrays.fill(s, o + 2, o + 2 + infoBytes, (byte) 0x5a);
			o += programInfoLength;
		}
		int[][] streams = {{0x1b, videoPid}, {0x0f, audioPid}};
		for (int[] stream : streams) {
			s[o] = (byte) stream[0];
			s[o + 1] = (byte) (0xe0 | (stream[1] >> 8));
			s[o + 2] = (byte) stream[1];
			s[o + 3] = (byte) 0xf0;
			s[o + 4] = 0;
			o += 5;
		}
		return s;
	}

	/** The section with its CRC-32/MPEG-2 appended. */
	public static byte[] withCrc(byte[] sectionNoCrc) {
		byte[] section = Arrays.copyOf(sectionNoCrc, sectionNoCrc.length + 4);
		int crc = crc32Mpeg2(sectionNoCrc);
		section[section.length - 4] = (byte) (crc >>> 24);
		section[section.length - 3] = (byte) (crc >>> 16);
		section[section.length - 2] = (byte) (crc >>> 8);
		section[section.length - 1] = (byte) crc;
		return section;
	}

	/** CRC-32/MPEG-2, bit by bit: independent of the table-driven one under test. */
	private static int crc32Mpeg2(byte[] data) {
		int crc = 0xffffffff;
		for (byte b : data) {
			crc ^= (b & 0xff) << 24;
			for (int i = 0; i < 8; i++) {
				crc = (crc & 0x80000000) != 0 ? (crc << 1) ^ 0x04c11db7 : crc << 1;
			}
		}
		return crc;
	}

	/** A packet continuing a PES: no PCR, no unit start. */
	public static MTSPacket payload(int pid) {
		return build(pid, null, false, null, null, true);
	}

	private static MTSPacket build(int pid, Long pcr27, boolean discontinuity, Long pts, Long dts, boolean continuation) {
		byte[] p = new byte[188];
		Arrays.fill(p, (byte) 0xff);
		p[0] = 0x47;
		boolean pes = pts != null;
		boolean hasPayload = pes || continuation;
		p[1] = (byte) ((pes ? 0x40 : 0) | ((pid >> 8) & 0x1f));
		p[2] = (byte) pid;
		int afc = (pcr27 != null ? 2 : 0) | (hasPayload ? 1 : 0);
		p[3] = (byte) (afc << 4);
		int o = 4;
		if (pcr27 != null) {
			p[4] = (byte) (hasPayload ? 7 : 183);
			p[5] = (byte) ((discontinuity ? 0x80 : 0) | 0x10);
			long base = pcr27 / 300;
			int ext = (int) (pcr27 % 300);
			p[6] = (byte) (base >> 25);
			p[7] = (byte) (base >> 17);
			p[8] = (byte) (base >> 9);
			p[9] = (byte) (base >> 1);
			p[10] = (byte) (((base & 1) << 7) | 0x7e | (ext >> 8));
			p[11] = (byte) ext;
			o = hasPayload ? 12 : 188;
		}
		if (pes) {
			p[o] = 0;
			p[o + 1] = 0;
			p[o + 2] = 1;
			p[o + 3] = (byte) 0xe0;
			p[o + 4] = 0;
			p[o + 5] = 0;
			p[o + 6] = (byte) 0x80;
			p[o + 7] = (byte) (dts != null ? 0xc0 : 0x80);
			p[o + 8] = (byte) (dts != null ? 10 : 5);
			writeTs(p, o + 9, dts != null ? 0x3 : 0x2, pts);
			if (dts != null) {
				writeTs(p, o + 14, 0x1, dts);
			}
		}
		return new MTSPacket(ByteBuffer.wrap(p));
	}

	private static void writeTs(byte[] p, int o, int prefix, long ts) {
		p[o] = (byte) ((prefix << 4) | ((ts >> 29) & 0x0e) | 1);
		p[o + 1] = (byte) (ts >> 22);
		p[o + 2] = (byte) (((ts >> 14) & 0xfe) | 1);
		p[o + 3] = (byte) (ts >> 7);
		p[o + 4] = (byte) (((ts << 1) & 0xfe) | 1);
	}

	/** The packet as it would be sent. */
	public static byte[] bytes(MTSPacket packet) {
		byte[] b = new byte[188];
		packet.getBuffer().duplicate().rewind().get(b);
		return b;
	}

	public static Long readPcr(MTSPacket packet) {
		return readPcr(bytes(packet));
	}

	public static Long readPcr(byte[] p) {
		int afc = (p[3] >> 4) & 3;
		if ((afc & 2) == 0 || (p[4] & 0xff) == 0 || (p[5] & 0x10) == 0) {
			return null;
		}
		long base = ((p[6] & 0xffL) << 25) | ((p[7] & 0xffL) << 17) | ((p[8] & 0xffL) << 9)
				| ((p[9] & 0xffL) << 1) | ((p[10] & 0x80L) >> 7);
		long ext = ((p[10] & 1L) << 8) | (p[11] & 0xffL);
		return base * 300 + ext;
	}

	public static Long readPts(MTSPacket packet) {
		return readPts(bytes(packet));
	}

	public static Long readPts(byte[] p) {
		int o = pesOffset(p);
		return o < 0 || ((p[o + 7] >> 6) & 2) == 0 ? null : readTs(p, o + 9);
	}

	public static Long readDts(MTSPacket packet) {
		return readDts(bytes(packet));
	}

	public static Long readDts(byte[] p) {
		int o = pesOffset(p);
		return o < 0 || ((p[o + 7] >> 6) & 3) != 3 ? null : readTs(p, o + 14);
	}

	public static int pid(byte[] p) {
		return ((p[1] & 0x1f) << 8) | (p[2] & 0xff);
	}

	private static int pesOffset(byte[] p) {
		int afc = (p[3] >> 4) & 3;
		if ((p[1] & 0x40) == 0 || (afc & 1) == 0) {
			return -1;
		}
		int o = (afc & 2) != 0 ? 5 + (p[4] & 0xff) : 4;
		if (o + 19 > 188 || p[o] != 0 || p[o + 1] != 0 || p[o + 2] != 1) {
			return -1;
		}
		return o;
	}

	private static long readTs(byte[] p, int o) {
		return ((p[o] & 0x0eL) << 29) | ((p[o + 1] & 0xffL) << 22) | ((p[o + 2] & 0xfeL) << 14)
				| ((p[o + 3] & 0xffL) << 7) | ((p[o + 4] & 0xfeL) >> 1);
	}

	/** AAC frames of 1024 samples at 44.1 kHz. */
	public static long aacTicks(int frames) {
		return frames * 1024L * 27_000_000L / 44_100;
	}

	/**
	 * An audio PES of ADTS frames (44.1 kHz, one raw data block each) of {@code frameBytes} bytes,
	 * split into TS packets. With 167-byte frames the second frame's header straddles two packets.
	 */
	public static List<MTSPacket> adtsPes(int pid, long pts, int frames, int frameBytes) {
		java.io.ByteArrayOutputStream pes = new java.io.ByteArrayOutputStream();
		byte[] header = {0, 0, 1, (byte) 0xc0, 0, 0, (byte) 0x80, (byte) 0x80, 5, 0, 0, 0, 0, 0};
		header[9] = (byte) (0x21 | ((pts >> 29) & 0x0e));
		header[10] = (byte) (pts >> 22);
		header[11] = (byte) (((pts >> 14) & 0xfe) | 1);
		header[12] = (byte) (pts >> 7);
		header[13] = (byte) (((pts << 1) & 0xfe) | 1);
		pes.writeBytes(header);
		for (int f = 0; f < frames; f++) {
			byte[] frame = new byte[frameBytes];
			frame[0] = (byte) 0xff;
			frame[1] = (byte) 0xf1; // MPEG-4, layer 0, no CRC
			frame[2] = (byte) (0x40 | (4 << 2)); // AAC LC, 44.1 kHz
			frame[3] = (byte) (0x80 | ((frameBytes >> 11) & 3)); // 2 channels
			frame[4] = (byte) (frameBytes >> 3);
			frame[5] = (byte) (((frameBytes & 7) << 5) | 0x1f);
			frame[6] = (byte) 0xfc; // one raw data block
			pes.writeBytes(frame);
		}
		byte[] bytes = pes.toByteArray();
		List<MTSPacket> packets = new java.util.ArrayList<>();
		for (int o = 0; o < bytes.length; o += 184) {
			int n = Math.min(184, bytes.length - o);
			byte[] p = new byte[188];
			java.util.Arrays.fill(p, (byte) 0xff);
			p[0] = 0x47;
			p[1] = (byte) ((o == 0 ? 0x40 : 0) | ((pid >> 8) & 0x1f));
			p[2] = (byte) pid;
			int start = 4;
			if (n < 184) {
				p[3] = 0x30;
				p[4] = (byte) (183 - n);
				if (183 - n > 0) {
					p[5] = 0;
				}
				start = 188 - n;
			} else {
				p[3] = 0x10;
			}
			System.arraycopy(bytes, o, p, start, n);
			packets.add(new MTSPacket(java.nio.ByteBuffer.wrap(p)));
		}
		return packets;
	}
}
