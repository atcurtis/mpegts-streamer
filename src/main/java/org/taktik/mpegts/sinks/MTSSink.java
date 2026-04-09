package org.taktik.mpegts.sinks;

import org.jcodec.containers.mps.psi.PMTSection;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PATSection;

public interface MTSSink extends AutoCloseable {
	void send(MTSPacket packet) throws Exception;

	default void notifyPmtSection(MTSPacket packet, PMTSection pmtSection) {
	}

	default void notifyPatSection(MTSPacket packet, PATSection patSection) {
	}
}
