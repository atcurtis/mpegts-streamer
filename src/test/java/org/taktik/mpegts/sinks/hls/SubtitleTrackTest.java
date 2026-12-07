package org.taktik.mpegts.sinks.hls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taktik.mpegts.sinks.VTTCue;

public class SubtitleTrackTest {

	private static final long S = 90_000; // one second, 90 kHz
	private static final Instant T0 = Instant.parse("2026-12-06T10:00:00Z");

	@TempDir
	Path dir;

	private SubtitleTrack track;

	@BeforeEach
	void setUp() {
		track = new SubtitleTrack(new HLSSinkFileStore(dir), new MediaPlaylist(5, 5, 6), 2 * S, T0);
	}

	private static VTTCue cue(double from, double to, String text) {
		return new VTTCue(Duration.ofMillis(Math.round(from * 1000)), Duration.ofMillis(Math.round(to * 1000)), text);
	}

	private void cut(long sequence, double at) {
		long pts = Math.round(at * S);
		track.onCut(new VariantSegmenter.Cut(sequence, pts, false, pts));
	}

	private void outputTime(double seconds) {
		track.onOutputTime(Math.round(seconds * S) * 300);
	}

	private String vtt(long sequence) throws IOException {
		return Files.readString(dir.resolve("subs_" + sequence + ".vtt"));
	}

	private String playlist() throws IOException {
		return Files.readString(dir.resolve("subs.m3u8"));
	}

	@Test
	public void writesOnlyAfterDelay() {
		cut(0, 0);
		cut(1, 2);
		outputTime(3.9);
		assertFalse(Files.exists(dir.resolve("subs_0.vtt")));
		assertFalse(Files.exists(dir.resolve("subs.m3u8")));
		outputTime(4.0);
		assertTrue(Files.exists(dir.resolve("subs_0.vtt")));
		assertFalse(Files.exists(dir.resolve("subs_1.vtt")), "still open");
	}

	@Test
	public void cueArrivingWithinDelayIsIncluded() throws Exception {
		cut(0, 0);
		cut(1, 2);
		outputTime(3);
		track.addCue(cue(1, 1.5, "late but in time"));
		outputTime(4);
		assertTrue(vtt(0).contains("00:00:01.000 --> 00:00:01.500\nlate but in time\n"), vtt(0));
	}

	@Test
	public void cueSpanningBoundaryIsInBothSegments() throws Exception {
		track.addCue(cue(1.5, 2.5, "spans"));
		track.addCue(cue(0.5, 1, "first only"));
		cut(0, 0);
		cut(1, 2);
		cut(2, 4);
		outputTime(6);
		assertTrue(vtt(0).contains("spans") && vtt(0).contains("first only"), vtt(0));
		assertTrue(vtt(1).contains("00:00:01.500 --> 00:00:02.500\nspans\n"), vtt(1));
		assertFalse(vtt(1).contains("first only"));
	}

	@Test
	public void lateCueIsDropped() throws Exception {
		cut(0, 0);
		cut(1, 2);
		outputTime(4);
		track.addCue(cue(0.5, 1, "too late"));
		track.addCue(cue(1.5, 2.5, "still due in segment 1"));
		cut(2, 4);
		outputTime(6);
		assertFalse(vtt(0).contains("too late"));
		assertFalse(vtt(1).contains("too late"));
		assertTrue(vtt(1).contains("still due in segment 1"));
	}

	@Test
	public void vttHasTimestampMapHeader() throws Exception {
		track.addCue(cue(0.5, 1, "a"));
		track.addCue(cue(1.2, 1.4, "b"));
		cut(0, 0);
		cut(1, 2);
		outputTime(4);
		assertEquals("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000\n\n"
				+ "00:00:00.500 --> 00:00:01.000\na\n\n"
				+ "00:00:01.200 --> 00:00:01.400\nb\n\n", vtt(0));
	}

	@Test
	public void sequenceAndDiscontinuityFollowVariantZero() throws Exception {
		track.onCut(new VariantSegmenter.Cut(0, 0, false, 0));
		track.onCut(new VariantSegmenter.Cut(1, 2 * S, false, 2 * S));
		// Segment 2 was abandoned by the video; 3 starts after a jump, and 1 ended at 3.333 s.
		track.onCut(new VariantSegmenter.Cut(3, 100 * S, true, 3 * S + 30_000));
		outputTime(102);
		track.close(102 * S);
		String text = playlist();
		assertTrue(text.contains("#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:00Z\n#EXTINF:2.0,\nsubs_0.vtt\n"), text);
		assertTrue(text.contains("#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:02Z\n#EXTINF:1.333,\nsubs_1.vtt\n"), text);
		assertTrue(text.contains("#EXT-X-DISCONTINUITY\n#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:01:40Z\n#EXTINF:2.0,\nsubs_3.vtt\n#EXT-X-ENDLIST\n"), text);
		assertFalse(text.contains("subs_2"));
	}

	@Test
	public void closeWritesPendingSegmentsAtOnce() throws Exception {
		track.addCue(cue(2.5, 3, "last"));
		cut(0, 0);
		cut(1, 2);
		outputTime(3);
		track.close(-1);
		assertTrue(Files.exists(dir.resolve("subs_0.vtt")));
		assertTrue(vtt(1).contains("last"), "the open interval ends at the last output time");
		assertTrue(playlist().contains("#EXTINF:1.0,\nsubs_1.vtt\n#EXT-X-ENDLIST\n"), playlist());
	}

	@Test
	public void cuesAddedConcurrentlyAreAllWritten() throws Exception {
		int cues = 1000;
		AtomicInteger added = new AtomicInteger();
		Thread adder = Thread.ofPlatform().start(() -> {
			for (int i = 0; i < cues; i++) {
				track.addCue(cue(i * 0.01, i * 0.01 + 0.005, "cue " + i + "."));
				added.incrementAndGet();
				if (i % 10 == 0) {
					Thread.yield();
				}
			}
		});
		long sequence = 0;
		for (int step = 0; step <= 1400; step++) {
			double now = step * 0.01;
			// Never let an interval be written before the cues due in it have been added.
			int needed = (int) Math.min(cues, Math.ceil((now - 2) / 0.01) + 1);
			while (added.get() < needed) {
				Thread.onSpinWait();
			}
			if (step % 200 == 0) {
				cut(sequence++, now);
			}
			outputTime(now);
		}
		adder.join();
		track.close(-1);
		StringBuilder all = new StringBuilder();
		try (Stream<Path> files = Files.list(dir)) {
			for (Path file : files.filter(f -> f.toString().endsWith(".vtt")).toList()) {
				all.append(Files.readString(file));
			}
		}
		for (int i = 0; i < cues; i++) {
			assertTrue(all.indexOf("\ncue " + i + ".\n") >= 0, "cue " + i + " missing");
		}
	}
}
