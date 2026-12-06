package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taktik.mpegts.sinks.hls.HLSSink;
import org.taktik.mpegts.sources.MTSSources;

/** Every variant of an HLS stream, muxed, through {@link Streamer} into a second {@link HLSSink}. */
public class HLSRoundTripTest {

	@TempDir
	Path in;

	@TempDir
	Path out;

	@Test
	public void republishesEveryVariant() throws Exception {
		URI master = HLSFixture.write(in);
		HLSSink sink = HLSFixture.sink(out);
		Streamer streamer = Streamer.builder()
				.setSource(MTSSources.hlsAllVariants(master))
				.setSink(sink)
				.setClock(new FakeOutputClock(0))
				.build();
		streamer.stream();
		streamer.join();
		sink.close();
		for (int v = 0; v < 2; v++) {
			int expected = HLSFixture.segmentFiles(in, v).size();
			assertTrue(expected >= 2, "fixture variant " + v + " has " + expected + " segments");
			assertEquals(expected, HLSFixture.segmentFiles(out, v).size(), "variant " + v);
		}
	}
}
