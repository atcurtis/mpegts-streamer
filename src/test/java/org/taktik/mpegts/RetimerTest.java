package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.taktik.mpegts.TestPackets.payload;
import static org.taktik.mpegts.TestPackets.pcr;
import static org.taktik.mpegts.TestPackets.pcrWithPes;
import static org.taktik.mpegts.TestPackets.pes;
import static org.taktik.mpegts.TestPackets.readDts;
import static org.taktik.mpegts.TestPackets.readPcr;
import static org.taktik.mpegts.TestPackets.readPts;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

public class RetimerTest {

	private static final long SECOND = 27_000_000L;
	private static final long FORTY_MS = SECOND / 25;
	/** With nothing known of the new source, its PCR maps one 90 kHz tick after the latest timestamp sent. */
	private static final long AFTER = 300;

	private Retimer retimer;

	private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

	@BeforeEach
	public void setUp() {
		retimer = new Retimer(SECOND, 8);
		retimer.updateProgram(4096, 256, new int[] {256, 257});
		logged.start();
		((Logger) LoggerFactory.getLogger(Retimer.class)).addAppender(logged);
	}

	@AfterEach
	public void tearDown() {
		((Logger) LoggerFactory.getLogger(Retimer.class)).detachAppender(logged);
	}

	private List<String> reanchorMessages() {
		return logged.list.stream().map(ILoggingEvent::getFormattedMessage)
				.filter(m -> m.startsWith("Re-anchored")).toList();
	}

	private Retimer.Scheduled only(List<Retimer.Scheduled> sent) {
		assertEquals(1, sent.size(), "expected exactly one packet to be released");
		return sent.get(0);
	}

	@Test
	public void firstPcrAnchorsAtNow() {
		Retimer.Scheduled s = only(retimer.process(pcr(256, 5_000_000), 1000));
		assertEquals(1000, s.sendAtTicks());
		assertEquals(1000L, readPcr(s.packet()));
	}

	@Test
	public void smallGapKeepsOffset() {
		long first = only(retimer.process(pcr(256, 5_000_000), 1000)).sendAtTicks();
		Retimer.Scheduled s = only(retimer.process(pcr(256, 5_000_000 + SECOND / 2), 2000));
		assertEquals(first + SECOND / 2, s.sendAtTicks());
		assertEquals(first + SECOND / 2, readPcr(s.packet()));
	}

	@Test
	public void bigGapReanchors() {
		long first = only(retimer.process(pcr(256, 5_000_000), 1000)).sendAtTicks();
		Retimer.Scheduled s = only(retimer.process(pcr(256, 5_000_000 + 2 * SECOND), first + 100));
		assertEquals(first + 100, s.sendAtTicks());
		assertEquals(first + 100, readPcr(s.packet()));
	}

	@Test
	public void discontinuityIndicatorReanchors() {
		long first = only(retimer.process(pcr(256, 5_000_000), 1000)).sendAtTicks();
		Retimer.Scheduled s = only(retimer.process(pcr(256, 5_000_000 + FORTY_MS, true), first + 5));
		assertEquals(first + 5, s.sendAtTicks());
	}

	@Test
	public void backwardsPcrReanchors() {
		Retimer.Scheduled first = only(retimer.process(pcrWithPes(256, 50_000_000, 200_000, null), 0));
		long latestSent = readPts(first.packet()) * 300;
		Retimer.Scheduled s = only(retimer.process(pcr(256, 10_000_000), 500));
		assertEquals(Math.max(500, latestSent + AFTER), s.sendAtTicks());
	}

	@Test
	public void fallingBehindReanchorsAtNow() {
		long first = only(retimer.process(pcr(256, 5_000_000), 0)).sendAtTicks();
		long now = first + 3 * SECOND;
		Retimer.Scheduled s = only(retimer.process(pcr(256, 5_000_000 + FORTY_MS), now));
		assertEquals(now, s.sendAtTicks());
		assertEquals(now, readPcr(s.packet()));
	}

	@Test
	public void sourceStartWaitsForLatestTimestamp() {
		Retimer.Scheduled first = only(retimer.process(pcrWithPes(256, 0, 90_000, null), 0));
		long latestPts = readPts(first.packet());
		MTSPacket splice = pcr(256, 77_000_000);
		splice.setSourceStart(true);
		Retimer.Scheduled s = only(retimer.process(splice, 10));
		assertEquals(latestPts * 300 + AFTER, s.sendAtTicks());
		assertEquals(latestPts * 300 + AFTER, readPcr(s.packet()));
	}

	@Test
	public void ptsAndDtsShiftWithProgramOffset() {
		long offset = 1000 - 5_000_000;
		retimer.process(pcr(256, 5_000_000), 1000);
		Retimer.Scheduled s = only(retimer.process(pes(257, 120_000, 117_000L), 1000));
		assertEquals(Retimer.NO_WAIT, s.sendAtTicks());
		assertEquals(120_000 + offset / 300, readPts(s.packet()));
		assertEquals(117_000 + offset / 300, readDts(s.packet()));
	}

	@Test
	public void packetsBeforeFirstPcrAreHeldThenReleasedInOrder() {
		MTSPacket a = pes(257, 120_000, null);
		MTSPacket b = payload(257);
		MTSPacket c = pcr(256, 5_000_000);
		assertTrue(retimer.process(a, 0).isEmpty());
		assertTrue(retimer.process(b, 0).isEmpty());
		List<Retimer.Scheduled> sent = retimer.process(c, 700);
		assertEquals(3, sent.size());
		assertSame(a, sent.get(0).packet());
		assertSame(b, sent.get(1).packet());
		assertSame(c, sent.get(2).packet());
		for (Retimer.Scheduled s : sent) {
			assertEquals(700, s.sendAtTicks());
		}
		assertEquals(120_000 + (700 - 5_000_000) / 300, readPts(a));
	}

	@Test
	public void heldPacketsAreBoundedAndDropOldest() {
		List<MTSPacket> held = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			MTSPacket p = payload(257);
			held.add(p);
			assertTrue(retimer.process(p, 0).isEmpty());
		}
		List<Retimer.Scheduled> sent = retimer.process(pcr(256, 5_000_000), 0);
		assertEquals(9, sent.size());
		for (int i = 0; i < 8; i++) {
			assertSame(held.get(i + 2), sent.get(i).packet());
		}
	}

	@Test
	public void unknownPidPassesThroughUnchanged() {
		retimer.process(pcr(256, 5_000_000), 1000);
		MTSPacket p = payload(600);
		byte[] before = TestPackets.bytes(p);
		Retimer.Scheduled s = only(retimer.process(p, 1000));
		assertEquals(Retimer.NO_WAIT, s.sendAtTicks());
		assertArrayEquals(before, TestPackets.bytes(s.packet()));
	}

	@Test
	public void timedPacketsOnUnknownPidsAreDropped() {
		// e.g. the next source's media arriving before its PAT/PMT: its clock is not ours.
		retimer.process(pcr(256, 5_000_000), 1000);
		assertTrue(retimer.process(pes(600, 1000, null), 1000).isEmpty());
		assertTrue(retimer.process(pcr(601, 9_000_000), 1000).isEmpty());
	}

	@Test
	public void laterProgramAnchorsAtNowNotAtStaleAnchor() {
		retimer.process(pcrWithPes(256, 5_000_000, 20_000, null), 0);
		long now = 100 * SECOND;
		// The PMT moves the PCR to another PID: that program must re-anchor at now, not at time 0.
		retimer.updateProgram(4096, 300, new int[] {256, 257});
		Retimer.Scheduled s = only(retimer.process(pcr(300, 7_000_000), now));
		assertEquals(now, s.sendAtTicks());
	}

	@Test
	public void heldDropsWarnOncePerUnanchoredPeriod() {
		ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(Retimer.class);
		ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender = new ch.qos.logback.core.read.ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			for (int i = 0; i < 20; i++) {
				retimer.process(payload(257), 0);
			}
			long warnings = appender.list.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN).count();
			assertEquals(1, warnings);
		} finally {
			logger.detachAppender(appender);
		}
	}

	@Test
	public void nullPidIsNeverAProgramPcrPid() {
		// PCR_PID 0x1FFF means the program has no PCR; null packets must not be held for it.
		retimer.updateProgram(4096, 0x1FFF, new int[] {256});
		Retimer.Scheduled s = only(retimer.process(payload(0x1FFF), 0));
		assertEquals(Retimer.NO_WAIT, s.sendAtTicks());
	}

	@Test
	public void pesWithoutTimestampHeaderIsNotRewritten() {
		retimer.process(pcr(256, 5_000_000), 1000);
		// A padding stream (stream_id 0xBE) has no PES header fields; bytes 7-13 are data.
		byte[] raw = TestPackets.bytes(pes(257, 120_000, 117_000L));
		raw[7] = (byte) 0xbe;
		byte[] expected = raw.clone();
		MTSPacket p = new MTSPacket(java.nio.ByteBuffer.wrap(raw));
		Retimer.Scheduled s = only(retimer.process(p, 1000));
		assertArrayEquals(expected, TestPackets.bytes(s.packet()));
	}

	@Test
	public void dedicatedPcrPidAnchorsProgram() {
		retimer = new Retimer(SECOND, 8);
		retimer.updateProgram(4096, 300, new int[] {256, 257});
		Retimer.Scheduled anchor = only(retimer.process(pcr(300, 9_000_000), 2000));
		assertEquals(2000, anchor.sendAtTicks());
		Retimer.Scheduled s = only(retimer.process(pes(256, 40_000, null), 2000));
		assertEquals(40_000 + (2000 - 9_000_000) / 300, readPts(s.packet()));
	}

	@Test
	public void twoProgramsMapToSameClock() {
		retimer.updateProgram(4097, 512, new int[] {512});
		Retimer.Scheduled a = only(retimer.process(pcr(256, 1_000_000), 0));
		Retimer.Scheduled b = only(retimer.process(pcr(512, 900_000_000), 0));
		assertEquals(0L, readPcr(a.packet()));
		assertEquals(0L, readPcr(b.packet()));
	}

	@Test
	public void reanchorLogSaysHowLongTheOutputPaused() {
		only(retimer.process(pcrWithPes(256, 0, 90_000, null), 0)); // sent at 0, PTS 1 s
		MTSPacket splice = pcr(256, 90_000_000);
		splice.setSourceStart(true);
		Retimer.Scheduled s = only(retimer.process(splice, 10));
		assertEquals(SECOND + AFTER, s.sendAtTicks());
		assertEquals(List.of("Re-anchored output timebase (new source): output paused 1000 ms"), reanchorMessages());
	}

	@Test
	public void reanchorIsLoggedOnceForClocksAnchoringTogether() {
		retimer.updateProgram(4097, 512, new int[] {512});
		only(retimer.process(pcr(256, 0), 0));
		only(retimer.process(pcr(512, 0), 0));
		MTSPacket splice = pcr(256, 90_000_000);
		splice.setSourceStart(true);
		only(retimer.process(splice, 2 * FORTY_MS));
		only(retimer.process(pcr(512, 90_000_000), 2 * FORTY_MS));
		assertEquals(List.of("Re-anchored output timebase (new source): output paused 80 ms"), reanchorMessages());
	}

	@Test
	public void firstAnchorHasNoKnownGap() {
		only(retimer.process(pcrWithPes(256, 0, 90_000, null), 0));
		assertEquals(1, retimer.anchorCount());
		assertEquals(null, retimer.lastAnchorGapTicks(), "nothing came before it to continue from");
	}

	@Test
	public void seamlessSpliceHasNoGap() {
		only(retimer.process(pcrWithPes(256, 0, 90_000, null), 0));
		MTSPacket splice = pcr(256, 90_000_000);
		splice.setSourceStart(true);
		MTSPacket firstFrame = pes(256, 90_000_000 / 300 + 45_000, null);
		only(retimer.process(splice, 10, List.of(firstFrame)));
		assertEquals(2, retimer.anchorCount());
		assertEquals(0L, retimer.lastAnchorGapTicks());
	}

	@Test
	public void spliceGapIsTheLargestAmongTheStreams() {
		only(retimer.process(pcrWithPes(256, 0, 90_000, null), 0)); // video at 1 s
		only(retimer.process(pes(257, 90_000, null), 0));              // audio at 1 s
		MTSPacket splice = pcr(256, 90_000_000);
		splice.setSourceStart(true);
		List<MTSPacket> ahead = List.of(
				pes(256, 300_000 + 45_000, null), // video leads its PCR by 0.5 s
				pes(257, 300_000 + 9_000, null)); // audio by 0.1 s: audio sets the anchor
		only(retimer.process(splice, 10, ahead));
		assertEquals(SECOND * 4 / 10, retimer.lastAnchorGapTicks(), "video starts 0.4 s later than it could");
	}

	@Test
	public void spliceGapIsUnknownWithoutLookAhead() {
		only(retimer.process(pcrWithPes(256, 0, 90_000, null), 0));
		MTSPacket splice = pcr(256, 90_000_000);
		splice.setSourceStart(true);
		only(retimer.process(splice, 10));
		assertEquals(null, retimer.lastAnchorGapTicks());
	}

	@Test
	public void spliceGapIncludesTimeTheOutputFellBehind() {
		only(retimer.process(pcrWithPes(256, 0, 90_000, null), 0));
		MTSPacket splice = pcr(256, 90_000_000);
		splice.setSourceStart(true);
		MTSPacket firstFrame = pes(256, 90_000_000 / 300 + 45_000, null);
		long now = 40_000_000;
		Retimer.Scheduled s = only(retimer.process(splice, now, List.of(firstFrame)));
		assertEquals(now, s.sendAtTicks());
		assertEquals(now - (SECOND + AFTER - SECOND / 2), retimer.lastAnchorGapTicks());
	}

	@Test
	public void lookAheadLetsTheNewSourceFollowOnDirectly() {
		Retimer.Scheduled first = only(retimer.process(pcrWithPes(256, 0, 90_000, null), 0));
		long latestSent = readPts(first.packet()) * 300;
		MTSPacket splice = pcr(256, 90_000_000);
		splice.setSourceStart(true);
		// The new source's first frame is 0.5 s after its first PCR.
		MTSPacket firstFrame = pes(256, 90_000_000 / 300 + 45_000, null);
		Retimer.Scheduled s = only(retimer.process(splice, 10, List.of(firstFrame)));
		assertEquals(latestSent + AFTER - SECOND / 2, s.sendAtTicks(), "the PCR comes 0.5 s before the frame it leads");
		only(retimer.process(firstFrame, 10));
		assertEquals(latestSent / 300 + 1, readPts(firstFrame), "the first new frame directly follows the last");
	}

	private List<String> warnings() {
		return logged.list.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
				.map(ILoggingEvent::getFormattedMessage).toList();
	}

	/** Video and audio at 1 s, then a splice whose look-ahead holds only the new source's first frame. */
	private void spliceWithShortLookAhead(long sourcePcr) {
		only(retimer.process(pcrWithPes(256, 0, 90_000, null), 0));
		only(retimer.process(pes(257, 90_000, null), 0));
		MTSPacket splice = pcr(256, sourcePcr);
		splice.setSourceStart(true);
		only(retimer.process(splice, 10, List.of(pes(256, sourcePcr / 300 + 45_000, null))));
	}

	@Test
	public void lookAheadThatRunsOutBeforeAStreamIsFoundWarns() {
		spliceWithShortLookAhead(90_000_000);
		List<String> warnings = warnings();
		assertEquals(1, warnings.size(), warnings.toString());
		assertTrue(warnings.get(0).contains("PID 257"), warnings.get(0));
		assertTrue(warnings.get(0).contains("1 packet"), warnings.get(0));
	}

	@Test
	public void lookAheadRunningOutWarnsOnlyOnce() {
		spliceWithShortLookAhead(90_000_000);
		MTSPacket splice = pcr(256, 180_000_000);
		splice.setSourceStart(true);
		only(retimer.process(splice, 20, List.of(pes(256, 180_000_000 / 300 + 45_000, null))));
		assertEquals(1, warnings().size(), warnings().toString());
	}

	@Test
	public void streamMissingFromAWholeSecondOfLookAheadDoesNotWarn() {
		only(retimer.process(pcrWithPes(256, 0, 90_000, null), 0));
		only(retimer.process(pes(257, 90_000, null), 0));
		MTSPacket splice = pcr(256, 90_000_000);
		splice.setSourceStart(true);
		List<MTSPacket> ahead = List.of(pes(256, 90_000_000 / 300 + 45_000, null),
				pcr(256, 90_000_000 + SECOND + FORTY_MS), pes(257, 90_000_000 / 300 + 99_000, null));
		only(retimer.process(splice, 10, ahead));
		assertEquals(List.of(), warnings(), "the look-ahead covered the whole second the Retimer searches");
	}

	/** AAC frames of 1024 samples at 44.1 kHz. */
	private static long aacTicks(int frames) {
		return frames * 1024L * SECOND / 44_100;
	}

	/**
	 * An audio PES of ADTS frames (44.1 kHz, one raw data block each) of {@code frameBytes} bytes,
	 * split into TS packets. With 167-byte frames the second frame's header straddles two packets.
	 */
	private static List<MTSPacket> adtsPes(int pid, long pts, int frames, int frameBytes) {
		java.io.ByteArrayOutputStream pes = new java.io.ByteArrayOutputStream();
		byte[] header = {0, 0, 1, (byte) 0xc0, 0, 0, (byte) 0x80, (byte) 0x80, 5, 0, 0, 0, 0, 0};
		header[9] = (byte) (0x21 | ((pts >> 29) & 0x0e));
		header[10] = (byte) (pts >> 22);
		header[11] = (byte) (((pts >> 14) & 0xfe) | 1);
		header[12] = (byte) (pts >> 7);
		header[13] = (byte) (((pts << 1) & 0xfe) | 1);
		pes.writeBytes(header);
		for (int f = 0; f < frames; f++) {
			byte[] frame = new byte[frameBytes];
			frame[0] = (byte) 0xff;
			frame[1] = (byte) 0xf1; // MPEG-4, layer 0, no CRC
			frame[2] = (byte) (0x40 | (4 << 2)); // AAC LC, 44.1 kHz
			frame[3] = (byte) (0x80 | ((frameBytes >> 11) & 3)); // 2 channels
			frame[4] = (byte) (frameBytes >> 3);
			frame[5] = (byte) (((frameBytes & 7) << 5) | 0x1f);
			frame[6] = (byte) 0xfc; // one raw data block
			pes.writeBytes(frame);
		}
		byte[] bytes = pes.toByteArray();
		List<MTSPacket> packets = new java.util.ArrayList<>();
		for (int o = 0; o < bytes.length; o += 184) {
			int n = Math.min(184, bytes.length - o);
			byte[] p = new byte[188];
			java.util.Arrays.fill(p, (byte) 0xff);
			p[0] = 0x47;
			p[1] = (byte) ((o == 0 ? 0x40 : 0) | ((pid >> 8) & 0x1f));
			p[2] = (byte) pid;
			int start = 4;
			if (n < 184) {
				p[3] = 0x30;
				p[4] = (byte) (183 - n);
				if (183 - n > 0) {
					p[5] = 0;
				}
				start = 188 - n;
			} else {
				p[3] = 0x10;
			}
			System.arraycopy(bytes, o, p, start, n);
			packets.add(new MTSPacket(java.nio.ByteBuffer.wrap(p)));
		}
		return packets;
	}

	@Test
	public void spliceFollowsTheEndOfAShortLastAacPes() {
		long start = 5 * SECOND; // the source's clock maps onto the output's 5 s later
		only(retimer.process(pcrWithPes(256, 0, 90_000, null), start)); // video at 1 s
		long pts = 90_000;
		long lastPts = 0;
		for (int frames : new int[] {16, 16, 5}) { // ffmpeg's 16 frames a PES, the last one short
			for (MTSPacket p : adtsPes(257, pts, frames, 167)) {
				retimer.process(p, start);
			}
			lastPts = pts;
			pts += aacTicks(frames) / 300;
		}
		MTSPacket splice = pcr(256, 90_000_000);
		splice.setSourceStart(true);
		long lead = SECOND / 10;
		List<MTSPacket> ahead = List.of(
				pes(256, (90_000_000 + lead) / 300, null),
				adtsPes(257, (90_000_000 + lead) / 300, 16, 167).get(0));
		Retimer.Scheduled s = only(retimer.process(splice, start + 10, ahead));
		assertEquals(start + lastPts * 300 + aacTicks(5) - lead, s.sendAtTicks(),
				"the new audio follows the 5 frames of the last PES, not a whole 16-frame step");
	}

	@Test
	public void streamThatIsNotAdtsKeepsThePesStep() {
		only(retimer.process(pcrWithPes(256, 0, 90_000, null), 0));
		only(retimer.process(pes(257, 90_000, null), 0));
		only(retimer.process(pes(257, 90_000 + 9_000, null), 0)); // 0.1 s steps, contents unknown
		MTSPacket splice = pcr(256, 90_000_000);
		splice.setSourceStart(true);
		List<MTSPacket> ahead = List.of(pes(256, 90_000_000 / 300, null), pes(257, 90_000_000 / 300, null));
		Retimer.Scheduled s = only(retimer.process(splice, 10, ahead));
		assertEquals((90_000 + 9_000) * 300L + SECOND / 10, s.sendAtTicks());
	}

	@Test
	public void newProgramsAfterSpliceShareAnchor() {
		only(retimer.process(pcrWithPes(256, 0, 90_000, null), 0));
		MTSPacket start = payload(0x11); // e.g. an SI packet that begins the new source
		start.setSourceStart(true);
		retimer.process(start, 10);
		retimer.retainPrograms(TestPackets.bits(5000, 5001));
		retimer.updateProgram(5000, 512, new int[] {512});
		retimer.updateProgram(5001, 513, new int[] {513});
		Retimer.Scheduled first = only(retimer.process(pcr(512, 123_456_000), 20));
		Retimer.Scheduled second = only(retimer.process(pcr(513, 987_000_000), 50));
		assertEquals(90_000L * 300 + AFTER, first.sendAtTicks());
		assertEquals(first.sendAtTicks(), second.sendAtTicks());
		assertTrue(retimer.process(pes(257, 1, null), 60).isEmpty(),
				"a timed packet on the old program's PID is dropped, not sent on a foreign clock");
	}

	@Test
	public void programsSharingAPcrPidBothAnchor() {
		retimer.updateProgram(4097, 256, new int[] {258});
		MTSPacket early = pes(258, 50_000, null);
		assertTrue(retimer.process(early, 0).isEmpty(), "held until the shared PCR");
		List<Retimer.Scheduled> sent = retimer.process(pcr(256, 5_000_000), 1000);
		assertEquals(2, sent.size());
		assertSame(early, sent.get(0).packet());
		long offset = 1000 - 5_000_000;
		assertEquals(50_000 + offset / 300, readPts(early));
		Retimer.Scheduled later = only(retimer.process(pes(258, 60_000, null), 1000));
		assertEquals(60_000 + offset / 300, readPts(later.packet()));
		// The first program shares the clock, so it is anchored too.
		Retimer.Scheduled other = only(retimer.process(pes(257, 70_000, null), 1000));
		assertEquals(70_000 + offset / 300, readPts(other.packet()));
	}

	@Test
	public void outlyingPtsDoesNotDelayNextAnchor() {
		retimer.process(pcrWithPes(256, 0, 90_000, null), 0); // normal lead: 1 s
		retimer.process(pes(257, 90_000L * 3600, null), 0);   // corrupt: an hour ahead
		MTSPacket splice = pcr(256, 77_000_000);
		splice.setSourceStart(true);
		Retimer.Scheduled s = only(retimer.process(splice, 10));
		assertEquals(90_000L * 300 + AFTER, s.sendAtTicks(), "anchored after the normal PTS, not the outlier");
	}

	@Test
	public void maxTimestampLeadIsConfigurable() {
		retimer = new Retimer(SECOND, 2 * SECOND, 8);
		retimer.updateProgram(4096, 256, new int[] {256, 257});
		retimer.process(pcrWithPes(256, 0, 90_000, null), 0);  // 1 s lead: counted
		retimer.process(pes(257, 90_000L * 3, null), 0);        // 3 s lead: beyond 2 s, ignored
		MTSPacket splice = pcr(256, 77_000_000);
		splice.setSourceStart(true);
		assertEquals(90_000L * 300 + AFTER, only(retimer.process(splice, 10)).sendAtTicks());
	}

	@Test
	public void stallBeforeNextPcrHoldsPacketsAndReanchors() {
		retimer.process(pcr(256, 5_000_000), 0);
		long now = 3 * SECOND; // the source stalled for 3 s
		MTSPacket afterStall = pes(257, 20_000, null);
		assertTrue(retimer.process(afterStall, now).isEmpty(), "held: the old offset is stale");
		List<Retimer.Scheduled> sent = retimer.process(pcr(256, 5_000_000 + FORTY_MS), now + 10);
		assertEquals(2, sent.size());
		assertSame(afterStall, sent.get(0).packet());
		assertEquals(now + 10, sent.get(1).sendAtTicks());
		long newOffset = now + 10 - (5_000_000 + FORTY_MS);
		assertEquals(20_000 + newOffset / 300, readPts(afterStall));
	}

	@Test
	public void discardHeldReportsAndClearsHeldPackets() {
		retimer.process(payload(257), 0);
		retimer.process(payload(257), 0);
		assertEquals(2, retimer.discardHeld());
		assertEquals(0, retimer.discardHeld());
	}
}
