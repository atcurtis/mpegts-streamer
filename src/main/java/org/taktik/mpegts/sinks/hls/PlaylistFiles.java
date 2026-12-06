package org.taktik.mpegts.sinks.hls;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import io.lindstrom.m3u8.model.AlternativeRendition;
import io.lindstrom.m3u8.model.MediaType;
import io.lindstrom.m3u8.model.MultivariantPlaylist;
import io.lindstrom.m3u8.model.Resolution;
import io.lindstrom.m3u8.model.Variant;
import io.lindstrom.m3u8.parser.MultivariantPlaylistParser;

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
		MultivariantPlaylist.Builder playlist = MultivariantPlaylist.builder()
				.version(6)
				.independentSegments(true);
		if (subtitles != null) {
			playlist.addAlternativeRenditions(AlternativeRendition.builder()
					.type(MediaType.SUBTITLES)
					.groupId("subs")
					.name(subtitles.name())
					.language(subtitles.language())
					.defaultRendition(true)
					.autoSelect(true)
					.uri(subtitles.uri())
					.build());
		}
		for (VariantEntry variant : variants) {
			Variant.Builder entry = Variant.builder()
					.bandwidth(variant.bandwidth())
					.resolution(Resolution.of(variant.width(), variant.height()))
					.uri(variant.uri());
			if (variant.codecs() != null) {
				entry.codecs(List.of(variant.codecs().split(",")));
			}
			if (subtitles != null) {
				entry.subtitles("subs");
			}
			playlist.addVariants(entry.build());
		}
		return MediaPlaylist.trimTrailingBlankLines(new MultivariantPlaylistParser().writePlaylistAsString(playlist.build()));
	}
}
