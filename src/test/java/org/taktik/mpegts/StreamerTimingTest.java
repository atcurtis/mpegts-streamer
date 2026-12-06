package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.sinks.Discontinuity;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sources.MTSSource;
import org.taktik.mpegts.sources.MTSSources;
import org.taktik.mpegts.sources.ProgMTSSource;

/** Runs {@link Streamer} on a fake clock and checks the timestamps it sends against that clock. */
public class StreamerTimingTest {

	private static final int PACKETS_PER_COPY = 16216;
	private static final int GAP_FROM = 4000;
	private static final int GAP_TO = 4100;

	/** A packet as sent, with the output clock (27 MHz ticks) at the moment it was sent. */
	private record Sent(long ticks, byte[] bytes, Long sourcePcr) {
	}

	/** Wraps a source: skips some packets, can corrupt the first, and records each packet's source PCR. */
	private static final class TestSource implements MTSSource {
		private final MTSSource inner;

		MTSSource inner() {
			return inner;
		}
		private final IntPredicate skip;
		private final boolean corruptFirstPat;
		private final java.util.function.ObjIntConsumer<MTSPacket> tamper;
		final List<Long> sourcePcrs = new ArrayList<>();
		private int index;

		TestSource(MTSSource inner, IntPredicate skip, boolean corruptFirstPat) {
			this(inner, skip, corruptFirstPat, (p, i) -> { });
		}

		TestSource(MTSSource inner, IntPredicate skip, boolean corruptFirstPat, java.util.function.ObjIntConsumer<MTSPacket> tamper) {
			this.inner = inner;
			this.skip = skip;
			this.corruptFirstPat = corruptFirstPat;
			this.tamper = tamper;
		}

		@Override
		public MTSPacket nextPacket() throws Exception {
			MTSPacket packet;
			do {
				packet = inner.nextPacket();
			} while (packet != null && skip.test(index++));
			if (packet == null) {
				return null;
			}
			if (corruptFirstPat && sourcePcrs.isEmpty() && packet.getPid() == 0) {
				// pointer_field 0, table_id 0, then a section_length of 0, which is invalid.
				packet.getPayload().put(2, (byte) 0xb0).put(3, (byte) 0x00);
			}
			tamper.accept(packet, sourcePcrs.size());
			sourcePcrs.add(TestPackets.readPcr(packet));
			return packet;
		}

		@Override
		public void close() throws Exception {
			inner.close();
		}
	}

	private static final class CollectingSink implements MTSSink {
		private final FakeOutputClock clock;
		final List<byte[]> bytes = new ArrayList<>();
		final List<Long> ticks = new ArrayList<>();

		CollectingSink(FakeOutputClock clock) {
			this.clock = clock;
		}

		@Override
		public void send(MTSPacket packet) {
			ticks.add(clock.nanoTime() * 27 / 1000);
			bytes.add(TestPackets.bytes(packet));
		}

		@Override
		public void close() {
		}
	}

	private File sample() throws Exception {
		return new File(getClass().getResource("/file_example_MP4_480_1_5MG.ts").toURI());
	}

	private List<Sent> run(TestSource source, Duration threshold) throws Exception {
		return run(source, threshold, null);
	}

	private List<Sent> run(TestSource source, Duration threshold, Duration maxLead) throws Exception {
		FakeOutputClock clock = new FakeOutputClock(0);
		CollectingSink sink = new CollectingSink(clock);
		Streamer.StreamerBuilder builder = Streamer.builder().setSource(source).setSink(sink).setClock(clock);
		if (threshold != null) {
			builder.setDiscontinuityThreshold(threshold);
		}
		if (maxLead != null) {
			builder.setMaxTimestampLead(maxLead);
		}
		Streamer streamer = builder.build();
		streamer.stream();
		streamer.join();
		assertEquals(source.sourcePcrs.size(), sink.bytes.size(), "every packet read is sent");
		List<Sent> sent = new ArrayList<>();
		for (int i = 0; i < sink.bytes.size(); i++) {
			sent.add(new Sent(sink.ticks.get(i), sink.bytes.get(i), source.sourcePcrs.get(i)));
		}
		return sent;
	}

	private TestSource splice() throws Exception {
		return new TestSource(ProgMTSSource.builder()
				.addSource(MTSSources.from(sample()))
				.addSource(MTSSources.from(sample()))
				.setFixContinuity(true)
				.build(), i -> false, false);
	}

	private TestSource withGap() throws Exception {
		return new TestSource(MTSSources.from(sample()), i -> i >= GAP_FROM && i <= GAP_TO, false);
	}

	@Test
	public void pcrMatchesClockWhenSent() throws Exception {
		int pcrs = 0;
		for (Sent s : run(splice(), null)) {
			Long pcr = TestPackets.readPcr(s.bytes());
			if (pcr != null) {
				pcrs++;
				assertTrue(Math.abs(pcr - s.ticks()) <= 27, "PCR " + pcr + " sent at " + s.ticks());
			}
		}
		assertTrue(pcrs > 100);
	}

	@Test
	public void timestampsNeverGoBackwardsAcrossSplice() throws Exception {
		Map<Integer, Long> lastDecode = new HashMap<>();
		for (Sent s : run(splice(), null)) {
			Long pts = TestPackets.readPts(s.bytes());
			if (pts == null) {
				continue;
			}
			Long dts = TestPackets.readDts(s.bytes());
			long decode = dts != null ? dts : pts;
			int pid = TestPackets.pid(s.bytes());
			Long last = lastDecode.put(pid, decode);
			if (last != null) {
				assertTrue(decode > last, "PID " + pid + ": decode time went from " + last + " to " + decode);
			}
		}
	}

	/** Latest PTS (90 kHz) on {@code pid} before the splice, and earliest after it. */
	private static long[] ptsAroundSplice(List<Sent> sent, int pid) {
		long before = Long.MIN_VALUE;
		long after = Long.MAX_VALUE;
		for (int i = 0; i < sent.size(); i++) {
			byte[] p = sent.get(i).bytes();
			Long pts = TestPackets.readPts(p);
			if (pts == null || TestPackets.pid(p) != pid) {
				continue;
			}
			if (i < PACKETS_PER_COPY) {
				before = Math.max(before, pts);
			} else {
				after = Math.min(after, pts);
			}
		}
		return new long[] {before, after};
	}

	@Test
	public void spliceLeavesNoGapBeyondTheSourcesOwn() throws Exception {
		List<Sent> sent = run(splice(), null);
		// Each audio PES of the sample holds 120 ms (10800 ticks): the next should follow on exactly.
		long[] audio = ptsAroundSplice(sent, 257);
		long audioStep = audio[1] - audio[0];
		assertTrue(audioStep >= 10_800 && audioStep <= 10_800 + 1, "audio PTS step across the splice: " + audioStep / 90 + " ms");
		// The sample's audio runs 0.5 s past its last video frame, so video has that gap and no more.
		long[] video = ptsAroundSplice(sent, 256);
		long videoStep = video[1] - video[0];
		assertTrue(videoStep > 0 && videoStep <= 54_000, "video PTS step across the splice: " + videoStep / 90 + " ms");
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

		/** Highest PTS on {@code pid} in {@code timeline}, or its lowest when {@code highest} is false. */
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

	@Test
	public void trimmingAudioAtSplicesClosesTheVideoGap() throws Exception {
		FakeOutputClock clock = new FakeOutputClock(0);
		TimelineSink sink = new TimelineSink();
		// A buffer bigger than both copies, so the whole splice is looked ahead at whatever the threads do.
		Streamer streamer = Streamer.builder().setSource(splice().inner()).setSink(sink).setClock(clock)
				.setBufferSize(2 * PACKETS_PER_COPY + 10).setTrimAudioAtSplices(true).build();
		streamer.stream();
		streamer.join();

		long lastFrame = sink.pts(256, 1, true);
		long videoStep = sink.pts(256, 2, false) - lastFrame;
		assertTrue(videoStep > 0 && videoStep <= 12_000, "video PTS step across the splice: " + videoStep / 90 + " ms");
		assertTrue(sink.pts(257, 1, true) < lastFrame + 3000, "no audio starts after the last frame ends");
		long audioStep = sink.pts(257, 2, false) - sink.pts(257, 1, true);
		assertEquals(10_800, audioStep, "audio follows on, one 120 ms PES later");

		int last = -1;
		for (byte[] p : sink.bytes) {
			if (TestPackets.pid(p) == 257 && (p[3] & 0x10) != 0) {
				int cc = p[3] & 0x0f;
				if (last >= 0) {
					assertEquals((last + 1) % 16, cc, "audio continuity counters run on across the trim");
				}
				last = cc;
			}
		}
	}

	/** Output PCR minus source PCR for each PCR packet, in order. */
	private static List<Long> offsets(List<Sent> sent) {
		List<Long> offsets = new ArrayList<>();
		for (Sent s : sent) {
			Long pcr = TestPackets.readPcr(s.bytes());
			if (pcr != null) {
				offsets.add(pcr - s.sourcePcr());
			}
		}
		return offsets;
	}

	@Test
	public void missingPacketsKeepTiming() throws Exception {
		List<Sent> sent = run(withGap(), null);
		for (Sent s : sent) {
			Long pcr = TestPackets.readPcr(s.bytes());
			if (pcr != null) {
				assertTrue(Math.abs(pcr - s.ticks()) <= 27);
			}
		}
		List<Long> offsets = offsets(sent);
		assertEquals(1, offsets.stream().distinct().count(), "one offset throughout: " + offsets.stream().distinct().toList());
	}

	@Test
	public void thresholdIsConfigurable() throws Exception {
		// PCRs in the sample are 100 ms apart, and the gap removes about 300 ms.
		List<Long> offsets = offsets(run(withGap(), Duration.ofMillis(200)));
		assertEquals(2, offsets.stream().distinct().count(), "re-anchored once: " + offsets.stream().distinct().toList());
		assertNotEquals(offsets.get(0), offsets.get(offsets.size() - 1));
	}

	@Test
	public void malformedPsiDoesNotStopStreaming() throws Exception {
		TestSource source = new TestSource(MTSSources.from(sample()), i -> false, true);
		List<Sent> sent = run(source, null);
		assertEquals(PACKETS_PER_COPY, sent.size());
	}

	@Test
	public void stopDoesNotWaitOutASendTimeSleep() throws Exception {
		// Time never advances and every sleep lasts 30 s: the streamer is stuck waiting for its second PCR.
		OutputClock stuck = new OutputClock() {
			@Override
			public long nanoTime() {
				return 0;
			}

			@Override
			public void sleepNanos(long nanos) throws InterruptedException {
				Thread.sleep(30_000);
			}
		};
		FakeOutputClock unused = new FakeOutputClock(0);
		CollectingSink sink = new CollectingSink(unused);
		Streamer streamer = Streamer.builder().setSource(MTSSources.from(sample())).setSink(sink).setClock(stuck).build();
		streamer.stream();
		long deadline = System.nanoTime() + 5_000_000_000L;
		while (sink.bytes.isEmpty() && System.nanoTime() < deadline) {
			Thread.sleep(10);
		}
		assertTrue(!sink.bytes.isEmpty(), "streaming started");
		Thread.sleep(200); // let the streaming thread reach its long sleep
		int sentBeforeStop = sink.bytes.size();
		org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(3), streamer::stop);
		assertEquals(sentBeforeStop, sink.bytes.size(), "no packets sent after stop()");
	}

	/** The splice, with the audio PTS of packet 10000's PES (or the next one) pushed an hour ahead. */
	private TestSource spliceWithCorruptPts() throws Exception {
		boolean[] done = {false};
		return new TestSource(ProgMTSSource.builder()
				.addSource(MTSSources.from(sample()))
				.addSource(MTSSources.from(sample()))
				.setFixContinuity(true)
				.build(), i -> false, false, (packet, i) -> {
					if (!done[0] && i >= 10000 && packet.getPid() == 257 && PesTimestamps.isPesStart(packet)) {
						done[0] = true;
						java.nio.ByteBuffer payload = packet.getPayload();
						long pts = PesTimestamps.read(payload, PesTimestamps.PTS_OFFSET);
						PesTimestamps.write(payload, PesTimestamps.PTS_OFFSET, pts + 90_000L * 3600);
					}
				});
	}

	private static long firstPcrAfterSplice(List<Sent> sent) {
		for (int i = PACKETS_PER_COPY; i < sent.size(); i++) {
			Long pcr = TestPackets.readPcr(sent.get(i).bytes());
			if (pcr != null) {
				return pcr;
			}
		}
		throw new AssertionError("no PCR after the splice");
	}

	@Test
	public void corruptPtsDoesNotDelayTheSplice() throws Exception {
		long hour = 27_000_000L * 3600;
		assertTrue(firstPcrAfterSplice(run(spliceWithCorruptPts(), null)) < hour);
	}

	@Test
	public void maxTimestampLeadIsConfigurable() throws Exception {
		long hour = 27_000_000L * 3600;
		assertTrue(firstPcrAfterSplice(run(spliceWithCorruptPts(), null, Duration.ofHours(2))) >= hour);
	}

	/** Records the order of every call the streamer makes on its sink. */
	private static final class RecordingSink implements MTSSink {
		final List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
		final List<byte[]> sent = new ArrayList<>();
		java.time.Instant startedAt;

		@Override
		public void start(java.time.Instant outputTimeZero) {
			startedAt = outputTimeZero;
			events.add("start");
		}

		final List<Discontinuity> discontinuities = new ArrayList<>();

		@Override
		public void discontinuity(Discontinuity discontinuity) {
			events.add("discontinuity");
			discontinuities.add(discontinuity);
		}

		@Override
		public void send(MTSPacket packet) {
			events.add("send " + sent.size());
			sent.add(TestPackets.bytes(packet));
		}

		@Override
		public void close() {
		}

		/** The index of the packet sent just after each discontinuity() call. */
		List<Integer> discontinuitiesBefore() {
			List<Integer> before = new ArrayList<>();
			for (int i = 0; i < events.size(); i++) {
				if (events.get(i).equals("discontinuity")) {
					before.add(Integer.parseInt(events.get(i + 1).substring("send ".length())));
				}
			}
			return before;
		}
	}

	private RecordingSink record(MTSSource source, Duration threshold, FakeOutputClock clock) throws Exception {
		RecordingSink sink = new RecordingSink();
		Streamer.StreamerBuilder builder = Streamer.builder().setSource(source).setSink(sink).setClock(clock);
		if (threshold != null) {
			builder.setDiscontinuityThreshold(threshold);
		}
		Streamer streamer = builder.build();
		streamer.stream();
		streamer.join();
		return sink;
	}

	@Test
	public void sinkIsStartedOnceBeforeAnyPacket() throws Exception {
		java.time.Instant before = java.time.Instant.now();
		RecordingSink sink = record(MTSSources.from(sample()), null, new FakeOutputClock(0));
		assertEquals("start", sink.events.get(0));
		assertEquals(1, sink.events.stream().filter("start"::equals).count());
		assertTrue(!sink.startedAt.isBefore(before) && !sink.startedAt.isAfter(java.time.Instant.now()));
	}

	private static boolean timed(byte[] p) {
		return TestPackets.readPcr(p) != null || TestPackets.readPts(p) != null;
	}

	/** Checks that the discontinuity came just before the first timed packet at or after {@code from}. */
	private static void assertBeforeFirstTimedPacket(RecordingSink sink, int from, int at) {
		assertTrue(at >= from, "discontinuity at " + at + ", before " + from);
		assertTrue(timed(sink.sent.get(at)), "the packet after the discontinuity has a timestamp");
		for (int i = from; i < at; i++) {
			assertTrue(!timed(sink.sent.get(i)), "packet " + i + " has a timestamp but came before the discontinuity");
		}
	}

	@Test
	public void sinkHearsEveryReanchorBeforeTheNextTimedPacket() throws Exception {
		RecordingSink sink = record(splice(), null, new FakeOutputClock(0));
		List<Integer> before = sink.discontinuitiesBefore();
		assertEquals(2, before.size(), "start-up and the splice: " + before);
		assertBeforeFirstTimedPacket(sink, 0, before.get(0));
		assertBeforeFirstTimedPacket(sink, PACKETS_PER_COPY, before.get(1));
		assertEquals(Discontinuity.BREAK, sink.discontinuities.get(0), "nothing to follow on from at the start");
		Duration gap = sink.discontinuities.get(1).timestampGap();
		// The sample's audio runs about 0.46 s past its video, and its last audio PES is short but
		// counted as a full 120 ms: the splice leaves video a gap of about 0.53 s.
		assertTrue(gap != null && gap.toMillis() >= 450 && gap.toMillis() <= 600, "gap at the splice: " + gap);
	}

	@Test
	public void sinkHearsStallReanchor() throws Exception {
		RecordingSink sink = record(withGap(), Duration.ofMillis(200), new FakeOutputClock(0));
		List<Integer> before = sink.discontinuitiesBefore();
		assertEquals(2, before.size(), "start-up and the re-anchor after the gap: " + before);
		assertBeforeFirstTimedPacket(sink, 0, before.get(0));
		// Packets before the gap keep their indices; the re-anchor happens at the first PCR after it.
		int reanchor = before.get(1);
		assertTrue(reanchor >= GAP_FROM, "re-anchored at " + reanchor);
		assertTrue(TestPackets.readPcr(sink.sent.get(reanchor)) != null, "re-anchored at a PCR");
		for (int i = GAP_FROM; i < reanchor; i++) {
			assertEquals(null, TestPackets.readPcr(sink.sent.get(i)), "no PCR between the gap and the re-anchor");
		}
	}

	@Test
	public void outputTimeAdvancesWithClock() throws Exception {
		FakeOutputClock clock = new FakeOutputClock(5_000);
		RecordingSink sink = new RecordingSink();
		Streamer streamer = Streamer.builder().setSource(MTSSources.from(sample())).setSink(sink).setClock(clock).build();
		assertEquals(Duration.ZERO, streamer.getOutputTime());
		streamer.stream();
		streamer.join();
		assertEquals(Duration.ofNanos(clock.nanoTime() - 5_000), streamer.getOutputTime());
		assertTrue(streamer.getOutputTime().compareTo(Duration.ofSeconds(20)) > 0);
	}
}
