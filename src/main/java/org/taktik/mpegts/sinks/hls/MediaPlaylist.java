package org.taktik.mpegts.sinks.hls;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
	private static final DateTimeFormatter DATE_TIME =
			DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX").withZone(ZoneOffset.UTC);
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
		StringBuilder text = new StringBuilder();
		text.append("#EXTM3U\n");
		text.append("#EXT-X-VERSION:6\n");
		text.append("#EXT-X-TARGETDURATION:").append(targetDurationSeconds).append('\n');
		text.append("#EXT-X-MEDIA-SEQUENCE:").append(mediaSequence).append('\n');
		text.append("#EXT-X-DISCONTINUITY-SEQUENCE:").append(discontinuitySequence).append('\n');
		text.append("#EXT-X-INDEPENDENT-SEGMENTS\n");
		for (SegmentInfo segment : window) {
			text.append("#EXT-X-PROGRAM-DATE-TIME:").append(DATE_TIME.format(segment.programDateTime())).append('\n');
			if (segment.discontinuity()) {
				text.append("#EXT-X-DISCONTINUITY\n");
			}
			text.append(String.format(Locale.ROOT, "#EXTINF:%.3f,", segment.durationSeconds())).append('\n');
			text.append(segment.fileName()).append('\n');
		}
		if (ended) {
			text.append("#EXT-X-ENDLIST\n");
		}
		return text.toString();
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
			List<String> lines = existingText.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
			if (lines.isEmpty() || !lines.get(0).equals("#EXTM3U")) {
				throw new IllegalArgumentException("not an M3U playlist");
			}
			Long mediaSequence = null;
			long discontinuitySequence = 0;
			List<SegmentInfo> segments = new ArrayList<>();
			Instant dateTime = null;
			boolean discontinuity = false;
			Double duration = null;
			for (String line : lines.subList(1, lines.size())) {
				if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
					mediaSequence = Long.parseLong(value(line));
				} else if (line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:")) {
					discontinuitySequence = Long.parseLong(value(line));
				} else if (line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")) {
					dateTime = DATE_TIME.parse(value(line), Instant::from);
				} else if (line.equals("#EXT-X-DISCONTINUITY")) {
					discontinuity = true;
				} else if (line.startsWith("#EXTINF:")) {
					String v = value(line);
					int comma = v.indexOf(',');
					duration = Double.parseDouble(comma >= 0 ? v.substring(0, comma) : v);
				} else if (!line.startsWith("#")) {
					if (duration == null || dateTime == null || mediaSequence == null) {
						throw new IllegalArgumentException("segment " + line + " lacks EXTINF, PROGRAM-DATE-TIME or MEDIA-SEQUENCE");
					}
					long sequence = mediaSequence + segments.size();
					Matcher m = FILE_NUMBER.matcher(line);
					if (m.find()) {
						sequence = Long.parseLong(m.group(1));
					}
					segments.add(new SegmentInfo(sequence, line, duration, discontinuity, dateTime));
					dateTime = null;
					discontinuity = false;
					duration = null;
				}
			}
			if (mediaSequence == null) {
				throw new IllegalArgumentException("no EXT-X-MEDIA-SEQUENCE");
			}
			playlist.mediaSequence = mediaSequence;
			playlist.discontinuitySequence = discontinuitySequence;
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
		} catch (RuntimeException e) {
			log.warn("Can't continue the existing playlist; starting afresh: {}", e.toString());
			return Optional.empty();
		}
		playlist.nextIsDiscontinuity = true;
		return Optional.of(playlist);
	}

	private static String value(String line) {
		return line.substring(line.indexOf(':') + 1);
	}
}
