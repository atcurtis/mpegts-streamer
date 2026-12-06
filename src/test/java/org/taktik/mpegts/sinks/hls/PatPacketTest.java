package org.taktik.mpegts.sinks.hls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.Crc32Mpeg2;
import org.taktik.mpegts.PATSection;

public class PatPacketTest {

	@Test
	public void buildsParsableSingleProgramPat() {
		byte[] p = PatPacket.build(1, 7, 4096, 0);
		assertEquals(188, p.length);
		assertEquals(0x47, p[0] & 0xff);
		assertEquals(0x40, p[1] & 0xff, "PUSI set, PID 0");
		assertEquals(0, p[2]);
		assertEquals(0x10, p[3] & 0xf0, "payload only");
		assertEquals(0, p[4], "pointer field");
		PATSection pat = PATSection.parsePAT(ByteBuffer.wrap(p, 5, 183).slice());
		assertEquals(org.taktik.mpegts.TestPackets.bits(4096), pat.getProgramPids());
		assertEquals(1, pat.getSpecificId());
		assertEquals(7, pat.getProgramByPID(4096).getProgramNumber());
		int sectionLength = ((p[6] & 0x0f) << 8) | (p[7] & 0xff);
		assertEquals(0, Crc32Mpeg2.compute(p, 5, 3 + sectionLength), "CRC checks out");
		for (int i = 5 + 3 + sectionLength; i < 188; i++) {
			assertEquals((byte) 0xff, p[i], "stuffing at " + i);
		}
	}

	@Test
	public void continuityCounterIsSet() {
		assertEquals(9, PatPacket.build(1, 1, 4096, 9)[3] & 0x0f);
		assertEquals(0, PatPacket.build(1, 1, 4096, 16)[3] & 0x0f);
		assertTrue((PatPacket.build(1, 1, 4096, 5)[3] & 0x10) != 0);
	}

	@Test
	public void bytesAreUnchangedByTheMoveToPsiPackets() {
		// PatPacket.build(1, 1, 0x1000, 3) as it was before it used PsiPackets: these bytes, then 0xff.
		byte[] expected = new byte[org.taktik.mpegts.Constants.MPEGTS_PACKET_SIZE];
		java.util.Arrays.fill(expected, (byte) 0xff);
		byte[] head = java.util.HexFormat.of().parseHex("474000130000b00d0001c100000001f0002ab104b2");
		System.arraycopy(head, 0, expected, 0, head.length);
		org.junit.jupiter.api.Assertions.assertArrayEquals(expected, PatPacket.build(1, 1, 0x1000, 3));
	}
}
