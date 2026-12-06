# Design: pure-Java on-demand HLS sources

## Intent

`wip`'s `HLSMTSSource` plays an HLS stream by running ffmpeg in a separate process:
`-re -i <master.m3u8> -map 0 -c copy`, with one `-program` per variant. That means shipping and
exec'ing ffmpeg, through JavaCV's bundled binary. This design reads HLS in Java instead.

It has two uses:

- **Simple media:** play one HLS stream (one variant) as an ordinary source, for example a clip in
  a `ProgMTSSource` programme.
- **All variants:** carry every variant of a master playlist through as one MPEG-TS stream, one
  programme per variant, as `wip`'s ffmpeg mapping did. `HLSSink` can then republish it, one
  variant per programme.

The stream `wip` pointed at shows what this has to read. It is on the LAN, under
`http://10.40.1.179/sbam/…/….m3u8`:

- a master playlist with 4 variants (1080p, 720p, 432p, 360p; about 10.2 Mbit/s together);
- each variant is on-demand: `#EXT-X-PLAYLIST-TYPE:VOD`, 720 segments, `#EXT-X-ENDLIST`;
- segments are `.ts`: H.264 on PID 0x100, which also carries the PCR, and AAC on 0x101 in the same
  segments, with the PMT on 0x1000 and an SDT;
- every variant has the same PIDs and the same PMT;
- the variants share a timeline (first video PTS 1.5 s in both variants checked) and segment
  boundaries.

## Goals

- `HLSMTSSource`: one variant, from a media playlist URI, or from a master playlist URI and a
  choice of variant.
- `ProgramMuxMTSSource`: a general source that combines N single-programme TS sources into one
  multi-programme stream. It knows nothing about HLS.
- `MultiVariantHLSMTSSource`: every variant of a master playlist, muxed by `ProgramMuxMTSSource`.
  This name was the user's suggestion, plus the project's `MTSSource` suffix.
- No external process. One small new dependency, for playlists: `io.lindstrom:m3u8-parser` (see
  below).
- Reads `file:` and `http(s):` URIs, both through `URIMTSSource`, so tests need no web server.

## Non-goals

- **Live HLS** (no `#EXT-X-ENDLIST`, playlists reloaded as they grow). This is out of scope and will
  be a separate source.
- **fMP4/CMAF segments** (`#EXT-X-MAP`), **encryption** (`#EXT-X-KEY` other than `METHOD=NONE`),
  **byte-range segments** (`#EXT-X-BYTERANGE`), and **separate audio or subtitle renditions**
  (`#EXT-X-MEDIA`). The stream above uses none of them.
- Seeking or starting part way in.
- Rewriting timestamps. The `Streamer`'s retimer maps every programme's timestamps onto the output
  clock, as it does for any source.
- Real-time pacing in the source. The `Streamer` paces output; `wip` needed ffmpeg's `-re` only
  because ffmpeg was in charge.

## Anti-goals

- **Silently playing garbage.** A playlist using a feature from the non-goals is refused when the
  source is built, with an error naming the tag.
- **Breaking a programme's decoding when muxing.** Each programme's packets keep their order, their
  continuity counters and their timestamps. Only PIDs and tables change.

## Approaches considered

- **A. Segment lockstep.** Fetch segment *n* of every variant, interleave, then go on to *n* + 1.
  This is the simplest, but it breaks on ladders whose variants have different segment boundaries.
- **B. Independent variants merged by time.** Each variant is read on its own and merged by
  timestamp. This is robust to unaligned segments.
- **C. B as two reusable pieces** *(chosen)*: a single-variant `HLSMTSSource` and a general
  `ProgramMuxMTSSource`. It costs about the same as B. The single-variant source is useful on its
  own for simple media, which is the reason the user gave for choosing it. The muxer can also
  combine any files, and it can be tested without HTTP.

## Design

### Playlists: `io.lindstrom:m3u8-parser`

Playlists are parsed with `io.lindstrom:m3u8-parser`, version 0.30, rather than a parser of our own.
This was the user's suggestion; they have used it in other projects.

**The library.**
- MIT licence, no runtime dependencies, a 357 KB jar, built for Java 8.
- It parsed the LAN stream's master playlist (all 4 variants, with bandwidth, resolution and
  codecs) and a 720-segment media playlist correctly. It also writes playlists.

**What it gives us.**
- Master playlist: `MultivariantPlaylist.variants()`.
- Media playlist: `MediaPlaylist.mediaSegments()`, each segment with its `uri()`, `duration()` and
  `discontinuity()`.
- Everything the refusals need: `ongoing()` (no `#EXT-X-ENDLIST`), and per segment `segmentMap()`,
  `segmentKeys()` and `byteRange()`. Alternative renditions come from
  `MultivariantPlaylist.alternativeRenditions()`.

**Our part.** A small package-private helper, `HLSPlaylists`, does what the library doesn't:
- fetches a playlist's text (through `URIMTSSource`'s connection handling or a plain read of the
  URI: the builder's call);
- tells a master playlist from a media playlist;
- resolves every URI against the playlist's own URI;
- applies the refusals: a live playlist, and `#EXT-X-MAP`, `#EXT-X-KEY` with a method other than
  `NONE`, `#EXT-X-BYTERANGE`, or an alternative rendition with a URI. Each is refused with an
  `IOException` naming the tag.

Parsing uses the library's `ParsingMode.LENIENT`, so tags it doesn't know are ignored rather than
failing the playlist *(my call: on-demand playlists often carry vendor tags)*.

### `HLSMTSSource` (one variant)

- **Builder:** `uri(URI)`. If it is a master playlist, `variant(int index)` picks a variant; the
  default is the first listed *(my call: HLS players start with the first entry)*. Also
  `readAhead(int segments)`, default 1.
- **Build:** fetches and checks the playlist(s), so a bad URI or an unsupported playlist fails at
  build time.
- **Playback:** the segments play back to back. A segment is fetched whole into memory on a virtual
  thread, `readAhead` segments ahead of the one playing, and parsed from memory.
  - Segment files here are 0.14 to 2.4 MB.
  - Segment fetches use `URIMTSSource`, so they get its HTTP resume and retries.
- **Discontinuity:** the first packet after `#EXT-X-DISCONTINUITY` is marked as a source start, so
  the `Streamer` re-anchors there.
- **Failed segment:** a segment that still fails after `URIMTSSource`'s retries is logged and
  skipped. The next packet is marked as a source start *(my call: one bad segment shouldn't end
  20 minutes of content)*.
- **Resettable:** `reset()` plays from segment 0 again, so it can be looped in a programme.
- **Close:** stops any fetch in progress.
- `MTSSources.hls(URI)` returns one with the defaults.

### `ProgramMuxMTSSource` (general muxer)

**Inputs.**
- N sources, given to a builder. Each should carry one programme.
- From an input with several programmes, only the first one in its PAT is used, with a warning
  logged once.

**Programmes and PIDs.**
- Input *i* (from 0) becomes programme number *i* + 1, with its PMT on PID `0x1000 + i`.
- Each elementary-stream PID of input *i* is given a new PID, `0x100 + 0x20·i + j`. Here *j* counts
  that input's streams in the order its PMTs first list them.
- The mapping is fixed for the life of the source, so a later PMT version keeps the same PIDs and
  only adds new ones.
- This allows 32 streams per input and 120 inputs. More than that is refused. *(My call: a fixed,
  predictable layout that never clashes and is easy to read in a TS analyser.)*

**Tables.**
- The inputs' PATs are replaced by the muxer's own PAT, which lists every input's programme.
- The muxer sends its PAT:
  - before any other packet, and
  - whenever any input sends a PAT, at most once per 100 ms of output time.
- Each input's PMT is rewritten when it changes, and sent wherever the input sends one. The
  rewritten PMT has the new programme number, PCR PID and stream PIDs; descriptors are kept; and the
  CRC is recomputed.
- The muxer keeps its own continuity counters for PID 0 and the PMT PIDs.
- Packets on PIDs that are not in an input's PMT (SDT, NIT, null, anything else) are dropped
  *(my call: there is no single SDT for a muxed stream)*.

**Packets.** Elementary-stream packets keep everything but their PID, including continuity
counters (each PID still has one writer), timestamps, and the source-start flag.

**Interleaving.**
- Each input has a "due time": its latest PCR minus its first PCR. Before its first PCR, its due
  time is 0.
- The next packet comes from the input with the earliest due time. Ties go to the lower input
  number.
- Inputs are read one packet ahead, so the decision is made on the next packet's PCR.
- Each input is measured from its own first PCR, so inputs with unrelated clocks interleave
  sensibly, and HLS variants that share a clock are off by at most their first-PCR difference
  (33 ms here). Only the order of packets depends on this; no timestamp changes.

**End.**
- An input that ends or fails drops out, with failures logged; its programme just stops.
- The muxer ends when every input has.
- It is resettable if every input is: reset resets every input and the PAT/PMT state.

### `MultiVariantHLSMTSSource`

- **Builder:** `uri(URI)` takes a master playlist. Optionally, `variants(int...)` takes a subset,
  in the order given; the default is all of them, in playlist order. Also `readAhead`.
- **Build:** makes one `HLSMTSSource` per variant and a `ProgramMuxMTSSource` over them. Programme
  *k* is the *k*-th variant chosen.
- It is a thin class. Most of the behaviour is the muxer's.
- `MTSSources.hlsAllVariants(URI)` *(name is the builder's call)*.

### `HLSSink` playlists move to the library *(in scope; the user's decision)*

- **Today:** `HLSSink` writes its playlists by hand and parses its own media playlists back on
  restart, about 150 lines in `MediaPlaylist` (`render` and `resume`) and `PlaylistFiles` (the master
  playlist).
- **Change:** writing and the restart parsing both use `io.lindstrom:m3u8-parser`. The sliding
  window, segment retention, numbering and file handling stay as they are.
- **Behaviour is unchanged.** Every playlist keeps the same tags and values: version, target
  duration, media and discontinuity sequence, independent segments, program date-time,
  discontinuities, durations, and the subtitle media and variant attributes.
  - Only the formatting may differ, for example how the library prints an `#EXTINF` duration.
  - Tests that compare exact text are updated only where formatting alone differs.
- **Restart** must still resume from playlists the current code wrote. A test covers this with a
  playlist in today's format.
- **Done separately,** in its own commits, before the source work, so a regression in the sink is
  easy to find.

### `wip`'s `HLSMTSSource`

It is replaced, not ported. Its name goes to the single-variant source.

## Testing

**`HLSSink`.** The existing `HLSSink`, `MediaPlaylist` and end-to-end tests pass, adjusted only for
formatting. A restart test reads a playlist written in today's format.

**Fixtures.**
- An HLS tree on disk, made at test time by `HLSSink` from `two_programs_h264_aac.ts`: a master,
  2 variants and `.ts` segments, read through `file:` URIs.
  - `HLSSink` writes live playlists only: it never writes `#EXT-X-ENDLIST`, and drops old segments.
    The test helper therefore sets `playlistSize` and `retainedSegments` large enough to keep every
    segment, then appends `#EXT-X-ENDLIST` to each media playlist *(my call: a test-only step,
    rather than an on-demand mode in `HLSSink`)*.
- A few small hand-written playlists covering each refused tag, relative URIs, and a
  discontinuity.

**`HLSMTSSource` tests.**
- Every segment plays, in order, with the right packet count.
- Choosing a variant.
- A discontinuity marks a source start.
- A missing segment is skipped and marked.
- Reset.
- Refusals.
- Read-ahead keeps the next segment ready.

**`ProgramMuxMTSSource` tests**, using files we have:
- the PAT lists N programmes;
- the PMTs are rewritten with a valid CRC;
- the PIDs follow the layout;
- every input's packets come through, in their own order, with unchanged bytes apart from the PID;
- interleaving follows due time;
- non-programme PIDs are dropped;
- an input ending or failing;
- reset.

**Round trip.** `MultiVariantHLSMTSSource` over the HLS fixture, through the `Streamer` into
`HLSSink`, gives the same number of variants and segments.

**Manual.** Point it at the LAN stream above and watch the UDP output in VLC (`udp://@:1234`), as
with the other `Streamer` tests. This is an opt-in test, not part of `mvn test`.

## Left to the builder

- The PMT writer: a `PMTSection` to section bytes, then TS packets, possibly several. It sits
  alongside the existing `PatPacket` builder, and can generalise it.
- How playlists are fetched, and the read-ahead thread structure.
- Whether `HLSPlaylists` exposes `BANDWIDTH`/`RESOLUTION` publicly (useful for picking a variant)
  or keeps them package-private for now.
- Log levels and messages.
- The muxer's PAT `transport_stream_id`: 1 is fine.
- PCR wrap-around (every 26.5 hours) is not handled in due times. On-demand content is far shorter
  *(my call)*.
- **To check:** the `Streamer`'s retimer handles several programmes on unrelated clocks (one clock
  per PCR PID). Its documentation says so; the muxer tests through the `Streamer` should confirm
  it.
