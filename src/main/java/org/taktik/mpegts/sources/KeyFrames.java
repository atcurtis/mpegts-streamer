package org.taktik.mpegts.sources;

import org.taktik.mpegts.MTSPacket;

/** Where a stream can be cut into or picked up: at a key frame. */
final class KeyFrames {

	private KeyFrames() {
	}

	/**
	 * The packet starts a key frame: its payload start, random access and PCR flags are all set. The
	 * PCR flag keeps out audio, which many muxers also flag as random access on every PES.
	 */
	static boolean isKeyFrame(MTSPacket packet) {
		if (!packet.isPayloadUnitStartIndicator() || !packet.isAdaptationFieldExist()) {
			return false;
		}
		MTSPacket.AdaptationField adapt = packet.getAdaptationField();
		return adapt != null && adapt.isRandomAccessIndicator() && adapt.isPcrFlag();
	}
}
