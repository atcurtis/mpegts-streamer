package org.taktik.mpegts.sinks.hls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.TestPackets;
import org.taktik.mpegts.sources.MTSSource;
import org.taktik.mpegts.sources.MTSSources;

public class RandomAccessKeyFrameDetectorTest {

	private final KeyFrameDetector detector = new RandomAccessKeyFrameDetector();

	@Test
	public void flagsKeyFramesInSample() throws Exception {
		MTSSource source = MTSSources.from(new File(getClass().getResource("/file_example_MP4_480_1_5MG.ts").toURI()));
		int keyFrames = 0;
		try {
			MTSPacket packet;
			while ((packet = source.nextPacket()) != null) {
				if (packet.getPid() == 256 && detector.isKeyFrameStart(packet)) {
					keyFrames++;
				}
			}
		} finally {
			source.close();
		}
		assertEquals(76, keyFrames);
	}

	@Test
	public void ignoresPacketsWithoutFlag() {
		assertFalse(detector.isKeyFrameStart(TestPackets.pes(256, 0, null)), "PES start without the flag");
		assertFalse(detector.isKeyFrameStart(TestPackets.pcrWithPes(256, 0, 0, null)), "adaptation field without the flag");
		assertFalse(detector.isKeyFrameStart(TestPackets.payload(256)), "continuation");
	}

	@Test
	public void flagsPesStartWithRandomAccess() {
		MTSPacket packet = TestPackets.pcrWithPes(256, 0, 0, null);
		packet.getAdaptationField().setRandomAccessIndicator(true);
		assertTrue(detector.isKeyFrameStart(packet));
	}
}
