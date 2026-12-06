package org.taktik.mpegts.sinks.hls;

import org.taktik.mpegts.MTSPacket;

/** Decides whether a video packet starts a key frame, where a segment may begin. */
public interface KeyFrameDetector {
	boolean isKeyFrameStart(MTSPacket packet);
}
