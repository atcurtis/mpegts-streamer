# HLSSinkStore: the HLS sink's file I/O behind an interface

## Intent

All of the HLS sink's file I/O goes through one interface, `HLSSinkStore`. A class, `HLSSinkFileStore`, implements it on the local filesystem. The sink's behaviour is unchanged. The point is that another backend, such as HTTP uploads, can be added later without the sink writing to any filesystem.

## Goals

- `HLSSinkStore` covers everything the sink does with files today:
  - preparing the output location;
  - writing segments, playlists and subtitles;
  - deleting old files;
  - checking for, reading and listing existing files, for resume and append.
- `HLSSinkFileStore` creates its directory itself.
- The design must not prevent an HTTP backend. Files are named by plain relative names (`"out_0_42.ts"`, `"master.m3u8"`), never `Path`.

## Non-goals and anti-goals

- No HTTP backend now.
- No change to what the sink writes, when, or under which names.
- Existing HLS tests must pass unchanged.

## Approaches

- **A. A writer handle per open file. Chosen.** `create` returns an `HLSSinkWriter`, which the caller appends to and then closes. Each backend keeps its open-file state in the writer.
- **B. A flat interface keyed by name** (`create(name)`, `append(name, …)`, `close(name)`). Rejected: every backend has to keep a map of open files, and an append to a closed file is caught only at run time.

## Design

```java
package org.taktik.mpegts.sinks.hls;

public interface HLSSinkStore {
    /** Opens {@code name} for writing. If {@code atomic}, readers see either the old file or the
     *  whole new one, never part of it. */
    HLSSinkWriter create(String name, boolean atomic) throws IOException;
    void rename(String from, String to) throws IOException;        // replaces {@code to}
    boolean deleteIfExists(String name) throws IOException;
    List<String> list() throws IOException;                        // names of files present
    /** Reads up to {@code length} bytes of {@code name}, from byte {@code position} of the file,
     *  into {@code buffer} at {@code offset}. Returns the count read, or -1 at the end of the file.
     *  @throws NoSuchFileException if it doesn't exist */
    int read(String name, long position, byte[] buffer, int offset, int length) throws IOException;
    /** Empty if absent. Only the metadata asked for is filled in. */
    Optional<FileInfo> stat(String name, StatOption... wanted) throws IOException;

    enum StatOption { WANTS_FILESIZE, WANTS_LAST_MODIFIED, WANTS_CRC }
}

public interface HLSSinkWriter extends AutoCloseable {
    void append(ByteBuffer data) throws IOException;
    /** true: keep the file (for atomic, publish it); false: discard what was written. Only the
     *  first close counts; later ones do nothing. */
    void close(boolean success) throws IOException;
    /** Same as close(false): a writer closed without being marked successful is discarded. */
    @Override default void close() throws IOException { close(false); }
}

/** Each field is empty unless it was asked for. */
public record FileInfo(String name, OptionalLong length, Optional<Instant> lastModified,
        OptionalLong crc32) {}
```

These are as decided:
- `create` takes an `atomic` flag. There is no separate `writeAtomically`.
- `HLSSinkWriter.close(boolean success)` decides whether the file is kept or discarded. Closing it automatically, with try-with-resources, counts as failure.
- **The CRC is computed incrementally** as bytes are appended. So `stat` on a file still being written returns its CRC so far, at once. This is meant to back an HTTP `ETag` later.
- **`read` fills a buffer the caller provides**, with an offset and a length. *My call:* it also takes the file position to read from, so a large file can be read in pieces, as an HTTP range request would.

### The CRC and `stat`

- **`stat` takes a variable list of `StatOption`s** saying which metadata is wanted. Each `FileInfo` field is filled in only if it was asked for, so a caller never pays for what it doesn't use. *My calls:*
  - With no options, `stat` only says whether the file exists, which is the cheapest check.
  - I added `WANTS_LAST_MODIFIED` beside your two.
  - Fields not asked for are empty (`OptionalLong` / `Optional`), not zero, so "not asked" can't be mistaken for "zero bytes".
- A writer keeps a running CRC32 and length as it appends.
- `stat(name, WANTS_CRC)` on a file that is being written, or that this storage wrote, returns the CRC from memory, without reading the file.
- The CRCs of finished files are kept by name:
  - they follow a `rename`;
  - they are dropped on `deleteIfExists`;
  - they are dropped when the file is overwritten.
- For a file this storage didn't write, such as one left by an earlier run, `stat(name, WANTS_CRC)` computes the CRC once by reading the file, and then keeps it. Without `WANTS_CRC`, the file is never read.
- `lastModified` comes from the filesystem.
- **A file created atomic isn't visible to `stat`, `read` or `list` until it is closed successfully.** Until then:
  - they see the old file under that name, if there is one;
  - if there is none, `stat` returns empty, `read` throws `NoSuchFileException`, and `list` doesn't include the name;
  - the temporary file is never visible under any name;
  - a failed close leaves everything as it was.

  Only files created non-atomic are visible, with their CRC so far, while they are being written.
- **Concurrency:** `stat`, `read` and `list` may be called from other threads (for example an HTTP server) while the sink writes, so `HLSSinkFileStore` is thread-safe for those calls. One writer is used by one thread.

### The `atomic` flag

- **Not atomic.** Bytes go straight to `name`. A successful close keeps the file. A failed close deletes the partial file: today's "abandon a segment".
- **Atomic.** Bytes go to a temporary name. A successful close moves it over `name` in one step. A failed close deletes the temporary file, leaving any old `name` untouched. `HLSSinkFileStore` uses `name + ".tmp"` and `ATOMIC_MOVE` + `REPLACE_EXISTING`, as `PlaylistFiles.writeAtomically` does now.

### `HLSSinkFileStore(Path dir)`

- It creates `dir`, and any missing parents, in its constructor. **If it can't, the constructor throws.**
  - *My call:* it throws `UncheckedIOException`, so that `HLSSink.Builder.build()` keeps its signature (no new checked exception) and throws it on to the caller.
  - This changes behaviour on purpose: today the sink only logs a warning, and only when output starts.
- Writers are backed by a `FileChannel` (`CREATE, TRUNCATE_EXISTING, WRITE`).
- `list()` returns plain file names, in no particular order.
- A name containing a path separator or `..` is refused with `IllegalArgumentException`.

### How the sink uses it

- **`VariantSegmenter`** holds an `HLSSinkWriter` (not atomic) for the open segment. It calls `close(true)` when the segment is finished, or `close(false)` when the segment is abandoned (deleted) or a write fails.
- **Playlists:** `PlaylistFiles.writeAtomically` is replaced by `create(name, true)`, `append`, `close(true)`.
- **Subtitles:** each WebVTT file is written with `create(name, false)`.
- **`HLSSink` start-up** uses:
  - `stat(name)`, with no options, to check whether `out_0.m3u8` exists;
  - `stat(name, WANTS_FILESIZE)` for the length, then `read` into a buffer, to decide whether a playlist ended and to resume it;
  - `list` and `deleteIfExists` to clear old files.
- **`HLSSink.Builder`** gets `store(HLSSinkStore)`.
  - `outputDir(path)` is shorthand for `store(new HLSSinkFileStore(path))`, so the directory is created (or the call throws) when it is set. Setting a store when one is already set (by either call) throws `IllegalStateException`, before any directory is created.
  - **By default** (neither set), `build()` creates an `HLSSinkFileStore` on `/dev/shm/hls_live/`. So existing callers keep working.
- **Log messages** name files by name, plus the storage's `toString()` (its directory, for `HLSSinkFileStore`).

## Constraints

- Java 25, no new dependencies, and the package `org.taktik.mpegts.sinks.hls`.
- Per the versioning policy, these are new public API types: a minor feature that does not break the API, so the version goes to 2.1.0.
- Work happens on branch `feature/hls-storage`, from master. Nothing is pushed without asking.

## Left to the builder

- **Error wording and logging levels**, as long as today's messages keep their meaning.
- **A small helper for one-shot writes**, if it reduces repetition in the sink.
- **Tests for `HLSSinkFileStore`**, one behaviour each:
  - the directory is created;
  - an atomic write is kept on success and discarded on failure, leaving the old file;
  - a non-atomic write is deleted on failure;
  - try-with-resources discards;
  - a second close does nothing;
  - rename replaces;
  - deleteIfExists reports correctly;
  - list and stat behave, including absent files;
  - stat fills in only the fields asked for, and with no options never reads the file;
  - read fills the caller's buffer from a position, returns -1 at the end, and throws for an absent file;
  - the CRC of a file still being written matches CRC32 of the bytes so far, and follows a rename;
  - the CRC of a file left by an earlier run is computed by reading it;
  - unsafe names are refused.
