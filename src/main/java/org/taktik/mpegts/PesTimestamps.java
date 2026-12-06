package org.taktik.mpegts;

import java.nio.ByteBuffer;

/**
 * Reads and writes the 33-bit PTS and DTS fields of a PES packet header.
 */
public final class PesTimestamps {
	/** Byte offset of the PTS field in a PES header. */
	public static final int PTS_OFFSET = 9;
	/** Byte offset of the DTS field in a PES header. */
	public static final int DTS_OFFSET = 14;
	/** Length in bytes of a PTS or DTS field. */
	public static final int LENGTH = 5;

	private PesTimestamps() {
	}

	/**
	 * Returns true if the packet starts a PES: payload_unit_start_indicator is set, and the
	 * payload is long enough to hold a PTS and starts with the 00 00 01 start code prefix.
	 */
	public static boolean isPesStart(MTSPacket packet) {
		if (!packet.isContainsPayload() || !packet.isPayloadUnitStartIndicator()) {
			return false;
		}
		ByteBuffer payload = packet.getPayload();
		return payload != null && payload.limit() >= PTS_OFFSET + LENGTH
				&& payload.get(0) == 0 && payload.get(1) == 0 && payload.get(2) == 1;
	}

	/**
	 * Returns true if the PES header has the optional fields that may hold a PTS and DTS.
	 * Some stream types (program_stream_map, padding, private_stream_2, ECM, EMM, DSM-CC,
	 * H.222.1 type E, program_stream_directory) have none: their bytes after the length are data.
	 */
	public static boolean hasHeaderFields(ByteBuffer payload) {
		int streamId = payload.get(3) & 0xff;
		return switch (streamId) {
			case 0xBC, 0xBE, 0xBF, 0xF0, 0xF1, 0xF2, 0xF8, 0xFF -> false;
			default -> true;
		};
	}

	/** Returns true if the PES header carries a PTS. */
	public static boolean hasPts(ByteBuffer payload) {
		return hasHeaderFields(payload) && (ptsDtsFlags(payload) & 0x2) != 0;
	}

	/** Returns the PES header's PTS_DTS_flags: 2 for a PTS only, 3 for a PTS and a DTS. */
	public static int ptsDtsFlags(ByteBuffer payload) {
		return (payload.get(7) >> 6) & 0x3;
	}

	/** Returns true if the PES header carries a DTS that fits in the payload. */
	public static boolean hasDts(ByteBuffer payload) {
		return hasHeaderFields(payload) && ptsDtsFlags(payload) == 0x3 && payload.limit() >= DTS_OFFSET + LENGTH;
	}

	/**
	 * Reads a 33-bit PES timestamp (PTS or DTS) stored in 5 bytes as
	 * {@code '00xx' [32..30] 1 | [29..15] 1 | [14..0] 1}.
	 */
	public static long read(ByteBuffer payload, int offset) {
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
	public static void write(ByteBuffer payload, int offset, long timestamp) {
		int prefix = payload.get(offset) & 0xF0;
		payload.put(offset, (byte) (prefix | ((timestamp >> 29) & 0x0E) | 0x1));
		payload.put(offset + 1, (byte) (timestamp >> 22));
		payload.put(offset + 2, (byte) (((timestamp >> 14) & 0xFE) | 0x1));
		payload.put(offset + 3, (byte) (timestamp >> 7));
		payload.put(offset + 4, (byte) (((timestamp << 1) & 0xFE) | 0x1));
	}

	/** Adds {@code delta90k} to the PTS, and to the DTS if there is one. */
	public static void shift(ByteBuffer payload, long delta90k) {
		write(payload, PTS_OFFSET, read(payload, PTS_OFFSET) + delta90k);
		if (hasDts(payload)) {
			write(payload, DTS_OFFSET, read(payload, DTS_OFFSET) + delta90k);
		}
	}
}
