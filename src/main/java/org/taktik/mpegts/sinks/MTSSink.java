package org.taktik.mpegts.sinks;

import java.time.Instant;

import org.jcodec.containers.mps.psi.PMTSection;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PATSection;

public interface MTSSink extends AutoCloseable {
	/**
	 * Called once by {@code Streamer.stream()}, before any packet is sent, with the wall-clock
	 * instant at which the output clock read 0. PCR, PTS and DTS of sent packets count from there.
	 */
	default void start(Instant outputTimeZero) {
	}

	/**
	 * Called just before the first packet sent after the output timebase was re-anchored: at
	 * start-up, at each new source, and after any break in the source's timing. Timestamps after
	 * this call do not follow on from those before it.
	 */
	default void discontinuity() {
	}

	void send(MTSPacket packet) throws Exception;

	default void notifyPmtSection(MTSPacket packet, PMTSection pmtSection) {
	}

	default void notifyPatSection(MTSPacket packet, PATSection patSection) {
	}
}
