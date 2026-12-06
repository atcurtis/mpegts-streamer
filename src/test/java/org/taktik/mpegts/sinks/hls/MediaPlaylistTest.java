package org.taktik.mpegts.sinks.hls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

public class MediaPlaylistTest {

	private static final Instant T0 = Instant.parse("2026-12-06T10:00:00Z");

	private static SegmentInfo seg(MediaPlaylist playlist, boolean discontinuity) {
		long n = playlist.nextSequence();
		return new SegmentInfo(n, "out_0_" + n + ".ts", 2.0, discontinuity, T0.plusSeconds(2 * n));
	}

	private static void addN(MediaPlaylist playlist, int n) {
		for (int i = 0; i < n; i++) {
			playlist.add(seg(playlist, false));
		}
	}

	@Test
	public void rendersHeaderAndSegments() {
		MediaPlaylist playlist = new MediaPlaylist(5, 5, 6);
		addN(playlist, 2);
		assertEquals("""
				#EXTM3U
				#EXT-X-VERSION:6
				#EXT-X-INDEPENDENT-SEGMENTS
				#EXT-X-TARGETDURATION:6
				#EXT-X-MEDIA-SEQUENCE:0
				#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:00Z
				#EXTINF:2.0,
				out_0_0.ts
				#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:02Z
				#EXTINF:2.0,
				out_0_1.ts
				""", playlist.render());
	}

	@Test
	public void windowKeepsLastPlaylistSize() {
		MediaPlaylist playlist = new MediaPlaylist(5, 5, 6);
		addN(playlist, 7);
		String text = playlist.render();
		assertTrue(text.contains("#EXT-X-MEDIA-SEQUENCE:2\n"), text);
		assertEquals(5, text.lines().filter(l -> l.endsWith(".ts")).count());
		assertTrue(text.contains("out_0_2.ts") && text.contains("out_0_6.ts") && !text.contains("out_0_1.ts"));
	}

	@Test
	public void discontinuitySequenceCountsDepartedDiscontinuities() {
		MediaPlaylist playlist = new MediaPlaylist(3, 3, 6);
		playlist.add(seg(playlist, false));
		playlist.add(seg(playlist, true));
		playlist.add(seg(playlist, false));
		assertFalse(playlist.render().contains("#EXT-X-DISCONTINUITY-SEQUENCE:"), "0, the default, is left out");
		assertEquals(1, playlist.render().lines().filter("#EXT-X-DISCONTINUITY"::equals).count());
		addN(playlist, 2); // segments 0 and 1 leave; 1 was a discontinuity
		String text = playlist.render();
		assertTrue(text.contains("#EXT-X-DISCONTINUITY-SEQUENCE:1\n"), text);
		assertEquals(0, text.lines().filter("#EXT-X-DISCONTINUITY"::equals).count());
	}

	@Test
	public void discontinuityTagPrecedesProgramDateTime() {
		MediaPlaylist playlist = new MediaPlaylist(3, 3, 6);
		playlist.add(seg(playlist, true));
		List<String> lines = playlist.render().lines().toList();
		int tag = lines.indexOf("#EXT-X-DISCONTINUITY");
		assertTrue(lines.get(tag + 1).startsWith("#EXT-X-PROGRAM-DATE-TIME:"));
		assertTrue(lines.get(tag + 2).startsWith("#EXTINF:"));
	}

	@Test
	public void deletesAfterRetention() {
		MediaPlaylist playlist = new MediaPlaylist(5, 2, 6);
		for (int i = 1; i <= 7; i++) {
			playlist.add(seg(playlist, false));
			assertEquals(List.of(), playlist.takeFilesToDelete(), "after add #" + i);
		}
		playlist.add(seg(playlist, false));
		assertEquals(List.of("out_0_0.ts"), playlist.takeFilesToDelete());
		assertEquals(List.of(), playlist.takeFilesToDelete(), "taken once");
	}

	@Test
	public void retainedZeroDeletesOnLeaving() {
		MediaPlaylist playlist = new MediaPlaylist(3, 0, 6);
		addN(playlist, 3);
		assertEquals(List.of(), playlist.takeFilesToDelete());
		addN(playlist, 1);
		assertEquals(List.of("out_0_0.ts"), playlist.takeFilesToDelete());
	}

	@Test
	public void abandonedSequenceIsSkipped() {
		MediaPlaylist playlist = new MediaPlaylist(5, 5, 6);
		addN(playlist, 1);
		playlist.abandonSequence();
		assertEquals(2, playlist.nextSequence());
		addN(playlist, 1);
		String text = playlist.render();
		assertTrue(text.contains("out_0_0.ts\n") && text.contains("out_0_2.ts\n") && !text.contains("out_0_1.ts"), text);
		assertTrue(text.contains("#EXT-X-MEDIA-SEQUENCE:0\n"));
	}

	@Test
	public void mediaSequenceCountsSegmentsLeavingEvenAfterAbandon() {
		MediaPlaylist playlist = new MediaPlaylist(3, 3, 6);
		addN(playlist, 1);
		playlist.abandonSequence();
		addN(playlist, 3); // segment 0 leaves: one segment removed
		assertTrue(playlist.render().contains("#EXT-X-MEDIA-SEQUENCE:1\n"), playlist.render());
	}

	@Test
	public void skipToRaisesTheNextNumberOnly() {
		MediaPlaylist playlist = new MediaPlaylist(5, 5, 6);
		addN(playlist, 2);
		playlist.skipTo(7);
		assertEquals(7, playlist.nextSequence());
		playlist.skipTo(3);
		assertEquals(7, playlist.nextSequence(), "never lowers it");
		playlist.add(seg(playlist, false));
		assertTrue(playlist.render().contains("#EXT-X-MEDIA-SEQUENCE:0\n"), "positions are unchanged");
		assertTrue(playlist.render().contains("_7."), playlist.render());
	}

	@Test
	public void endAppendsEndlist() {
		MediaPlaylist playlist = new MediaPlaylist(5, 5, 6);
		addN(playlist, 1);
		playlist.end();
		assertTrue(playlist.render().endsWith("out_0_0.ts\n#EXT-X-ENDLIST\n"));
	}

	@Test
	public void resumeContinuesNumberingWithDiscontinuity() {
		MediaPlaylist playlist = new MediaPlaylist(3, 3, 6);
		addN(playlist, 4);
		playlist.end();
		MediaPlaylist resumed = MediaPlaylist.resume(playlist.render(), 3, 3, 6).orElseThrow();
		assertEquals(4, resumed.nextSequence());
		resumed.add(seg(resumed, false));
		String text = resumed.render();
		assertFalse(text.contains("#EXT-X-ENDLIST"), text);
		assertTrue(text.contains("#EXT-X-MEDIA-SEQUENCE:2\n"), text);
		assertTrue(text.contains("#EXT-X-DISCONTINUITY\n#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:08Z\n#EXTINF:2.0,\nout_0_4.ts\n"), text);
		assertTrue(text.contains("#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:04Z\n#EXTINF:2.0,\nout_0_2.ts"), text);
		resumed.add(seg(resumed, false));
		assertEquals(List.of(), resumed.takeFilesToDelete());
	}

	@Test
	public void resumeKeepsDiscontinuitySequence() {
		MediaPlaylist playlist = new MediaPlaylist(2, 2, 6);
		playlist.add(seg(playlist, true));
		addN(playlist, 2);
		MediaPlaylist resumed = MediaPlaylist.resume(playlist.render(), 2, 2, 6).orElseThrow();
		assertTrue(resumed.render().contains("#EXT-X-DISCONTINUITY-SEQUENCE:1\n"), resumed.render());
	}

	@Test
	public void resumesFromAPlaylistInTheOldFormat() {
		String old = """
				#EXTM3U
				#EXT-X-VERSION:6
				#EXT-X-TARGETDURATION:6
				#EXT-X-MEDIA-SEQUENCE:2
				#EXT-X-DISCONTINUITY-SEQUENCE:1
				#EXT-X-INDEPENDENT-SEGMENTS
				#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:04.000Z
				#EXTINF:2.000,
				out_0_2.ts
				#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:06.000Z
				#EXT-X-DISCONTINUITY
				#EXTINF:1.040,
				out_0_3.ts
				#EXT-X-ENDLIST
				""";
		MediaPlaylist resumed = MediaPlaylist.resume(old, 5, 5, 6).orElseThrow();
		assertEquals(4, resumed.nextSequence());
		String text = resumed.render();
		assertTrue(text.contains("#EXT-X-MEDIA-SEQUENCE:2\n"), text);
		assertTrue(text.contains("#EXT-X-DISCONTINUITY-SEQUENCE:1\n"), text);
		assertTrue(text.contains("#EXTINF:1.04,\nout_0_3.ts\n"), text);
		assertTrue(text.contains("#EXT-X-DISCONTINUITY\n#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:06Z\n"), text);
		assertFalse(text.contains("#EXT-X-ENDLIST"), text);
	}

	@Test
	public void programDateTimeKeepsMillisecondsOnly() {
		MediaPlaylist playlist = new MediaPlaylist(5, 5, 6);
		playlist.add(new SegmentInfo(0, "out_0_0.ts", 1.6, false, Instant.parse("2026-12-06T16:03:55.563732124Z")));
		String text = playlist.render();
		assertTrue(text.contains("#EXT-X-PROGRAM-DATE-TIME:2026-12-06T16:03:55.563Z\n"), text);
	}

	@Test
	public void malformedExistingPlaylistStartsFresh() {
		assertEquals(Optional.empty(), MediaPlaylist.resume("garbage", 3, 3, 6));
		assertEquals(Optional.empty(), MediaPlaylist.resume("#EXTM3U\n#EXTINF:abc,\nx.ts\n", 3, 3, 6));
		assertEquals(Optional.empty(), MediaPlaylist.resume("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:x\n", 3, 3, 6));
	}
}
