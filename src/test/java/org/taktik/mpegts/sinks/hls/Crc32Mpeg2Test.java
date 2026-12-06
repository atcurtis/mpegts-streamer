package org.taktik.mpegts.sinks.hls;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.nio.ByteBuffer;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.TestPackets;
import org.taktik.mpegts.sources.MTSSource;
import org.taktik.mpegts.sources.MTSSources;

public class Crc32Mpeg2Test {

	/** The first PAT packet of the sample file. */
	static byte[] samplePat() throws Exception {
		MTSSource source = MTSSources.from(new File(Crc32Mpeg2Test.class.getResource("/file_example_MP4_480_1_5MG.ts").toURI()));
		try {
			MTSPacket packet;
			while ((packet = source.nextPacket()) != null) {
				if (packet.getPid() == 0) {
					return TestPackets.bytes(packet);
				}
			}
		} finally {
			source.close();
		}
		throw new AssertionError("no PAT in sample");
	}

	@Test
	public void matchesPatInSampleFile() throws Exception {
		byte[] p = samplePat();
		int start = 5 + (p[4] & 0xff); // after the pointer field
		int sectionLength = ((p[start + 1] & 0x0f) << 8) | (p[start + 2] & 0xff);
		int crcAt = start + 3 + sectionLength - 4;
		int expected = ByteBuffer.wrap(p, crcAt, 4).getInt();
		assertEquals(expected, Crc32Mpeg2.compute(p, start, crcAt - start));
	}

	@Test
	public void crcOfSectionIncludingCrcIsZero() throws Exception {
		byte[] p = samplePat();
		int start = 5 + (p[4] & 0xff);
		int sectionLength = ((p[start + 1] & 0x0f) << 8) | (p[start + 2] & 0xff);
		assertEquals(0, Crc32Mpeg2.compute(p, start, 3 + sectionLength));
	}
}
