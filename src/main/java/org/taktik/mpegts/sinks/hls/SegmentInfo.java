package org.taktik.mpegts.sinks.hls;

import java.time.Instant;

/**
 * A completed segment as listed in a media playlist.
 *
 * @param sequence        the number in its file name
 * @param discontinuity   whether {@code #EXT-X-DISCONTINUITY} precedes it
 * @param programDateTime the wall-clock time of its first frame
 */
record SegmentInfo(long sequence, String fileName, double durationSeconds, boolean discontinuity,
		Instant programDateTime) {
}
