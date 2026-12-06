package org.taktik.mpegts.sources;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import io.lindstrom.m3u8.model.AlternativeRendition;
import io.lindstrom.m3u8.model.KeyMethod;
import io.lindstrom.m3u8.model.MediaPlaylist;
import io.lindstrom.m3u8.model.MediaSegment;
import io.lindstrom.m3u8.model.MultivariantPlaylist;
import io.lindstrom.m3u8.model.SegmentKey;
import io.lindstrom.m3u8.model.Variant;
import io.lindstrom.m3u8.parser.MediaPlaylistParser;
import io.lindstrom.m3u8.parser.MultivariantPlaylistParser;
import io.lindstrom.m3u8.parser.ParsingMode;
import io.lindstrom.m3u8.parser.PlaylistParserException;

/**
 * Reads on-demand HLS playlists with m3u8-parser: fetches them, tells a master playlist from a
 * media playlist, resolves URIs, and refuses what the HLS sources can't play, naming the tag.
 */
final class HLSPlaylists {
	private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
	private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

	/** One segment of a media playlist, its URI resolved. */
	record Segment(URI uri, double durationSeconds, boolean discontinuity) {
	}

	private HLSPlaylists() {
	}

	/** Reads the whole text of a playlist, from a {@code file:} or {@code http(s):} URI. */
	static String fetch(URI uri) throws IOException {
		String scheme = uri.getScheme();
		if ("file".equalsIgnoreCase(scheme)) {
			return Files.readString(Path.of(uri), StandardCharsets.UTF_8);
		}
		if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
			try (HttpClient client = HttpClient.newBuilder()
					.connectTimeout(CONNECT_TIMEOUT)
					.followRedirects(HttpClient.Redirect.NORMAL)
					.build()) {
				HttpResponse<String> response = client.send(
						HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT).GET().build(),
						HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
				if (response.statusCode() / 100 != 2) {
					throw new IOException("HTTP " + response.statusCode() + " for " + uri);
				}
				return response.body();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IOException("interrupted fetching " + uri, e);
			}
		}
		throw new IOException("unsupported URI scheme: " + uri);
	}

	/** The variant URIs of a master playlist, in playlist order, resolved against {@code masterUri}. */
	static List<URI> variants(URI masterUri) throws IOException {
		String text = fetch(masterUri);
		if (!isMaster(text)) {
			throw new IOException(masterUri + " is a media playlist, not a master playlist");
		}
		return variants(masterUri, text);
	}

	/**
	 * The segments of a media playlist; or, if {@code uri} is a master playlist, of its variant at
	 * {@code variantIndex}.
	 */
	static List<Segment> segments(URI uri, int variantIndex) throws IOException {
		String text = fetch(uri);
		if (isMaster(text)) {
			List<URI> variants = variants(uri, text);
			if (variantIndex < 0 || variantIndex >= variants.size()) {
				throw new IllegalArgumentException("variant " + variantIndex + " of " + variants.size() + " in " + uri);
			}
			URI media = variants.get(variantIndex);
			return mediaSegments(media, fetch(media));
		}
		return mediaSegments(uri, text);
	}

	private static boolean isMaster(String text) {
		return text.contains("#EXT-X-STREAM-INF");
	}

	private static List<URI> variants(URI masterUri, String text) throws IOException {
		MultivariantPlaylist playlist;
		try {
			playlist = new MultivariantPlaylistParser(ParsingMode.LENIENT).readPlaylist(text);
		} catch (PlaylistParserException | RuntimeException e) {
			throw new IOException("can't read the master playlist " + masterUri + ": " + e.getMessage(), e);
		}
		for (AlternativeRendition rendition : playlist.alternativeRenditions()) {
			if (rendition.uri().isPresent()) {
				throw new IOException(masterUri + ": separate renditions (#EXT-X-MEDIA with a URI) are not supported");
			}
		}
		List<URI> uris = new ArrayList<>();
		for (Variant variant : playlist.variants()) {
			uris.add(resolve(masterUri, variant.uri()));
		}
		if (uris.isEmpty()) {
			throw new IOException(masterUri + " lists no variants");
		}
		return uris;
	}

	private static List<Segment> mediaSegments(URI mediaUri, String text) throws IOException {
		MediaPlaylist playlist;
		try {
			playlist = new MediaPlaylistParser(ParsingMode.LENIENT).readPlaylist(text);
		} catch (PlaylistParserException | RuntimeException e) {
			throw new IOException("can't read the media playlist " + mediaUri + ": " + e.getMessage(), e);
		}
		if (playlist.ongoing()) {
			throw new IOException(mediaUri + " is a live playlist (no #EXT-X-ENDLIST); only on-demand HLS is supported");
		}
		List<Segment> segments = new ArrayList<>();
		for (MediaSegment segment : playlist.mediaSegments()) {
			if (segment.segmentMap().isPresent()) {
				throw new IOException(mediaUri + ": fMP4 segments (#EXT-X-MAP) are not supported");
			}
			for (SegmentKey key : segment.segmentKeys()) {
				if (key.method() != KeyMethod.NONE) {
					throw new IOException(mediaUri + ": encrypted segments (#EXT-X-KEY METHOD=" + key.method() + ") are not supported");
				}
			}
			if (segment.byteRange().isPresent()) {
				throw new IOException(mediaUri + ": byte-range segments (#EXT-X-BYTERANGE) are not supported");
			}
			segments.add(new Segment(resolve(mediaUri, segment.uri()), segment.duration(), segment.discontinuity()));
		}
		return segments;
	}

	private static URI resolve(URI base, String uri) throws IOException {
		try {
			return base.resolve(uri);
		} catch (IllegalArgumentException e) {
			throw new IOException("bad URI " + uri + " in " + base, e);
		}
	}
}
