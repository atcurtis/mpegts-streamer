package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

public class PesTimestampsTest {

	/** A PES header with the given PTS_DTS_flags; timestamp fields carry the matching prefixes. */
	private static ByteBuffer pesHeader(int ptsDtsFlags) {
		byte[] b = new byte[32];
		b[2] = 1;
		b[3] = (byte) 0xE0;
		b[6] = (byte) 0x80;
		b[7] = (byte) (ptsDtsFlags << 6);
		b[9] = (byte) (ptsDtsFlags == 3 ? 0x31 : 0x21);
		b[14] = 0x11;
		return ByteBuffer.wrap(b);
	}

	/** A 188-byte TS packet on PID 256 whose payload starts with 00 00 01. */
	private static MTSPacket packet(boolean unitStart) {
		byte[] p = new byte[188];
		Arrays.fill(p, (byte) 0xff);
		p[0] = 0x47;
		p[1] = (byte) ((unitStart ? 0x40 : 0) | 0x01);
		p[2] = 0x00;
		p[3] = 0x10;
		byte[] header = pesHeader(2).array();
		System.arraycopy(header, 0, p, 4, header.length);
		return new MTSPacket(ByteBuffer.wrap(p));
	}

	@Test
	public void readsAndWritesFullRange() {
		ByteBuffer payload = pesHeader(3);
		for (long ts : new long[] {0x1_FFFF_FFFFL, 0x1_0000_0000L, 0L, 0x8000_0000L}) {
			PesTimestamps.write(payload, PesTimestamps.PTS_OFFSET, ts);
			assertEquals(ts, PesTimestamps.read(payload, PesTimestamps.PTS_OFFSET));
			assertEquals(3, (payload.get(PesTimestamps.PTS_OFFSET) >> 4) & 0xf, "prefix nibble kept");
		}
	}

	@Test
	public void shiftMovesPtsAndDts() {
		ByteBuffer payload = pesHeader(3);
		PesTimestamps.write(payload, PesTimestamps.PTS_OFFSET, 129_000);
		PesTimestamps.write(payload, PesTimestamps.DTS_OFFSET, 126_000);
		PesTimestamps.shift(payload, 2_709_000);
		assertEquals(2_838_000, PesTimestamps.read(payload, PesTimestamps.PTS_OFFSET));
		assertEquals(2_835_000, PesTimestamps.read(payload, PesTimestamps.DTS_OFFSET));
		assertEquals(3, (payload.get(PesTimestamps.PTS_OFFSET) >> 4) & 0xf);
		assertEquals(1, (payload.get(PesTimestamps.DTS_OFFSET) >> 4) & 0xf);
	}

	@Test
	public void isPesStartRejectsMidPesStartCode() {
		assertTrue(PesTimestamps.isPesStart(packet(true)));
		assertFalse(PesTimestamps.isPesStart(packet(false)));
	}
}
