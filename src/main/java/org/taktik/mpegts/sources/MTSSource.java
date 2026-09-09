package org.taktik.mpegts.sources;

import org.taktik.mpegts.MTSPacket;

public interface MTSSource {
	MTSPacket nextPacket() throws Exception;
	void close() throws Exception;
}
