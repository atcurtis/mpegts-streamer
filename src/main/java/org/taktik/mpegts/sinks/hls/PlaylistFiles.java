package org.taktik.mpegts.sinks.hls;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/** Writing playlists so a web server never serves a half-written one, and the master playlist. */
final class PlaylistFiles {
	private PlaylistFiles() {
	}

	/** One variant in the master playlist. {@code codecs} may be null. */
	record VariantEntry(String uri, long bandwidth, int width, int height, String codecs) {
	}

	/** The subtitle track in the master playlist. */
	record SubtitleEntry(String uri, String language, String name) {
	}

	/** Writes {@code text} to a temporary file beside {@code file}, then renames it over {@code file}. */
	static void writeAtomically(Path file, String text) throws IOException {
		Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
		Files.writeString(tmp, text, StandardCharsets.UTF_8);
		Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
	}

	/** @param subtitles null when there is no subtitle track */
	static String renderMaster(List<VariantEntry> variants, SubtitleEntry subtitles) {
		StringBuilder text = new StringBuilder();
		text.append("#EXTM3U\n");
		text.append("#EXT-X-VERSION:6\n");
		text.append("#EXT-X-INDEPENDENT-SEGMENTS\n");
		if (subtitles != null) {
			text.append("#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"").append(subtitles.name())
					.append("\",LANGUAGE=\"").append(subtitles.language())
					.append("\",DEFAULT=YES,AUTOSELECT=YES,URI=\"").append(subtitles.uri()).append("\"\n");
		}
		for (VariantEntry variant : variants) {
			text.append("#EXT-X-STREAM-INF:BANDWIDTH=").append(variant.bandwidth())
					.append(",RESOLUTION=").append(variant.width()).append('x').append(variant.height());
			if (variant.codecs() != null) {
				text.append(",CODECS=\"").append(variant.codecs()).append('"');
			}
			if (subtitles != null) {
				text.append(",SUBTITLES=\"subs\"");
			}
			text.append('\n').append(variant.uri()).append('\n');
		}
		return text.toString();
	}
}
