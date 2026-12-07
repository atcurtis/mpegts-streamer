package org.taktik.mpegts.sinks.hls;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.util.Arrays;

/** Helpers over {@link HLSSinkStore}. */
final class HLSSinkStores {
	private HLSSinkStores() {
	}

	/**
	 * Reads the whole of {@code name}.
	 *
	 * @throws NoSuchFileException if it doesn't exist
	 */
	static byte[] readAll(HLSSinkStore store, String name) throws IOException {
		long size = store.stat(name, HLSSinkStore.StatOption.WANTS_FILESIZE)
				.orElseThrow(() -> new NoSuchFileException(name))
				.length().orElseThrow();
		if (size > Integer.MAX_VALUE - 8) {
			throw new IOException(name + " is too large to read whole: " + size + " bytes");
		}
		byte[] data = new byte[(int) size];
		int filled = 0;
		while (filled < data.length) {
			int n = store.read(name, filled, data, filled, data.length - filled);
			if (n < 0) {
				break;
			}
			filled += n;
		}
		return filled == data.length ? data : Arrays.copyOf(data, filled);
	}

	/** Writes {@code text} as UTF-8 to {@code name}, replacing any old file of that name. */
	static void write(HLSSinkStore store, String name, CharSequence text, boolean atomic) throws IOException {
		HLSSinkWriter writer = store.create(name, atomic);
		try {
			writer.append(ByteBuffer.wrap(text.toString().getBytes(StandardCharsets.UTF_8)));
			writer.close(true);
		} finally {
			writer.close(false); // does nothing once closed successfully
		}
	}
}
