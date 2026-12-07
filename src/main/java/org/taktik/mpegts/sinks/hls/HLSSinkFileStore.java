package org.taktik.mpegts.sinks.hls;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * An {@link HLSSinkStore} that keeps its files in one directory, which it creates.
 *
 * <p>The length and CRC32 of each file it writes are kept as the bytes are appended, so {@link #stat}
 * reports them for a file still being written without reading it. For a file it didn't write, such
 * as one left by an earlier run, the CRC is computed once by reading the file, when asked for.
 *
 * <p>An atomic file is written to {@code name + ".tmp"} and moved over {@code name} when its writer
 * is closed successfully. That temporary file is never listed.
 */
public final class HLSSinkFileStore implements HLSSinkStore {
	private static final String TMP_SUFFIX = ".tmp";

	private final Path dir;
	/** Length and CRC of the visible files whose content this store knows. */
	private final Map<String, Meta> metas = new ConcurrentHashMap<>();
	/** The temporary names of atomic files being written. */
	private final Set<String> openTemporaries = new CopyOnWriteArraySet<>();
	/** The names with an open writer. */
	private final Set<String> writing = new CopyOnWriteArraySet<>();
	/** Held while a name changes which file or content it refers to, and while stat looks one up. */
	private final Object names = new Object();

	/**
	 * @throws UncheckedIOException if {@code dir} can't be created
	 */
	public HLSSinkFileStore(Path dir) {
		this.dir = dir;
		try {
			Files.createDirectories(dir);
		} catch (IOException e) {
			throw new UncheckedIOException("Can't create the HLS output directory " + dir, e);
		}
	}

	/** The directory the files are kept in. */
	public Path directory() {
		return dir;
	}

	@Override
	public String toString() {
		return dir.toString();
	}

	@Override
	public HLSSinkWriter create(String name, boolean atomic) throws IOException {
		Path target = resolve(name);
		if (!writing.add(name)) {
			throw new IllegalStateException(name + " is already being written");
		}
		Meta meta = new Meta();
		try {
			if (atomic) {
				String temporary = name + TMP_SUFFIX;
				openTemporaries.add(temporary);
				try {
					return new Writer(name, target, dir.resolve(temporary), temporary, meta,
							open(dir.resolve(temporary)));
				} catch (IOException | RuntimeException e) {
					openTemporaries.remove(temporary);
					throw e;
				}
			}
			synchronized (names) {
				FileChannel channel = open(target);
				metas.put(name, meta);
				return new Writer(name, target, target, null, meta, channel);
			}
		} catch (IOException | RuntimeException e) {
			writing.remove(name);
			throw e;
		}
	}

	@Override
	public void rename(String from, String to) throws IOException {
		Path source = resolve(from);
		Path target = resolve(to);
		synchronized (names) {
			if (writing.contains(from) || writing.contains(to)) {
				throw new IllegalStateException("Can't rename " + from + " to " + to + " while either is being written");
			}
			Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			Meta meta = metas.remove(from);
			if (meta != null) {
				metas.put(to, meta);
			} else {
				metas.remove(to);
			}
		}
	}

	@Override
	public boolean deleteIfExists(String name) throws IOException {
		Path file = resolve(name);
		synchronized (names) {
			metas.remove(name);
			return Files.deleteIfExists(file);
		}
	}

	@Override
	public List<String> list() throws IOException {
		try (Stream<Path> files = Files.list(dir)) {
			return files.filter(Files::isRegularFile)
					.map(file -> file.getFileName().toString())
					.filter(name -> !openTemporaries.contains(name))
					.toList();
		}
	}

	@Override
	public int read(String name, long position, byte[] buffer, int offset, int length) throws IOException {
		Path file = resolve(name);
		if (position < 0) {
			throw new IllegalArgumentException("position must not be negative, was " + position);
		}
		ByteBuffer target = ByteBuffer.wrap(buffer, offset, length);
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
			if (length == 0) {
				return position >= channel.size() ? -1 : 0;
			}
			int total = 0;
			while (target.hasRemaining()) {
				int n = channel.read(target, position + total);
				if (n < 0) {
					break;
				}
				total += n;
			}
			return total == 0 ? -1 : total;
		}
	}

	@Override
	public Optional<FileInfo> stat(String name, StatOption... wanted) throws IOException {
		Path file = resolve(name);
		Set<StatOption> options = wanted.length == 0 ? EnumSet.noneOf(StatOption.class) : EnumSet.of(wanted[0], wanted);
		BasicFileAttributes attributes;
		Meta meta;
		long[] known;
		synchronized (names) {
			try {
				attributes = Files.readAttributes(file, BasicFileAttributes.class);
			} catch (NoSuchFileException e) {
				return Optional.empty();
			}
			meta = metas.get(name);
			known = meta == null ? null : meta.snapshot();
		}
		if (!attributes.isRegularFile()) {
			return Optional.empty();
		}
		if (known == null && options.contains(StatOption.WANTS_CRC)) {
			Meta computed = Meta.of(file);
			if (computed == null) {
				return Optional.empty();
			}
			Meta cached = metas.putIfAbsent(name, computed);
			known = (cached == null ? computed : cached).snapshot();
		}
		OptionalLong length = OptionalLong.empty();
		if (options.contains(StatOption.WANTS_FILESIZE)) {
			length = OptionalLong.of(known != null ? known[0] : attributes.size());
		}
		Optional<Instant> lastModified = options.contains(StatOption.WANTS_LAST_MODIFIED)
				? Optional.of(attributes.lastModifiedTime().toInstant())
				: Optional.empty();
		OptionalLong crc = options.contains(StatOption.WANTS_CRC) ? OptionalLong.of(known[1]) : OptionalLong.empty();
		return Optional.of(new FileInfo(name, length, lastModified, crc));
	}

	private Path resolve(String name) {
		if (name == null || name.isEmpty() || name.contains("/") || name.contains("\\") || name.contains("..")
				|| name.indexOf('\0') >= 0 || name.equals(".")) {
			throw new IllegalArgumentException("Not a plain file name: " + name);
		}
		return dir.resolve(name);
	}

	private static FileChannel open(Path file) throws IOException {
		return FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
				StandardOpenOption.WRITE);
	}

	/** The length and CRC32 of a file's content, kept consistent with each other. */
	private static final class Meta {
		private final CRC32 crc = new CRC32();
		private long length;

		synchronized void add(ByteBuffer written) {
			length += written.remaining();
			crc.update(written);
		}

		/** {length, crc}. */
		synchronized long[] snapshot() {
			return new long[] {length, crc.getValue()};
		}

		/** The content of {@code file} as it is now, or null if it has gone. */
		static Meta of(Path file) throws IOException {
			Meta meta = new Meta();
			ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
			try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
				while (channel.read(buffer) >= 0) {
					buffer.flip();
					meta.add(buffer);
					buffer.clear();
				}
			} catch (NoSuchFileException e) {
				return null;
			}
			return meta;
		}
	}

	private final class Writer implements HLSSinkWriter {
		private final String name;
		private final Path target;
		private final Path file;
		/** Null unless atomic. */
		private final String temporary;
		private final Meta meta;
		private final FileChannel channel;
		private boolean closed;

		Writer(String name, Path target, Path file, String temporary, Meta meta, FileChannel channel) {
			this.name = name;
			this.target = target;
			this.file = file;
			this.temporary = temporary;
			this.meta = meta;
			this.channel = channel;
		}

		@Override
		public void append(ByteBuffer data) throws IOException {
			if (closed) {
				throw new IllegalStateException(name + " is closed");
			}
			ByteBuffer written = data.duplicate();
			while (data.hasRemaining()) {
				channel.write(data);
			}
			written.limit(data.position());
			meta.add(written);
		}

		@Override
		public void close(boolean success) throws IOException {
			if (closed) {
				return;
			}
			closed = true;
			IOException failure = null;
			try {
				channel.close();
			} catch (IOException e) {
				failure = e;
				success = false;
			}
			try {
				if (temporary == null) {
					if (!success) {
						synchronized (names) {
							metas.remove(name, meta);
							Files.deleteIfExists(file);
						}
					}
				} else if (success) {
					synchronized (names) {
						Files.move(file, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
						metas.put(name, meta);
					}
				} else {
					Files.deleteIfExists(file);
				}
			} catch (IOException e) {
				if (failure == null) {
					failure = e;
				} else {
					failure.addSuppressed(e);
				}
			} finally {
				if (temporary != null) {
					openTemporaries.remove(temporary);
				}
				writing.remove(name);
			}
			if (failure != null) {
				throw failure;
			}
		}
	}
}
