package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.taktik.mpegts.TestPackets.aacTicks;
import static org.taktik.mpegts.TestPackets.adtsPes;

import java.util.List;

import org.junit.jupiter.api.Test;

public class AdtsCounterTest {

	@Test
	public void countsFramesAcrossPackets() {
		List<MTSPacket> pes = adtsPes(0x101, 90_000, 5, 167);
		AdtsCounter counter = AdtsCounter.forPesStart(pes.get(0));
		assertNotNull(counter);
		for (MTSPacket p : pes.subList(1, pes.size())) {
			assertTrue(counter.accept(p));
		}
		assertEquals(aacTicks(5), counter.ticks());
	}

	@Test
	public void notAdtsIsNull() {
		assertNull(AdtsCounter.forPesStart(TestPackets.pes(0x101, 90_000, null)));
	}

	@Test
	public void malformedHeaderIsRefused() {
		List<MTSPacket> pes = adtsPes(0x101, 90_000, 5, 167);
		AdtsCounter counter = AdtsCounter.forPesStart(pes.get(0));
		assertNotNull(counter);
		// The first packet holds 170 bytes of frames: frame 1 and 3 bytes of frame 2's header. The
		// second packet carries the header's last 4 bytes at 4..7, then the other 160 bytes of
		// frame 2, so frame 3's header, and its sync byte, start at offset 168.
		byte[] bytes = TestPackets.bytes(pes.get(1));
		bytes[168] = 0;
		assertFalse(counter.accept(new MTSPacket(java.nio.ByteBuffer.wrap(bytes))));
	}
}
