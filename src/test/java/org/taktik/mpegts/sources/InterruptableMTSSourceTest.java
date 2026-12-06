package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.taktik.mpegts.Constants;
import org.taktik.mpegts.MTSPacket;

public class InterruptableMTSSourceTest {

	/** Two programmes: PAT, PMTs on 0x1000 and 0x1001; its first video key frame is packet 4. */
	private static File main;
	/** One programme. */
	private static File other;
	private static List<byte[]> mainPackets;
	private static int otherCount;

	@BeforeAll
	static void load() throws Exception {
		main = new File(InterruptableMTSSourceTest.class.getResource("/two_programs_h264_aac.ts").toURI());
		other = new File(InterruptableMTSSourceTest.class.getResource("/file_example_MP4_480_1_5MG.ts").toURI());
		mainPackets = new ArrayList<>();
		MTSSource source = MTSSources.from(main);
		MTSPacket packet;
		while ((packet = source.nextPacket()) != null) {
			mainPackets.add(bytesOf(packet));
		}
		source.close();
		source = MTSSources.from(other);
		while (source.nextPacket() != null) {
			otherCount++;
		}
		source.close();
	}

	private static byte[] bytesOf(MTSPacket packet) {
		ByteBuffer buffer = packet.getBuffer().duplicate();
		buffer.position(0).limit(Constants.MPEGTS_PACKET_SIZE);
		byte[] out = new byte[Constants.MPEGTS_PACKET_SIZE];
		buffer.get(out);
		return out;
	}

	private static boolean isSplicePoint(MTSPacket packet) {
		MTSPacket.AdaptationField adapt = packet.getAdaptationField();
		return packet.isPayloadUnitStartIndicator() && packet.isAdaptationFieldExist() && adapt != null
				&& adapt.isRandomAccessIndicator() && adapt.isPcrFlag();
	}

	/** Remembers every packet it hands out, and whether it was closed. */
	private static final class Tracked implements MTSSource {
		final MTSSource inner;
		final Set<MTSPacket> handedOut = Collections.newSetFromMap(new IdentityHashMap<>());
		int count;
		boolean closed;

		Tracked(File file) throws Exception {
			inner = MTSSources.from(file);
		}

		@Override
		public MTSPacket nextPacket() throws Exception {
			MTSPacket packet = inner.nextPacket();
			if (packet != null) {
				handedOut.add(packet);
				count++;
			}
			return packet;
		}

		@Override
		public void close() throws Exception {
			closed = true;
			inner.close();
		}
	}

	private static List<MTSPacket> readAll(MTSSource source) throws Exception {
		List<MTSPacket> out = new ArrayList<>();
		MTSPacket packet;
		while ((packet = source.nextPacket()) != null) {
			out.add(packet);
			if (out.size() > 100_000) {
				throw new AssertionError("never ends");
			}
		}
		return out;
	}

	private static InterruptableMTSSource interruptable(MTSSource source) throws Exception {
		return InterruptableMTSSource.builder().source(source).build();
	}

	@Test
	public void withoutAnInterruptItPassesTheSourceThrough() throws Exception {
		Tracked tracked = new Tracked(main);
		List<MTSPacket> out = readAll(interruptable(tracked));
		assertEquals(mainPackets.size(), out.size());
		assertTrue(out.stream().allMatch(tracked.handedOut::contains));
		assertTrue(out.stream().noneMatch(MTSPacket::isSourceStart));
	}

	@Test
	public void anInterruptPlaysAtTheNextKeyFrameThenTheSourceCarriesOn() throws Exception {
		Tracked mainSource = new Tracked(main);
		Tracked breakSource = new Tracked(other);
		InterruptableMTSSource source = interruptable(mainSource);
		source.enqueueInterrupt(breakSource);
		assertTrue(source.isInterrupted());

		List<MTSPacket> out = readAll(source);

		// Main up to its first key frame, the break, main's PAT and two PMTs again, then main from the key frame.
		assertEquals(mainPackets.size() + otherCount + 3, out.size());
		for (int i = 0; i < 4; i++) {
			assertArrayEquals(mainPackets.get(i), bytesOf(out.get(i)));
			assertFalse(out.get(i).isSourceStart());
		}
		assertTrue(breakSource.handedOut.contains(out.get(4)));
		assertTrue(out.get(4).isSourceStart());
		assertTrue(breakSource.handedOut.contains(out.get(4 + otherCount - 1)));
		assertTrue(breakSource.closed);

		List<MTSPacket> tables = out.subList(4 + otherCount, 4 + otherCount + 3);
		assertEquals(List.of(0, 0x1000, 0x1001), tables.stream().map(MTSPacket::getPid).toList());
		assertTrue(tables.get(0).isSourceStart());
		for (MTSPacket table : tables) {
			assertFalse(mainSource.handedOut.contains(table), "a copy, not the packet already sent");
		}

		MTSPacket resumed = out.get(4 + otherCount + 3);
		assertTrue(isSplicePoint(resumed));
		assertFalse(resumed.isSourceStart());
		assertArrayEquals(mainPackets.get(4), bytesOf(resumed));
		assertArrayEquals(mainPackets.get(mainPackets.size() - 1), bytesOf(out.get(out.size() - 1)));
		assertFalse(source.isInterrupted());
	}

	@Test
	public void theReplayedTablesAreTheLatestOnes() throws Exception {
		InterruptableMTSSource source = interruptable(MTSSources.from(main));
		List<MTSPacket> before = new ArrayList<>();
		for (int i = 0; i < 2000; i++) {
			before.add(source.nextPacket());
		}
		source.enqueueInterrupt(MTSSources.from(other));
		List<MTSPacket> after = readAll(source);
		int resumeAt = 0;
		while (after.get(resumeAt).getPid() != 0 || !after.get(resumeAt).isSourceStart()) {
			resumeAt++;
		}
		byte[] lastPat = null;
		for (MTSPacket packet : before) {
			if (packet.getPid() == 0) {
				lastPat = bytesOf(packet);
			}
		}
		for (int i = 0; i < resumeAt && !after.get(i).isSourceStart(); i++) {
			if (after.get(i).getPid() == 0) {
				lastPat = bytesOf(after.get(i));
			}
		}
		assertArrayEquals(lastPat, bytesOf(after.get(resumeAt)));
	}

	@Test
	public void anInterruptQueuedMidStreamWaitsForTheNextKeyFrame() throws Exception {
		Tracked breakSource = new Tracked(other);
		InterruptableMTSSource source = interruptable(MTSSources.from(main));
		for (int i = 0; i < 1000; i++) {
			source.nextPacket();
		}
		source.enqueueInterrupt(breakSource);
		List<MTSPacket> out = readAll(source);
		int cut = 0;
		while (!breakSource.handedOut.contains(out.get(cut))) {
			cut++;
		}
		assertTrue(cut < 1000);
		// The packet that would have come next from main is a key frame, held back until after the break.
		assertTrue(isSplicePoint(new MTSPacket(ByteBuffer.wrap(mainPackets.get(1000 + cut)))));
		for (int i = 1000; i < 1000 + cut; i++) {
			assertFalse(isSplicePoint(new MTSPacket(ByteBuffer.wrap(mainPackets.get(i)))), "skipped a key frame at " + i);
		}
		assertEquals(mainPackets.size() - 1000 + otherCount + 3, out.size());
	}

	@Test
	public void queuedInterruptsPlayBackToBack() throws Exception {
		Tracked first = new Tracked(other);
		Tracked second = new Tracked(other);
		InterruptableMTSSource source = interruptable(MTSSources.from(main));
		source.enqueueInterrupt(first);
		source.enqueueInterrupt(second);
		List<MTSPacket> out = readAll(source);
		assertEquals(mainPackets.size() + 2 * otherCount + 3, out.size());
		MTSPacket secondStart = out.get(4 + otherCount);
		assertTrue(second.handedOut.contains(secondStart));
		assertTrue(secondStart.isSourceStart());
	}

	@Test
	public void anEmptyInterruptChangesNothing() throws Exception {
		InterruptableMTSSource source = interruptable(MTSSources.from(main));
		source.enqueueInterrupt(MTSSources.nullSource());
		List<MTSPacket> out = readAll(source);
		assertEquals(mainPackets.size(), out.size());
		assertTrue(out.stream().noneMatch(MTSPacket::isSourceStart));
	}

	@Test
	public void cancelEndsTheSourceAtTheNextKeyFrame() throws Exception {
		InterruptableMTSSource source = interruptable(MTSSources.from(main));
		for (int i = 0; i < 1000; i++) {
			source.nextPacket();
		}
		source.cancel();
		List<MTSPacket> out = readAll(source);
		assertTrue(isSplicePoint(new MTSPacket(ByteBuffer.wrap(mainPackets.get(1000 + out.size())))));
		assertTrue(source.isCancelled());
		assertNull(source.nextPacket());
	}

	@Test
	public void cancelDuringABreakGoesBackToTheSource() throws Exception {
		Tracked breakSource = new Tracked(other);
		InterruptableMTSSource source = interruptable(MTSSources.from(main));
		source.enqueueInterrupt(breakSource);
		for (int i = 0; i < 4 + 1000; i++) {
			source.nextPacket();
		}
		source.cancel();
		List<MTSPacket> out = readAll(source);
		assertTrue(breakSource.closed);
		assertFalse(source.isCancelled());
		int resumeAt = 0;
		while (breakSource.handedOut.contains(out.get(resumeAt))) {
			resumeAt++;
		}
		assertTrue(resumeAt < otherCount - 1000, "cut short");
		assertEquals(0, out.get(resumeAt).getPid());
		assertTrue(out.get(resumeAt).isSourceStart());
		assertEquals(mainPackets.size() - 4 + 3, out.size() - resumeAt);
	}

	@Test
	public void aCancelMadeDuringABreakThatEndsByItselfIsSpent() throws Exception {
		// A break of main's first four packets: tables, no key frame.
		byte[] four = new byte[4 * Constants.MPEGTS_PACKET_SIZE];
		for (int i = 0; i < 4; i++) {
			System.arraycopy(mainPackets.get(i), 0, four, i * Constants.MPEGTS_PACKET_SIZE, Constants.MPEGTS_PACKET_SIZE);
		}
		InterruptableMTSSource source = interruptable(MTSSources.from(main));
		source.enqueueInterrupt(MTSSources.from(com.google.common.io.ByteSource.wrap(four)));
		for (int i = 0; i < 4 + 1; i++) {
			source.nextPacket();
		}
		source.cancel();
		List<MTSPacket> out = readAll(source);
		assertFalse(source.isCancelled());
		assertEquals(3 + 3 + mainPackets.size() - 4, out.size());
	}

	@Test
	public void anInterruptQueuedAtTheEndStillPlays() throws Exception {
		InterruptableMTSSource source = interruptable(MTSSources.from(main));
		for (int i = 0; i < mainPackets.size(); i++) {
			source.nextPacket();
		}
		Tracked breakSource = new Tracked(other);
		source.enqueueInterrupt(breakSource);
		List<MTSPacket> out = readAll(source);
		assertEquals(otherCount, out.size());
		assertTrue(out.get(0).isSourceStart());
	}

	@Test
	public void closeClosesEverySource() throws Exception {
		Tracked mainSource = new Tracked(main);
		Tracked playing = new Tracked(other);
		Tracked queued = new Tracked(other);
		InterruptableMTSSource source = interruptable(mainSource);
		source.enqueueInterrupt(playing);
		source.enqueueInterrupt(queued);
		for (int i = 0; i < 10; i++) {
			source.nextPacket();
		}
		source.close();
		assertTrue(mainSource.closed);
		assertTrue(playing.closed);
		assertTrue(queued.closed);
		assertThrows(IllegalStateException.class, source::nextPacket);
	}

	@Test
	public void builderNeedsASource() {
		assertThrows(NullPointerException.class, () -> InterruptableMTSSource.builder().build());
	}

	@Test
	public void sourceIsWhatItWasBuiltWith() throws Exception {
		MTSSource inner = MTSSources.from(main);
		assertSame(inner, interruptable(inner).getSource());
	}
}
