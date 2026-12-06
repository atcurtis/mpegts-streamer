package org.taktik.mpegts.sinks;

import org.taktik.mpegts.MTSPacket;

public interface MTSSink extends AutoCloseable {
	default boolean hasRealTimePacing() {
		return false;
	}

	default boolean canHandleMTSMarkerPackets() {
		return false;
	}

	void send(MTSPacket packet) throws Exception;
}
