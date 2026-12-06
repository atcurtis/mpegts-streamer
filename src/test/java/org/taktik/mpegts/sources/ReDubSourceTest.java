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
}
