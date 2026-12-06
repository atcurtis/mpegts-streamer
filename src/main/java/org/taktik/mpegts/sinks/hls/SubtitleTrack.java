package org.taktik.mpegts.sinks.hls;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.sinks.VTTCue;

/**
 * The WebVTT subtitle track. Its segments follow variant 0's cuts, and each is written a delay
 * after its interval ends, so cues arriving at or just after "now" still make it in.
 *
 * <p>{@link #addCue} may be called from any thread; the rest from the streaming thread.
 */
final class SubtitleTrack {
	private static final Logger log = LoggerFactory.getLogger(SubtitleTrack.class);
	private static final String HEADER = "WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000\n\n";

	/** One subtitle segment: {@code [start, end)} in 90 kHz ticks; end is -1 while open. */
	private record Interval(long sequence, long start, long end, boolean discontinuity) {
	}

	private final Path dir;
	private final MediaPlaylist playlist;
	private final long delayTicks;
	private final Instant outputTimeZero;
	private final List<VTTCue> cues = new ArrayList<>();
	private final ArrayDeque<Interval> pending = new ArrayDeque<>();
	private Interval open;
	private long writtenUpTo = Long.MIN_VALUE;
	private long lastOutputTime = -1;

	SubtitleTrack(Path dir, MediaPlaylist playlist, long delayTicks90k, Instant outputTimeZero) {
		this.dir = dir;
		this.playlist = playlist;
		this.delayTicks = delayTicks90k;
		this.outputTimeZero = outputTimeZero;
	}

	/** Adds a cue; times are presentation times on the output clock. Dropped if its segments are already written. */
	synchronized void addCue(VTTCue cue) {
		if (ticks(cue.end()) <= writtenUpTo) {
			log.debug("Dropping a subtitle cue that ends at {}, before the subtitles already written", cue.end());
			return;
		}
		cues.add(cue);
	}

	/** Variant 0 cut: the open interval ends where its video segment ended, and a new one starts. */
	synchronized void onCut(VariantSegmenter.Cut cut) {
		if (open != null) {
			pending.addLast(new Interval(open.sequence(), open.start(), Math.max(open.start(), cut.previousEndPts90k()),
					open.discontinuity()));
		}
		open = new Interval(cut.sequence(), cut.startPts90k(), -1, cut.discontinuity());
	}

	/** Writes every interval whose end plus the delay has passed. {@code pcr27} is the output clock in 27 MHz ticks. */
	synchronized void onOutputTime(long pcr27) {
		long now = pcr27 / 300;
		lastOutputTime = Math.max(lastOutputTime, now);
		while (!pending.isEmpty() && pending.peekFirst().end() + delayTicks <= now) {
			write(pending.removeFirst());
		}
	}

	/**
	 * Writes every pending interval now and ends the playlist.
	 *
	 * @param endPts90k where the open interval ends (variant 0's last segment end), or -1 to end it at the
	 *                  last output time seen
	 */
	synchronized void close(long endPts90k) {
		close(endPts90k, true);
	}

	/** As {@link #close(long)}, ending the playlist only if {@code endPlaylist}; otherwise it is left open to continue. */
	synchronized void close(long endPts90k, boolean endPlaylist) {
		if (open != null) {
			long end = endPts90k >= 0 ? endPts90k : lastOutputTime;
			pending.addLast(new Interval(open.sequence(), open.start(), Math.max(open.start(), end), open.discontinuity()));
			open = null;
		}
		while (!pending.isEmpty()) {
			write(pending.removeFirst());
		}
		if (endPlaylist) {
			playlist.end();
		}
		writePlaylist();
	}

	private void write(Interval interval) {
		StringBuilder text = new StringBuilder(HEADER);
		for (VTTCue cue : cues) {
			if (ticks(cue.start()) < interval.end() && ticks(cue.end()) > interval.start()) {
				text.append(cue.toString().replace(System.lineSeparator(), "\n")).append('\n');
			}
		}
		String name = "subs_" + interval.sequence() + ".vtt";
		try {
			Files.writeString(dir.resolve(name), text, StandardCharsets.UTF_8);
		} catch (IOException e) {
			log.warn("Can't write subtitle segment {}: {}", name, e.toString());
			return;
		}
		writtenUpTo = Math.max(writtenUpTo, interval.end());
		cues.removeIf(cue -> ticks(cue.end()) <= writtenUpTo);
		playlist.add(new SegmentInfo(interval.sequence(), name, (interval.end() - interval.start()) / 90_000.0,
				interval.discontinuity(), outputTimeZero.plusNanos(interval.start() * 100_000 / 9)));
		for (String gone : playlist.takeFilesToDelete()) {
			try {
				Files.deleteIfExists(dir.resolve(gone));
			} catch (IOException e) {
				log.warn("Can't delete old subtitle segment {}: {}", gone, e.toString());
			}
		}
		writePlaylist();
	}

	private void writePlaylist() {
		try {
			PlaylistFiles.writeAtomically(dir.resolve("subs.m3u8"), playlist.render());
		} catch (IOException e) {
			log.warn("Can't write the subtitle playlist: {}", e.toString());
		}
	}

	private static long ticks(Duration time) {
		return time.toNanos() * 9 / 100_000;
	}
}
