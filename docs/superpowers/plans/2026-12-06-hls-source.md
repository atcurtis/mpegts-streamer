# Pure-Java on-demand HLS sources: implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Play on-demand HLS in Java: one variant as an ordinary source, or every variant muxed into one multi-programme MPEG-TS stream. Also move `HLSSink`'s playlist text onto `io.lindstrom:m3u8-parser`.

**Architecture:** There are three new sources.
- `HLSMTSSource` plays one variant's segments back to back, fetched ahead on virtual threads through `URIMTSSource`.
- `ProgramMuxMTSSource` merges N single-programme sources by PCR due time. It rewrites PIDs, the PAT and the PMTs.
- `MultiVariantHLSMTSSource` is one `HLSMTSSource` per variant, under the muxer.

A package-private `HLSPlaylists` helper wraps m3u8-parser, and a new public `PsiPackets` writes PAT and PMT sections. `HLSSink`'s `MediaPlaylist` and `PlaylistFiles` change first, in their own commits.

**Tech stack:**
- Java 21 (virtual threads), Maven, JUnit 5.
- `io.lindstrom:m3u8-parser:0.30` (new).
- Existing: `URIMTSSource`, `SectionAssembler`, `PMTSection`, `PATSection`, `Crc32Mpeg2`, `Streamer`, `HLSSink`, `FakeOutputClock`.

**Spec:** `docs/superpowers/specs/2026-12-06-hls-source-design.md`

## Global constraints

- **Dependency:** only one new one, `io.lindstrom:m3u8-parser` version `0.30`. Parse in `ParsingMode.LENIENT` for sources and `STRICT` for `HLSSink`'s restart.
- **Out of scope (non-goals):**
  - live playlists (no `#EXT-X-ENDLIST`);
  - `#EXT-X-MAP`;
  - `#EXT-X-KEY` with a method other than `NONE`;
  - `#EXT-X-BYTERANGE`;
  - `#EXT-X-MEDIA` with a `URI`.

  Each is refused at build with an `IOException` whose message names the tag.
- **Muxer layout:**
  - input *i* (from 0) becomes programme *i*+1, with its PMT on PID `0x1000 + i`;
  - its ES PIDs become `0x100 + 0x20·i + j`;
  - at most 32 streams per input and 120 inputs;
  - PAT `transport_stream_id` 1.
- **Muxer PAT:** sent before any other packet, and again when an input sends a PAT, at most once per 100 ms of output time (2,700,000 ticks of 27 MHz).
- **Muxer packets:** ES packets keep every byte but the PID, plus the source-start flag. Non-programme PIDs are dropped.
- **No external process. No timestamp rewriting. No pacing in sources.**
- **`HLSSink`:** behaviour unchanged; only formatting may differ. It must still resume from a playlist in today's format.
- **Git and PRs:**
  - Never push to `origin/master`. Work stays on `feature/hls-source`.
  - Never commit `media/`.
  - Commit messages end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- **Full suite** (about 3 minutes; run it in the background):

  ```
  mvn -B test -Dtest='!Streamer2Test' -Dsurefire.failIfNoSpecifiedTests=false
  ```

## Review focus

1. **A PMT longer than one TS packet,** from an input or rewritten, is reassembled and re-split correctly, with continuity counters running on. Task 3 pins it with `pmtSpanningTwoPacketsRoundTrips`.
2. **ES packets an input sends before its first PMT** (or, for later inputs, before their PAT) are dropped, not emitted on an unmapped PID. Task 7: `packetsBeforeTheFirstPmtAreDropped`.
3. **A PCR carried on its own PID,** not an ES PID in the PMT, is mapped like a stream PID, so the programme keeps its clock. Task 7: `pcrOnlyPidIsMapped`.
4. **Relative segment URIs** containing `..` or a query string, and absolute `http:` segment URIs inside a `file:` playlist, resolve with `URI.resolve`. Task 4: `resolvesRelativeAndAbsoluteSegmentUris`.
5. **`close()` while a segment fetch is in flight** returns promptly, and later `nextPacket()` throws `IllegalStateException`. Task 6: `closeDuringAFetchReturnsPromptly`.

---

### Task 1: m3u8-parser dependency; `MediaPlaylist` writes and resumes through the library

**Files:**
- Modify: `pom.xml` (add the dependency after `guava`).
- Modify: `src/main/java/org/taktik/mpegts/sinks/hls/MediaPlaylist.java`: `render()` and `resume(...)` only; remove `value(...)` and the `DATE_TIME` formatter if they become unused.
- Modify: `src/test/java/org/taktik/mpegts/sinks/hls/MediaPlaylistTest.java`.
- Modify: `src/test/java/org/taktik/mpegts/sinks/hls/VariantSegmenterTest.java:127-148`, formatting only.
- Modify any `HLSSinkTest`, `HLSSinkEndToEndTest` or `StreamerHLSTest` assertions that the suite run shows break on formatting alone.

**Interfaces:**
- Produces nothing new. `MediaPlaylist`'s API is unchanged: `String render()`, and `static Optional<MediaPlaylist> resume(String, int playlistSize, int retainedSegments, int targetDurationSeconds)`.

**Library output (probed in jshell against 0.30).** These are the formatting differences the tests must absorb:
- `#EXTINF:2.0,` where today's code writes `#EXTINF:2.000,`. The library prints the `double` as given.
- `#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:04Z` (without `.000`), and `…06.123Z` when there are milliseconds.
- `#EXT-X-DISCONTINUITY` comes **before** `#EXT-X-PROGRAM-DATE-TIME`, where today it comes after.
- `#EXT-X-INDEPENDENT-SEGMENTS` comes right after `#EXT-X-VERSION`.

- [ ] **Step 1: Add the dependency.**

  ```xml
  <dependency>
      <groupId>io.lindstrom</groupId>
      <artifactId>m3u8-parser</artifactId>
      <version>0.30</version>
  </dependency>
  ```

- [ ] **Step 2: Write the failing restart test in `MediaPlaylistTest`.**

  ```java
  @Test
  public void resumesFromAPlaylistInTheOldFormat() {
      String old = """
              #EXTM3U
              #EXT-X-VERSION:6
              #EXT-X-TARGETDURATION:6
              #EXT-X-MEDIA-SEQUENCE:2
              #EXT-X-DISCONTINUITY-SEQUENCE:1
              #EXT-X-INDEPENDENT-SEGMENTS
              #EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:04.000Z
              #EXTINF:2.000,
              out_0_2.ts
              #EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:06.000Z
              #EXT-X-DISCONTINUITY
              #EXTINF:1.040,
              out_0_3.ts
              #EXT-X-ENDLIST
              """;
      MediaPlaylist resumed = MediaPlaylist.resume(old, 5, 5, 6).orElseThrow();
      assertEquals(4, resumed.nextSequence());
      String text = resumed.render();
      assertTrue(text.contains("#EXT-X-MEDIA-SEQUENCE:2\n"), text);
      assertTrue(text.contains("#EXT-X-DISCONTINUITY-SEQUENCE:1\n"), text);
      assertTrue(text.contains("#EXTINF:1.04,\nout_0_3.ts\n"), text);
      assertTrue(text.contains("#EXT-X-DISCONTINUITY\n#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:06Z\n"), text);
      assertFalse(text.contains("#EXT-X-ENDLIST"), text);
  }
  ```

  Also rewrite the exact-text expectations to the library's format:
  - `rendersHeaderAndSegments` takes the whole new text.
  - `discontinuityTagFollowsProgramDateTime` becomes `discontinuityTagPrecedesProgramDateTime`: the line after the tag starts with `#EXT-X-PROGRAM-DATE-TIME:`, and the one after that with `#EXTINF:`.
  - In `resumeContinuesNumberingWithDiscontinuity`, the strings become `"#EXT-X-DISCONTINUITY\n#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:08Z\n#EXTINF:2.0,\nout_0_4.ts\n"` and `"#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:04Z\n#EXTINF:2.0,\nout_0_2.ts"`.

  Leave the three cases in `malformedExistingPlaylistStartsFresh` as they are.

- [ ] **Step 3: Run `mvn -B -q test -Dtest=MediaPlaylistTest`.**

  Expected: FAIL. The rewritten expectations don't match today's `render()`, and the restart test fails on `#EXTINF:1.04,`.

- [ ] **Step 4: Reimplement `render()` and `resume(...)` on the library.**
  - **`render()`** builds an `io.lindstrom.m3u8.model.MediaPlaylist` and returns `new MediaPlaylistParser().writePlaylistAsString(...)`. The builder takes:
    - `version(6)`, `targetDuration`, `mediaSequence`, `discontinuitySequence`, `independentSegments(true)`, `ongoing(!ended)`;
    - per segment, `MediaSegment` with `uri`, `duration`, `discontinuity`, and `programDateTime(OffsetDateTime.ofInstant(t, ZoneOffset.UTC))`.

    Round each duration to milliseconds first, with `Math.round(d * 1000) / 1000.0`, so values keep today's precision.
  - **`resume(...)`** parses with `new MediaPlaylistParser(ParsingMode.STRICT).readPlaylist(text)`.
    - It takes `mediaSequence`, `discontinuitySequence`, and each segment's `uri`, `duration`, `discontinuity` and `programDateTime`.
    - A segment without `programDateTime` throws `IllegalArgumentException`, as today.
    - Catch `RuntimeException` **and** `PlaylistParserException`, and return empty with the same warning.
    - The sequence number still comes from `FILE_NUMBER`. The window, deletion and `nextIsDiscontinuity` logic stay as they are.
  - The library writes a blank line at the end of the text. If `endAppendsEndlist`'s `endsWith` fails because of it, strip the trailing blank line in `render()`, so that the text ends with exactly one `\n`.

- [ ] **Step 5: Run `mvn -B -q test -Dtest='MediaPlaylistTest,VariantSegmenterTest,HLSSinkTest,HLSSinkEndToEndTest,StreamerHLSTest'`.**

  Expected: `MediaPlaylistTest` passes. Any other failure must be a formatting difference only (`2.000` → `2.0`, `.000Z` → `Z`, tag order). Fix those assertions to the new text and rerun until everything passes. A failure that isn't formatting is a regression: debug it.

  `HLSSinkEndToEndTest`'s `EXTINF` regex `[0-9.]+` already accepts both formats.

- [ ] **Step 6: Commit.**

  ```bash
  git add pom.xml src/main/java/org/taktik/mpegts/sinks/hls/MediaPlaylist.java src/test/java
  git commit -m "Write and resume HLSSink media playlists with m3u8-parser"
  ```

### Task 2: `PlaylistFiles.renderMaster` through the library

**Files:**
- Modify: `src/main/java/org/taktik/mpegts/sinks/hls/PlaylistFiles.java` (`renderMaster`).
- Modify: `src/test/java/org/taktik/mpegts/sinks/hls/PlaylistFilesTest.java`.

**Interfaces:** `renderMaster(List<VariantEntry>, SubtitleEntry)` keeps its signature.

- [ ] **Step 1: Rewrite both expectations in `PlaylistFilesTest` to the library's attribute order.** For `rendersMasterWithSubtitles`:

  ```
  #EXTM3U
  #EXT-X-VERSION:6
  #EXT-X-INDEPENDENT-SEGMENTS
  #EXT-X-MEDIA:TYPE=SUBTITLES,URI="subs.m3u8",GROUP-ID="subs",LANGUAGE="en",NAME="English",DEFAULT=YES,AUTOSELECT=YES
  #EXT-X-STREAM-INF:BANDWIDTH=1500000,CODECS="avc1.64001e,mp4a.40.2",RESOLUTION=640x360,SUBTITLES="subs"
  out_0.m3u8
  #EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=320x180,SUBTITLES="subs"
  out_1.m3u8
  ```

  `rendersMasterWithoutSubtitles` is the same text without the `MEDIA` line and the `SUBTITLES` attributes. If the library ends the text with a blank line, keep the trimming rule from Task 1.

- [ ] **Step 2: Run `mvn -B -q test -Dtest=PlaylistFilesTest`.** Expected: FAIL, on attribute order.
- [ ] **Step 3: Implement `renderMaster` with `MultivariantPlaylist.builder()`.**
  - The playlist: `version(6)`, `independentSegments(true)`.
  - When `subtitles` isn't null, add one `AlternativeRendition`: `type(MediaType.SUBTITLES)`, `groupId("subs")`, `name`, `language`, `defaultRendition(true)`, `autoSelect(true)`, `uri`.
  - Per variant, a `Variant` with:
    - `bandwidth`;
    - `resolution(Resolution.of(w, h))`;
    - `codecs`, split on `,` when not null;
    - `subtitles("subs")` when there are subtitles;
    - `uri`.

  Write it with `new MultivariantPlaylistParser().writePlaylistAsString(...)`.
- [ ] **Step 4: Run `mvn -B -q test -Dtest='PlaylistFilesTest,HLSSinkTest,HLSSinkEndToEndTest'`.** Expected: PASS. Fix formatting-only assertions as in Task 1.
- [ ] **Step 5: Run the full suite in the background.** Expected: all tests pass.
- [ ] **Step 6: Commit**, with the message "Write HLSSink's master playlist with m3u8-parser".

### Task 3: `PsiPackets`, a PAT and PMT writer

**Files:**
- Create: `src/main/java/org/taktik/mpegts/PsiPackets.java`.
- Modify: `src/main/java/org/taktik/mpegts/sinks/hls/PatPacket.java`. `build` delegates to `PsiPackets`, with byte-identical output.
- Test: `src/test/java/org/taktik/mpegts/PsiPacketsTest.java`.

**Interfaces (produces):**

```java
public final class PsiPackets {
    /** A whole PAT section, CRC included. programs: program_number → PMT PID, in that order. */
    public static byte[] patSection(int transportStreamId, int version, Map<Integer, Integer> programs);
    /** A whole PMT section, CRC included. Descriptors and stream types are copied as given. */
    public static byte[] pmtSection(int programNumber, int version, int pcrPid,
            List<PMTSection.Descriptor> programDescriptors, List<PMTSection.PMTStream> streams);
    /** The section split into 188-byte TS packets on pid: the first has PUSI and pointer_field 0; payload only;
     *  continuity counters from firstContinuityCounter, mod 16; the rest is stuffed with 0xff. */
    public static List<byte[]> packets(int pid, byte[] section, int firstContinuityCounter);
}
```

Every section has `current_next_indicator` 1 and section numbers 0/0.

- [ ] **Step 1: Write the failing tests in `PsiPacketsTest`.**
  - `patRoundTrips`: `patSection(1, 0, {1→0x1000, 2→0x1001})` goes through `packets(0, …, 5)`, then `new MTSPacket(ByteBuffer.wrap(p))`, then `SectionAssembler.accept`, then `PATSection.parsePAT`. Expect programmes `[1, 2]`, PMT PIDs `[0x1000, 0x1001]`, and the packet's continuity counter 5.
  - `pmtRoundTrips`: `pmtSection(3, 7, 0x140, [Descriptor(0x05, "HDMV")], [PMTStream(0x1B, 0x140, []), PMTStream(0x0F, 0x141, [Descriptor(0x0A, "eng\0")])])` reassembles and parses with `PMTSection.parse` to the same programme number, version, PCR PID, stream types, PIDs and descriptor bytes.
  - `pmtSpanningTwoPacketsRoundTrips`: 40 streams, each with a 6-byte descriptor, give more than 183 bytes. `packets(0x1000, s, 15)` returns 2 packets with counters 15 and 0, only the first having PUSI, and the section reassembles to 40 streams.
  - `patPacketIsUnchanged`: `PatPacket.build(1, 1, 0x1000, 3)` gives the same bytes as before the change. Capture the expected array by running `build` on the current code before you change `PatPacket`, and paste it as a hex literal.
- [ ] **Step 2: Run `mvn -B -q test -Dtest=PsiPacketsTest`.** Expected: compile failure, because `PsiPackets` doesn't exist.
- [ ] **Step 3: Implement `PsiPackets`.** CRC with `Crc32Mpeg2.compute` over everything from `table_id` to before the CRC. Then make `PatPacket.build` return `packets(0, patSection(tsId, 0, Map.of(programNumber, pmtPid)), cc).get(0)`.
- [ ] **Step 4: Run `mvn -B -q test -Dtest='PsiPacketsTest,PatPacketTest,HLSSinkTest'`.** Expected: PASS.
- [ ] **Step 5: Commit**, with the message "Add a PAT and PMT section writer".

### Task 4: `HLSPlaylists`, fetching, resolving and refusing

**Files:**
- Create: `src/main/java/org/taktik/mpegts/sources/HLSPlaylists.java` (package-private).
- Test: `src/test/java/org/taktik/mpegts/sources/HLSPlaylistsTest.java`. Playlists are written to a `@TempDir` and read through `file:` URIs.

**Interfaces (produces):**

```java
final class HLSPlaylists {
    record Segment(URI uri, double durationSeconds, boolean discontinuity) {}
    /** Reads the whole text: java.net.http.HttpClient for http(s), Files.readString for file. Timeouts: 10 s connect, 30 s request. */
    static String fetch(URI uri) throws IOException;
    /** The variant URIs of a master playlist, in playlist order, resolved against masterUri. */
    static List<URI> variants(URI masterUri) throws IOException;
    /** The segments of a media playlist; or, if uri is a master playlist, of its variant at variantIndex. */
    static List<Segment> segments(URI uri, int variantIndex) throws IOException;
}
```

- **Master or media:** the text contains `#EXT-X-STREAM-INF`.
- **Parsing:** `ParsingMode.LENIENT`.
- **Refusals,** each an `IOException` whose message contains the tag:
  - `ongoing()` → `#EXT-X-ENDLIST`;
  - `segmentMap().isPresent()` → `#EXT-X-MAP`;
  - any `segmentKeys()` whose method isn't `NONE` → `#EXT-X-KEY`;
  - `byteRange().isPresent()` → `#EXT-X-BYTERANGE`;
  - any `alternativeRendition` with a `uri` → `#EXT-X-MEDIA`.
- **Out-of-range variant index:** `IllegalArgumentException`. **A master playlist with no variants:** `IOException`.

- [ ] **Step 1: Write the failing tests.**
  - `readsAMediaPlaylist`: 3 segments `a.ts`, `b.ts`, `c.ts` with durations 2.0, 2.0 and 1.5; `#EXT-X-DISCONTINUITY` before `c.ts`; ENDLIST. Expect 3 segments, URIs resolved to `dir/a.ts` and so on, durations equal, and only `c` marked as a discontinuity.
  - `picksAVariantFromAMaster`: a master listing `v0/p.m3u8` and `v1/p.m3u8`. `segments(master, 1)` returns `dir/v1/<seg>`, and `variants(master)` the two URIs in order.
  - `resolvesRelativeAndAbsoluteSegmentUris` (Review focus 4): segments `../x/a.ts?k=1` and `http://example.invalid/b.ts`. Expect `dir.resolve("../x/a.ts?k=1")` by `URI.resolve`, and the absolute URI unchanged.
  - `refuses` (a `@ParameterizedTest`), one case per tag, each asserting `IOException` with the tag in its message:
    - no ENDLIST;
    - `#EXT-X-MAP:URI="init.mp4"`;
    - `#EXT-X-KEY:METHOD=AES-128,URI="k"`;
    - `#EXT-X-BYTERANGE:1000@0`;
    - a master with `#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="x",URI="a.m3u8"`.
  - `acceptsKeyMethodNone`: `#EXT-X-KEY:METHOD=NONE` is accepted.
  - `variantIndexOutOfRange`: `segments(master, 2)` with 2 variants throws `IllegalArgumentException`.
  - `missingPlaylistFails`: `segments(dir/nope.m3u8, 0)` throws `IOException`.
- [ ] **Step 2: Run `mvn -B -q test -Dtest=HLSPlaylistsTest`.** Expected: compile failure.
- [ ] **Step 3: Implement `HLSPlaylists`.**
- [ ] **Step 4: Run `mvn -B -q test -Dtest=HLSPlaylistsTest`.** Expected: PASS.
- [ ] **Step 5: Commit**, with the message "Read on-demand HLS playlists with m3u8-parser".

### Task 5: HLS test fixture

**Files:**
- Create: `src/test/java/org/taktik/mpegts/sources/HLSFixture.java`.
- Test: `src/test/java/org/taktik/mpegts/sources/HLSFixtureTest.java`.

**Interfaces (produces):**

```java
final class HLSFixture {
    /** Writes master.m3u8, out_0.m3u8, out_1.m3u8 and out_{v}_{n}.ts under dir by streaming
     *  two_programs_h264_aac.ts once through Streamer (FakeOutputClock(0)) into HLSSink
     *  (segmentDuration 2 s, playlistSize 1000, retainedSegments 1000,
     *  variant(1, 1_500_000, 640, 360), variant(2, 400_000, 320, 180)), then appends
     *  "#EXT-X-ENDLIST\n" to each out_N.m3u8. Returns dir.resolve("master.m3u8").toUri(). */
    static URI write(Path dir) throws Exception;
    /** The segment files listed in out_{variant}.m3u8, in order. */
    static List<Path> segmentFiles(Path dir, int variant) throws IOException;
}
```

- [ ] **Step 1: Write `fixtureIsAnOnDemandLadder`.** After `write(dir)`:
  - `HLSPlaylists.variants(master)` has size 2;
  - `HLSPlaylists.segments(master, v)` succeeds for both variants, with at least 2 segments each;
  - every listed file exists, and its size is a multiple of 188.
- [ ] **Step 2: Run it.** Expected: compile failure, then PASS once `HLSFixture` is written.
- [ ] **Step 3: Commit**, with the message "Add an on-demand HLS fixture made by HLSSink".

### Task 6: `HLSMTSSource`

**Files:**
- Create: `src/main/java/org/taktik/mpegts/sources/HLSMTSSource.java`.
- Modify: `src/main/java/org/taktik/mpegts/sources/MTSSources.java`. Add `public static HLSMTSSource hls(URI uri) throws IOException`.
- Test: `src/test/java/org/taktik/mpegts/sources/HLSMTSSourceTest.java`.

**Interfaces:**
- Consumes `HLSPlaylists.segments(URI, int)` and `HLSPlaylists.Segment`, and `HLSFixture.write` and `segmentFiles`.
- Produces:

  ```java
  public final class HLSMTSSource implements ResettableMTSSource {
      public static Builder builder();
      public static final class Builder {
          public Builder uri(URI uri);
          public Builder variant(int index);     // default 0
          public Builder readAhead(int segments); // default 1, must be >= 0
          Builder fetcher(SegmentFetcher fetcher); // package-private, for tests
          public HLSMTSSource build() throws IOException; // loads and checks the playlists
      }
      /** Fetches one segment whole: by default drains URIMTSSource.builder().setURI(uri).build() into a list. */
      interface SegmentFetcher { List<MTSPacket> fetch(URI uri) throws Exception; }
  }
  ```

**Behaviour:**
- **Fetching:** while segment *k* plays, segments *k*+1 to *k*+`readAhead` are fetched as `Future`s on `Executors.newVirtualThreadPerTaskExecutor()`.
- **Source starts:** the first packet of a segment is marked `setSourceStart(true)` if the segment has `discontinuity`, or if the segment before it failed. The source's very first packet is never marked.
- **A failed fetch** (the `Future` throws) is logged at WARN and skipped.
- **`reset()`** cancels the futures and starts again at segment 0.
- **`close()`** cancels the futures, shuts down the executor without waiting for running fetches, and makes later `nextPacket()` calls throw `IllegalStateException`.

- [ ] **Step 1: Write the failing tests.** All of them use `HLSFixture.write(@TempDir)` in a `@BeforeAll`, with `assertTimeoutPreemptively` of 10 s.
  - `playsEverySegmentInOrder`: on variant 0, the packet count equals the sum of `segmentFiles(dir, 0)` sizes / 188. The packets' bytes equal the files concatenated. No packet is marked as a source start.
  - `choosesTheVariant`: on variant 1, the count equals variant 1's file total.
  - `discontinuityMarksASourceStart`:
    - Write `disc.m3u8` in the fixture directory: variant 0's first two segments, with `#EXT-X-DISCONTINUITY` before the second, then ENDLIST.
    - Exactly one packet is marked: the one at index `size(seg0) / 188`.
  - `missingSegmentIsSkippedAndMarked`:
    - Copy variant 0's playlist and segments into a fresh `@TempDir`, and delete the second segment file.
    - The count equals the total without it. The first packet of the third segment is marked.
  - `resetPlaysFromTheStart`: read 1000 packets, `reset()`, and the next packet's bytes equal the first segment's first 188 bytes.
  - `readAheadFetchesTheNextSegmentOnly`:
    - Use a recording `SegmentFetcher` that delegates to the default and records the URIs it is asked for.
    - Use `readAhead(1)` and read one packet.
    - Within 2 s, segments 0 and 1 have been requested, and segment 2 has not.
  - `closeDuringAFetchReturnsPromptly` (Review focus 5):
    - Use a fetcher that blocks on a latch for segment 1.
    - Read a packet, then `close()` within 1 s.
    - `nextPacket()` then throws `IllegalStateException`.
  - `refusesAtBuild`: a live playlist (no ENDLIST) makes `build()` throw an `IOException` naming `#EXT-X-ENDLIST`.
  - `mtsSourcesHls`: `MTSSources.hls(master)` plays variant 0.
- [ ] **Step 2: Run `mvn -B -q test -Dtest=HLSMTSSourceTest`.** Expected: compile failure.
- [ ] **Step 3: Implement `HLSMTSSource` and `MTSSources.hls`.**
- [ ] **Step 4: Run `HLSMTSSourceTest` 3 times; it depends on timing.** Expected: PASS every time.
- [ ] **Step 5: Commit**, with the message "Add HLSMTSSource: one on-demand HLS variant in Java".

### Task 7: `ProgramMuxMTSSource`

**Files:**
- Create: `src/main/java/org/taktik/mpegts/sources/ProgramMuxMTSSource.java`.
- Test: `src/test/java/org/taktik/mpegts/sources/ProgramMuxMTSSourceTest.java`.

**Interfaces:**
- Consumes `PsiPackets.patSection`, `pmtSection` and `packets` (Task 3); `SectionAssembler`; `PATSection.parsePAT`; `PMTSection.parse`.
- Produces:

  ```java
  public class ProgramMuxMTSSource implements MTSSource {
      public static Builder builder();
      public static final class Builder {
          public Builder addSource(MTSSource source); // input i, in call order
          /** ResettableMTSSource when every input is one (a private Resettable subclass, as MTSBuffer does). */
          public ProgramMuxMTSSource build();          // IllegalArgumentException: no inputs, or more than 120
      }
  }
  ```

**Per-input state:**
- a `SectionAssembler`;
- the PMT PID chosen from its first PAT (its first programme; WARN once if there are more);
- `Map<Integer,Integer> pidMap`;
- the last PMT section bytes it received;
- its rewritten PMT;
- `firstPcr`, `latestPcr`;
- one packet held ahead (`next`);
- `ended`.

**PID mapping:**
- On each PMT from an input, every stream PID is given `0x100 + 0x20·i + j` in first-seen order. So is the PCR PID, if it isn't a stream PID.
- Existing mappings are never changed. A 33rd PID throws `IllegalStateException`, which the input's failure handling catches.

**Output:**
- An output queue of `MTSPacket`. The muxer's own PAT goes first, version 0, with programmes 1..N on `0x1000+i`, and its own counter for PID 0.
- **Input PAT:** consumed, not emitted. Queue the muxer's PAT if at least 2,700,000 ticks of output time have passed since the last one. Output time is the largest due time emitted.
- **Input PMT,** when a section completes:
  - If its bytes differ from the last one, rewrite it: programme *i*+1, the same version, the mapped PCR PID, the mapped streams, descriptors copied.
  - Either way, queue the rewritten section's packets on `0x1000+i`, with that PMT PID's own counter.
- **ES packets** on a mapped PID: `setPid(mapped)` and queue them.
- **Everything else is dropped,** including ES packets that arrive before the input's PMT.
- **Choosing the input:**
  - due = (the PCR of `next`, if it carries one, else `latestPcr`) − `firstPcr`, or 0 before any PCR;
  - take the smallest due, and the lowest *i* on ties.
- **An input that throws** is logged at WARN and marked ended. `nextPacket()` returns null when every input has ended and the queue is empty.
- **Reset** (the `Resettable` subclass): resets every input and clears all state, so the PAT is sent first again. The PID maps are rebuilt, to the same values.

- [ ] **Step 1: Write the failing tests.** The inputs are `MTSSources.from(File)` of `file_example_MP4_480_1_5MG.ts` (single programme, PMT `0x1000`, PIDs `0x100` and `0x101`), called **F**, and `two_programs_h264_aac.ts`, called **T**. Collect all output in a list.
  - `patListsEveryProgramme`: for inputs F and T, the first packet is on PID 0 and parses to programmes 1 and 2 on `0x1000` and `0x1001`. Every later PAT is the same.
  - `pmtsAreRewrittenWithValidCrc`:
    - Each PMT on `0x1000` and `0x1001` passes `SectionAssembler`, which checks the CRC.
    - It parses with programme numbers 1 and 2.
    - Programme 1 has PCR PID `0x100` and streams `0x100`, `0x101`. Programme 2 has PCR PID `0x120` and streams `0x120`, `0x121`.
  - `pidsFollowTheLayout`: the output PIDs are exactly {0, `0x1000`, `0x1001`, `0x100`, `0x101`, `0x120`, `0x121`}. T's second programme (`0x102`, `0x103`, PMT `0x1001` in T) never appears, and neither does T's SDT on `0x11`.
  - `esPacketsAreUnchangedButForThePid`:
    - For each input, take its ES packets, in order, from a fresh read of the file. Keep only PIDs in its first programme's PMT, and drop any before its first PMT.
    - The output's packets for that input are byte-for-byte equal to them, with bytes 1–2 patched to the mapped PID. Compare `getBuffer()` contents.
  - `pcrDueTimesNeverGoBack`: across the output, the due time of each packet carrying a PCR (its PCR minus its input's first PCR) never decreases.
  - `inputThatFailsDropsOut`:
    - F, plus an input that delegates to T and throws after 500 packets.
    - The output has every one of F's ES packets.
    - No output packet maps to input 1 after the point at which input 1's 500th packet would have come.
    - `nextPacket()` ends with null.
  - `shorterInputEnds`: F, plus T cut to 300 packets by a wrapper. Both appear, and the stream ends after all of F.
  - `resetStartsAgainWithThePat`: with resettable inputs the build is a `ResettableMTSSource`. Read 2000 packets, `reset()`, and the next packet is the PAT, then the same sequence as the first read's first 200 packets.
  - `notResettableWithAPlainInput`: when one input isn't a `ResettableMTSSource`, the build isn't either.
  - `packetsBeforeTheFirstPmtAreDropped` (Review focus 2): an input that sends 5 ES packets on `0x100`, then F. None of those 5 appears in the output.
  - `pcrOnlyPidIsMapped` (Review focus 3):
    - A hand-built input: a PAT, then a PMT with PCR PID `0x1FF` and a stream on `0x100`, then a packet on `0x1FF` carrying a PCR.
    - Build the PAT and PMT with `PsiPackets`, and the PCR packet with `new MTSPacket(...)` plus an adaptation field.
    - The PCR packet comes out on the PCR PID of the rewritten PMT, which is `0x101`.
  - `refusesTooManyInputs`: 121 inputs throw `IllegalArgumentException`.
- [ ] **Step 2: Run `mvn -B -q test -Dtest=ProgramMuxMTSSourceTest`.** Expected: compile failure.
- [ ] **Step 3: Implement `ProgramMuxMTSSource`.**
- [ ] **Step 4: Run `mvn -B -q test -Dtest=ProgramMuxMTSSourceTest`.** Expected: PASS.
- [ ] **Step 5: Commit**, with the message "Add ProgramMuxMTSSource: N single-programme sources as one stream".

### Task 8: `MultiVariantHLSMTSSource` and the round trip

**Files:**
- Create: `src/main/java/org/taktik/mpegts/sources/MultiVariantHLSMTSSource.java`.
- Modify: `MTSSources.java`. Add `public static MultiVariantHLSMTSSource hlsAllVariants(URI master) throws IOException`.
- Test: `src/test/java/org/taktik/mpegts/sources/MultiVariantHLSMTSSourceTest.java`.
- Test: `src/test/java/org/taktik/mpegts/HLSRoundTripTest.java`.

**Interfaces:**
- Consumes `HLSPlaylists.variants`, `HLSMTSSource.builder()`, and `ProgramMuxMTSSource.builder()`.
- Produces:

  ```java
  public final class MultiVariantHLSMTSSource implements ResettableMTSSource {
      public static Builder builder();
      public static final class Builder {
          public Builder uri(URI master);
          public Builder variants(int... indexes); // default: all, in playlist order
          public Builder readAhead(int segments);   // default 1, passed to each HLSMTSSource
          public MultiVariantHLSMTSSource build() throws IOException; // IOException if uri is a media playlist
      }
  }
  ```

  It delegates `nextPacket`, `reset` and `close` to the resettable muxer.

- [ ] **Step 1: Write the failing tests.**
  - `MultiVariantHLSMTSSourceTest.oneProgrammePerVariant`: over the fixture, the PAT lists 2 programmes. The ES packet count equals the two variants' ES packet counts added together.
  - `variantsSubsetInOrder`: `variants(1)` gives 1 programme, whose ES packets are variant 1's.
  - `mediaPlaylistIsRefused`: `uri(out_0.m3u8)` makes `build()` throw `IOException`.
  - `HLSRoundTripTest.republishesEveryVariant`:
    - Stream `MTSSources.hlsAllVariants(fixtureMaster)` through `Streamer` (`FakeOutputClock(0)`) into a second `HLSSink`. Give it the fixture's settings (`variant(1, …)`, `variant(2, …)`, segment duration 2 s, large playlist and retention) and a second `@TempDir`.
    - Close the sink.
    - The output has `out_0.m3u8` and `out_1.m3u8`. Each lists as many segments as the fixture's matching playlist.
- [ ] **Step 2: Run `mvn -B -q test -Dtest='MultiVariantHLSMTSSourceTest,HLSRoundTripTest'`.** Expected: compile failure.
- [ ] **Step 3: Implement `MultiVariantHLSMTSSource` and `MTSSources.hlsAllVariants`.**
- [ ] **Step 4: Run the same tests.** Expected: PASS.

  The round trip is also the check, which the spec left to the builder, that the retimer handles one clock per programme. If the segment counts differ, debug before changing the assertion. A legitimate ±1 at the very end is acceptable only with a ledgered ruling.
- [ ] **Step 5: Run the full suite in the background.** Expected: all pass.
- [ ] **Step 6: Commit**, with the message "Add MultiVariantHLSMTSSource: every HLS variant as one programme each".

### Task 9: Manual LAN and VLC test

**Files:**
- Create: `src/test/java/org/taktik/mpegts/HLSManualTest.java`.

- [ ] **Step 1: Write the test.**
  - `@EnabledIfSystemProperty(named = "hls.url", matches = ".+")`.
  - It streams `MTSSources.hlsAllVariants(URI.create(System.getProperty("hls.url")))` through `Streamer` (real clock) to `UDPTransport` on port 1234, as `Streamer2Test` does.
  - It runs for `Long.getLong("hls.seconds", 60)` seconds, then stops.
- [ ] **Step 2: Check that `mvn -B -q test -Dtest=HLSManualTest` without the property skips it.** Expected: 1 test skipped.
- [ ] **Step 3: Commit**, with the message "Add an opt-in manual test of the HLS sources against a live server".
- [ ] **Step 4: Hand over to the user.** Ask them to run the following and watch `udp://@:1234` in VLC, expecting 4 programmes:

  ```
  mvn -B test -Dtest=HLSManualTest -Dhls.url=http://10.40.1.179/sbam/462a4eb2-9894-4e06-b626-aa656b908ce7/462a4eb2-9894-4e06-b626-aa656b908ce7.m3u8
  ```
