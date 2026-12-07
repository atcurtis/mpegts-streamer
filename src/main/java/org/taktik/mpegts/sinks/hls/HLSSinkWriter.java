package org.taktik.mpegts.sinks.hls;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * A file being written to an {@link HLSSinkStore}. It must be closed with {@link #close(boolean)}:
 * {@code true} keeps the file, {@code false} discards it. Closing it any other way, for example by
 * try-with-resources, discards it.
 */
public interface HLSSinkWriter extends AutoCloseable {

	/** Appends all of {@code data}'s remaining bytes. */
	void append(ByteBuffer data) throws IOException;

	/**
	 * Finishes the file. {@code true} keeps it (an atomic file then becomes visible, replacing any
	 * old one); {@code false} discards what was written (an atomic file's old version, if any, is
	 * left as it was). Only the first close counts; later ones do nothing.
	 */
	void close(boolean success) throws IOException;

	/** The same as {@code close(false)}: a writer not marked successful is discarded. */
	@Override
	default void close() throws IOException {
		close(false);
	}
}
