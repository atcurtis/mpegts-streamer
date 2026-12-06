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
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class RetimerTest {

	private static final long SECOND = 27_000_000L;
	private static final long FORTY_MS = SECOND / 25;

	private Retimer retimer;

	@BeforeEach
	public void setUp() {
		retimer = new Retimer(SECOND, 8);
		retimer.updateProgram(4096, 256, new int[] {256, 257});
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
		assertEquals(Math.max(500, latestSent), s.sendAtTicks());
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
		assertEquals(latestPts * 300, s.sendAtTicks());
		assertEquals(latestPts * 300, readPcr(s.packet()));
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
	public void newProgramsAfterSpliceShareAnchor() {
		only(retimer.process(pcrWithPes(256, 0, 90_000, null), 0));
		MTSPacket start = payload(0x11); // e.g. an SI packet that begins the new source
		start.setSourceStart(true);
		retimer.process(start, 10);
		retimer.retainPrograms(Set.of(5000, 5001));
		retimer.updateProgram(5000, 512, new int[] {512});
		retimer.updateProgram(5001, 513, new int[] {513});
		Retimer.Scheduled first = only(retimer.process(pcr(512, 123_456_000), 20));
		Retimer.Scheduled second = only(retimer.process(pcr(513, 987_000_000), 50));
		assertEquals(90_000L * 300, first.sendAtTicks());
		assertEquals(first.sendAtTicks(), second.sendAtTicks());
		assertTrue(retimer.process(pes(257, 1, null), 60).isEmpty(),
				"a timed packet on the old program's PID is dropped, not sent on a foreign clock");
	}
}
