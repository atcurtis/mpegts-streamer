package org.taktik.mpegts.sinks.hls;

import org.taktik.mpegts.MTSPacket;

/**
 * Finds key frames by the adaptation field's {@code random_access_indicator} on a packet that
 * starts a PES, as FFmpeg and most encoders set it. Sources that don't set it need a detector that
 * parses the video codec.
 */
public final class RandomAccessKeyFrameDetector implements KeyFrameDetector {
	@Override
	public boolean isKeyFrameStart(MTSPacket packet) {
		MTSPacket.AdaptationField field = packet.getAdaptationField();
		return packet.isPayloadUnitStartIndicator() && field != null && field.isRandomAccessIndicator();
	}
}
