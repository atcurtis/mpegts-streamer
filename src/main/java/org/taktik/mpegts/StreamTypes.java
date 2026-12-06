package org.taktik.mpegts;

import java.util.Set;

/** What kind of elementary stream a PMT {@code stream_type} declares. */
public final class StreamTypes {
	/** MPEG-1/2 video, MPEG-4 Part 2, H.264, HEVC, MVC, VC-1. */
	private static final Set<Integer> VIDEO = Set.of(0x01, 0x02, 0x10, 0x1B, 0x24, 0x42, 0xEA);
	/** MPEG-1/2 audio, AAC (ADTS and LATM), AC-3, E-AC-3 (ATSC). Private data (0x06), which may be audio, is not included. */
	private static final Set<Integer> AUDIO = Set.of(0x03, 0x04, 0x0F, 0x11, 0x81, 0x87);

	private StreamTypes() {
	}

	public static boolean isVideo(int streamType) {
		return VIDEO.contains(streamType);
	}

	public static boolean isAudio(int streamType) {
		return AUDIO.contains(streamType);
	}
}
