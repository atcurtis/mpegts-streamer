package org.taktik.mpegts.sinks.hls;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class PlaylistFilesTest {

	@TempDir
	Path dir;

	private static final List<PlaylistFiles.VariantEntry> VARIANTS = List.of(
			new PlaylistFiles.VariantEntry("out_0.m3u8", 1_500_000, 640, 360, "avc1.64001e,mp4a.40.2"),
			new PlaylistFiles.VariantEntry("out_1.m3u8", 400_000, 320, 180, null));

	@Test
	public void rendersMasterWithSubtitles() {
		assertEquals("""
				#EXTM3U
				#EXT-X-VERSION:6
				#EXT-X-INDEPENDENT-SEGMENTS
				#EXT-X-MEDIA:TYPE=SUBTITLES,URI="subs.m3u8",GROUP-ID="subs",LANGUAGE="en",NAME="English",DEFAULT=YES,AUTOSELECT=YES
				#EXT-X-STREAM-INF:BANDWIDTH=1500000,CODECS="avc1.64001e,mp4a.40.2",RESOLUTION=640x360,SUBTITLES="subs"
				out_0.m3u8
				#EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=320x180,SUBTITLES="subs"
				out_1.m3u8
				""", PlaylistFiles.renderMaster(VARIANTS, new PlaylistFiles.SubtitleEntry("subs.m3u8", "en", "English")));
	}

	@Test
	public void rendersMasterWithoutSubtitles() {
		assertEquals("""
				#EXTM3U
				#EXT-X-VERSION:6
				#EXT-X-INDEPENDENT-SEGMENTS
				#EXT-X-STREAM-INF:BANDWIDTH=1500000,CODECS="avc1.64001e,mp4a.40.2",RESOLUTION=640x360
				out_0.m3u8
				#EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=320x180
				out_1.m3u8
				""", PlaylistFiles.renderMaster(VARIANTS, null));
	}

	@Test
	public void writeAtomicallyLeavesNoTempFile() throws Exception {
		Path file = dir.resolve("out_0.m3u8");
		HLSSinkStore store = new HLSSinkFileStore(dir);
		PlaylistFiles.writeAtomically(store, "out_0.m3u8", "old\n");
		PlaylistFiles.writeAtomically(store, "out_0.m3u8", "new\n");
		assertEquals("new\n", Files.readString(file));
		try (var files = Files.list(dir)) {
			assertEquals(List.of(file), files.toList());
		}
	}
}
