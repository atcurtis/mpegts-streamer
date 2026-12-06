package org.taktik.mpegts.sources;

import org.taktik.mpegts.MTSPacket;

/**
 * A source with no packets. Resettable, so it can sit inside a loop of a {@link ProgMTSSource}.
 * Closing it does nothing, so the one instance can be shared.
 */
public final class NullMTSSource implements ResettableMTSSource {

	public static final NullMTSSource INSTANCE = new NullMTSSource();

	private NullMTSSource() {
	}

	@Override
	public MTSPacket nextPacket() {
		return null;
	}

	@Override
	public void reset() {
	}

	@Override
	public void close() {
	}
}
