package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PMTSection;
import org.taktik.mpegts.SectionAssembler;
import org.taktik.mpegts.StreamTypes;
import org.taktik.mpegts.TestPackets;

public class ReDubSourceTest {

	private static final long AUDIO_PCR = 900_000_000L;
	/** The audio input's ES is shifted by this (90 kHz) onto the fixture's video timeline. */
	private static final long AUDIO_SHIFT = -AUDIO_PCR / 300;

	private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

	@BeforeEach
	public void setUp() {
		logged.start();
		((Logger) LoggerFactory.getLogger(ReDubSource.class)).addAppender(logged);
	}

	@AfterEach
	public void tearDown() {
		((Logger) LoggerFactory.getLogger(ReDubSource.class)).detachAppender(logged);
	}

	private List<String> warnings() {
		return logged.list.stream().filter(e -> e.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage).toList();
	}

	private static ReDubSource reDub(MTSSource video, MTSSource audio) {
		return ReDubSource.builder().video(video).audio(audio).build();
	}

	private static List<MTSPacket> drain(MTSSource source) throws Exception {
		List<MTSPacket> packets = new ArrayList<>();
		for (MTSPacket p; (p = source.nextPacket()) != null; ) {
			packets.add(p);
		}
		return packets;
	}

	private static List<MTSPacket> drain(MTSSource video, MTSSource audio) throws Exception {
		return drain(reDub(video, audio));
	}

	private static List<MTSPacket> onPid(List<MTSPacket> packets, int pid) {
		return packets.stream().filter(p -> p.getPid() == pid).toList();
	}

	/** The PMT sections on {@code pid}, parsed. */
	private static List<PMTSection> pmts(List<MTSPacket> packets, int pid) {
		SectionAssembler assembler = new SectionAssembler();
		List<PMTSection> pmts = new ArrayList<>();
		for (MTSPacket p : onPid(packets, pid)) {
			for (SectionAssembler.Section s : assembler.accept(p)) {
				pmts.add(PMTSection.parse(s.data().duplicate()));
			}
		}
		return pmts;
	}

	/** The output audio PIDs of each output PMT PID, from its last PMT. */
	private static List<Integer> audioPids(List<MTSPacket> out, int programmes) {
		List<Integer> pids = new ArrayList<>();
		for (int i = 0; i < programmes; i++) {
			List<PMTSection> sections = pmts(out, ReDubStreams.pmtPid(i));
			PMTSection pmt = sections.get(sections.size() - 1);
			for (PMTSection.PMTStream s : pmt.getStreams()) {
				if (StreamTypes.isAudio(s.getStreamTypeTag())) {
					pids.add(s.getPid());
				}
			}
		}
		return pids;
	}

	/** The audio input's packets on programme {@code programme}'s audio PID. */
	private static List<MTSPacket> audioInput(int programmes, int frames, int programme) throws Exception {
		return onPid(drain(ReDubStreams.audio(programmes, frames, AUDIO_PCR)), ReDubStreams.audioPid(programme));
	}

	/** Bytes 4 on, with the PTS of a PES start blanked. */
	private static byte[] esBytes(MTSPacket packet) {
		byte[] b = TestPackets.bytes(packet);
		if ((b[1] & 0x40) != 0) {
			int o = (((b[3] >> 4) & 2) != 0) ? 5 + (b[4] & 0xff) : 4;
			Arrays.fill(b, o + 9, o + 14, (byte) 0);
		}
		return Arrays.copyOfRange(b, 4, 188);
	}

	private static void assertCarries(List<MTSPacket> input, List<MTSPacket> output) {
		assertFalse(output.isEmpty());
		assertTrue(output.size() <= input.size());
		for (int n = 0; n < output.size(); n++) {
			assertArrayEquals(esBytes(input.get(n)), esBytes(output.get(n)), "packet " + n);
			Long in = TestPackets.readPts(input.get(n));
			if (in != null) {
				assertEquals(in + AUDIO_SHIFT, TestPackets.readPts(output.get(n)));
			}
		}
	}

	private static void assertCcsRun(List<MTSPacket> packets) {
		for (int n = 0; n < packets.size(); n++) {
			assertEquals(n & 0x0f, packets.get(n).getContinuityCounter(), "packet " + n);
		}
	}

	@Test
	public void videoAudioIsRemoved() throws Exception {
		List<MTSPacket> out = drain(ReDubStreams.video(2, 50), ReDubStreams.audio(1, 50, AUDIO_PCR));
		assertFalse(out.isEmpty());
		assertTrue(onPid(out, 0x101).isEmpty());
		assertTrue(onPid(out, 0x103).isEmpty());
	}

	@Test
	public void videoPacketsAreUnchanged() throws Exception {
		Set<Integer> removed = Set.of(0x101, 0x103, ReDubStreams.pmtPid(0), ReDubStreams.pmtPid(1));
		List<byte[]> expected = drain(ReDubStreams.video(2, 50)).stream()
				.filter(p -> !removed.contains(p.getPid())).map(TestPackets::bytes).toList();
		List<MTSPacket> out = drain(ReDubStreams.video(2, 50), ReDubStreams.audio(1, 50, AUDIO_PCR));
		List<Integer> audio = audioPids(out, 2);
		List<byte[]> actual = out.stream()
				.filter(p -> !removed.contains(p.getPid()) && !audio.contains(p.getPid()))
				.map(TestPackets::bytes).toList();
		assertTrue(actual.stream().anyMatch(b -> TestPackets.pid(b) == ReDubStreams.OTHER_PID));
		assertTrue(actual.stream().anyMatch(b -> TestPackets.pid(b) == 0));
		assertEquals(expected.size(), actual.size());
		for (int n = 0; n < expected.size(); n++) {
			assertArrayEquals(expected.get(n), actual.get(n), "packet " + n);
		}
	}

	@Test
	public void patPassesThrough() throws Exception {
		List<MTSPacket> in = onPid(drain(ReDubStreams.video(2, 50)), 0);
		List<MTSPacket> out = onPid(drain(ReDubStreams.video(2, 50), ReDubStreams.audio(1, 50, AUDIO_PCR)), 0);
		assertEquals(in.size(), out.size());
		for (int n = 0; n < in.size(); n++) {
			assertArrayEquals(TestPackets.bytes(in.get(n)), TestPackets.bytes(out.get(n)));
		}
	}

	@Test
	public void oneAudioProgrammeGoesToEvery() throws Exception {
		List<MTSPacket> out = drain(ReDubStreams.video(2, 50), ReDubStreams.audio(1, 50, AUDIO_PCR));
		List<Integer> audio = new ArrayList<>();
		for (int i = 0; i < 2; i++) {
			List<PMTSection> sections = pmts(out, ReDubStreams.pmtPid(i));
			assertFalse(sections.isEmpty());
			PMTSection pmt = sections.get(0);
			assertEquals(i + 1, pmt.getProgramNumber());
			PMTSection.PMTStream[] streams = pmt.getStreams();
			assertEquals(2, streams.length);
			assertEquals(0x1b, streams[0].getStreamTypeTag());
			assertEquals(ReDubStreams.videoPid(i), streams[0].getPid());
			assertEquals(0x0f, streams[1].getStreamTypeTag());
			audio.add(streams[1].getPid());
		}
		assertNotEquals(audio.get(0), audio.get(1));
		List<MTSPacket> input = audioInput(1, 50, 0);
		for (int pid : audio) {
			List<MTSPacket> copies = onPid(out, pid);
			assertCarries(input, copies);
			assertCcsRun(copies);
		}
	}

	@Test
	public void programmesMatchByPosition() throws Exception {
		List<MTSPacket> out = drain(ReDubStreams.video(2, 50), ReDubStreams.audio(2, 50, AUDIO_PCR));
		List<Integer> audio = audioPids(out, 2);
		assertEquals(2, audio.size());
		for (int i = 0; i < 2; i++) {
			List<MTSPacket> copies = onPid(out, audio.get(i));
			assertCarries(audioInput(2, 50, i), copies);
			assertEquals(0xc0 + i, TestPackets.bytes(copies.get(0))[4 + 3] & 0xff);
		}
	}

	@Test
	public void unmatchedProgrammesWarnOnce() throws Exception {
		unmatchedVideoProgrammeWarnsOnce();
		logged.list.clear();
		unmatchedAudioProgrammeWarnsOnce();
	}

	private void unmatchedVideoProgrammeWarnsOnce() throws Exception {
		List<MTSPacket> out = drain(ReDubStreams.video(3, 50), ReDubStreams.audio(2, 50, AUDIO_PCR));
		List<String> warnings = warnings();
		assertEquals(1, warnings.size(), warnings.toString());
		assertTrue(warnings.get(0).contains("number 3"), warnings.get(0));
		List<PMTSection> third = pmts(out, ReDubStreams.pmtPid(2));
		assertFalse(third.isEmpty());
		assertTrue(Arrays.stream(third.get(0).getStreams()).noneMatch(s -> StreamTypes.isAudio(s.getStreamTypeTag())));
		assertEquals(2, audioPids(out, 2).size());
	}

	private void unmatchedAudioProgrammeWarnsOnce() throws Exception {
		List<MTSPacket> out = drain(ReDubStreams.video(1, 50), ReDubStreams.audio(2, 50, AUDIO_PCR));
		List<String> warnings = warnings();
		assertEquals(1, warnings.size(), warnings.toString());
		assertTrue(warnings.get(0).contains("number 2"), warnings.get(0));
		List<Integer> audio = audioPids(out, 1);
		assertEquals(1, audio.size());
		assertCarries(audioInput(2, 50, 0), onPid(out, audio.get(0)));
	}

	@Test
	public void firstAudioLinesUpWithTheFirstFrame() throws Exception {
		List<MTSPacket> out = drain(ReDubStreams.video(2, 50), ReDubStreams.audio(1, 50, AUDIO_PCR));
		List<Integer> audio = audioPids(out, 2);
		for (int i = 0; i < 2; i++) {
			Long video = onPid(out, ReDubStreams.videoPid(i)).stream().map(TestPackets::readPts)
					.filter(java.util.Objects::nonNull).findFirst().orElseThrow();
			Long first = onPid(out, audio.get(i)).stream().map(TestPackets::readPts)
					.filter(java.util.Objects::nonNull).findFirst().orElseThrow();
			assertEquals(ReDubStreams.LEAD, video);
			assertEquals(video, first);
		}
	}

	private static List<Long> ptsOn(List<MTSPacket> packets, int pid) {
		return onPid(packets, pid).stream().map(TestPackets::readPts).filter(java.util.Objects::nonNull).toList();
	}

	/**
	 * The video's first frame has a DTS 80 ms before its PTS; the audio leads its PCR by 0.5 s, not
	 * 0.7 s, and starts 5 frames after its first PCR. Its first PES must play at the frame's DTS.
	 */
	@Test
	public void firstAudioPesMapsToTheFirstFramesEarlierTimestamp() throws Exception {
		long dtsLead = 7_200;
		long audioLead = 45_000;
		int audioStart = 5;
		List<MTSPacket> out = drain(ReDubStreams.video(1, 50, new int[] {0}, dtsLead),
				ReDubStreams.audio(1, 50, AUDIO_PCR, audioLead, audioStart));
		Long firstDts = onPid(out, 0x100).stream().map(TestPackets::readDts)
				.filter(java.util.Objects::nonNull).findFirst().orElseThrow();
		assertEquals(ReDubStreams.LEAD - dtsLead, firstDts);
		List<Long> audio = ptsOn(out, audioPids(out, 1).get(0));
		assertEquals(firstDts, audio.get(0));
		// Every later PES keeps its spacing: one shift for the whole programme.
		List<Long> input = ptsOn(drain(ReDubStreams.audio(1, 50, AUDIO_PCR, audioLead, audioStart)), 0x101);
		long shift = audio.get(0) - input.get(0);
		for (int k = 0; k < audio.size(); k++) {
			assertEquals(input.get(k) + shift, audio.get(k), "PES " + k);
		}
	}

	/**
	 * Programme 2's picture starts at frame 0, programme 1's at frame 3; the one audio programme,
	 * starting 2 frames after its PCR, goes to both. It is aligned once, to the earlier (programme 2's)
	 * first frame, and both copies share that offset, so each keeps the input's sync with its picture.
	 */
	@Test
	public void oneAudioProgrammeAlignsToTheEarliestFirstFrame() throws Exception {
		List<MTSPacket> out = drain(ReDubStreams.video(2, 50, new int[] {3, 0}, 0),
				ReDubStreams.audio(1, 50, AUDIO_PCR, ReDubStreams.LEAD, 2));
		List<Integer> audio = audioPids(out, 2);
		long firstVideo0 = ptsOn(out, 0x100).get(0);
		long firstVideo1 = ptsOn(out, 0x102).get(0);
		assertEquals(ReDubStreams.LEAD + 3 * 3_600, firstVideo0);
		assertEquals(ReDubStreams.LEAD, firstVideo1);
		List<Long> copy0 = ptsOn(out, audio.get(0));
		List<Long> copy1 = ptsOn(out, audio.get(1));
		assertEquals(firstVideo1, copy1.get(0));
		assertEquals(firstVideo1, copy0.get(0));
		assertEquals(copy0, copy1);
	}

	@Test
	public void audioIsInterleavedByDueTime() throws Exception {
		List<MTSPacket> out = drain(ReDubStreams.video(2, 50), ReDubStreams.audio(1, 50, AUDIO_PCR));
		List<Integer> audio = audioPids(out, 2);
		Map<Integer, Integer> pesCount = new LinkedHashMap<>();
		long videoElapsed = -1;
		int checked = 0;
		for (MTSPacket p : out) {
			Long pcr = TestPackets.readPcr(p);
			if (pcr != null && (p.getPid() == 0x100 || p.getPid() == 0x102)) {
				videoElapsed = pcr; // the video clocks map onto elapsed time with offset 0
			}
			if (!audio.contains(p.getPid())) {
				continue;
			}
			if (p.isPayloadUnitStartIndicator()) {
				pesCount.merge(p.getPid(), 1, Integer::sum);
			}
			int k = pesCount.get(p.getPid()) - 1;
			// Sent in the audio input after its first PCR at or past audioTime(k).
			long audioElapsed = Math.ceilDiv(ReDubStreams.audioTime(k), ReDubStreams.FRAME) * ReDubStreams.FRAME;
			assertTrue(videoElapsed >= 0, "audio before any video PCR");
			assertTrue(Math.abs(audioElapsed - videoElapsed) <= 2_700_000L,
					"audio due " + audioElapsed + " after video at " + videoElapsed);
			checked++;
		}
		assertTrue(checked > 0);
	}

	@Test
	public void endsWhenEitherInputEnds() throws Exception {
		endsWhenTheVideoEnds();
		endsWhenTheAudioEnds();
	}

	private void endsWhenTheVideoEnds() throws Exception {
		ReDubSource source = reDub(ReDubStreams.video(1, 10), ReDubStreams.audio(1, 100, AUDIO_PCR));
		List<MTSPacket> out = drain(source);
		List<Long> pcrs = onPid(out, 0x100).stream().map(TestPackets::readPcr).toList();
		assertEquals(10, pcrs.size());
		assertEquals(9 * ReDubStreams.FRAME, pcrs.get(9));
		List<Integer> audio = audioPids(out, 1);
		long pes = onPid(out, audio.get(0)).stream().filter(MTSPacket::isPayloadUnitStartIndicator).count();
		assertTrue(pes >= 1 && pes <= 3, "audio PES sent: " + pes);
		assertNull(source.nextPacket());
		assertNull(source.nextPacket());
	}

	private void endsWhenTheAudioEnds() throws Exception {
		ReDubSource source = reDub(ReDubStreams.video(1, 100), ReDubStreams.audio(1, 10, AUDIO_PCR));
		List<MTSPacket> out = drain(source);
		List<Long> pcrs = onPid(out, 0x100).stream().map(TestPackets::readPcr).toList();
		long last = pcrs.get(pcrs.size() - 1);
		assertTrue(last >= 8 * ReDubStreams.FRAME && last <= 10 * ReDubStreams.FRAME, "last video PCR " + last);
		assertNull(source.nextPacket());
		assertNull(source.nextPacket());
	}

	/** A source that is not resettable. */
	private static MTSSource plain(MTSSource source) {
		return new MTSSource() {
			@Override
			public MTSPacket nextPacket() throws Exception {
				return source.nextPacket();
			}

			@Override
			public void close() throws Exception {
				source.close();
			}
		};
	}

	@Test
	public void resettableOnlyWhenBothAre() {
		assertInstanceOf(ResettableMTSSource.class,
				reDub(ReDubStreams.video(1, 10), ReDubStreams.audio(1, 10, AUDIO_PCR)));
		assertFalse(reDub(plain(ReDubStreams.video(1, 10)), ReDubStreams.audio(1, 10, AUDIO_PCR))
				instanceof ResettableMTSSource);
		assertFalse(reDub(ReDubStreams.video(1, 10), plain(ReDubStreams.audio(1, 10, AUDIO_PCR)))
				instanceof ResettableMTSSource);
	}

	@Test
	public void resetStartsOver() throws Exception {
		ReDubSource source = reDub(ReDubStreams.video(2, 50), ReDubStreams.audio(1, 50, AUDIO_PCR));
		List<byte[]> first = drain(source).stream().map(TestPackets::bytes).toList();
		((ResettableMTSSource) source).reset();
		List<byte[]> second = drain(source).stream().map(TestPackets::bytes).toList();
		assertFalse(first.isEmpty());
		assertEquals(first.size(), second.size());
		for (int n = 0; n < first.size(); n++) {
			assertArrayEquals(first.get(n), second.get(n), "packet " + n);
		}
	}

	@Test
	public void closeClosesBoth() throws Exception {
		AtomicInteger closed = new AtomicInteger();
		MTSSource video = new MTSSource() {
			@Override
			public MTSPacket nextPacket() {
				return null;
			}

			@Override
			public void close() {
				closed.incrementAndGet();
			}
		};
		MTSSource audio = new MTSSource() {
			@Override
			public MTSPacket nextPacket() {
				return null;
			}

			@Override
			public void close() {
				closed.addAndGet(10);
			}
		};
		reDub(video, audio).close();
		assertEquals(11, closed.get());
	}

	/** {@code source}, checking {@code check} before each packet it gives. */
	private static MTSSource watched(MTSSource source, Runnable check) {
		return new MTSSource() {
			@Override
			public MTSPacket nextPacket() throws Exception {
				check.run();
				return source.nextPacket();
			}

			@Override
			public void close() throws Exception {
				source.close();
			}
		};
	}

	@Test
	public void holdIsBounded() throws Exception {
		List<MTSPacket> audioPackets = new ArrayList<>(ReDubStreams.psi(1));
		byte[] nul = new byte[188];
		Arrays.fill(nul, (byte) 0xff);
		nul[0] = 0x47;
		nul[1] = 0x1f;
		nul[2] = (byte) 0xff;
		nul[3] = 0x10;
		MTSPacket nullPacket = new MTSPacket(ByteBuffer.wrap(nul));
		for (int n = 0; n < 200_000; n++) {
			audioPackets.add(nullPacket);
		}
		MTSSource rest = ReDubStreams.audio(1, 50, AUDIO_PCR);
		MTSSource audioInput = new MTSSource() {
			int i;

			@Override
			public MTSPacket nextPacket() throws Exception {
				return i < audioPackets.size() ? audioPackets.get(i++) : rest.nextPacket();
			}

			@Override
			public void close() {
			}
		};
		ReDubSource[] self = new ReDubSource[1];
		int[] most = new int[1];
		Runnable check = () -> most[0] = Math.max(most[0], self[0].held());
		self[0] = reDub(watched(ReDubStreams.video(1, 150_000), check), watched(audioInput, check));
		List<MTSPacket> out = new ArrayList<>();
		for (MTSPacket p; (p = self[0].nextPacket()) != null; ) {
			out.add(p);
			check.run();
		}
		assertTrue(most[0] <= ReDubSource.MAX_HELD, "held " + most[0]);
		assertTrue(most[0] >= ReDubSource.MAX_HELD - 1, "held " + most[0]);
		Predicate<String> held = w -> w.contains("held");
		List<String> warnings = warnings().stream().filter(held).toList();
		assertEquals(2, warnings.size(), warnings.toString());
		assertTrue(warnings.stream().anyMatch(w -> w.contains("video")), warnings.toString());
		assertTrue(warnings.stream().anyMatch(w -> w.contains("audio")), warnings.toString());
		// The video's PMT was among the oldest packets dropped, so the output has none to read the PID from.
		assertFalse(onPid(out, ReDubPmts.FIRST_AUDIO_PID).isEmpty());
		assertFalse(onPid(out, 0x100).isEmpty());
	}

	// ---- Jumps ------------------------------------------------------------------------------------

	/** {@code source} looped: played {@code times} times in all, each start marked as a source start. */
	private static MTSSource looped(ResettableMTSSource source, int times) {
		return ProgMTSSource.builder().addSource(source).loops(times).build();
	}

	/** A source of {@code packets} in order, each a fresh copy; reset starts them again. */
	private static ResettableMTSSource copies(List<MTSPacket> packets) {
		return new ResettableMTSSource() {
			int i;

			@Override
			public MTSPacket nextPacket() {
				return i < packets.size() ? new MTSPacket(ByteBuffer.wrap(TestPackets.bytes(packets.get(i++)))) : null;
			}

			@Override
			public void reset() {
				i = 0;
			}

			@Override
			public void close() {
			}
		};
	}

	private static List<Integer> marked(List<MTSPacket> packets) {
		List<Integer> marked = new ArrayList<>();
		for (int n = 0; n < packets.size(); n++) {
			if (packets.get(n).isSourceStart()) {
				marked.add(n);
			}
		}
		return marked;
	}

	/** The PES starts on {@code pid}: their positions in {@code packets}. */
	private static List<Integer> pesStarts(List<MTSPacket> packets, int pid) {
		List<Integer> starts = new ArrayList<>();
		for (int n = 0; n < packets.size(); n++) {
			if (packets.get(n).getPid() == pid && TestPackets.readPts(packets.get(n)) != null) {
				starts.add(n);
			}
		}
		return starts;
	}

	/**
	 * The new offset of the video clock on {@code pid} at its jump (PCR going backwards): the last PCR
	 * before it plus the last interval, less the first PCR after it.
	 */
	private static long videoJumpOffset(List<MTSPacket> out, int pid) {
		List<Long> pcrs = onPid(out, pid).stream().map(TestPackets::readPcr).filter(java.util.Objects::nonNull).toList();
		for (int n = 2; n < pcrs.size(); n++) {
			if (pcrs.get(n) < pcrs.get(n - 1)) {
				return pcrs.get(n - 1) + (pcrs.get(n - 1) - pcrs.get(n - 2)) - pcrs.get(n);
			}
		}
		throw new AssertionError("no jump on PID " + pid);
	}

	/**
	 * Every audio PES copy before the loop's source start (the last marked packet) is in the video's
	 * old timebase, and every one after it in the new: the input's PTS shifted as the first PES was,
	 * less the video's re-basing offset after the mark. So no audio is lost, and none in the new
	 * timebase precedes the mark.
	 */
	private static void assertAudioTimebaseSwitchesAtTheMark(List<MTSPacket> out, List<Long> input, int audioPid,
			long videoOffset27) {
		List<Integer> marks = marked(out);
		assertAudioTimebaseSwitchesAt(out, marks.get(marks.size() - 1), input, audioPid, videoOffset27);
	}

	/** As {@link #assertAudioTimebaseSwitchesAtTheMark}, switching at output packet {@code mark}. */
	private static void assertAudioTimebaseSwitchesAt(List<MTSPacket> out, int mark, List<Long> input, int audioPid,
			long videoOffset27) {
		List<Integer> starts = pesStarts(out, audioPid);
		assertTrue(starts.stream().anyMatch(n -> n < mark) && starts.stream().anyMatch(n -> n > mark),
				"audio on both sides of the mark");
		long shift = TestPackets.readPts(out.get(starts.get(0))) - input.get(0);
		for (int k = 0; k < starts.size(); k++) {
			int n = starts.get(k);
			long expected = input.get(k) + shift - (n > mark ? videoOffset27 / 300 : 0);
			assertEquals(expected, TestPackets.readPts(out.get(n)), "PES " + k + " at " + n + ", mark at " + mark);
		}
	}

	@Test
	public void videoSourceStartPassesThrough() throws Exception {
		List<MTSPacket> videoIn = drain(looped(ReDubStreams.video(1, 20), 2));
		List<MTSPacket> out = drain(looped(ReDubStreams.video(1, 20), 2), ReDubStreams.audio(1, 60, AUDIO_PCR));
		List<Integer> marks = marked(out);
		// The video input's own first packet is marked too (ProgMTSSource marks every start): it passes through.
		assertEquals(0, marks.get(0));
		assertEquals(2, marks.size(), marks.toString());
		MTSPacket loop = out.get(marks.get(1));
		assertTrue(videoIn.stream().anyMatch(p -> Arrays.equals(TestPackets.bytes(p), TestPackets.bytes(loop))),
				"the loop's mark is on a video-input packet");
		assertEquals(0, loop.getPid());
	}

	@Test
	public void audioCarriesOnAcrossAVideoJump() throws Exception {
		List<MTSPacket> out = drain(looped(ReDubStreams.video(1, 20), 2), ReDubStreams.audio(1, 60, AUDIO_PCR));
		int audioPid = audioPids(out, 1).get(0);
		List<Integer> marks = marked(out);
		int mark = marks.get(marks.size() - 1);
		// After the source start, audio is in the video's new timebase: within 1 s of the next PCR.
		int checked = 0;
		for (int n : pesStarts(out, audioPid)) {
			if (n < mark) {
				continue;
			}
			Long next = null;
			for (int m = n + 1; m < out.size() && next == null; m++) {
				if (out.get(m).getPid() == 0x100) {
					next = TestPackets.readPcr(out.get(m));
				}
			}
			if (next != null) {
				long pts27 = TestPackets.readPts(out.get(n)) * 300;
				assertTrue(Math.abs(pts27 - next) <= 27_000_000L, "audio PTS " + pts27 + " vs next PCR " + next);
				checked++;
			}
		}
		assertTrue(checked > 0);
		// The elapsed-time gap across the jump is one audio PES.
		long offset = videoJumpOffset(out, 0x100);
		assertEquals(20 * ReDubStreams.FRAME, offset);
		long before = -1;
		long after = -1;
		for (int n : pesStarts(out, audioPid)) {
			if (n < mark) {
				before = TestPackets.readPts(out.get(n));
			} else if (after < 0) {
				after = TestPackets.readPts(out.get(n)) + offset / 300;
			}
		}
		double pes = ReDubStreams.audioTime(1) / 300.0;
		assertTrue(Math.abs((after - before) - pes) <= 1, "gap " + (after - before) + " vs " + pes);
		assertAudioTimebaseSwitchesAtTheMark(out, ptsOn(drain(ReDubStreams.audio(1, 60, AUDIO_PCR)), 0x101),
				audioPid, offset);
	}

	/**
	 * The loop starts with a packet on the video's own audio PID, which is dropped, so its mark moves to
	 * the next video packet out: the PCR that jumps. No audio stamped in the new timebase may go out
	 * before that packet (the Streamer's Retimer re-anchors there).
	 *
	 * <p>The audio's PTS lead its PCR by half a frame more than the video's, so its due times fall
	 * half-way between the video's PCRs: audio PES 4, due at 19.5 frames, comes between the dropped
	 * marked packet (due at 19) and the PCR that jumps (due at 20).
	 */
	@Test
	public void newTimebaseAudioNeverPrecedesAMovedSourceStart() throws Exception {
		long audioLead = ReDubStreams.LEAD + ReDubStreams.FRAME / 300 / 2;
		List<MTSPacket> plain = drain(ReDubStreams.video(1, 20));
		MTSPacket firstVideo = onPid(plain, 0x100).get(0);
		MTSPacket firstAudio = onPid(plain, 0x101).get(0);
		List<MTSPacket> packets = new ArrayList<>(List.of(firstAudio, firstVideo));
		plain.stream().filter(p -> p != firstVideo && p != firstAudio).forEach(packets::add);
		List<MTSPacket> out = drain(looped(copies(packets), 2), ReDubStreams.audio(1, 60, AUDIO_PCR, audioLead, 0));
		List<Integer> marks = marked(out);
		assertEquals(2, marks.size(), marks.toString());
		MTSPacket loop = out.get(marks.get(1));
		assertEquals(0x100, loop.getPid());
		assertEquals(0L, TestPackets.readPcr(loop));
		long offset = videoJumpOffset(out, 0x100);
		assertEquals(20 * ReDubStreams.FRAME, offset);
		assertAudioTimebaseSwitchesAtTheMark(out,
				ptsOn(drain(ReDubStreams.audio(1, 60, AUDIO_PCR, audioLead, 0)), 0x101),
				audioPids(out, 1).get(0), offset);
	}

	/**
	 * As {@link #newTimebaseAudioNeverPrecedesAMovedSourceStart}, but the video simply runs twice with
	 * no source start: the jump is only its PCR going back. No audio in the new timebase may go out
	 * before that PCR (the Retimer re-anchors there).
	 *
	 * <p>Here the audio's PTS lead their PCR by half a frame less than the video's, so audio PES 4,
	 * due at 19.5 frames, comes between the video's last PCR before the jump (due at 19) and the PCR
	 * that jumps (due at 20).
	 */
	@Test
	public void newTimebaseAudioNeverPrecedesAJumpingPcr() throws Exception {
		long audioLead = ReDubStreams.LEAD - ReDubStreams.FRAME / 300 / 2;
		List<MTSPacket> once = drain(ReDubStreams.video(1, 20));
		List<MTSPacket> twice = new ArrayList<>(once);
		twice.addAll(once);
		List<MTSPacket> out = drain(copies(twice), ReDubStreams.audio(1, 60, AUDIO_PCR, audioLead, 0));
		assertEquals(List.of(), marked(out));
		int jump = -1;
		long last = -1;
		for (int n = 0; n < out.size() && jump < 0; n++) {
			Long pcr = out.get(n).getPid() == 0x100 ? TestPackets.readPcr(out.get(n)) : null;
			if (pcr != null) {
				if (pcr < last) {
					jump = n;
				}
				last = pcr;
			}
		}
		assertTrue(jump > 0);
		long offset = videoJumpOffset(out, 0x100);
		assertEquals(20 * ReDubStreams.FRAME, offset);
		assertAudioTimebaseSwitchesAt(out, jump, ptsOn(drain(ReDubStreams.audio(1, 60, AUDIO_PCR, audioLead, 0)), 0x101),
				audioPids(out, 1).get(0), offset);
	}

	/**
	 * The video's PES have a DTS two frames before their PTS, so the loop's first frame decodes two
	 * frames before its PCR's PTS. As the Streamer's Retimer requires, the carry-on leaves the last frame
	 * before the loop (by its PTS) one frame step, and the first frame after it (by its DTS) follows
	 * that: 22 frames, not the 20 the PCRs alone give. The audio carries on in that timebase.
	 */
	@Test
	public void videoJumpLeavesRoomForTheLastFrame() throws Exception {
		long dtsLead = 2 * ReDubStreams.FRAME / 300;
		List<MTSPacket> out = drain(looped(ReDubStreams.video(1, 20, new int[1], dtsLead), 2),
				ReDubStreams.audio(1, 60, AUDIO_PCR));
		assertAudioTimebaseSwitchesAtTheMark(out, ptsOn(drain(ReDubStreams.audio(1, 60, AUDIO_PCR)), 0x101),
				audioPids(out, 1).get(0), 22 * ReDubStreams.FRAME);
	}

	/**
	 * After a splice, video programme 2 sends PCRs but never a frame. Audio waits for each programme's
	 * first frame after a jump, but not for good: a second on, it goes, to both programmes.
	 */
	@Test
	public void programmeWithNoFrameAfterAJumpDoesNotHoldTheAudio() throws Exception {
		MTSSource video = spliced(ReDubStreams.video(2, 20), ReDubStreams.video(2, 100, new int[] {0, 1000}, 0));
		List<MTSPacket> out = drain(video, ReDubStreams.audio(1, 200, AUDIO_PCR));
		int mark = marked(out).get(1);
		for (int pid : audioPids(out, 2)) {
			long after = pesStarts(out, pid).stream().filter(n -> n > mark).count();
			assertTrue(after > 10, "PID " + pid + ": " + after + " PES after the splice");
		}
		assertEquals(1, warnings().stream().filter(w -> w.contains("no frame")).count(), warnings().toString());
	}

	/**
	 * Two video programmes whose PCRs start and end apart, as in a real multi-programme file: programme
	 * 1's run from frame 1 to 19, programme 2's from frame 0 to 16. Looped 40 times under one audio
	 * programme. The programmes share one elapsed-time line, so each copy of the audio keeps its
	 * distance from its own programme's PCR, loop after loop: it doesn't drift.
	 */
	@Test
	public void multiProgrammeVideoLoopKeepsEachCopyNearItsPcr() throws Exception {
		int loops = 40;
		MTSSource video = looped(ReDubStreams.videoSpans(20, new int[] {1, 0}, new int[] {19, 16}), loops);
		List<MTSPacket> out = drain(video, ReDubStreams.audio(1, 20 * loops + 100, AUDIO_PCR));
		List<Integer> audio = audioPids(out, 2);
		for (int r = 0; r < 2; r++) {
			int pcrPid = ReDubStreams.videoPid(r);
			int pid = audio.get(r);
			Long pcr = null;
			long least = Long.MAX_VALUE;
			long most = Long.MIN_VALUE;
			int checked = 0;
			for (MTSPacket p : out) {
				if (p.getPid() == pcrPid && TestPackets.readPcr(p) != null) {
					pcr = TestPackets.readPcr(p);
				} else if (p.getPid() == pid && TestPackets.readPts(p) != null && pcr != null) {
					long lead = TestPackets.readPts(p) * 300 - pcr;
					least = Math.min(least, lead);
					most = Math.max(most, lead);
					checked++;
				}
			}
			assertTrue(checked > 4 * loops, "programme " + r + ": " + checked + " PES checked");
			// The lead varies by about one audio PES and one frame over a loop; a drift of even one frame a
			// loop would add 1.6 s over 40.
			long bound = ReDubStreams.audioTime(1) + 2 * ReDubStreams.FRAME;
			assertTrue(most - least <= bound, "programme " + r + ": audio PTS - PCR from " + least / 27_000
					+ " to " + most / 27_000 + " ms");
		}
	}

	/**
	 * One audio packet, in the middle of a PES, has an adaptation field with a PCR flag, running past the
	 * packet's end.
	 * It and the rest of its PES are dropped, once warned about; the audio plays on from the next PES.
	 */
	@Test
	public void malformedAudioPacketIsDropped() throws Exception {
		List<MTSPacket> packets = new ArrayList<>(drain(ReDubStreams.audio(1, 60, AUDIO_PCR)));
		List<Integer> starts = pesStarts(packets, 0x101);
		int bad = starts.get(5) + 1;
		assertEquals(0x101, packets.get(bad).getPid());
		assertNull(TestPackets.readPts(packets.get(bad)));
		byte[] b = TestPackets.bytes(packets.get(bad));
		b[3] = (byte) ((b[3] & 0xcf) | 0x30);
		b[4] = (byte) 200;
		b[5] = 0x10; // and a PCR flag
		packets.set(bad, new MTSPacket(ByteBuffer.wrap(b)));
		List<MTSPacket> out = drain(ReDubStreams.video(1, 50), copies(packets));
		List<MTSPacket> audio = onPid(out, audioPids(out, 1).get(0));
		assertCcsRun(audio);
		List<Long> pts = ptsOn(out, audioPids(out, 1).get(0));
		assertTrue(pts.size() > 7, "PES sent: " + pts.size());
		// PES 5 is cut short: its start went out, the rest didn't. PES 6 went out whole.
		List<MTSPacket> input = onPid(packets, 0x101);
		assertTrue(countBetween(input, 5) > 1);
		assertEquals(0, countBetween(audio, 5));
		assertEquals(countBetween(input, 6), countBetween(audio, 6));
		assertEquals(1, warnings().stream().filter(w -> w.contains("malformed")).count(), warnings().toString());
	}

	/** How many of {@code audio}'s packets follow PES start {@code k}, up to the next PES start. */
	private static int countBetween(List<MTSPacket> audio, int k) {
		int seen = -1;
		int count = 0;
		for (MTSPacket p : audio) {
			if (TestPackets.readPts(p) != null) {
				seen++;
			} else if (seen == k) {
				count++;
			}
		}
		return count;
	}

	@Test
	public void audioJumpIsAbsorbed() throws Exception {
		List<MTSPacket> out = drain(ReDubStreams.video(1, 100), looped(ReDubStreams.audio(1, 20, AUDIO_PCR), 2));
		assertEquals(List.of(), marked(out));
		int loopPes = ptsOn(drain(ReDubStreams.audio(1, 20, AUDIO_PCR)), 0x101).size();
		List<Long> pts = ptsOn(out, audioPids(out, 1).get(0));
		assertTrue(pts.size() > loopPes + 1, "PES sent: " + pts.size());
		double pes = ReDubStreams.audioTime(1) / 300.0;
		for (int k = 1; k < pts.size(); k++) {
			long step = pts.get(k) - pts.get(k - 1);
			assertTrue(Math.abs(step - pes) <= 1, "PES " + k + " step " + step + " vs " + pes);
		}
	}

	/**
	 * The audio input runs twice with no source start, so its jump shows only in its PCR: going back,
	 * leaping forward more than 1 s, or carrying a discontinuity_indicator while running on. Each is
	 * absorbed: the output PTS keep rising by one PES duration across it.
	 */
	@Test
	public void audioPcrJumpIsAbsorbed() throws Exception {
		assertAudioRunsOn("PCR back", ReDubStreams.audio(1, 20, AUDIO_PCR), false);
		assertAudioRunsOn("PCR leaps 2 s", ReDubStreams.audio(1, 20, AUDIO_PCR + 70 * ReDubStreams.FRAME), false);
		assertAudioRunsOn("discontinuity_indicator", ReDubStreams.audio(1, 20, AUDIO_PCR + 20 * ReDubStreams.FRAME), true);
	}

	/** The audio is audio(1, 20) followed by {@code second}; a discontinuity_indicator on the second's first PCR if asked. */
	private void assertAudioRunsOn(String jump, MTSSource second, boolean flagged) throws Exception {
		List<MTSPacket> first = drain(ReDubStreams.audio(1, 20, AUDIO_PCR));
		List<MTSPacket> packets = new ArrayList<>(first);
		boolean marked = !flagged;
		for (MTSPacket p : drain(second)) {
			if (!marked && TestPackets.readPcr(p) != null) {
				byte[] b = TestPackets.bytes(p);
				b[5] |= (byte) 0x80; // discontinuity_indicator
				p = new MTSPacket(ByteBuffer.wrap(b));
				marked = true;
			}
			packets.add(p);
		}
		List<MTSPacket> out = drain(ReDubStreams.video(1, 100), copies(packets));
		assertEquals(List.of(), marked(out), jump);
		int loopPes = ptsOn(first, 0x101).size();
		List<Long> pts = ptsOn(out, audioPids(out, 1).get(0));
		assertTrue(pts.size() > loopPes + 1, jump + ": PES sent: " + pts.size());
		double pes = ReDubStreams.audioTime(1) / 300.0;
		for (int k = 1; k < pts.size(); k++) {
			long step = pts.get(k) - pts.get(k - 1);
			assertTrue(Math.abs(step - pes) <= 1, jump + ": PES " + k + " step " + step + " vs " + pes);
		}
	}

	/**
	 * One audio programme with two streams, of 8- and 5-frame PES. At the loop both re-start at the
	 * later of the two streams' ends.
	 */
	@Test
	public void rebaseFollowsTheLaterEndingStream() throws Exception {
		List<MTSPacket> once = drain(ReDubStreams.audioTwoStreams(20, AUDIO_PCR));
		int countA = ptsOn(once, ReDubStreams.audioPid(0)).size();
		int countB = ptsOn(once, ReDubStreams.SECOND_AUDIO_PID).size();
		List<MTSPacket> out = drain(ReDubStreams.video(1, 100), looped(ReDubStreams.audioTwoStreams(20, AUDIO_PCR), 2));
		List<Integer> audio = audioPids(out, 1);
		assertEquals(2, audio.size());
		List<Long> a = ptsOn(out, audio.get(0));
		List<Long> b = ptsOn(out, audio.get(1));
		assertTrue(a.size() > countA && b.size() > countB);
		double endA = a.get(countA - 1) + TestPackets.aacTicks(ReDubStreams.ADTS_FRAMES) / 300.0;
		double endB = b.get(countB - 1) + TestPackets.aacTicks(ReDubStreams.SECOND_ADTS_FRAMES) / 300.0;
		assertTrue(Math.abs(endA - endB) > 2, "the streams end apart: " + endA + ", " + endB);
		double end = Math.max(endA, endB);
		assertTrue(Math.abs(a.get(countA) - end) <= 1, "first after the loop " + a.get(countA) + " vs " + end);
		assertTrue(Math.abs(b.get(countB) - end) <= 1, "first after the loop " + b.get(countB) + " vs " + end);
	}

	// ---- Table changes ----------------------------------------------------------------------------

	/** {@code sources} played one after the other, each start marked as a source start. */
	private static MTSSource spliced(MTSSource... sources) {
		ProgMTSSource.ProgMTSSourceBuilder builder = ProgMTSSource.builder();
		for (MTSSource source : sources) {
			builder.addSource(source);
		}
		return builder.build();
	}

	/** A PMT section and the position in the output of its last packet. */
	private record PmtAt(int at, PMTSection pmt) {
		List<Integer> audio() {
			return Arrays.stream(pmt.getStreams()).filter(s -> StreamTypes.isAudio(s.getStreamTypeTag()))
					.map(PMTSection.PMTStream::getPid).toList();
		}
	}

	private static List<PmtAt> pmtsAt(List<MTSPacket> packets, int pid) {
		SectionAssembler assembler = new SectionAssembler();
		List<PmtAt> pmts = new ArrayList<>();
		for (int n = 0; n < packets.size(); n++) {
			if (packets.get(n).getPid() == pid) {
				for (SectionAssembler.Section s : assembler.accept(packets.get(n))) {
					pmts.add(new PmtAt(n, PMTSection.parse(s.data().duplicate())));
				}
			}
		}
		return pmts;
	}

	/** Every step between output audio PTS is one PES duration, ± 1. */
	private static void assertPesStepsRun(List<Long> pts) {
		double pes = ReDubStreams.audioTime(1) / 300.0;
		for (int k = 1; k < pts.size(); k++) {
			long step = pts.get(k) - pts.get(k - 1);
			assertTrue(Math.abs(step - pes) <= 1, "PES " + k + " step " + step + " vs " + pes);
		}
	}

	@Test
	public void pcrOnARemovedAudioPidIsKept() throws Exception {
		List<Long> in = onPid(drain(ReDubStreams.videoPcrOnAudio(50)), 0x101).stream().map(TestPackets::readPcr)
				.filter(java.util.Objects::nonNull).toList();
		assertEquals(50, in.size());
		List<MTSPacket> out = drain(ReDubStreams.videoPcrOnAudio(50), ReDubStreams.audio(1, 60, AUDIO_PCR));
		List<MTSPacket> kept = onPid(out, 0x101);
		assertEquals(in, kept.stream().map(TestPackets::readPcr).toList());
		for (MTSPacket p : kept) {
			assertFalse(p.isContainsPayload());
			assertEquals(kept.get(0).getContinuityCounter(), p.getContinuityCounter());
		}
		List<PMTSection> sections = pmts(out, ReDubStreams.pmtPid(0));
		assertFalse(sections.isEmpty());
		for (PMTSection pmt : sections) {
			assertEquals(0x101, pmt.getPcrPid());
			assertTrue(Arrays.stream(pmt.getStreams()).noneMatch(s -> s.getPid() == 0x101));
		}
		List<Integer> audio = audioPids(out, 1);
		assertEquals(1, audio.size());
		assertFalse(onPid(out, audio.get(0)).isEmpty());
	}

	@Test
	public void audioPmtChangeKeepsPidsByPosition() throws Exception {
		assertSoundtrackCarriesOn(ReDubStreams.audioOn(20, AUDIO_PCR, ReDubStreams.videoPid(0), 0x1a1));
	}

	/** As {@link #audioPmtChangeKeepsPidsByPosition}, but the copy's PCR moves too, to 0x1A0. */
	@Test
	public void audioPcrPidChangeIsFollowed() throws Exception {
		assertSoundtrackCarriesOn(ReDubStreams.audioOn(20, AUDIO_PCR, 0x1a0, 0x1a1));
	}

	/** The audio is audio(1, 20) spliced to {@code next}: one output audio PID, unbroken. */
	private void assertSoundtrackCarriesOn(MTSSource next) throws Exception {
		List<MTSPacket> out = drain(ReDubStreams.video(1, 100), spliced(ReDubStreams.audio(1, 20, AUDIO_PCR), next));
		List<PMTSection> sections = pmts(out, ReDubStreams.pmtPid(0));
		int pid = audioPids(out, 1).get(0);
		for (PMTSection pmt : sections) {
			assertEquals(0, pmt.getVersionNumber());
			assertEquals(List.of(pid), new PmtAt(0, pmt).audio());
		}
		int loopPes = ptsOn(drain(ReDubStreams.audio(1, 20, AUDIO_PCR)), 0x101).size();
		List<Long> pts = ptsOn(out, pid);
		assertTrue(pts.size() > loopPes + 1, "PES sent: " + pts.size());
		assertPesStepsRun(pts);
		assertCcsRun(onPid(out, pid));
	}

	/**
	 * The video's PMT changes while its packets are held before ready (the audio starts 10 frames after
	 * its first PCR): 0x101 is audio before the change and private data after it. Each packet goes by
	 * the PMT as of itself: the audio before the change is dropped, the private data after it kept.
	 */
	@Test
	public void videoPmtChangeAppliesFromItself() throws Exception {
		List<MTSPacket> out = drain(ReDubStreams.videoPmtChange(50, 3),
				ReDubStreams.audio(1, 60, AUDIO_PCR, ReDubStreams.LEAD, 10));
		List<MTSPacket> on = onPid(out, 0x101);
		assertEquals(47, on.size());
		assertTrue(on.stream().noneMatch(MTSPacket::isPayloadUnitStartIndicator));
		assertTrue(onPid(out, 0x1a1).isEmpty());
		List<PmtAt> sections = pmtsAt(out, ReDubStreams.pmtPid(0));
		assertEquals(2, sections.size());
		assertTrue(Arrays.stream(sections.get(1).pmt().getStreams()).anyMatch(s -> s.getPid() == 0x101
				&& s.getStreamTypeTag() == 0x06));
		assertEquals(sections.get(0).audio(), sections.get(1).audio());
	}

	/**
	 * The audio splices to a copy that is another programme (number 7) with its PMT on another PID
	 * (0x1010); its source start is on its PAT. The programme at the same PAT position carries on: one
	 * output audio PID, CCs and PES steps unbroken, and the output PMT never changes. Run with the PCR
	 * where it was, and moved to 0x1A0.
	 */
	@Test
	public void audioProgrammeRenumberedKeepsItsAudio() throws Exception {
		assertRenumberedKeepsItsAudio(ReDubStreams.videoPid(0), ReDubStreams.audioPid(0));
		assertRenumberedKeepsItsAudio(0x1a0, 0x1a1);
	}

	private void assertRenumberedKeepsItsAudio(int pcrPid, int audioPid) throws Exception {
		MTSSource audio = spliced(ReDubStreams.audio(1, 20, AUDIO_PCR),
				ReDubStreams.audioAs(7, 0x1010, 20, AUDIO_PCR, pcrPid, audioPid));
		List<MTSPacket> out = drain(ReDubStreams.video(1, 100), audio);
		String which = "PCR 0x" + Integer.toHexString(pcrPid);
		List<PmtAt> sections = pmtsAt(out, ReDubStreams.pmtPid(0));
		assertEquals(List.of(0), sections.stream().map(s -> s.pmt().getVersionNumber()).toList(), which);
		int pid = sections.get(0).audio().get(0);
		int loopPes = ptsOn(drain(ReDubStreams.audio(1, 20, AUDIO_PCR)), 0x101).size();
		List<Long> pts = ptsOn(out, pid);
		assertTrue(pts.size() > loopPes + 1, which + ": PES sent: " + pts.size());
		assertPesStepsRun(pts);
		assertCcsRun(onPid(out, pid));
	}

	/**
	 * Before ready, the video's PMT lists private data on 0x1E00 (ReDub's first audio PID), then drops
	 * it. The held packets go out by the tables as of each: the audio avoids 0x1E00, which carries only
	 * the private data, and no PMT lists a PID twice.
	 */
	@Test
	public void videoPidReleasedBeforeReadyIsNotShared() throws Exception {
		int clash = ReDubPmts.FIRST_AUDIO_PID;
		List<MTSPacket> out = drain(ReDubStreams.videoPrivateUntil(50, clash, 2),
				ReDubStreams.audio(1, 60, AUDIO_PCR, ReDubStreams.LEAD, 10));
		List<PmtAt> sections = pmtsAt(out, ReDubStreams.pmtPid(0));
		assertFalse(sections.isEmpty());
		for (PmtAt s : sections) {
			List<Integer> listed = Arrays.stream(s.pmt().getStreams()).map(PMTSection.PMTStream::getPid).toList();
			assertEquals(listed.size(), Set.copyOf(listed).size(), "PIDs listed: " + listed);
		}
		List<MTSPacket> on = onPid(out, clash);
		assertEquals(2, on.size());
		assertTrue(on.stream().noneMatch(MTSPacket::isPayloadUnitStartIndicator));
		int pid = sections.get(sections.size() - 1).audio().get(0);
		assertNotEquals(clash, pid);
		assertFalse(ptsOn(out, pid).isEmpty());
		assertCcsRun(onPid(out, pid));
	}

	@Test
	public void extraAudioStreamIsAddedAndVersionBumps() throws Exception {
		MTSSource audio = spliced(ReDubStreams.audio(1, 20, AUDIO_PCR), ReDubStreams.audioTwoStreams(20, AUDIO_PCR),
				ReDubStreams.audio(1, 20, AUDIO_PCR));
		List<MTSPacket> out = drain(ReDubStreams.video(1, 100), audio);
		List<PmtAt> sections = pmtsAt(out, ReDubStreams.pmtPid(0));
		assertEquals(List.of(0, 1, 2), sections.stream().map(s -> s.pmt().getVersionNumber()).toList());
		int first = sections.get(0).audio().get(0);
		assertEquals(List.of(first), sections.get(0).audio());
		assertEquals(2, sections.get(1).audio().size());
		assertEquals(first, sections.get(1).audio().get(0));
		int second = sections.get(1).audio().get(1);
		assertNotEquals(first, second);
		assertEquals(List.of(first), sections.get(2).audio());
		// The second stream is sent only while the PMT lists it.
		List<Integer> on = new ArrayList<>();
		for (int n = 0; n < out.size(); n++) {
			if (out.get(n).getPid() == second) {
				on.add(n);
			}
		}
		assertFalse(on.isEmpty());
		assertTrue(on.get(0) > sections.get(1).at() && on.get(on.size() - 1) < sections.get(2).at(), on.toString());
		assertCcsRun(onPid(out, first));
		assertCcsRun(onPid(out, second));
		assertTrue(ptsOn(out, first).stream().anyMatch(java.util.Objects::nonNull));
		List<Long> afterAll = new ArrayList<>();
		for (int n = sections.get(2).at(); n < out.size(); n++) {
			if (out.get(n).getPid() == first && TestPackets.readPts(out.get(n)) != null) {
				afterAll.add(TestPackets.readPts(out.get(n)));
			}
		}
		assertFalse(afterAll.isEmpty(), "audio after the last PMT");
	}

	@Test
	public void videoPidClashMovesTheAudio() throws Exception {
		Logger pmtLog = (Logger) LoggerFactory.getLogger(ReDubPmts.class);
		pmtLog.addAppender(logged);
		try {
			int clash = ReDubPmts.FIRST_AUDIO_PID;
			MTSSource video = spliced(ReDubStreams.video(1, 20), ReDubStreams.videoWithPrivate(20, clash));
			List<MTSPacket> out = drain(video, ReDubStreams.audio(1, 60, AUDIO_PCR));
			List<PmtAt> sections = pmtsAt(out, ReDubStreams.pmtPid(0));
			assertEquals(2, sections.size());
			assertEquals(0, sections.get(0).pmt().getVersionNumber());
			assertEquals(List.of(clash), sections.get(0).audio());
			PmtAt moved = sections.get(1);
			assertEquals(1, moved.pmt().getVersionNumber());
			assertEquals(1, moved.audio().size());
			int pid = moved.audio().get(0);
			assertNotEquals(clash, pid);
			assertTrue(Arrays.stream(moved.pmt().getStreams()).anyMatch(s -> s.getPid() == clash && s.getStreamTypeTag() == 0x06));
			List<String> moves = warnings().stream().filter(w -> w.contains("moving")).toList();
			assertEquals(1, moves.size(), moves.toString());
			assertTrue(moves.get(0).contains("0x1e00"), moves.get(0));
			// Before the move, the clash PID is the audio; after it, only the video's private data.
			List<MTSPacket> before = onPid(out.subList(0, moved.at()), clash);
			List<MTSPacket> after = onPid(out.subList(moved.at(), out.size()), clash);
			assertTrue(before.stream().anyMatch(MTSPacket::isPayloadUnitStartIndicator));
			assertEquals(20, after.size());
			assertTrue(after.stream().noneMatch(MTSPacket::isPayloadUnitStartIndicator));
			assertTrue(onPid(out.subList(0, moved.at()), pid).isEmpty());
			assertFalse(ptsOn(out.subList(moved.at(), out.size()), pid).isEmpty());
			assertCcsRun(onPid(out, pid));
		} finally {
			pmtLog.detachAppender(logged);
		}
	}

	/**
	 * Programme 2's PMT starts using the PID of programme 1's audio: programme 1's audio moves, and its
	 * PMT, which the video input does not send again, is sent anew with the new PID.
	 */
	@Test
	public void videoPidClashInAnotherProgrammeResendsItsPmt() throws Exception {
		Logger pmtLog = (Logger) LoggerFactory.getLogger(ReDubPmts.class);
		pmtLog.addAppender(logged);
		try {
			int clash = ReDubPmts.FIRST_AUDIO_PID;
			List<MTSPacket> out = drain(ReDubStreams.videoSecondPmtChange(50, 20, clash),
					ReDubStreams.audio(1, 60, AUDIO_PCR));
			List<PmtAt> first = pmtsAt(out, ReDubStreams.pmtPid(0));
			List<PmtAt> second = pmtsAt(out, ReDubStreams.pmtPid(1));
			assertEquals(2, first.size());
			assertEquals(2, second.size());
			assertEquals(List.of(clash), first.get(0).audio());
			PmtAt moved = first.get(1);
			assertEquals(1, moved.pmt().getVersionNumber());
			int pid = moved.audio().get(0);
			assertNotEquals(clash, pid);
			assertNotEquals(second.get(1).audio().get(0), pid);
			assertTrue(moved.at() > second.get(1).at());
			assertEquals(1, warnings().stream().filter(w -> w.contains("moving")).count(), warnings().toString());
			List<MTSPacket> after = onPid(out.subList(second.get(1).at(), out.size()), clash);
			assertEquals(30, after.size());
			assertTrue(after.stream().noneMatch(MTSPacket::isPayloadUnitStartIndicator));
			assertTrue(onPid(out.subList(0, moved.at()), pid).isEmpty());
			assertFalse(ptsOn(out, pid).isEmpty());
		} finally {
			pmtLog.detachAppender(logged);
		}
	}

	/**
	 * The video splices to a copy whose PCR is on 0x101 (its audio PID) instead of 0x100: a new clock.
	 * The audio waits for it, and carries on in its timebase from the mark with no PES lost.
	 */
	@Test
	public void videoPcrPidChangeKeepsTheAudio() throws Exception {
		List<MTSPacket> out = drain(spliced(ReDubStreams.video(1, 20), ReDubStreams.videoPcrOnAudio(20)),
				ReDubStreams.audio(1, 60, AUDIO_PCR));
		List<Long> pcrs = new ArrayList<>();
		for (MTSPacket p : out) {
			Long pcr = p.getPid() == 0x100 || p.getPid() == 0x101 ? TestPackets.readPcr(p) : null;
			if (pcr != null) {
				pcrs.add(pcr);
			}
		}
		assertEquals(40, pcrs.size());
		assertEquals(19 * ReDubStreams.FRAME, pcrs.get(19));
		assertEquals(0L, pcrs.get(20));
		assertAudioTimebaseSwitchesAtTheMark(out, ptsOn(drain(ReDubStreams.audio(1, 60, AUDIO_PCR)), 0x101),
				audioPids(out, 1).get(0), 20 * ReDubStreams.FRAME);
	}

	/**
	 * The video splices from two programmes to one, its new PAT either first or after a packet that
	 * carries the source start (so audio waits for programme 2's clock until the PAT drops it).
	 */
	@Test
	public void videoPatChangeRematches() throws Exception {
		assertVideoPatChangeRematches(ReDubStreams.video(1, 20));
		List<MTSPacket> second = drain(ReDubStreams.video(1, 20));
		MTSPacket other = onPid(second, ReDubStreams.OTHER_PID).get(0);
		List<MTSPacket> markFirst = new ArrayList<>(List.of(other));
		second.stream().filter(p -> p != other).forEach(markFirst::add);
		assertVideoPatChangeRematches(copies(markFirst));
	}

	private void assertVideoPatChangeRematches(MTSSource next) throws Exception {
		List<MTSPacket> out = drain(spliced(ReDubStreams.video(2, 20), next), ReDubStreams.audio(1, 60, AUDIO_PCR));
		List<Integer> audio = audioPids(out, 2);
		List<Integer> pats = new ArrayList<>();
		for (int n = 0; n < out.size(); n++) {
			if (out.get(n).getPid() == 0) {
				pats.add(n);
			}
		}
		assertEquals(2, pats.size());
		int at = pats.get(1);
		List<MTSPacket> before = out.subList(0, at);
		List<MTSPacket> after = out.subList(at, out.size());
		assertFalse(ptsOn(before, audio.get(1)).isEmpty());
		assertFalse(ptsOn(after, audio.get(0)).isEmpty(), "programme 1 gets audio after the new PAT");
		assertTrue(onPid(after, audio.get(1)).isEmpty(), "programme 2's audio after the new PAT");
		assertTrue(onPid(after, ReDubStreams.pmtPid(1)).isEmpty());
		assertTrue(onPid(out, ReDubStreams.audioPid(1)).isEmpty(), "the video's own audio of programme 2");
		assertCcsRun(onPid(out, audio.get(0)));
	}

	/**
	 * The audio splices from one programme to two, the second file's audio leading its PCR by less
	 * (0.2 s, not 0.7 s). Video programme 2 changes source, from its copy of audio programme 1 to audio
	 * programme 2; its soundtrack must carry on from where its audio ended, not go back. Run with the
	 * source start on the PAT; on a packet before it; and with programme 2's first PCR before
	 * programme 1's first audio (the PAT and two PMTs are the first 3 packets).
	 */
	@Test
	public void rematchedProgrammeCarriesOnFromItsAudioEnd() throws Exception {
		assertRematchCarriesOn(ReDubStreams.audio(2, 40, AUDIO_PCR, 18_000, 0));
		List<MTSPacket> second = drain(ReDubStreams.audio(2, 40, AUDIO_PCR, 18_000, 0));
		MTSPacket pcr = second.stream().filter(p -> TestPackets.readPcr(p) != null).findFirst().orElseThrow();
		List<MTSPacket> markFirst = new ArrayList<>(List.of(pcr));
		second.stream().filter(p -> p != pcr).forEach(markFirst::add);
		assertRematchCarriesOn(copies(markFirst));
		// Programme 2's first PCR comes before programme 1's first audio, as in two_programs_h264_aac.ts.
		MTSPacket pcr2 = second.stream().filter(p -> p.getPid() == ReDubStreams.videoPid(1)).findFirst().orElseThrow();
		List<MTSPacket> pcr2First = new ArrayList<>(second.subList(0, 3));
		pcr2First.add(pcr2);
		second.subList(3, second.size()).stream().filter(p -> p != pcr2).forEach(pcr2First::add);
		assertRematchCarriesOn(copies(pcr2First));
	}

	private void assertRematchCarriesOn(MTSSource next) throws Exception {
		List<MTSPacket> out = drain(ReDubStreams.video(2, 100), spliced(ReDubStreams.audio(1, 20, AUDIO_PCR), next));
		List<Integer> pids = audioPids(out, 2);
		for (int pid : pids) {
			List<Long> pts = ptsOn(out, pid);
			int loopPes = ptsOn(drain(ReDubStreams.audio(1, 20, AUDIO_PCR)), 0x101).size();
			assertTrue(pts.size() > loopPes + 1, "PES sent: " + pts.size());
			assertPesStepsRun(pts);
			assertCcsRun(onPid(out, pid));
		}
	}

	/**
	 * The audio splices from one programme to two: video programme 2 now gets audio programme 2, on the
	 * same PID, its counters unbroken, and carrying on within a second of its picture.
	 */
	@Test
	public void audioPatChangeRematches() throws Exception {
		MTSSource audio = spliced(ReDubStreams.audio(1, 20, AUDIO_PCR), ReDubStreams.audio(2, 40, AUDIO_PCR));
		List<MTSPacket> out = drain(ReDubStreams.video(2, 100), audio);
		List<Integer> pids = audioPids(out, 2);
		for (int i = 0; i < 2; i++) {
			List<MTSPacket> copies = onPid(out, pids.get(i));
			assertCcsRun(copies);
			List<Integer> streamIds = copies.stream().filter(p -> TestPackets.readPts(p) != null)
					.map(p -> TestPackets.bytes(p)[4 + 3] & 0xff).toList();
			// Programme 1 keeps audio programme 1 (stream_id 0xC0); programme 2 switches to audio programme 2 (0xC1).
			int switched = i == 0 ? streamIds.size() : streamIds.indexOf(0xc1);
			assertTrue(switched > 0, streamIds.toString());
			assertTrue(streamIds.subList(0, switched).stream().allMatch(id -> id == 0xc0), streamIds.toString());
			assertTrue(streamIds.subList(switched, streamIds.size()).stream().allMatch(id -> id == 0xc1),
					streamIds.toString());
		}
		// Audio programme 2's copy plays within a second of programme 2's picture.
		for (int n = 0; n < out.size(); n++) {
			MTSPacket p = out.get(n);
			if (p.getPid() != pids.get(1) || TestPackets.readPts(p) == null) {
				continue;
			}
			Long next = null;
			for (int m = n + 1; m < out.size() && next == null; m++) {
				if (out.get(m).getPid() == ReDubStreams.videoPid(1)) {
					next = TestPackets.readPcr(out.get(m));
				}
			}
			if (next != null) {
				long pts27 = TestPackets.readPts(p) * 300;
				assertTrue(Math.abs(pts27 - next) <= 27_000_000L, "audio PTS " + pts27 + " vs next PCR " + next);
			}
		}
		assertEquals(List.of(), warnings());
	}
}
