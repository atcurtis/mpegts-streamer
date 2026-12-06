# Global output timebase for Streamer

Date: 2026-12-06
Status: draft, awaiting approval

## Why

After a splice, audio and video go out of sync. `ContinuityFixer` shifts each
source's timestamps so the PCR continues from where the previous source stopped,
plus 100 ms. A muxer sends audio ahead of when it plays. At the end of the test
file, audio PTS runs about 0.45 s past the video, so the next source's audio
timestamps go backwards by about 0.4 s. Players then drop or resynchronise audio.

The streamer also has to tolerate sources with missing packets, for example a
live source over HTTP or UDP. Today `Streamer` resets its pacing whenever a
source's PCR goes backwards or jumps forward more than 100 ms. Gaps therefore
make the output drift away from real time.

## Goals

- One output clock: 27 MHz, starting at 0 when `stream()` is called and advancing
  with `System.nanoTime()`. Every PCR, PTS and DTS sent is on this clock.
- Each PCR goes out when the output clock reaches its value, not earlier.
- Missing packets are tolerated. A short gap in a source becomes the same gap in
  the output, and the timestamps after it still match the output clock.
- At a splice, or when a source's timing jumps, no stream's PTS or DTS goes
  backwards (option B1, below).
- The threshold that decides when a jump counts as a discontinuity can be
  configured.

## Non-goals

- Wraparound of the 33-bit PCR base and PTS/DTS (every 26.5 hours). The
  application is assumed never to run for more than 24 hours continuously.
  Starting the clock at 0 means wraparound cannot happen within that time. The
  code does not handle it.
- Keeping the gap after a splice as short as possible (option B2, reading ahead
  into the next source, was rejected).
- Changing the output's packet payloads beyond timestamps and continuity counters.
- HLS output, and the code on the `hls` branch.

## Anti-goals

- Timestamps that go backwards in any output stream.
- Output that falls further and further behind, or ahead of, real time.
- Losing the start of video after a splice. Dropping the first PES of a new source
  could cost up to a whole group of pictures.

## Approaches considered

- **A: start the next source immediately at a splice.** The new audio overlaps
  audio already sent by about 0.5 s and players glitch. Rejected.
- **B1 (first chosen, now the fallback): start the next source once everything
  already sent has been presented.** The new source's first PCR maps to the
  latest PTS or DTS already sent on the output clock. This is safe without
  reading ahead because a valid stream never has a PTS earlier than its PCR. The
  gap is about 1.2 s with the test file, which the user found too noticeable.
- **B2 (chosen since): look up to 1 s ahead into the next source** to find each
  stream's first PTS/DTS, and make each stream follow on from its own last PES.
  With the test file, audio is seamless and video has a 0.5 s gap, which is the
  file's own audio running on past its last frame. The look-ahead reads the
  packets already queued in `Streamer`'s buffer, so nothing is held back or
  reordered. At a new source `Streamer` waits up to 500 ms for that buffer to
  fill; the player is still playing out the previous source meanwhile, so the
  wait costs nothing on screen. The original worry, stalling on a slow live
  source, is limited to that 500 ms, and whatever the look-ahead misses falls
  back to B1's rule.
  - *Option, off by default:* `StreamerBuilder.setTrimAudioAtSplices(true)`
    drops the outgoing source's audio PES that start after its last video frame
    ends (`SpliceAudioTrimmer`, on source timestamps, before the retimer), and
    shifts that PID's continuity counters to close the gap. The video then sets
    the anchor: with the test file the video gap falls from 0.5 s to one audio
    PES (0.12 s), audio stays continuous, and the logged pause from 600 ms to
    120 ms, at the cost of about 0.4 s of tail audio per splice.

Where the rewriting happens (decided in conversation, my proposal):

- **In `Streamer`'s streaming thread, just before `sink.send()` (chosen).**
  Pacing and rewriting must use the same clock, and only the streaming thread
  knows when a packet actually goes out.
- In `ContinuityFixer`, in the buffering thread (today's design). Rejected: it
  runs up to `bufferSize` packets ahead of sending and cannot know the real time.
- In a sink wrapper. Rejected: `Streamer` would still pace from the source PCR,
  so the two clocks would drift.

## Design

### Output clock

- `Streamer` records `startNanos = System.nanoTime()` in `stream()`. The output
  clock in 27 MHz ticks is `(System.nanoTime() - startNanos) * 27 / 1000`.
- *Builder's call, noted for review:* read the time through a small
  package-private clock interface (`nanoTime()` and `sleepNanos(long)`) so that
  tests can use a fake clock. Production code uses the system clock.

### Per-program offsets

- `Streamer` already parses the PAT and PMTs. From them it keeps a map from each
  elementary stream PID to its program, and from each program to its PCR PID.
- Each program has an offset: `outputTime = sourceTime + offset`, in 27 MHz
  ticks. PCRs use the offset directly. PTS and DTS (90 kHz) use `offset / 300`.
- All programs are mapped onto the same output clock, but each has its own
  offset. This keeps programs whose source clocks started at different values in
  line with each other.
- Packets whose PID is not in any program (PAT, PMTs, SI tables, null packets)
  are sent unchanged and are not paced.

### Anchoring (re-anchoring)

A program is *anchored* when its offset is known. A program is unanchored at the
start, and becomes unanchored again after a discontinuity.

- **On a program's first PCR packet while unanchored:** `offset = anchorTime -
  sourcePCR`, where `anchorTime` is the earliest output time such that:
  - it is not before `outputClockNow`;
  - each stream that has been sent before has its first new PTS/DTS at least one
    PES step after its latest one sent (the step is the smallest seen between
    that stream's PES, e.g. 120 ms for the test file's audio);
  - each stream new to the output has its first PTS/DTS after every timestamp
    sent before the discontinuity.
  - A stream's first new PTS/DTS is looked for in the packets held for the clock
    and the packets queued after this one, up to 1 s of source time past the
    first PCR or the next source start. A stream not found there is assumed to
    start no earlier than the PCR (B1's rule), except that a stream never timed
    before is ignored if other streams were found, so a data PID without PES
    can't bring back the full gap.
  - A first timestamp more than 1 s before its PCR (invalid) is treated as 1 s
    before it, so one corrupt value can't hold the output up for long.
  - If several programs re-anchor after the same discontinuity, they all use the
    same `anchorTime`. It is fixed when the first of them anchors, from every
    program whose first PCR is in the look-ahead. A program anchoring later uses
    it too, unless that would send one of its timestamps backwards.
- **Packets of an unanchored program that arrive before its first PCR** are held
  in a small queue and sent, rewritten, once the program anchors.
  - *Builder's call:* the queue is bounded by `bufferSize`. If it fills up, the
    oldest held packets are dropped and a warning is logged.

### Discontinuities

All programs become unanchored when any of these happens:

1. **The source starts a new segment.** `ProgMTSSource` and `MultiMTSSource` mark
   the first packet of each new source with a new in-memory flag on `MTSPacket`
   (for example `isSourceStart()`). The flag is never written to the stream.
   - The wire `discontinuity_indicator` isn't used for this, because a packet
     without an adaptation field can't carry it without shifting its payload.
2. **A source PCR has `discontinuity_indicator` set.**
3. **A program's source PCR goes backwards.**
4. **A program's source PCR jumps forward by more than the threshold.**
5. **The streamer falls behind.** A PCR's output time is earlier than
   `outputClockNow` by more than the threshold, for example because a live source
   stalled and the buffer emptied.

The threshold is set with `StreamerBuilder.setDiscontinuityThreshold(Duration)`.
The default is 1 s.

A forward jump at or below the threshold is treated as missing packets. The
offset is kept, so `Streamer` waits out the gap in real time.

### Pacing

- When a PCR packet arrives, `Streamer` sleeps until the output clock reaches the
  packet's output PCR, then sends it.
- After a splice, `anchorTime` can be later than the current output clock. The
  wait before the new source's first PCR is then the B1 gap. Nothing else
  creates it.
- Other packets are sent as soon as they come off the buffer, as today.
- This replaces the current `firstPcr`/`lastPcr`/`averageSleep` logic, the
  100 ms "too high" reset, and `getPCRPid()`'s use of only the first program.

### Rewriting

- PCR: `MTSPacket.AdaptationField.PCR.setValue(sourcePCR + offset)`.
  - Fix `setValue`: `(int) value % 300` truncates values past about 80 s.
    It must be `(int) (value % 300)`.
- PTS and DTS: only in packets with `payload_unit_start_indicator` set, using the
  same parsing, bounds checks and marker-preserving writes as the current
  `ContinuityFixer.fixPTS`. Both shift by `offset / 300`.
- OPCR is left unchanged.

### ContinuityFixer

- It keeps only the continuity-counter fix, which must stay with the source
  because it depends on source order.
- PCR and PTS/DTS rewriting move to `Streamer`.
- Shared PES timestamp helpers (`readTimestamp`/`writeTimestamp`) move to a small
  utility class.
- `MultiMTSSource` and `ProgMTSSource` set the new source-start flag. They do this
  whether or not `fixContinuity` is on, because `Streamer` needs it either way.
- *Builder's call:* `LoopingMTSSource` doesn't need the flag. A loop makes the
  PCR go backwards, which rule 3 already detects.

## Tests

- **Unit tests with a fake clock** (no real sleeping):
  - Output PCR equals the output clock when each PCR is sent.
  - A forward gap at or below the threshold is waited out with the offset kept.
  - A gap above the threshold, a backwards jump, or a set source-start flag
    re-anchors.
  - After a splice of the test file onto itself, PTS and DTS never go backwards
    on any PID, audio follows on exactly (one 120 ms PES step), and video's gap
    is no more than the file's own 0.5 s.
  - Two programs with different source clocks both map onto the output clock.
  - A test that drops packets from a source and checks timing continues.
- **Existing tests:**
  - `ContinuityFixerTest` changes to match. The fixer no longer rewrites
    timestamps, so the timestamp checks move to the `Streamer` tests.
  - `StreamerTest` stays as the end-to-end UDP run.
- **Manual check:** after `StreamerTest`, the user checks playback of
  `udp://@:1234` in VLC, including across the splice.

## Left to the builder

- Class and method names. The clock interface's exact shape.
- Logging levels and messages for anchoring and discontinuities.
- How PAT/PMT changes mid-stream update the PID-to-program map. They do so
  today; keep that behaviour.
