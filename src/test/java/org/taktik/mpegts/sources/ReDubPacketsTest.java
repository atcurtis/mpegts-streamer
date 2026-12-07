package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.TestPackets;

public class ReDubPacketsTest {

	@Test
	public void audioCopyRewritesPidCcAndTimestamps() {
		MTSPacket in = TestPackets.pes(0x101, 90_000, 89_000L);
		byte[] before = TestPackets.bytes(in);
		MTSPacket out = ReDubPackets.audioCopy(in, 0x1E00, 5, 9_000);
		byte[] b = TestPackets.bytes(out);
		assertEquals(0x1E00, TestPackets.pid(b));
		assertEquals(5, b[3] & 0x0f);
		assertEquals(Long.valueOf(99_000), TestPackets.readPts(b));
		assertEquals(Long.valueOf(98_000), TestPackets.readDts(b));
		assertArrayEquals(before, TestPackets.bytes(in));
	}

	@Test
	public void audioCopyWrapsAt33Bits() {
		MTSPacket in = TestPackets.pes(0x101, (1L << 33) - 100, null);
		MTSPacket out = ReDubPackets.audioCopy(in, 0x1E00, 0, 200);
		assertEquals(Long.valueOf(100), TestPackets.readPts(out));
	}

	@Test
	public void audioCopyRemovesThePcr() {
		MTSPacket in = TestPackets.pcrWithPes(0x101, 27_000_000, 90_000, null);
		MTSPacket out = ReDubPackets.audioCopy(in, 0x1E00, 1, 10);
		byte[] b = TestPackets.bytes(out);
		assertEquals(7, b[4] & 0xff);
		assertEquals(0, b[5] & 0x10);
		assertEquals(Long.valueOf(90_010), TestPackets.readPts(b));
		assertNull(TestPackets.readPcr(b));
		assertNull(TestPackets.readPcr(out));
		for (int i = 6; i < 12; i++) {
			assertEquals((byte) 0xff, b[i]);
		}
		assertFalse(out.getAdaptationField().isPcrFlag());
	}

	/**
	 * An adaptation field whose length can't hold the PCR its flag announces, or runs past the packet:
	 * where the payload starts is unknown, so no copy is made.
	 */
	@Test
	public void audioCopyRefusesAMalformedAdaptationField() {
		for (int length : new int[] {1, 6, 184, 255}) {
			byte[] b = TestPackets.bytes(TestPackets.pcrWithPes(0x101, 27_000_000, 90_000, null));
			b[4] = (byte) length;
			MTSPacket in = new MTSPacket(java.nio.ByteBuffer.wrap(b));
			assertNull(ReDubPackets.audioCopy(in, 0x1E00, 1, 10), "adaptation_field_length " + length);
			assertArrayEquals(b, TestPackets.bytes(in));
		}
		byte[] noPcr = TestPackets.bytes(TestPackets.pes(0x101, 90_000, null));
		noPcr[3] = (byte) ((noPcr[3] & 0xcf) | 0x30); // an adaptation field, then the payload
		noPcr[4] = (byte) 200;
		noPcr[5] = 0;
		assertNull(ReDubPackets.audioCopy(new MTSPacket(java.nio.ByteBuffer.wrap(noPcr)), 0x1E00, 1, 10));
	}

	@Test
	public void audioCopyIsNeverASourceStart() {
		MTSPacket in = TestPackets.pes(0x101, 90_000, null);
		in.setSourceStart(true);
		assertFalse(ReDubPackets.audioCopy(in, 0x1E00, 0, 0).isSourceStart());
	}

	@Test
	public void copiesAreIndependent() {
		MTSPacket in = TestPackets.pes(0x101, 90_000, 89_000L);
		byte[] before = TestPackets.bytes(in);
		MTSPacket a = ReDubPackets.audioCopy(in, 0x1E00, 1, 1_000);
		MTSPacket b = ReDubPackets.audioCopy(in, 0x1E01, 2, 2_000);
		assertEquals(0x1E00, a.getPid());
		assertEquals(1, a.getContinuityCounter());
		assertEquals(Long.valueOf(91_000), TestPackets.readPts(a));
		assertEquals(0x1E01, b.getPid());
		assertEquals(2, b.getContinuityCounter());
		assertEquals(Long.valueOf(92_000), TestPackets.readPts(b));
		assertArrayEquals(before, TestPackets.bytes(in));
	}

	@Test
	public void pcrOnlyCarriesThePcr() {
		MTSPacket in = TestPackets.pcrWithPes(0x101, 27_000_000, 90_000, null);
		in.getAdaptationField().setDiscontinuityIndicator(true);
		MTSPacket out = ReDubPackets.pcrOnly(in, 3);
		byte[] b = TestPackets.bytes(out);
		assertEquals(2, (b[3] >> 4) & 3);
		assertEquals(183, b[4] & 0xff);
		assertEquals(Long.valueOf(27_000_000), TestPackets.readPcr(b));
		assertTrue((b[5] & 0x80) != 0);
		assertEquals(0x101, TestPackets.pid(b));
		assertEquals(3, b[3] & 0x0f);
		assertEquals(0, b[1] & 0x40);
		assertFalse(out.isContainsPayload());
		assertTrue(out.getAdaptationField().isDiscontinuityIndicator());
	}
}
