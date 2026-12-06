package org.taktik.mpegts.sinks;

import java.time.Instant;

import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PATSection;
import org.taktik.mpegts.PMTSection;

public interface MTSSink extends AutoCloseable {
	/**
	 * Called once by {@code Streamer.stream()}, before any packet is sent, with the wall-clock
	 * instant at which the output clock read 0. PCR, PTS and DTS of sent packets count from there.
	 */
	default void start(Instant outputTimeZero) {
	}

	/**
	 * Called once the output timebase has been (re-)anchored, before the first packet with a PCR,
	 * PTS or DTS on the new timebase: at start-up, at each new source, and after any break in the
	 * source's timing. Packets without timestamps (PAT, PMT, …) may come before it. Whether the
	 * timestamps follow on from those before, and with what gap, is in {@code discontinuity}.
	 */
	default void discontinuity(Discontinuity discontinuity) {
	}

	void send(MTSPacket packet) throws Exception;

	default void notifyPmtSection(MTSPacket packet, PMTSection pmtSection) {
	}

	default void notifyPatSection(MTSPacket packet, PATSection patSection) {
	}
}
