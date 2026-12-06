package org.taktik.mpegts.sinks.hls;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.lindstrom.m3u8.model.MediaSegment;
import io.lindstrom.m3u8.parser.MediaPlaylistParser;
import io.lindstrom.m3u8.parser.ParsingMode;
import io.lindstrom.m3u8.parser.PlaylistParserException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The live window of one media playlist: which segments are listed, their numbering, and which
 * files may be deleted.
 *
 * <p>Two numberings are kept apart. The number in a segment's file name ({@link SegmentInfo#sequence()})
 * comes from {@link #nextSequence()} and skips numbers that were abandoned. {@code EXT-X-MEDIA-SEQUENCE}
 * goes up by exactly one for each segment that leaves the window, as HLS requires.
 */
final class MediaPlaylist {
	private static final Logger log = LoggerFactory.getLogger(MediaPlaylist.class);
	private static final Pattern FILE_NUMBER = Pattern.compile("_(\\d+)\\.[A-Za-z0-9]+$");

	private final int playlistSize;
	private final int retainedSegments;
	private final int targetDurationSeconds;
	private final ArrayDeque<SegmentInfo> window = new ArrayDeque<>();
	private final ArrayDeque<SegmentInfo> departed = new ArrayDeque<>();
	private final List<String> toDelete = new ArrayList<>();
	private long mediaSequence;
	private long discontinuitySequence;
	private long nextSequence;
	private boolean nextIsDiscontinuity;
	private boolean ended;

	MediaPlaylist(int playlistSize, int retainedSegments, int targetDurationSeconds) {
		this.playlistSize = playlistSize;
		this.retainedSegments = retainedSegments;
		this.targetDurationSeconds = targetDurationSeconds;
	}

	/** The number to give the next segment's file. */
	long nextSequence() {
		return nextSequence;
	}

	/**
	 * Raises the next file number to at least {@code sequence}, so that every track of the sink
	 * continues from the same number after a restart. Numbers skipped are never used; window
	 * positions and {@code EXT-X-MEDIA-SEQUENCE} are unaffected.
	 */
	void skipTo(long sequence) {
		nextSequence = Math.max(nextSequence, sequence);
	}

	/** Uses up the next number without listing a segment, after a segment had to be abandoned. */
	void abandonSequence() {
		nextSequence++;
	}

	/** Lists a completed segment; the oldest leaves the window if it is full. */
	void add(SegmentInfo segment) {
		if (nextIsDiscontinuity && !segment.discontinuity()) {
			segment = new SegmentInfo(segment.sequence(), segment.fileName(), segment.durationSeconds(), true,
					segment.programDateTime());
		}
		nextIsDiscontinuity = false;
		window.addLast(segment);
		nextSequence = Math.max(nextSequence, segment.sequence() + 1);
		while (window.size() > playlistSize) {
			SegmentInfo gone = window.removeFirst();
			mediaSequence++;
			if (gone.discontinuity()) {
				discontinuitySequence++;
			}
			departed.addLast(gone);
		}
		while (departed.size() > retainedSegments) {
			toDelete.add(departed.removeFirst().fileName());
		}
	}

	/** Returns, once each, the files of segments that left the window more than the retention ago. */
	List<String> takeFilesToDelete() {
		List<String> files = List.copyOf(toDelete);
		toDelete.clear();
		return files;
	}

	/** Ends the playlist: it gets {@code #EXT-X-ENDLIST}. */
	void end() {
		ended = true;
	}

	boolean isEmpty() {
		return window.isEmpty();
	}

	String render() {
		io.lindstrom.m3u8.model.MediaPlaylist.Builder builder = io.lindstrom.m3u8.model.MediaPlaylist.builder()
				.version(6)
				.independentSegments(true)
				.targetDuration(targetDurationSeconds)
				.mediaSequence(mediaSequence)
				.discontinuitySequence(discontinuitySequence)
				.ongoing(!ended);
		for (SegmentInfo segment : window) {
			builder.addMediaSegments(MediaSegment.builder()
					.programDateTime(OffsetDateTime.ofInstant(segment.programDateTime().truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC))
					.discontinuity(segment.discontinuity())
					.duration(Math.round(segment.durationSeconds() * 1000) / 1000.0)
					.uri(segment.fileName())
					.build());
		}
		return trimTrailingBlankLines(new MediaPlaylistParser().writePlaylistAsString(builder.build()));
	}

	/** The library ends its text with an empty line; playlists here end with a single newline. */
	static String trimTrailingBlankLines(String text) {
		int end = text.length();
		while (end > 0 && text.charAt(end - 1) == '\n') {
			end--;
		}
		return text.substring(0, end) + "\n";
	}

	/**
	 * Continues a playlist left by an earlier run: same window, numbering and discontinuity
	 * sequence, without {@code #EXT-X-ENDLIST}, and the next segment marked as a discontinuity.
	 * Returns empty, with a warning, if the text can't be read as a media playlist.
	 */
	static Optional<MediaPlaylist> resume(String existingText, int playlistSize, int retainedSegments,
			int targetDurationSeconds) {
		MediaPlaylist playlist = new MediaPlaylist(playlistSize, retainedSegments, targetDurationSeconds);
		try {
			io.lindstrom.m3u8.model.MediaPlaylist existing =
					new MediaPlaylistParser(ParsingMode.STRICT).readPlaylist(existingText);
			long mediaSequence = existing.mediaSequence();
			List<SegmentInfo> segments = new ArrayList<>();
			for (MediaSegment segment : existing.mediaSegments()) {
				Instant dateTime = segment.programDateTime()
						.orElseThrow(() -> new IllegalArgumentException("segment " + segment.uri() + " lacks PROGRAM-DATE-TIME"))
						.toInstant();
				long sequence = mediaSequence + segments.size();
				Matcher m = FILE_NUMBER.matcher(segment.uri());
				if (m.find()) {
					sequence = Long.parseLong(m.group(1));
				}
				segments.add(new SegmentInfo(sequence, segment.uri(), segment.duration(), segment.discontinuity(), dateTime));
			}
			playlist.mediaSequence = mediaSequence;
			playlist.discontinuitySequence = existing.discontinuitySequence();
			playlist.nextSequence = mediaSequence + segments.size();
			for (SegmentInfo segment : segments) {
				playlist.window.addLast(segment);
				playlist.nextSequence = Math.max(playlist.nextSequence, segment.sequence() + 1);
			}
			while (playlist.window.size() > playlistSize) {
				SegmentInfo gone = playlist.window.removeFirst();
				playlist.mediaSequence++;
				if (gone.discontinuity()) {
					playlist.discontinuitySequence++;
				}
				playlist.toDelete.add(gone.fileName());
			}
		} catch (RuntimeException | PlaylistParserException e) {
			log.warn("Can't continue the existing playlist; starting afresh: {}", e.toString());
			return Optional.empty();
		}
		playlist.nextIsDiscontinuity = true;
		return Optional.of(playlist);
	}
}
