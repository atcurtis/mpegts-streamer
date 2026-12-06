package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.taktik.mpegts.TestPackets.payload;
import static org.taktik.mpegts.TestPackets.pes;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class SpliceAudioTrimmerTest {

	private static final int PMT = 4096;
	private static final int VIDEO = 256;
	private static final int AUDIO = 257;
	private static final long FRAME = 3000; // 90 kHz

	private SpliceAudioTrimmer trimmer;

	@BeforeEach
	public void setUp() {
		trimmer = new SpliceAudioTrimmer();
		trimmer.updateProgram(PMT, PMTSection.parse(ByteBuffer.wrap(TestPackets.withCrc(TestPackets.pmtSection(1, VIDEO, AUDIO, 0)))));
	}

	private static MTSPacket sourceStart(MTSPacket packet) {
		packet.setSourceStart(true);
		return packet;
	}

	/** Feeds the packets in order, each with those after it as the look-ahead; returns which were dropped. */
	private List<Boolean> feed(List<MTSPacket> packets) {
		List<Boolean> dropped = new ArrayList<>();
		for (int i = 0; i < packets.size(); i++) {
			List<MTSPacket> upcoming = packets.subList(i + 1, packets.size());
			boolean spliceQueued = upcoming.stream().anyMatch(MTSPacket::isSourceStart);
			dropped.add(trimmer.drop(packets.get(i), spliceQueued, upcoming));
		}
		return dropped;
	}

	/** The outgoing source: video frames at 0 and 3000 (so it ends at 6000), audio running on to 8000. */
	private static List<MTSPacket> outgoing() {
		return new ArrayList<>(List.of(
				pes(VIDEO, 0, null),
				pes(AUDIO, 0, null),
				pes(VIDEO, FRAME, null),
				pes(AUDIO, 4000, null),      // starts before the video ends: kept
				payload(AUDIO),
				pes(AUDIO, 2 * FRAME, null), // starts as the video ends: dropped
				payload(AUDIO),              // the rest of that PES: dropped
				pes(AUDIO, 8000, null)));    // dropped
	}

	@Test
	public void audioStartingAfterTheLastVideoFrameIsDroppedBeforeASplice() {
		List<MTSPacket> packets = outgoing();
		packets.add(sourceStart(pes(VIDEO, 90_000, null)));
		packets.add(pes(AUDIO, 90_000, null));
		assertEquals(List.of(false, false, false, false, false, true, true, true, false, false), feed(packets));
	}

	@Test
	public void nothingIsDroppedWithoutASpliceAhead() {
		assertEquals(List.of(false, false, false, false, false, false, false, false), feed(outgoing()));
	}

	@Test
	public void videoQueuedAfterTheAudioStillCounts() {
		// The last video frame is muxed after the audio that runs past the earlier frames.
		List<MTSPacket> packets = new ArrayList<>(List.of(
				pes(VIDEO, 0, null),
				pes(AUDIO, 4000, null), // before the end of the frame at 3000, which is queued: kept
				pes(VIDEO, FRAME, null),
				pes(AUDIO, 6000, null), // dropped
				sourceStart(pes(VIDEO, 90_000, null))));
		assertEquals(List.of(false, false, false, true, false), feed(packets));
	}

	@Test
	public void continuityCountersCloseTheGap() {
		List<MTSPacket> packets = outgoing();
		packets.add(sourceStart(pes(VIDEO, 90_000, null)));
		packets.add(pes(AUDIO, 90_000, null));
		int cc = 0;
		for (MTSPacket packet : packets) {
			if (packet.getPid() == AUDIO) {
				packet.setContinuityCounter(cc++ % 16);
			}
		}
		feed(packets);
		// Audio counters run 0..6; the packets with 3, 4 and 5 are dropped, so 6 becomes 3.
		assertEquals(3, packets.get(packets.size() - 1).getContinuityCounter());
	}

	@Test
	public void audioIsKeptWhenItsProgramSentNoVideo() {
		trimmer = new SpliceAudioTrimmer();
		trimmer.updateProgram(PMT, PMTSection.parse(ByteBuffer.wrap(TestPackets.withCrc(TestPackets.pmtSection(1, VIDEO, AUDIO, 0)))));
		List<MTSPacket> packets = new ArrayList<>(List.of(
				pes(AUDIO, 0, null),
				pes(AUDIO, 8000, null),
				sourceStart(pes(AUDIO, 90_000, null))));
		assertEquals(List.of(false, false, false), feed(packets));
	}

	@Test
	public void theNextSourceIsTrimmedAtItsOwnSplice() {
		List<MTSPacket> packets = outgoing();
		packets.add(sourceStart(pes(VIDEO, 90_000, null)));
		packets.add(pes(AUDIO, 90_000 + 2 * FRAME, null)); // after the new source's only frame, but no splice ahead: kept
		List<Boolean> dropped = feed(packets);
		assertEquals(false, dropped.get(dropped.size() - 1));
	}
}
