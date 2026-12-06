package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sources.MTSSource;

/** How {@link Streamer} reads the PAT and PMTs it passes through. */
public class StreamerProgramTablesTest {

	private static final int PMT = 4096;
	private static final int VIDEO = 256;
	private static final int AUDIO = 257;
	private static final int FRAMES = 50;
	private static final long FRAME = 3600;

	private static final class ListSource implements MTSSource {
		private final Deque<MTSPacket> packets;

		ListSource(List<MTSPacket> packets) {
			this.packets = new ArrayDeque<>(packets);
		}

		@Override
		public MTSPacket nextPacket() {
			return packets.poll();
		}

		@Override
		public void close() {
		}
	}

	private static final class Recorder implements MTSSink {
		final List<Integer> pids = new ArrayList<>();
		final List<PMTSection> pmts = new ArrayList<>();
		final List<PATSection> pats = new ArrayList<>();

		@Override
		public void send(MTSPacket packet) {
			pids.add(packet.getPid());
		}

		@Override
		public void notifyPmtSection(MTSPacket packet, PMTSection pmtSection) {
			pmts.add(pmtSection);
		}

		@Override
		public void notifyPatSection(MTSPacket packet, PATSection patSection) {
			pats.add(patSection);
		}

		@Override
		public void close() {
		}

		long count(int pid) {
			return pids.stream().filter(p -> p == pid).count();
		}
	}

	private static Recorder stream(int pmtInfoBytes) throws Exception {
		List<MTSPacket> packets = new ArrayList<>();
		packets.addAll(TestPackets.psiPackets(0, TestPackets.patSection(1, PMT)));
		packets.addAll(TestPackets.psiPackets(PMT, TestPackets.pmtSection(1, VIDEO, AUDIO, pmtInfoBytes)));
		for (int i = 0; i < FRAMES; i++) {
			long pts = 90_000 + i * FRAME;
			packets.add(TestPackets.pcrWithPes(VIDEO, pts * 300, pts, null));
			packets.add(TestPackets.pes(AUDIO, pts, null));
		}
		Recorder sink = new Recorder();
		Streamer streamer = Streamer.builder().setSource(new ListSource(packets)).setSink(sink)
				.setClock(new FakeOutputClock(0)).build();
		streamer.stream();
		streamer.join();
		return sink;
	}

	@Test
	public void singlePacketPmtProgramIsSent() throws Exception {
		Recorder sink = stream(0);
		assertEquals(FRAMES, sink.count(VIDEO));
		assertEquals(FRAMES, sink.count(AUDIO));
		assertEquals(1, sink.pmts.size());
	}

	@Test
	public void twoPacketPmtProgramIsSent() throws Exception {
		Recorder sink = stream(200);
		assertEquals(2, sink.count(PMT), "both PMT packets are passed on");
		assertEquals(FRAMES, sink.count(VIDEO), "video is not dropped for want of a PMT");
		assertEquals(FRAMES, sink.count(AUDIO));
		assertEquals(1, sink.pmts.size(), "the sink hears of the PMT once it is whole");
		assertEquals(VIDEO, sink.pmts.get(0).getPcrPid());
		assertEquals(2, sink.pmts.get(0).getStreams().length);
		assertEquals(1, sink.pats.size());
	}
}
