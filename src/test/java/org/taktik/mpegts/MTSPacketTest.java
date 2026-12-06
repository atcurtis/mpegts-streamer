package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

public class MTSPacketTest {

	@Test
	public void pcrSetValueKeepsExtensionAboveIntRange() {
		byte[] p = new byte[188];
		Arrays.fill(p, (byte) 0xff);
		p[0] = 0x47;
		p[1] = 0x01;
		p[2] = 0x00;
		p[3] = 0x20; // adaptation field only
		p[4] = (byte) 183;
		p[5] = 0x10; // PCR flag
		Arrays.fill(p, 6, 12, (byte) 0);
		MTSPacket packet = new MTSPacket(ByteBuffer.wrap(p));

		long value = 27_000_000L * 3600 + 123;
		packet.getAdaptationField().getPcr().setValue(value);
		assertEquals(value, packet.getAdaptationField().getPcr().getValue());
	}
}
