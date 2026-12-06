package org.taktik.mpegts.sources;

import java.nio.ByteBuffer;
import java.util.Arrays;

import org.taktik.mpegts.Constants;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PesTimestamps;

/** Packet-level rewriting for {@link ReDubSource}: audio copies on new PIDs, and PCR-only packets. */
final class ReDubPackets {
	private static final long TS_MASK = (1L << 33) - 1;
	/** Offset of the adaptation field's flags byte; its length byte is at 4. */
	private static final int FLAGS = 5;
	private static final int PCR_FLAG = 0x10;
	private static final int PCR_LENGTH = 6;

	private ReDubPackets() {
	}

	/**
	 * A new packet: a copy of an audio packet on {@code pid} with continuity counter {@code cc}, its
	 * PTS and DTS shifted by {@code shift90k} (mod 2^33), its PCR removed, and not a source start.
	 * The input is not changed. Null if its adaptation field is malformed (too short for the PCR its
	 * flag announces, or running past the packet): where its payload starts can't be known.
	 */
	static MTSPacket audioCopy(MTSPacket in, int pid, int cc, long shift90k) {
		byte[] p = bytes(in);
		p[1] = (byte) ((p[1] & 0xe0) | ((pid >> 8) & 0x1f));
		p[2] = (byte) pid;
		p[3] = (byte) ((p[3] & 0xf0) | (cc & 0x0f));
		if (!removePcr(p)) {
			return null;
		}
		MTSPacket out = new MTSPacket(ByteBuffer.wrap(p));
		if (PesTimestamps.isPesStart(out)) {
			ByteBuffer payload = out.getPayload();
			long shift = shift90k & TS_MASK;
			if (PesTimestamps.hasPts(payload)) {
				PesTimestamps.write(payload, PesTimestamps.PTS_OFFSET,
						(PesTimestamps.read(payload, PesTimestamps.PTS_OFFSET) + shift) & TS_MASK);
				if (PesTimestamps.hasDts(payload)) {
					PesTimestamps.write(payload, PesTimestamps.DTS_OFFSET,
							(PesTimestamps.read(payload, PesTimestamps.DTS_OFFSET) + shift) & TS_MASK);
				}
			}
		}
		return out;
	}

	/**
	 * An adaptation-field-only packet carrying {@code in}'s PCR and discontinuity_indicator, on the
	 * same PID, with continuity counter {@code cc}. {@code in} must have a PCR.
	 */
	static MTSPacket pcrOnly(MTSPacket in, int cc) {
		byte[] src = bytes(in);
		boolean discontinuity = in.getAdaptationField() != null && in.getAdaptationField().isDiscontinuityIndicator();
		byte[] p = new byte[Constants.MPEGTS_PACKET_SIZE];
		Arrays.fill(p, (byte) 0xff);
		p[0] = Constants.TS_MARKER;
		p[1] = (byte) ((src[1] & 0x20) | ((in.getPid() >> 8) & 0x1f)); // no unit start; keep transport_priority
		p[2] = (byte) in.getPid();
		p[3] = (byte) (0x20 | (cc & 0x0f));
		p[4] = (byte) 183;
		p[FLAGS] = (byte) ((discontinuity ? 0x80 : 0) | PCR_FLAG);
		System.arraycopy(src, FLAGS + 1, p, FLAGS + 1, PCR_LENGTH);
		return new MTSPacket(ByteBuffer.wrap(p));
	}

	private static byte[] bytes(MTSPacket packet) {
		byte[] b = new byte[Constants.MPEGTS_PACKET_SIZE];
		packet.getBuffer().duplicate().rewind().get(b);
		return b;
	}

	/**
	 * Clears the PCR flag and removes the PCR bytes in place, keeping the adaptation field's length:
	 * the later fields move up and the freed bytes become 0xff stuffing. False, with nothing changed,
	 * if the adaptation field is malformed.
	 */
	private static boolean removePcr(byte[] p) {
		int afc = (p[3] >> 4) & 3;
		int length = p[4] & 0xff;
		if ((afc & 2) == 0 || length == 0) {
			return true;
		}
		if (FLAGS + length > Constants.MPEGTS_PACKET_SIZE) {
			return false;
		}
		if ((p[FLAGS] & PCR_FLAG) == 0) {
			return true;
		}
		if (length < 1 + PCR_LENGTH) {
			return false;
		}
		int end = FLAGS + length; // one past the field
		int pcrStart = FLAGS + 1;
		System.arraycopy(p, pcrStart + PCR_LENGTH, p, pcrStart, end - pcrStart - PCR_LENGTH);
		Arrays.fill(p, end - PCR_LENGTH, end, (byte) 0xff);
		p[FLAGS] &= ~PCR_FLAG;
		return true;
	}
}
