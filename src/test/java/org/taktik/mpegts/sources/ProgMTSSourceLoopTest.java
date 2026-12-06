package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.taktik.mpegts.MTSPacket;

/** {@code loops(n)} plays the looped section n times in all, as {@code MultiMTSSource.loops} does. */
public class ProgMTSSourceLoopTest {

	private static File sample;
	private static long once;

	@BeforeAll
	static void countOnePass() throws Exception {
		sample = new File(ProgMTSSourceLoopTest.class.getResource("/file_example_MP4_480_1_5MG.ts").toURI());
		once = count(MTSSources.from(sample));
	}

	private static long count(MTSSource source) throws Exception {
		long n = 0;
		MTSPacket packet;
		// A cap, so a loop that never ends fails rather than hangs.
		while ((packet = source.nextPacket()) != null && n <= 20 * once + 20_000) {
			n++;
		}
		source.close();
		return n;
	}

	@Test
	public void loopsPlaysTheSourceThatManyTimes() throws Exception {
		assertEquals(3 * once, count(ProgMTSSource.builder().addSource(MTSSources.from(sample)).loops(3).build()));
	}

	@Test
	public void loopsOfOnePlaysOnce() throws Exception {
		assertEquals(once, count(ProgMTSSource.builder().addSource(MTSSources.from(sample)).loops(1).build()));
	}

	@Test
	public void loopsCoverEverySourceSinceTheMark() throws Exception {
		MTSSource source = ProgMTSSource.builder()
				.addSource(MTSSources.from(sample))
				.mark("body")
				.addSource(MTSSources.from(sample))
				.addSource(MTSSources.from(sample))
				.loops("body", 2)
				.build();
		assertEquals(once + 2 * 2 * once, count(source));
	}

	@Test
	public void innerLoopCountsAfreshOnEachOuterPass() throws Exception {
		MTSSource source = ProgMTSSource.builder()
				.mark("outer")
				.addSource(MTSSources.from(sample))
				.mark("inner")
				.addSource(MTSSources.from(sample))
				.loops("inner", 2)
				.addSource(MTSSources.from(sample))
				.loops("outer", 2)
				.build();
		// Each outer pass: 1 + 2 + 1.
		assertEquals(2 * 4 * once, count(source));
	}
}
