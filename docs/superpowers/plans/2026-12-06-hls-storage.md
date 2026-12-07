# HLSSinkStore Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Route all of the HLS sink's file I/O through a new `HLSSinkStore` interface, with `HLSSinkFileStore` as its filesystem implementation and the builder's default.

**Architecture:**
- **New types:** `HLSSinkStore`, `HLSSinkWriter`, `FileInfo` and `HLSSinkFileStore`, all in `org.taktik.mpegts.sinks.hls`.
- **Callers:** `VariantSegmenter`, `SubtitleTrack`, `PlaylistFiles` and `HLSSink` take a store instead of a `Path`.
- **What stays the same:** what is written, when, and under which names.

**Tech Stack:** Java 25, JUnit 5, Maven, with no new dependencies.

**Spec:** `docs/superpowers/specs/2026-12-06-hls-storage-design.md`

## Global Constraints

- Package `org.taktik.mpegts.sinks.hls`. The new public types are `HLSSinkStore` (with its nested enum `StatOption { WANTS_FILESIZE, WANTS_LAST_MODIFIED, WANTS_CRC }`), `HLSSinkWriter`, `FileInfo` and `HLSSinkFileStore`, plus `HLSSink.Builder.store(HLSSinkStore)`.
- Files are named by plain relative names, never `Path`. A name containing `/`, `\` or `..` is refused with `IllegalArgumentException`.
- `HLSSinkFileStore(Path dir)` creates `dir` and its parents. If it can't, it throws `UncheckedIOException`.
- A file created atomic is invisible to `stat`, `read` and `list` until `close(true)`. Its temporary file is `name + ".tmp"`, moved with `ATOMIC_MOVE` + `REPLACE_EXISTING`.
- The CRC is CRC32, kept incrementally by writers.
- The sink's behaviour is unchanged. The public-API tests (`HLSSinkTest`, `HLSSinkEndToEndTest`, `StreamerHLSTest`, `HLSFixture` users) pass without edits. Package-private tests change only to pass a store where they passed a `Path`.
- Commits end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Single tests: `mvn -B test -Dtest=<Class>`. Full suite: `mvn -B test -Dtest='!Streamer2Test' -Dsurefire.failIfNoSpecifiedTests=false`, in the background (about 3 min). Never pipe Maven through `-q` and grep.
- Work on branch `feature/hls-storage`. Don't push without asking.

## Review Focus

1. **`stat`/`read`/`list` from another thread while a writer appends:** no exception, and the length and CRC are consistent with some prefix of what was written. Test in Task 1 (`statWhileAppendingFromAnotherThread`).
2. **An atomic write over an existing file, then `close(false)`:** the old file's bytes, length and CRC are unchanged. Test in Task 1.
3. **`deleteIfExists` or a new `create` on a name whose CRC is cached:** a later `stat(WANTS_CRC)` doesn't return the stale CRC. Test in Task 1.
4. **A segment whose write fails mid-way:** it is discarded through the writer, so no partial file is left and no file is listed. Test in Task 2, with a store whose writer throws.
5. **A sink built on a store that isn't the filesystem:** it never touches the filesystem, and still resumes from that store. Test in Task 3, with an in-memory store.

---

### Task 1: The store interface and HLSSinkFileStore

**Files:**
- Create: `src/main/java/org/taktik/mpegts/sinks/hls/HLSSinkStore.java`, `HLSSinkWriter.java`, `FileInfo.java`, `HLSSinkFileStore.java`
- Test: `src/test/java/org/taktik/mpegts/sinks/hls/HLSSinkFileStoreTest.java`

**Interfaces:**
- Produces exactly the spec's signatures:
  - `HLSSinkWriter create(String name, boolean atomic)`
  - `void rename(String from, String to)`
  - `boolean deleteIfExists(String name)`
  - `List<String> list()`
  - `int read(String name, long position, byte[] buffer, int offset, int length)`
  - `Optional<FileInfo> stat(String name, StatOption... wanted)`
  - `HLSSinkWriter.append(ByteBuffer)`, `close(boolean success)`, and a default `close()` that does `close(false)`
  - `record FileInfo(String name, OptionalLong length, Optional<Instant> lastModified, OptionalLong crc32)`
  - `HLSSinkFileStore(Path dir)`, whose `toString()` returns the directory
- Also produces a package-private helper in main code, `static byte[] readAll(HLSSinkStore store, String name)`, in `HLSSinkStores.java`; it throws `NoSuchFileException` if the file is absent. It does `stat(WANTS_FILESIZE)` and then reads in a loop; Task 3 uses it to resume playlists.

- [ ] **Step 1: Write the failing tests**, one behaviour each (`@TempDir`):
  - `createsItsDirectory`: `new HLSSinkFileStore(tmp.resolve("a/b"))`, and the directory exists.
  - `directoryThatCannotBeCreatedThrows`: a regular file blocks the path, so construction throws `UncheckedIOException`.
  - `nonAtomicWriteIsVisibleWhileOpen`: after `append("abc")`, `stat(name, WANTS_FILESIZE, WANTS_CRC)` gives length 3 and the CRC32 of `"abc"`, and `list()` contains the name.
  - `nonAtomicFailedCloseDeletes`: `close(false)`, and the file is absent from disk and from `list()`.
  - `atomicWriteIsInvisibleUntilClosed`:
    - with no old file: `stat` is empty, `read` throws `NoSuchFileException`, `list()` lacks the name, and no `.tmp` is listed;
    - after `close(true)`, the content is readable.
  - `atomicWriteOverOldFileShowsOldUntilClosed`, then `close(false)`: the old bytes, length and CRC are unchanged (Review Focus 2).
  - `tryWithResourcesDiscards`: a non-atomic file written in a try block without `close(true)` is gone.
  - `secondCloseDoesNothing`: `close(true)` then `close(false)` keeps the file.
  - `renameReplacesAndCarriesTheCrc`: the CRC after `rename(a, b)` equals the CRC of a's bytes, and `a` is absent.
  - `deleteIfExistsReports`: `true`, then `false`.
  - `staleCrcIsNotReturned` (Review Focus 3): write `"x"`, stat the CRC, delete, write `"y"` under the same name; the CRC is CRC32 of `"y"`. Repeat by overwriting without deleting.
  - `crcOfAFileFromAnEarlierRun`: a file written with `Files.write` before the store existed gets CRC32 of its bytes.
  - `statFillsOnlyWhatWasAsked`: with no options, all three fields are empty; with `WANTS_FILESIZE` only, the length is present and the others empty.
  - `readFromAPosition`: for `"hello world"`, `read(name, 6, buf, 2, 5)` returns 5, and `buf[2..7)` is `"world"`. A read at length 11 returns -1.
  - `unsafeNamesAreRefused`: `"../x"`, `"a/b"` and `"a\\b"` throw `IllegalArgumentException` from `create`, `read` and `stat`.
  - `statWhileAppendingFromAnotherThread` (Review Focus 1):
    - one thread appends 2,000 chunks of 188 bytes;
    - another stats `WANTS_FILESIZE, WANTS_CRC` in a loop;
    - every result is a length that is a multiple of 188, with the matching CRC32 of that prefix. Precompute the CRC of each prefix.
- [ ] **Step 2: Run** `mvn -B test -Dtest=HLSSinkFileStoreTest`. Expected: compile failure.
- [ ] **Step 3: Implement.**
  - **Shared state:** `HLSSinkFileStore` keeps a thread-safe map from name to `Meta`, which holds length, CRC and whether it is complete.
  - **Writers** update their `Meta` under its lock after each successful `FileChannel.write`, so `stat` reads a consistent (length, CRC) pair.
  - **Atomic writers** keep their `Meta` private until `close(true)`. Then they move the file and publish the `Meta` under `name`.
  - **Cache maintenance:**
    - `rename` moves the cache entry;
    - `deleteIfExists` and `create` drop it.
  - **Files without an entry:** `stat(WANTS_CRC)` reads the file once to compute the CRC, then caches it.
  - **`list()`** filters out `*.tmp` names that belong to open atomic writers.
- [ ] **Step 4: Run** the same command. Expected: pass.
- [ ] **Step 5: Commit**, with the message "Add HLSSinkStore and its filesystem implementation".

### Task 2: Segments, playlists and subtitles write through the store

**Files:**
- Modify:
  - `VariantSegmenter.java`: the constructor's `Path dir` becomes `HLSSinkStore store`;
  - `SubtitleTrack.java`: the same change;
  - `PlaylistFiles.java`: `writeAtomically(Path, String)` becomes `writeAtomically(HLSSinkStore store, String name, String text)`, which does `create(name, true)`, `append` of the UTF-8 bytes, then `close(true)`;
  - `HLSSink.java`: only to pass the store along. Temporarily build `new HLSSinkFileStore(dir)` where it constructs these classes; Task 3 replaces that.
- Test:
  - `VariantSegmenterTest`, `SubtitleTrackTest` and `PlaylistFilesTest`: pass `new HLSSinkFileStore(dir)` where they passed `dir`. Their assertions stay unchanged.
  - New in `VariantSegmenterTest`: `failedSegmentWriteLeavesNoFile`.

**Interfaces:**
- Consumes Task 1's `HLSSinkStore` and `HLSSinkWriter`.
- Produces:
  - `VariantSegmenter(int index, HLSSinkStore store, int programNumber, …)`, otherwise unchanged;
  - `SubtitleTrack(HLSSinkStore store, MediaPlaylist playlist, long delayTicks90k, Instant outputTimeZero)`;
  - `PlaylistFiles.writeAtomically(HLSSinkStore, String, String)`.

- [ ] **Step 1: Write the failing test** `failedSegmentWriteLeavesNoFile` (Review Focus 4).
  - The fixture is a test store wrapping `HLSSinkFileStore`, whose writer throws `IOException` on its 3rd `append`.
  - After a segment's worth of packets:
    - the abandoned segment name is absent from `list()`;
    - the writer saw `close(false)`;
    - the next segment is marked as a discontinuity.
  - Also update the three tests' constructors. They won't compile yet.
- [ ] **Step 2: Run** `mvn -B test -Dtest='VariantSegmenterTest,SubtitleTrackTest,PlaylistFilesTest'`. Expected: compile failure.
- [ ] **Step 3: Implement.**
  - The segmenter holds an `HLSSinkWriter` (`create(fileName, false)`) in place of the `FileChannel`.
  - A finished segment gets `close(true)`.
  - `abandon` gets `close(false)` in place of `Files.deleteIfExists`.
  - Old segments are deleted with `store.deleteIfExists(name)`.
  - Subtitle files use `create(name, false)`, then `append`, then `close(true)`.
  - Log messages name the file and `store`.
- [ ] **Step 4: Run** the same command, then `mvn -B test -Dtest='HLSSink*Test,StreamerHLSTest'`. Expected: pass.
- [ ] **Step 5: Commit**, with the message "Write HLS segments, playlists and subtitles through HLSSinkStore".

### Task 3: HLSSink start-up and the builder's store

**Files:**
- Modify: `HLSSink.java`, covering the constructor, `start` (the directory, `ended`, `playlist`, `deleteOwnFiles`, the master playlist) and `Builder`.
- Create: `src/test/java/org/taktik/mpegts/sinks/hls/MemoryStore.java`, a test-only in-memory `HLSSinkStore` with the same atomic-visibility rules.
- Test: `HLSSinkTest` (new tests only).

**Interfaces:**
- Consumes Tasks 1–2 and `HLSSinkStores.readAll`.
- Produces `public Builder store(HLSSinkStore store)`.

- [ ] **Step 1: Write the failing tests:**
  - `buildCreatesTheDefaultStoresDirectory`: `outputDir(tmp.resolve("new/dir"))` then `build()`; the directory exists right after `build()`, before any packet.
  - `buildThrowsWhenTheDirectoryCannotBeCreated`: a regular file blocks the path; `build()` throws `UncheckedIOException`.
  - `storeAndOutputDirTogetherAreRefused`: `IllegalStateException`.
  - `sinkWritesOnlyToItsStore` (Review Focus 5): on a `MemoryStore`, run the same packets as an existing `HLSSinkTest` case. Then:
    - the store holds `master.m3u8`, `out_0.m3u8` and segments;
    - a `@TempDir` created for the test stays empty;
    - the default `/dev/shm/hls_live` isn't touched (compare its listing before and after, if it exists).
  - `sinkResumesFromItsStore`: write with a `MemoryStore`, close without ending (as the existing resume test does), then build a second sink on the same store. The playlist continues: same media sequence, next segment marked as a discontinuity.
- [ ] **Step 2: Run** `mvn -B test -Dtest=HLSSinkTest`. Expected: the new tests fail; `store(...)` doesn't exist.
- [ ] **Step 3: Implement.**
  - The sink holds an `HLSSinkStore`. `build()` resolves it: the given store, or `new HLSSinkFileStore(outputDir)`.
  - "outputDir is required" stays when neither is set.
  - Start-up:
    - `stat("out_0.m3u8")` checks existence;
    - `readAll` reads a playlist for `ended` and `resume`;
    - `list()` plus `deleteIfExists` replace `Files.list` and `Files.deleteIfExists`;
    - the master playlist goes through `PlaylistFiles.writeAtomically(store, "master.m3u8", …)`.
  - Remove the `Files.createDirectories` call and the `dir` field.
- [ ] **Step 4: Run** `mvn -B test -Dtest=HLSSinkTest`, then the full suite in the background. Expected: pass, with 0 failures.
- [ ] **Step 5: Commit**, with the message "HLSSink: use HLSSinkStore for all file I/O; add Builder.store".
