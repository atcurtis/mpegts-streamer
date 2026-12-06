# Pure-Java live HLS sink

Date: 2026-12-06
Status: approved 2026-12-06

## Why

`FFmpegHLSSink` on the `wip` branch publishes the streamer's output as live HLS.
To do that it runs FFmpeg in-process through JavaCV and re-muxes every packet.
That pulls in large native dependencies and costs CPU.

The streamer's output is already MPEG-TS on one continuous timebase (see
`2026-12-06-global-timebase-design.md`). An HLS segment can therefore be made by
copying a program's TS packets into a file. This needs no demuxing, no
re-muxing and no external process.

## What it serves

- One live channel. Each program in the stream is a different quality of the
  same content: video plus audio, at a declared bit-rate and resolution.
- One WebVTT subtitle track in a single language, shared by every variant.
- The files go to a memory filesystem (default `/dev/shm/hls_live/`). A web server
  such as nginx or Apache serves them; this code never serves HTTP.
- Every source has the same program structure: the same programs, the same
  program numbers and the same PIDs.

## Goals

- **Playlists:**
  - A master playlist listing one variant per declared program, with
    `BANDWIDTH` and `RESOLUTION` taken from the declared values.
  - One media playlist per variant, and one subtitle media playlist.
- **Live window:** a rolling window of a configurable number of segments.
  Older segments are deleted.
- **Key frames:** every TS segment starts with a PAT, then that program's PMT,
  then a video key frame.
- **Aligned segments:** boundaries fall at the same timestamp in every variant and
  in the subtitle track, so players can switch quality cleanly. This holds when the
  encoders put key frames at the same timestamps in every program.
- **Discontinuities:** a new source, and every other re-anchor of the output
  timebase, starts a new segment tagged `#EXT-X-DISCONTINUITY`, unless the
  `maxSeamlessGap` option is set and the timestamps carry on (see below).
- **Wall-clock mapping:** `#EXT-X-PROGRAM-DATE-TIME` on every segment.
- **Cheap per packet:** a map lookup and a file write; nothing is decoded.

## Non-goals

- Fragmented MP4/CMAF segments, low-latency HLS, byte-range segments.
- More than one subtitle language, or alternative audio tracks.
- Re-encoding or transcoding.
- Detecting key frames by parsing video codecs (H.264/HEVC/MPEG-2). The detector
  is an interface so this can be added later.
- Programs appearing or disappearing mid-stream.
- Merging the rest of the `wip` branch (interruptible sources, strain relief,
  marker packets, the `MTSPacket` interface split). That is a separate project.

## Anti-goals

- A player fetching a half-written playlist.
- A playlist referring to a segment that has already been deleted, or that is
  not complete.
- Segment boundaries in different places in different variants, which breaks
  switching between qualities.
- Slowing the streamer's pacing.

## Constraints

- Java 25, no new dependencies. jcodec has since been removed: the PAT and PMT
  are parsed by the project's own `PATSection` and `PMTSection`.
  - CRC-32/MPEG-2 is written by hand (`org.taktik.mpegts.Crc32Mpeg2`). It is used
    to write the generated PAT and to check every incoming PAT and PMT section.
    `java.util.zip.CRC32` is a different CRC.
  - PID-sized tables and the null PID use `Constants.PID_COUNT`, `PID_MASK` and
    `NULL_PID`.
  - `VTTCue` is brought over from `wip` unchanged.
- The sink is an `MTSSink`. `Streamer` calls `send()` from its streaming thread
  at each packet's send time, so writes happen in real time.
- The output timebase starts at 0 when `stream()` is called. PTS, DTS and PCR are
  continuous across splices; that is `Retimer`'s job.

## Approaches considered

- **Repackage TS packets (chosen).** Route each packet by PID to its variant's
  current segment file. At each cut, start the new file with a generated
  single-program PAT and the program's latest PMT. Uses very little CPU.
- **Demux to elementary streams and re-mux** (like FFmpeg and nginx's ts module).
  Rejected: it needs a TS muxer, rebuilds timing `Retimer` already gets right,
  and only pays off for output formats that are non-goals.
- **Write files from a separate thread.** Rejected: on a memory filesystem
  writes take microseconds. A queue and a thread would add shutdown and ordering
  problems for no gain.

## Design

### Configuration (decided)

`HLSSink.builder()`, all set before `Streamer.stream()`:

- **`outputDir(Path)`**: default `/dev/shm/hls_live/`. Created if missing.
- **`segmentDuration(Duration)`**: the target, default 2 s. A cut happens at
  the first key frame at or after this long since the segment started.
- **`playlistSize(int)`**: segments listed in each media playlist, default 5.
  Must be at least 3.
- **`retainedSegments(int)`**: how many segments are kept on disk after they leave
  the playlist, for players still fetching from an older playlist. Default: the
  same as `playlistSize`. 0 deletes a segment as soon as it leaves the playlist.
- **`variant(int programNumber, long bandwidthBps, int width, int height)`**:
  one per program to publish, in the order they appear in the master playlist.
  - The variant index `%v` in file names is the position in this order, from 0.
  - The subtitle track follows variant 0's cuts (see Subtitles).
  - An optional `codecs(String)` adds a `CODECS` attribute, e.g.
    `"avc1.64001f,mp4a.40.2"`.
- **`subtitles(String language, String name)`**: enables the subtitle track,
  e.g. `("en", "English")`. Without it, no subtitle playlist or `.vtt` files
  are written.
- **`subtitleDelay(Duration)`**: how long after its interval ends a subtitle
  segment is written, so that live captions arriving at or just after "now" still
  make it in. Default 2 s. See Subtitles.
- **File names**, as in `wip`: master `master.m3u8`, media playlists
  `out_%v.m3u8`, segments `out_%v_%d.ts`. The subtitle playlist is `subs.m3u8`
  and its segments `subs_%d.vtt`. `%d` is the media sequence number.
- **`maxSegmentDuration(Duration)`** *(my call)*: the value written as
  `#EXT-X-TARGETDURATION`, rounded up to whole seconds. Default 3 × the target,
  so it never changes during the stream, as the HLS spec requires. A segment
  that runs longer (no key frame came) is still cut only at a key frame, and a
  warning is logged.

### Finding programs and PIDs

- The sink reads the PAT and the PMTs it receives through
  `notifyPatSection`/`notifyPmtSection`, which `Streamer` already calls. These
  give each declared program's PMT PID and elementary stream PIDs.
  - `Streamer` puts each section back together with `SectionAssembler` before
    parsing it, so a PAT or PMT spanning several packets is read whole, and only
    calls the sink once the section is complete.
  - `SectionAssembler` drops a section whose CRC does not check out. The previous
    tables then stay in force.
  - `notifyPmtSection` takes `org.taktik.mpegts.PMTSection` (it took jcodec's).
    There are no downstream users of `MTSSink`, so the change is not
    compatibility-managed.
- The video PID is the first stream whose stream type is a video type. Key frames
  are detected on it.
- Packets on PIDs of programs that weren't declared, and SI tables other than PAT
  and PMT (SDT, EIT, …), are not written to any segment *(my call)*.
- A declared program missing from the PAT logs a warning once, and that variant is
  left out of the master playlist *(builder's call)*. The master playlist is
  written once every variant that is present has completed its first segment.
- Each variant keeps the raw bytes of its program's most recent PMT packet(s),
  as collected by its own `SectionAssembler`. These are written at the start of
  each segment, and the PMT packets in the stream are also copied as they arrive.

### Key frames

- `KeyFrameDetector` interface: `boolean isKeyFrameStart(MTSPacket packet)`,
  called for packets on a variant's video PID.
- The only implementation for now returns true when the packet starts a PES
  (`payload_unit_start_indicator`) and its adaptation field has
  `random_access_indicator` set. FFmpeg and most encoders set this flag. The test
  file sets it on 76 of its 901 video frames.

### Segmenting

- **Before the first cut:** nothing is written for a variant until its first key
  frame. The first segment of every variant starts at that key frame.
- **Cutting:** each variant cuts on its own. When a video key frame arrives whose
  PTS is at least `segmentDuration` after the start PTS of the variant's current
  segment, the variant closes that segment and opens the next one at this key frame.
  - When the encoders put key frames at the same timestamps in every program, every
    variant picks the same boundaries and keeps the same sequence numbers. This does
    not depend on the order in which the programs' packets arrive.
  - When key frames don't line up, each variant still cuts only at its own key
    frames, so boundaries may differ by up to a GOP. Players cope, though switching
    is less clean. Nothing tries to fix this.
- **Opening a segment:** write a generated PAT listing only that program, then the
  stored PMT packet(s), then the key-frame packet and what follows. The PAT's
  continuity counter increments per variant. The PMT copies are rewritten with the
  variant's own PMT continuity counter, so the PMT PID stays continuous within each
  segment.
- **Discontinuities:**
  - `Streamer` calls `MTSSink.discontinuity(Discontinuity)` once the output
    timebase has been anchored, before the first packet with a timestamp on it:
    at start-up, and after a new source, a PCR discontinuity, a PCR jump or
    backstep, falling behind, and a stall. PAT and PMT packets may go before it.
  - `Retimer` reports anchorings to `Streamer` through a counter that `Streamer`
    checks before each packet it sends, with the largest gap any stream's
    timestamps were left with. `Discontinuity.timestampGap()` carries it, or null
    when the timestamps don't follow on (start-up, a new stream, a stream not
    found in the look-ahead).
  - The sink then sets a pending-discontinuity flag. Every variant cuts at its next
    key frame, whatever `segmentDuration` says, and the new segment is tagged
    `#EXT-X-DISCONTINUITY`.
  - *Option, `maxSeamlessGap(Duration)`, not set by default:* when the
    timestamps follow on with no gap above it, and no variant's streams (PIDs and
    stream types in its PMT) changed since the last re-anchor, nothing is cut or
    tagged, so players play straight on instead of resetting their decoders. HLS
    requires the tag when encoding parameters change, which the sink can't see, so
    this is only for sources encoded alike. With the looped test file, the gap is
    about 0.53 s, or about 0.05 s with `setTrimAudioAtSplices`.
  - The subtitle segment that starts at variant 0's forced cut is tagged too.
  - `isSourceStart()` isn't used by the sink. Re-anchoring already covers it, even
    when the flagged packet was dropped.
- **Segment duration (`#EXTINF`, 3 decimals):**
  - Normally: the next segment's first video PTS minus this segment's first video
    PTS.
  - For a segment that ends at a discontinuity or at end of stream: its own last
    video PTS, plus one frame interval, minus its first video PTS. The frame
    interval is the most recent difference between consecutive video PTS values. A
    gap in the timeline is then never counted in a segment's duration.
- **Audio PES across a cut:** packets are routed as they arrive. An audio PES that
  started before the cut finishes in the old segment, and the next audio PES starts
  in the new one. Players accept this; it is what FFmpeg's HLS muxer does.
- **End of stream:** on `close()`, every open segment is completed and listed. The
  playlists get `#EXT-X-ENDLIST`.

### Writing files

- **Segments** are written in place. They're opened when the segment starts and
  closed when it ends. A segment is added to its playlist only after it is closed,
  so a playlist never refers to an incomplete segment.
- **Playlists** (master, media, subtitle) are written to a temporary file in
  the same directory, then renamed over the old one with
  `Files.move(..., ATOMIC_MOVE)`.
  - The master playlist is written once (see Finding programs and PIDs).
  - A media playlist is rewritten each time its variant completes a segment.
- **Deleting:** a segment is deleted once it has left its playlist and a further
  `retainedSegments` segments have been completed. Players that loaded an older
  playlist can still fetch it.
- **I/O errors** are logged and do not stop the streamer. The affected segment is
  abandoned and its sequence number is not reused. The variant keeps its cut
  schedule: the next segment starts at the key frame where it would have started
  anyway, with `#EXT-X-DISCONTINUITY`, so its numbers and boundaries stay in step
  with the other variants *(user's call)*.

### Media playlist format

```
#EXTM3U
#EXT-X-VERSION:6
#EXT-X-TARGETDURATION:<maxSegmentDuration, whole seconds>
#EXT-X-MEDIA-SEQUENCE:<sequence number of the first listed segment>
#EXT-X-DISCONTINUITY-SEQUENCE:<discontinuities that have left the window>
#EXT-X-INDEPENDENT-SEGMENTS
#EXT-X-PROGRAM-DATE-TIME:<ISO-8601, ms>   (before every segment)
#EXT-X-DISCONTINUITY                      (when that segment starts after a splice)
#EXTINF:<seconds, 3 decimals>,
out_<v>_<n>.ts
```

### Master playlist format

```
#EXTM3U
#EXT-X-VERSION:6
#EXT-X-INDEPENDENT-SEGMENTS
#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="<name>",LANGUAGE="<language>",DEFAULT=YES,AUTOSELECT=YES,URI="subs.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=<bps>,RESOLUTION=<w>x<h>[,CODECS="<codecs>"][,SUBTITLES="subs"]
out_<v>.m3u8
```

The `EXT-X-MEDIA` line and `SUBTITLES` attribute appear only when subtitles are
enabled.

### Subtitles

- **Input:** `HLSSink.addCue(VTTCue cue)` may be called from any thread. Cue
  times are presentation times on the output clock: a cue at 12.5 s shows with
  the video frame whose PTS is 12.5 s × 90 000.
  - `Streamer` gets `Duration getOutputTime()`, the current output clock (≈ the
    PCR being sent), so a caller can schedule a cue relative to "now".
  - Video presents later than it is sent by its PTS lead (about 0.7 s in the
    test file).
- **Segments:** the subtitle track has one segment per cut of variant 0, with the
  same sequence number, duration and discontinuity tags. It covers
  `[cut time, next cut time)`.
  - **When it is written:** cues are typically live captions arriving at or just
    after "now". So a subtitle segment is written only once the output clock
    passes `next cut time + subtitleDelay`. The output clock here is the latest
    PCR the sink has seen.
  - The subtitle playlist therefore runs about one segment behind the video
    playlists. That is normal in HLS; players fetch subtitles separately.
  - The file is `subs_<n>.vtt`, containing every received cue that overlaps the
    interval.
  - A cue spanning a boundary is written in every segment it overlaps, with its
    full original times, as HLS expects.
  - A cue that arrives after its interval has already been written is dropped,
    with a debug log.
  - On `close()`, every pending subtitle segment is written straight away.
- **File format:**

```
WEBVTT
X-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000

<cues, using VTTCue.toString()>
```

  `MPEGTS:0` maps to `LOCAL 0`, because cue times and PTS are both measured on
  the output clock from 0.

### Wall-clock mapping

- `MTSSink` gets a default method `void start(Instant outputTimeZero)`.
  `Streamer.stream()` calls it with the wall-clock instant at which the output
  clock read 0.
- A segment's `EXT-X-PROGRAM-DATE-TIME` is `outputTimeZero` plus its first video
  PTS.

### Restarting *(my call, following `wip`'s `append_list`)*

- On start, if `out_0.m3u8` exists in the output directory, the sink reads the
  highest media sequence number from each variant playlist and from the subtitle
  playlist. Every variant then continues from the highest of the variants'
  numbers, so segment file names stay aligned across variants *(user's call)*.
  A variant whose playlist is missing or unreadable starts afresh at that shared
  number. Files a restart leaves behind are not cleaned up: the output is on a
  memory filesystem, cleared on reboot.
- The first new segment is tagged `#EXT-X-DISCONTINUITY`, and the old segments
  stay listed until they leave the window. Players connected across a restart
  keep going.
- Otherwise, files matching the sink's name patterns are deleted on start.

## Tests

- **Unit tests (no real time; synthetic packets from `TestPackets`):**
  - The CRC-32/MPEG-2 and the generated PAT match a PAT from the test file.
  - PSI sections spanning several packets, sharing a packet, or failing their
    CRC are assembled or dropped correctly (`SectionAssemblerTest`).
  - Cuts in variant 0 happen only at key frames, at or after the target
    duration.
  - Variant 1 cuts at its first key frame at or after variant 0's cut time.
  - Every segment file starts PAT, PMT, then a key-frame packet.
  - A source-start packet forces a cut and `#EXT-X-DISCONTINUITY` everywhere.
  - Playlist contents: sequence numbers, window size, `#EXTINF`,
    `DISCONTINUITY-SEQUENCE`, `PROGRAM-DATE-TIME`, `ENDLIST` on close.
  - Playlists are replaced atomically and never list an unfinished segment.
  - Old segments are deleted only after `retainedSegments` more segments, and
    `retainedSegments(0)` deletes them as soon as they leave the playlist.
  - Cue selection per subtitle segment, including cues spanning a boundary and
    late cues.
  - A subtitle segment is written only after `subtitleDelay` has passed, and a cue
    arriving within the delay is included.
  - Restart continues sequence numbers.
- **Test asset:** a short (about 10 s) two-program H.264/AAC TS file, at 640×360
  and 320×180, with key frames every 1 s at the same timestamps in both programs.
  - It is generated once with the `ffmpeg` command line and committed under
    `src/test/resources/`, together with the command that made it.
  - The tests then run without FFmpeg installed, for example in CI.
  - The existing MPEG-2 test file stays for single-variant tests.
- **End-to-end:**
  - Stream the two-program asset through `Streamer` into `HLSSink` in a temporary
    directory, spliced onto itself once.
  - Check with `ffprobe` that each segment decodes and starts with a key frame.
  - Check that `ffmpeg -i master.m3u8` plays through with no timestamp warnings.
- **Manual:** the user plays `master.m3u8` from the two-program asset through
  their web server in VLC or a browser player. Browser players can't play the
  MPEG-2/MP2 test file.

## Follow-ups (not in this work)

These `wip` branch features are to be imported later, each as its own piece of work:

- An HLS source built on FFmpeg (`HLSMTSSource`), including reading remote HLS
  video content.
- The other playout sources (`URIMTSSource`, `InterruptableMTSSource`,
  `StrainReliefMTSSource`, `PlaceHolderMTSSource`, `MTSBuffer`).

Nothing in this design should make those harder. In particular, the sink depends
only on `MTSSink` and the packets it receives, not on how sources are built.

## Left to the builder

- Replacing the stub `org.taktik.mpegts.sinks.HLSSink` with the new sink.

- Class names inside `org.taktik.mpegts.sinks.hls`, and whether to reuse the
  `wip`/`hls` branch classes there (`HLSConfig`, `PlaylistBuilder`, …) or start
  fresh.
- Buffering of segment writes (a `FileChannel` per open segment is fine).
- Log levels and messages.
