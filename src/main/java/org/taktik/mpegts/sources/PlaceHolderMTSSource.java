package org.taktik.mpegts.sources;

import org.taktik.mpegts.MTSPacket;

/**
 * A slot in a programme whose source is chosen later, for example content that is only known once
 * playout has started. Until a source is set it has no packets, so a {@link ProgMTSSource} that
 * reaches it moves straight on.
 *
 * <p>{@link #setSource} may be called from any thread. The streaming thread picks up the new source
 * at its next packet.
 */
public class PlaceHolderMTSSource extends AbstractMTSSource {

	private volatile MTSSource source;

	/**
	 * Plays {@code source} from now on, or nothing if it is null. Returns the source it replaces,
	 * which the caller now owns and must close.
	 */
	public MTSSource setSource(MTSSource source) {
		MTSSource previous = this.source;
		this.source = source;
		return previous;
	}

	@Override
	protected MTSPacket nextPacketInternal() throws Exception {
		MTSSource current = source;
		return current != null ? current.nextPacket() : null;
	}

	/** Closes the source it holds, if any. */
	@Override
	protected void closeInternal() throws Exception {
		MTSSource current = setSource(null);
		if (current != null) {
			current.close();
		}
	}
}
