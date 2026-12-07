package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sources.MTSSource;
import org.taktik.mpegts.sources.MTSSources;
import org.taktik.mpegts.sources.ReDubSource;

/**
 * {@link ReDubSource} through the {@link Streamer}, on real files: what comes out, after the
 * Streamer's re-timing, is one ordinary set of programmes.
 */
public class ReDubStreamerTest {

	private static final File TWO_PROGRAMMES = new File("src/test/resources/two_programs_h264_aac.ts");
	private static final File ONE_PROGRAMME = new File("src/test/resources/file_example_MP4_480_1_5MG.ts");
	private static final long PTS_MODULUS = 1L << 33;
	private static final long TWO_SECONDS = 2 * 90_000L;

	/** What the sink saw, in order, with the programme tables as the Streamer announced them. */
	private static final class Recorder implements MTSSink {
		/** PMT PIDs, from the PATs. */
		final Set<Integer> pmtPids = new HashSet<>();
		/** Latest PMT of each programme number. */
		final Map<Integer, PMTSection> pmts = new HashMap<>();
		/** Every PID a PMT has listed, with the programme that listed it last. */
		final Map<Integer, Integer> listed = new HashMap<>();
		final Set<Integer> audioPids = new HashSet<>();
		final Map<Integer, Long> lastPcr = new HashMap<>(); // by PCR PID
		final Map<Integer, Long> firstPcr = new HashMap<>();
		final Map<Integer, Long> lastPts = new HashMap<>();
		final Map<Integer, Integer> lastCc = new HashMap<>();
		final Map<Integer, Integer> counts = new TreeMap<>();
		final Map<Integer, Integer> checked = new TreeMap<>();
		final List<String> failures = new ArrayList<>();
		/** The ADTS frames of each audio PID's latest PES, or null if it isn't ADTS. */
		final Map<Integer, AdtsCounter> adts = new HashMap<>();
		/** Audio PES that don't start where the PES before them ends (± 1 tick): a gap or an overlap. */
		final List<String> gaps = new ArrayList<>();

		@Override
		public void send(MTSPacket packet) {
			int pid = packet.getPid();
			counts.merge(pid, 1, Integer::sum);
			Long pcr = TestPackets.readPcr(packet);
			if (pcr != null) {
				lastPcr.put(pid, pcr);
				firstPcr.putIfAbsent(pid, pcr);
			}
			if (!audioPids.contains(pid)) {
				return;
			}
			int cc = packet.getContinuityCounter();
			Integer previous = lastCc.put(pid, cc);
			if (previous != null && cc != (packet.isContainsPayload() ? (previous + 1) & 15 : previous)) {
				failures.add("PID " + pid + ": CC " + previous + " then " + cc);
			}
			Long pts = TestPackets.readPts(packet);
			if (pts == null || !PesTimestamps.isPesStart(packet)) {
				AdtsCounter counter = adts.get(pid);
				if (counter != null && !counter.accept(packet)) {
					adts.put(pid, null);
				}
				return;
			}
			Long before = lastPts.put(pid, pts);
			AdtsCounter ended = adts.put(pid, AdtsCounter.forPesStart(packet));
			if (before != null && ended != null && ended.ticks() > 0) {
				long gap = modularDifference(pts, before) - ended.ticks() / 300;
				if (Math.abs(gap) > 1) {
					gaps.add("PID " + pid + ": PTS " + pts + " is " + gap + " ticks after the PES before it ends");
				}
			}
			if (before != null && modularDifference(pts, before) < 0) {
				failures.add("PID " + pid + ": PTS back from " + before + " to " + pts);
			}
			PMTSection pmt = pmts.get(listed.get(pid));
			Long clock = pmt == null ? null : lastPcr.get(pmt.getPcrPid());
			if (clock != null) {
				checked.merge(pid, 1, Integer::sum);
				long distance = modularDifference(pts, clock / 300);
				if (Math.abs(distance) > TWO_SECONDS) {
					failures.add("PID " + pid + ": PTS " + pts + " is " + distance + " ticks from the PCR");
				}
			}
		}

		@Override
		public void notifyPatSection(MTSPacket packet, PATSection pat) {
			for (PROGSection prog : pat.getPrograms()) {
				pmtPids.add(prog.getPmtPid());
			}
		}

		@Override
		public void notifyPmtSection(MTSPacket packet, PMTSection pmt) {
			pmts.put(pmt.getProgramNumber(), pmt);
			listed.put(pmt.getPcrPid(), pmt.getProgramNumber());
			for (PMTSection.PMTStream stream : pmt.getStreams()) {
				listed.put(stream.getPid(), pmt.getProgramNumber());
				if (StreamTypes.isAudio(stream.getStreamTypeTag())) {
					audioPids.add(stream.getPid());
				}
			}
		}

		@Override
		public void close() {
		}

		private static long modularDifference(long a, long b) {
			return Math.floorMod(a - b + PTS_MODULUS / 2, PTS_MODULUS) - PTS_MODULUS / 2;
		}
	}

	private static MTSSource file(File file) throws Exception {
		return MTSSources.from(file);
	}

	private static Recorder stream(MTSSource source) throws Exception {
		Recorder sink = new Recorder();
		Streamer streamer = Streamer.builder().setSource(source).setSink(sink)
				.setClock(new FakeOutputClock(0)).build();
		streamer.stream();
		streamer.join();
		return sink;
	}

	private static void assertWellFormed(Recorder sink, int expectedAudioPids) {
		assertEquals(expectedAudioPids, sink.audioPids.size(), "audio PIDs listed: " + sink.audioPids);
		assertTrue(sink.failures.isEmpty(), () -> sink.failures.size() + " failures, first: " + sink.failures.get(0));
		for (int pid : sink.audioPids) {
			assertTrue(sink.counts.getOrDefault(pid, 0) > 0, "no packets on audio PID " + pid);
			assertTrue(sink.checked.getOrDefault(pid, 0) > 1, "PTS not checked on PID " + pid);
		}
		Set<Integer> listedPids = new HashSet<>(sink.listed.keySet());
		for (int pid : sink.counts.keySet()) {
			// PIDs below 0x20 are DVB system tables (the inputs carry an SDT on 0x11): no PMT lists them
			boolean psi = pid < 0x20 || sink.pmtPids.contains(pid) || pid == 0x1FFF;
			assertTrue(psi || listedPids.contains(pid), "PID " + pid + " carries packets but no PMT lists it");
		}
		for (int pid : sink.audioPids) {
			assertNotNull(sink.listed.get(pid));
		}
	}

	@Test
	public void oneAudioProgrammeOnTwoVideoProgrammes() throws Exception {
		Recorder sink = stream(ReDubSource.builder().video(file(TWO_PROGRAMMES)).audio(file(ONE_PROGRAMME)).build());
		assertEquals(2, sink.pmts.size());
		assertWellFormed(sink, 2); // each programme has its own copy of the one audio
	}

	@Test
	public void twoAudioProgrammesOnOneVideoProgramme() throws Exception {
		Recorder sink = stream(ReDubSource.builder().video(file(ONE_PROGRAMME)).audio(file(TWO_PROGRAMMES)).build());
		assertEquals(1, sink.pmts.size());
		assertWellFormed(sink, 1); // the second audio programme has no partner
	}

	@Test
	public void audioSpliceToProgrammesNumberedDifferently() throws Exception {
		MTSSource audio = MTSSources.program().addSource(ONE_PROGRAMME.toURI()).addSource(TWO_PROGRAMMES.toURI()).build();
		MTSSource video = MTSSources.program().addSource(TWO_PROGRAMMES.toURI()).loops(8).build();
		Recorder sink = stream(ReDubSource.builder().video(video).audio(audio).build());
		// the output must run on past the end of the first audio file (30.5 s), into the second
		long span = sink.lastPcr.get(0x100) - sink.firstPcr.get(0x100);
		assertTrue(span > 32 * 27_000_000L, "the output is only " + span / 27_000_000.0 + " s long");
		assertEquals(2, sink.pmts.size());
		assertWellFormed(sink, 2);
		// The audio plays on unbroken through the video's loops and the audio's splice.
		assertTrue(sink.gaps.isEmpty(), () -> sink.gaps.size() + " gaps, first: " + sink.gaps.get(0));
	}

	@Test
	public void mtsSourcesReDub() throws Exception {
		Recorder viaBuilder = stream(ReDubSource.builder().video(file(TWO_PROGRAMMES)).audio(file(ONE_PROGRAMME)).build());
		Recorder viaHelper = stream(MTSSources.reDub(file(TWO_PROGRAMMES), file(ONE_PROGRAMME)));
		assertFalse(viaBuilder.counts.isEmpty());
		assertEquals(viaBuilder.counts, viaHelper.counts);
	}
}
