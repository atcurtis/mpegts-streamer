package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.taktik.mpegts.MTSPacket;

/** The wip shortcuts on {@link ProgMTSSource.ProgMTSSourceBuilder}. */
public class ProgMTSSourceBuilderTest {

	private static File sample;
	private static long once;

	@BeforeAll
	static void countOnePass() throws Exception {
		sample = new File(ProgMTSSourceBuilderTest.class.getResource("/two_programs_h264_aac.ts").toURI());
		once = count(MTSSources.from(sample));
	}

	private static long count(MTSSource source) throws Exception {
		long n = 0;
		while (source.nextPacket() != null && n <= 20 * once + 20_000) {
			n++;
		}
		source.close();
		return n;
	}

	/** Counts the packets read from a file source. */
	private static final class Counting implements ResettableMTSSource {
		final ResettableMTSSource inner;
		final AtomicInteger reads = new AtomicInteger();

		Counting() throws Exception {
			inner = MTSSources.from(sample);
		}

		@Override
		public MTSPacket nextPacket() throws Exception {
			reads.incrementAndGet();
			return inner.nextPacket();
		}

		@Override
		public void reset() throws Exception {
			inner.reset();
		}

		@Override
		public void close() throws Exception {
			inner.close();
		}
	}

	@Test
	public void addsFilesAndUris() throws Exception {
		MTSSource source = MTSSources.program()
				.addSource(sample)
				.addSource(sample.toURI())
				.addSource("named", MTSSources.from(sample))
				.build();
		assertEquals(3 * once, count(source));
	}

	@Test
	public void thenRunRunsWhenPlaybackGetsThere() throws Exception {
		AtomicInteger ran = new AtomicInteger();
		MTSSource source = MTSSources.program()
				.addSource(sample)
				.thenRun(ran::incrementAndGet)
				.addSource(sample)
				.build();
		for (long i = 0; i < once; i++) {
			source.nextPacket();
		}
		assertEquals(0, ran.get());
		source.nextPacket();
		assertEquals(1, ran.get());
		assertEquals(once - 1, count(source));
		assertEquals(1, ran.get());
	}

	@Test
	public void thenRunRunsOnEveryPassOfALoop() throws Exception {
		AtomicInteger ran = new AtomicInteger();
		MTSSource source = MTSSources.program()
				.addSource(sample)
				.thenRun(ran::incrementAndGet)
				.loops(3)
				.build();
		assertEquals(3 * once, count(source));
		assertEquals(3, ran.get());
	}

	@Test
	public void aFailingTaskDoesNotStopPlayback() throws Exception {
		MTSSource source = MTSSources.program()
				.addSource(sample)
				.thenRun(() -> {
					throw new IllegalStateException("boom");
				})
				.addSource(sample)
				.build();
		assertEquals(2 * once, count(source));
	}

	@Test
	public void bufferReadsTheSourceAheadFromWhenTheProgrammeIsBuilt() throws Exception {
		assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
			Counting counting = new Counting();
			MTSSource source = MTSSources.program()
					.addSource(sample)
					.addSource("buffered", counting)
					.buffer(50)
					.build();
			while (counting.reads.get() < 50) {
				Thread.sleep(5);
			}
			assertEquals(2 * once, count(source));
		});
	}

	@Test
	public void aBufferedSourceCanBeLooped() throws Exception {
		assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
			Counting counting = new Counting();
			MTSSource source = MTSSources.program()
					.addSource("buffered", counting)
					.buffer(50)
					.loops(2)
					.build();
			assertEquals(2 * once, count(source));
			assertTrue(counting.reads.get() >= 2 * once);
		});
	}
}
