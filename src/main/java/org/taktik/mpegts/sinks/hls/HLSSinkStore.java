package org.taktik.mpegts.sinks.hls;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Where an {@link HLSSink} keeps its files: segments, playlists and subtitles. Files are named by
 * plain relative names, such as {@code "out_0_42.ts"} or {@code "master.m3u8"}, never by path, so a
 * store need not be a filesystem. {@link HLSSinkFileStore} keeps them in a directory.
 *
 * <p>A file created atomic is invisible to {@link #stat}, {@link #read} and {@link #list} until its
 * writer is closed successfully; until then they see the old file of that name, if any. A file
 * created non-atomic is visible while it is written, with its length and CRC so far.
 *
 * <p>{@code stat}, {@code read} and {@code list} may be called from other threads while files are
 * being written. Each {@link HLSSinkWriter} is used by one thread.
 */
public interface HLSSinkStore {

	/** The metadata {@link #stat} is asked to fill in. */
	enum StatOption {
		WANTS_FILESIZE, WANTS_LAST_MODIFIED, WANTS_CRC
	}

	/**
	 * Opens {@code name} for writing, replacing any file of that name once the writer is closed
	 * successfully. If {@code atomic}, readers see either the old file or the whole new one, never
	 * part of it.
	 *
	 * @throws IllegalArgumentException if the name contains a path separator or {@code ..}
	 * @throws IllegalStateException    if a writer on {@code name} is still open
	 */
	HLSSinkWriter create(String name, boolean atomic) throws IOException;

	/**
	 * Renames {@code from} to {@code to}, replacing {@code to} if it exists.
	 *
	 * @throws IllegalStateException if a writer on either name is still open
	 */
	void rename(String from, String to) throws IOException;

	/** Deletes {@code name}; returns whether it existed. */
	boolean deleteIfExists(String name) throws IOException;

	/** The names of the files present, in no particular order. */
	List<String> list() throws IOException;

	/**
	 * Reads up to {@code length} bytes of {@code name}, from byte {@code position} of the file, into
	 * {@code buffer} at {@code offset}.
	 *
	 * @return the number of bytes read, or -1 if {@code position} is at or past the end of the file
	 * @throws java.nio.file.NoSuchFileException if the file doesn't exist
	 */
	int read(String name, long position, byte[] buffer, int offset, int length) throws IOException;

	/**
	 * Describes {@code name}, or returns empty if it doesn't exist. Only the metadata in
	 * {@code wanted} is filled in; with none, this only says whether the file exists.
	 */
	Optional<FileInfo> stat(String name, StatOption... wanted) throws IOException;
}
