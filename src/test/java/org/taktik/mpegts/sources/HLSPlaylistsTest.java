package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class HLSPlaylistsTest {

	@TempDir
	Path dir;

	private URI write(String name, String text) throws IOException {
		Path file = dir.resolve(name);
		Files.createDirectories(file.getParent());
		Files.writeString(file, text);
		return file.toUri();
	}

	private static String media(String... lines) {
		return "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-PLAYLIST-TYPE:VOD\n"
				+ String.join("\n", lines) + "\n";
	}

	private static final String MASTER = """
			#EXTM3U
			#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
			v0/p.m3u8
			#EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=320x180
			v1/p.m3u8
			""";

	@Test
	public void readsAMediaPlaylist() throws Exception {
		URI uri = write("p.m3u8", media("#EXTINF:2.0,", "a.ts", "#EXTINF:2.0,", "b.ts",
				"#EXT-X-DISCONTINUITY", "#EXTINF:1.5,", "c.ts", "#EXT-X-ENDLIST"));
		List<HLSPlaylists.Segment> segments = HLSPlaylists.segments(uri, 0);
		assertEquals(List.of(dir.resolve("a.ts").toUri(), dir.resolve("b.ts").toUri(), dir.resolve("c.ts").toUri()),
				segments.stream().map(HLSPlaylists.Segment::uri).toList());
		assertEquals(List.of(2.0, 2.0, 1.5), segments.stream().map(HLSPlaylists.Segment::durationSeconds).toList());
		assertEquals(List.of(false, false, true), segments.stream().map(HLSPlaylists.Segment::discontinuity).toList());
	}

	@Test
	public void picksAVariantFromAMaster() throws Exception {
		URI master = write("master.m3u8", MASTER);
		write("v0/p.m3u8", media("#EXTINF:2.0,", "s0.ts", "#EXT-X-ENDLIST"));
		write("v1/p.m3u8", media("#EXTINF:2.0,", "s1.ts", "#EXT-X-ENDLIST"));
		assertEquals(List.of(dir.resolve("v0/p.m3u8").toUri(), dir.resolve("v1/p.m3u8").toUri()),
				HLSPlaylists.variants(master));
		assertEquals(dir.resolve("v1/s1.ts").toUri(), HLSPlaylists.segments(master, 1).get(0).uri());
		assertEquals(dir.resolve("v0/s0.ts").toUri(), HLSPlaylists.segments(master, 0).get(0).uri());
	}

	@Test
	public void resolvesRelativeAndAbsoluteSegmentUris() throws Exception {
		URI uri = write("sub/p.m3u8", media("#EXTINF:2.0,", "../x/a.ts?k=1", "#EXTINF:2.0,",
				"http://example.invalid/b.ts", "#EXT-X-ENDLIST"));
		List<HLSPlaylists.Segment> segments = HLSPlaylists.segments(uri, 0);
		assertEquals(uri.resolve("../x/a.ts?k=1"), segments.get(0).uri());
		assertTrue(segments.get(0).uri().toString().endsWith("/x/a.ts?k=1"), segments.get(0).uri().toString());
		assertFalse(segments.get(0).uri().toString().contains("/sub/"), segments.get(0).uri().toString());
		assertEquals(URI.create("http://example.invalid/b.ts"), segments.get(1).uri());
	}

	@Test
	public void refusesMediaPlaylistFeatures() throws Exception {
		String[][] cases = {
				{"#EXT-X-ENDLIST", "#EXTINF:2.0,\na.ts"},
				{"#EXT-X-MAP", "#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2.0,\na.m4s\n#EXT-X-ENDLIST"},
				{"#EXT-X-KEY", "#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:2.0,\na.ts\n#EXT-X-ENDLIST"},
				{"#EXT-X-BYTERANGE", "#EXTINF:2.0,\n#EXT-X-BYTERANGE:1000@0\na.ts\n#EXT-X-ENDLIST"}};
		for (String[] c : cases) {
			URI uri = write("p.m3u8", media(c[1]));
			IOException e = assertThrows(IOException.class, () -> HLSPlaylists.segments(uri, 0), c[0]);
			assertTrue(e.getMessage().contains(c[0]), e.getMessage());
		}
	}

	@Test
	public void refusesARenditionWithAUri() throws Exception {
		URI master = write("master.m3u8", """
				#EXTM3U
				#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="x",URI="a.m3u8"
				#EXT-X-STREAM-INF:BANDWIDTH=800000,AUDIO="a"
				v0/p.m3u8
				""");
		write("v0/p.m3u8", media("#EXTINF:2.0,", "s0.ts", "#EXT-X-ENDLIST"));
		IOException e = assertThrows(IOException.class, () -> HLSPlaylists.segments(master, 0));
		assertTrue(e.getMessage().contains("#EXT-X-MEDIA"), e.getMessage());
		assertThrows(IOException.class, () -> HLSPlaylists.variants(master));
	}

	@Test
	public void acceptsKeyMethodNone() throws Exception {
		URI uri = write("p.m3u8", media("#EXT-X-KEY:METHOD=NONE", "#EXTINF:2.0,", "a.ts", "#EXT-X-ENDLIST"));
		assertEquals(1, HLSPlaylists.segments(uri, 0).size());
	}

	@Test
	public void variantIndexOutOfRange() throws Exception {
		URI master = write("master.m3u8", MASTER);
		assertThrows(IllegalArgumentException.class, () -> HLSPlaylists.segments(master, 2));
	}

	@Test
	public void missingPlaylistFails() {
		assertThrows(IOException.class, () -> HLSPlaylists.segments(dir.resolve("nope.m3u8").toUri(), 0));
	}

	@Test
	public void ignoresUnknownTags() throws Exception {
		URI uri = write("p.m3u8", media("#EXT-X-VENDOR-THING:42", "#EXTINF:2.0,", "a.ts", "#EXT-X-ENDLIST"));
		assertEquals(1, HLSPlaylists.segments(uri, 0).size());
	}
}
