package org.taktik.mpegts.sinks.hls;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.zip.CRC32;

/** An {@link HLSSinkStore} kept in memory, with the same visibility rules as {@link HLSSinkFileStore}. */
final class MemoryStore implements HLSSinkStore {
	private final Map<String, ByteArrayOutputStream> files = new TreeMap<>();

	synchronized String text(String name) throws IOException {
		ByteArrayOutputStream file = files.get(name);
		if (file == null) {
			throw new NoSuchFileException(name);
		}
		return file.toString(StandardCharsets.UTF_8);
	}

	@Override
	public synchronized HLSSinkWriter create(String name, boolean atomic) {
		ByteArrayOutputStream content = new ByteArrayOutputStream();
		if (!atomic) {
			files.put(name, content);
		}
		return new HLSSinkWriter() {
			private boolean closed;

			@Override
			public void append(ByteBuffer data) throws IOException {
				synchronized (MemoryStore.this) {
					if (closed) {
						throw new IllegalStateException(name + " is closed");
					}
					Channels.newChannel(content).write(data);
				}
			}

			@Override
			public void close(boolean success) {
				synchronized (MemoryStore.this) {
					if (closed) {
						return;
					}
					closed = true;
					if (atomic && success) {
						files.put(name, content);
					} else if (!atomic && !success) {
						files.remove(name, content);
					}
				}
			}
		};
	}

	@Override
	public synchronized void rename(String from, String to) throws IOException {
		ByteArrayOutputStream file = files.remove(from);
		if (file == null) {
			throw new NoSuchFileException(from);
		}
		files.put(to, file);
	}

	@Override
	public synchronized boolean deleteIfExists(String name) {
		return files.remove(name) != null;
	}

	@Override
	public synchronized List<String> list() {
		return List.copyOf(files.keySet());
	}

	@Override
	public synchronized int read(String name, long position, byte[] buffer, int offset, int length)
			throws IOException {
		ByteArrayOutputStream file = files.get(name);
		if (file == null) {
			throw new NoSuchFileException(name);
		}
		byte[] all = file.toByteArray();
		if (position >= all.length) {
			return -1;
		}
		int n = (int) Math.min(length, all.length - position);
		System.arraycopy(all, (int) position, buffer, offset, n);
		return n;
	}

	@Override
	public synchronized Optional<FileInfo> stat(String name, StatOption... wanted) {
		ByteArrayOutputStream file = files.get(name);
		if (file == null) {
			return Optional.empty();
		}
		List<StatOption> options = List.of(wanted);
		byte[] all = file.toByteArray();
		CRC32 crc = new CRC32();
		crc.update(all);
		return Optional.of(new FileInfo(name,
				options.contains(StatOption.WANTS_FILESIZE) ? OptionalLong.of(all.length) : OptionalLong.empty(),
				options.contains(StatOption.WANTS_LAST_MODIFIED) ? Optional.of(Instant.now()) : Optional.empty(),
				options.contains(StatOption.WANTS_CRC) ? OptionalLong.of(crc.getValue()) : OptionalLong.empty()));
	}
}
