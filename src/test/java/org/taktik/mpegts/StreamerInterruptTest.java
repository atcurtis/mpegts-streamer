package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.sinks.Discontinuity;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sources.InterruptableMTSSource;
import org.taktik.mpegts.sources.MTSSource;
import org.taktik.mpegts.sources.MTSSources;

/** An interrupt, played through the Streamer, splices in and back out like any other source change. */
public class StreamerInterruptTest {

	private static final int VIDEO = 0x100;

	private static File resource(String name) throws Exception {
		return new File(StreamerInterruptTest.class.getResource(name).toURI());
	}

	/** Collects packets, each tagged with how many discontinuities the sink had heard of by then. */
	private static final class TimelineSink implements MTSSink {
		final List<byte[]> bytes = new ArrayList<>();
		final List<Integer> timeline = new ArrayList<>();
		private int discontinuities;

		@Override
		public void discontinuity(Discontinuity discontinuity) {
			discontinuities++;
		}

		@Override
		public void send(MTSPacket packet) {
			bytes.add(TestPackets.bytes(packet));
			timeline.add(discontinuities);
		}

		@Override
		public void close() {
		}

		long pts(int pid, int timeline, boolean highest) {
			long result = highest ? Long.MIN_VALUE : Long.MAX_VALUE;
			for (int i = 0; i < bytes.size(); i++) {
				Long pts = TestPackets.readPts(bytes.get(i));
				if (pts != null && TestPackets.pid(bytes.get(i)) == pid && this.timeline.get(i) == timeline) {
					result = highest ? Math.max(result, pts) : Math.min(result, pts);
				}
			}
			return result;
		}
	}

	/** Reads the main source, queueing the interrupt once {@code at} packets have been read. */
	private static final class InterruptAt implements MTSSource {
		final MTSSource inner;
		final int at;
		InterruptableMTSSource target;
		MTSSource interrupt;
		int read;

		InterruptAt(MTSSource inner, int at) {
			this.inner = inner;
			this.at = at;
		}

		@Override
		public MTSPacket nextPacket() throws Exception {
			if (read++ == at) {
				target.enqueueInterrupt(interrupt);
			}
			return inner.nextPacket();
		}

		@Override
		public void close() throws Exception {
			inner.close();
		}
	}

	@Test
	public void theStreamerSplicesIntoAnInterruptAndBackOut() throws Exception {
		InterruptAt main = new InterruptAt(MTSSources.from(resource("/two_programs_h264_aac.ts")), 2000);
		InterruptableMTSSource source = InterruptableMTSSource.builder().source(main).build();
		main.target = source;
		main.interrupt = MTSSources.from(resource("/file_example_MP4_480_1_5MG.ts"));

		FakeOutputClock clock = new FakeOutputClock(0);
		// A buffer bigger than the whole stream, so the splices are looked ahead at whatever the threads do.
		TimelineSink sink = new TimelineSink();
		Streamer streamer = Streamer.builder().setSource(source).setSink(sink).setClock(clock)
				.setBufferSize(30_000).setTrimAudioAtSplices(true).build();
		streamer.stream();
		streamer.join();

		// Main, the interrupt, main again: the sink hears of each. Back in main, its audio starts about
		// 290 ms before the key frame it resumes at, and follows on from the interrupt's, so the video
		// gap there is about 400 ms.
		assertEquals(3, (int) sink.timeline.get(sink.timeline.size() - 1));
		for (int timeline = 1; timeline < 3; timeline++) {
			long before = sink.pts(VIDEO, timeline, true);
			long after = sink.pts(VIDEO, timeline + 1, false);
			assertTrue(before < after, "video PTS runs on from timeline " + timeline + ": " + before + " then " + after);
			assertTrue(after - before <= 54_000, "a gap of " + (after - before) / 90 + " ms after timeline " + timeline);
		}
	}
}
