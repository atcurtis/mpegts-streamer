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
}
