# Global Output Timebase Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Put every PCR, PTS and DTS that `Streamer` sends onto one 27 MHz output clock that tracks real time, so splices and missing packets no longer break A/V sync.

**Architecture:** A new `Retimer` holds the per-program offsets and the rules for discontinuities. It is pure logic: packet plus current clock in, scheduled packets out, no sleeping. `Streamer` parses PAT/PMT as today, feeds the program map and every packet to `Retimer`, sleeps on an injectable `OutputClock` until each packet's send time, then sends it. `ContinuityFixer` shrinks to the continuity-counter fix. The splicing sources mark each new source's first packet.

**Tech Stack:** Java 25, Maven, JUnit Jupiter 6.0.3, Surefire 3.5.4, slf4j, Guava, jcodec 0.2.5 (`PMTSection`). jcodec has since been removed; `PMTSection` is now `org.taktik.mpegts.PMTSection`.

**Spec:** `docs/superpowers/specs/2026-12-06-global-timebase-design.md`

## Global Constraints

- The output clock is 27 MHz, starts at 0 when `stream()` is called, and is derived from `System.nanoTime()`: `ticks = (nanoTime - startNanos) * 27 / 1000`.
- PTS and DTS are 90 kHz. A 27 MHz offset becomes a PTS/DTS offset of `offset / 300`.
- Wraparound of the 33-bit PCR base or PTS/DTS is not handled. The application never runs for more than 24 hours.
- The discontinuity threshold is set with `StreamerBuilder.setDiscontinuityThreshold(java.time.Duration)` and defaults to 1 s.
- The splice rule is B1: `anchorTime = max(outputClockNow, latestTimestampSent)`. There is no read-ahead.
- No new dependencies.
- Indent with tabs in files that already use tabs (most of `org.taktik.mpegts`). Files that use spaces keep spaces.
- Run tests with `mvn -B test -Dtest=<Class>`. `Streamer2Test` needs network access; don't include it in verification runs.

## Review Focus

1. **A live source stalls longer than the threshold** (the buffer is empty, then packets resume). Expected: re-anchor at the current time, no burst of overdue packets. Pinned in Task 3: `fallingBehindReanchorsAtNow`.
2. **A truncated or malformed PAT/PMT**, which is likely when packets are missing. Expected: logged, the previous program map is kept, the streaming thread keeps running. Pinned in Task 4: `malformedPsiDoesNotStopStreaming`.
3. **A program whose PCR is never seen** (the PCR PID is missing). Expected: held packets stay bounded and the oldest are dropped with a warning. Memory doesn't grow and other programs aren't stalled. Pinned in Task 3: `heldPacketsAreBoundedAndDropOldest`.
4. **A program carries its PCR on a dedicated PID with no PES.** Expected: it anchors and paces like any other program. Pinned in Task 3: `dedicatedPcrPidAnchorsProgram`.
5. **The next source uses different PIDs or programs from the last.** Expected: programs missing from the new PAT are forgotten, and new programs anchor fresh with the same shared `anchorTime`. Pinned in Task 3: `newProgramsAfterSpliceShareAnchor`.

---

## File Structure

| File | Responsibility |
|---|---|
| `src/main/java/org/taktik/mpegts/PesTimestamps.java` (create) | Read and write the 33-bit PTS/DTS fields of a PES header. Moved from `ContinuityFixer`. |
| `src/main/java/org/taktik/mpegts/MTSPacket.java` (modify) | Add the in-memory `sourceStart` flag. Fix the `PCR.setValue` truncation. |
| `src/main/java/org/taktik/mpegts/OutputClock.java` (create) | Package-private clock interface plus its system implementation. |
| `src/main/java/org/taktik/mpegts/Retimer.java` (create) | Offsets, anchoring, discontinuity rules, hold queue, rewriting. |
| `src/main/java/org/taktik/mpegts/Streamer.java` (modify) | Wire the clock and `Retimer`. Remove the old PCR pacing. Add the threshold to the builder. |
| `src/main/java/org/taktik/mpegts/sources/ContinuityFixer.java` (modify) | Continuity counters only. |
| `src/main/java/org/taktik/mpegts/sources/ProgMTSSource.java`, `MultiMTSSource.java` (modify) | Set `sourceStart` on each new source's first packet. |
| `src/test/java/org/taktik/mpegts/TestPackets.java` (create) | Build synthetic TS packets and read back PCR/PTS/DTS, for tests. |
| `src/test/java/org/taktik/mpegts/FakeOutputClock.java` (create) | Test clock where sleeping advances time instantly. |

---

### Task 1: PES timestamp helpers and PCR fix

**Files:**
- Create: `src/main/java/org/taktik/mpegts/PesTimestamps.java`
- Modify: `src/main/java/org/taktik/mpegts/sources/ContinuityFixer.java` (the `readTimestamp`/`writeTimestamp` methods and the offset constants move out)
- Modify: `src/main/java/org/taktik/mpegts/MTSPacket.java:54-58` (`PCR.setValue`)
- Test: `src/test/java/org/taktik/mpegts/PesTimestampsTest.java`, `src/test/java/org/taktik/mpegts/MTSPacketTest.java`

**Interfaces:**
- Produces (all `public final class PesTimestamps`, static):
  - `int PTS_OFFSET = 9`, `int DTS_OFFSET = 14`, `int LENGTH = 5` (byte offsets in a PES header)
  - `boolean isPesStart(MTSPacket p)`: payload present, `payload_unit_start_indicator` set, payload at least `PTS_OFFSET + LENGTH` bytes, starts `00 00 01`.
  - `int ptsDtsFlags(ByteBuffer payload)`: `(payload.get(7) >> 6) & 3`.
  - `long read(ByteBuffer payload, int offset)`, `void write(ByteBuffer payload, int offset, long ts)`: bodies are the current `ContinuityFixer.readTimestamp`/`writeTimestamp`, which keep the marker prefix.
  - `void shift(ByteBuffer payload, long delta90k)`: adds `delta90k` to the PTS, and to the DTS when flags are `11` and the payload is long enough. Returns nothing.

- [ ] **Step 1: Write the failing tests**
  - `PesTimestampsTest.readsAndWritesFullRange()`: write `0x1_FFFF_FFFFL` and `0x1_0000_0000L` into a PTS field with prefix `0x3_`, read them back equal, and check the prefix nibble is still `3`.
  - `PesTimestampsTest.shiftMovesPtsAndDts()`: a header with flags `11`, PTS 129000, DTS 126000, shifted by 2709000, gives PTS 2838000, DTS 2835000 and markers `3`/`1`.
  - `PesTimestampsTest.isPesStartRejectsMidPesStartCode()`: a packet whose payload starts `00 00 01` without PUSI → `false`.
  - `MTSPacketTest.pcrSetValueKeepsExtensionAboveIntRange()`: `setValue(27_000_000L * 3600 + 123)` gives `getValue()` equal to the same value.

- [ ] **Step 2: Run them and see them fail.** `mvn -B test -Dtest='PesTimestampsTest,MTSPacketTest'`. Expected: compile failure (no `PesTimestamps`). After stubbing, `pcrSetValueKeepsExtensionAboveIntRange` fails.

- [ ] **Step 3: Implement `PesTimestamps`.** Make `ContinuityFixer.fixPTS` call it, so the class still behaves the same until Task 5. Change `PCR.setValue` to `extension = (int) (value % 300)`.

- [ ] **Step 4: Run the tests.** `mvn -B test -Dtest='PesTimestampsTest,MTSPacketTest,ContinuityFixerTest'`. Expected: all pass.

- [ ] **Step 5: Commit.** `git commit -m "Extract PES timestamp helpers and fix PCR extension truncation"`

---

### Task 2: Source-start flag on spliced sources

**Files:**
- Modify: `src/main/java/org/taktik/mpegts/MTSPacket.java`
- Modify: `src/main/java/org/taktik/mpegts/sources/ProgMTSSource.java:42-56`, `src/main/java/org/taktik/mpegts/sources/MultiMTSSource.java:55-69`
- Test: `src/test/java/org/taktik/mpegts/sources/SourceStartFlagTest.java`

**Interfaces:**
- Produces: `MTSPacket.isSourceStart(): boolean`, `MTSPacket.setSourceStart(boolean)`. This is a plain field. It doesn't call `markDirty()` and is never serialized.
- Both sources set it on the first packet returned from each source, including the very first. This happens whether or not `fixContinuity` is on.

- [ ] **Step 1: Write the failing test.** `SourceStartFlagTest.flagsFirstPacketOfEachSource()`, for each of `ProgMTSSource` and `MultiMTSSource` with the sample file added twice and `fixContinuity=false`:
  - read all packets;
  - the flagged indexes are exactly `[0, 16216]` (16216 packets per copy);
  - the serialized bytes of a flagged packet equal the same packet read without splicing.

- [ ] **Step 2: Run it and see it fail.** `mvn -B test -Dtest=SourceStartFlagTest`. Expected: compile failure.

- [ ] **Step 3: Implement it.** Add the field to `MTSPacket`. In each source, keep a `boolean atSourceStart` that is set initially and in `nextSource()`, and consumed by the next packet returned.

- [ ] **Step 4: Run the test.** Same command. Expected: pass.

- [ ] **Step 5: Commit.** `git commit -m "Mark the first packet of each spliced source"`

---

### Task 3: OutputClock and Retimer

**Files:**
- Create: `src/main/java/org/taktik/mpegts/OutputClock.java`, `src/main/java/org/taktik/mpegts/Retimer.java`
- Create (test support): `src/test/java/org/taktik/mpegts/TestPackets.java`, `src/test/java/org/taktik/mpegts/FakeOutputClock.java`
- Test: `src/test/java/org/taktik/mpegts/RetimerTest.java`

**Interfaces:**
- Consumes: `PesTimestamps` (Task 1), `MTSPacket.isSourceStart()` (Task 2).
- Produces:
  - `interface OutputClock { long nanoTime(); void sleepNanos(long nanos) throws InterruptedException; static OutputClock system(); }` (package-private). `system()` uses `System.nanoTime()` and `Thread.sleep(Duration.ofNanos(n))`.
  - `final class Retimer` (package-private):
    - `Retimer(long thresholdTicks, int maxHeldPackets)`
    - `void updateProgram(int pmtPid, int pcrPid, int[] esPids)`: replaces the PID map for that PMT. Keeps the program's offset if `pcrPid` is unchanged.
    - `void retainPrograms(java.util.Set<Integer> pmtPids)`: forgets programs not in the PAT.
    - `List<Scheduled> process(MTSPacket packet, long nowTicks)`: rewrites in place and returns the packets to send now, in source order.
    - `record Scheduled(MTSPacket packet, long sendAtTicks)`. `long NO_WAIT = Long.MIN_VALUE`.
  - Test support:
    - `TestPackets.pcr(int pid, long pcr27)`, `pcr(int pid, long pcr27, boolean discontinuityIndicator)`, `pes(int pid, long pts, Long dts)`, `pcrWithPes(int pid, long pcr27, long pts, Long dts)`, `payload(int pid)`. Each returns an `MTSPacket` parsed from 188 bytes.
    - `TestPackets.readPcr/readPts/readDts(MTSPacket)` return `Long` or `null`.
    - `FakeOutputClock(long startNanos)`, where `sleepNanos` adds to the time; `advanceNanos(long)`.

`process` algorithm (the spec's rules, in order):

```
if packet.isSourceStart(): discontinuity()
prog = program owning packet.pid (by PCR PID or ES PID); if none: return [Scheduled(packet, NO_WAIT)]
if packet has a PCR (adaptation field pcrFlag):
    src = PCR value
    if prog anchored and (pcr discontinuity_indicator || src < prog.lastSrcPcr
                          || src - prog.lastSrcPcr > threshold
                          || src + prog.offset < nowTicks - threshold): discontinuity()
    prog.lastSrcPcr = src
    if prog not anchored:
        if sharedAnchor == null: sharedAnchor = max(nowTicks, latestSentTicks)
        prog.offset = sharedAnchor - src
    out = [held packets of prog, then packet], each rewritten, all with sendAt = src + prog.offset
    clear prog.held; return out
if prog not anchored: hold (drop oldest + warn when over maxHeldPackets); return []
rewrite(packet); return [Scheduled(packet, NO_WAIT)]

discontinuity(): every program unanchored (offset = null); sharedAnchor = null; log at info
rewrite(p): if PCR, set PCR += offset; if PesTimestamps.isPesStart(p), shift(offset / 300)
            and latestSentTicks = max(latestSentTicks, newPts*300, newDts*300)
```

- [ ] **Step 1: Write the failing tests** in `RetimerTest`. Threshold is 1 s (27_000_000 ticks), `maxHeldPackets` 8, and the program is `updateProgram(4096, 256, {256, 257})` unless stated:
  - `firstPcrAnchorsAtNow`: `process(pcr(256, 5_000_000), now=1000)` → sendAt 1000, PCR rewritten to 1000.
  - `smallGapKeepsOffset`: PCRs at source 5_000_000 then 5_000_000 + 13_500_000 (0.5 s) → second sendAt = first sendAt + 13_500_000.
  - `bigGapReanchors`: second PCR 2 s later, with now = first + 100 → second sendAt = first + 100.
  - `discontinuityIndicatorReanchors`: second PCR 0.04 s later but built with `discontinuityIndicator=true`, with now = first + 5 → second sendAt = first + 5.
  - `backwardsPcrReanchors`: second PCR earlier than the first → re-anchors at `max(now, latestSent)`.
  - `fallingBehindReanchorsAtNow` (Review Focus 1): PCRs 0.04 s apart, with `now` set 3 s after the first was sent before the second → second sendAt == now, not a time in the past.
  - `sourceStartWaitsForLatestTimestamp` (B1): send `pcrWithPes(256, 0, pts=90_000, null)` at now 0 (output PTS = 90_000 + offset/300). Then a `sourceStart` PCR at now 10 → sendAt == latest output PTS × 300.
  - `ptsAndDtsShiftWithProgramOffset`: `pes(257, 120_000, 117_000)` after anchoring → both shifted by `offset / 300`.
  - `packetsBeforeFirstPcrAreHeldThenReleasedInOrder`: `pes(257, …)`, `payload(257)`, then `pcr(256, …)` → the first two calls return empty, and the third returns three packets in source order, all with the PCR's sendAt.
  - `heldPacketsAreBoundedAndDropOldest` (Review Focus 3): 10 × `payload(257)` without a PCR, then a PCR → 8 held packets are released (the last 8) plus the PCR packet.
  - `unknownPidPassesThroughUnchanged`: `pes(600, 1000, null)` on a PID that is in no program → `NO_WAIT` and identical bytes.
  - `dedicatedPcrPidAnchorsProgram` (Review Focus 4): `updateProgram(4096, 300, {256, 257})`. A `pcr(300, …)` anchors, and later `pes(256, …)` is shifted.
  - `twoProgramsMapToSameClock`: program A source PCR 1_000_000 and program B source PCR 900_000_000, both first seen at now 0 → both PCRs are rewritten to 0.
  - `newProgramsAfterSpliceShareAnchor` (Review Focus 5): after a splice, `retainPrograms({5000})` and `updateProgram(5000, 512, {512})`. The first PCRs of the new program and of a second new program both use the same anchor.

- [ ] **Step 2: Run them and see them fail.** `mvn -B test -Dtest=RetimerTest`. Expected: compile failure.

- [ ] **Step 3: Implement `OutputClock` and `Retimer`** following the algorithm above.

- [ ] **Step 4: Run the tests.** `mvn -B test -Dtest=RetimerTest`. Expected: all 14 pass.

- [ ] **Step 5: Commit.** `git commit -m "Add Retimer and OutputClock for a global output timebase"`

---

### Task 4: Streamer uses the output clock and Retimer

**Files:**
- Modify: `src/main/java/org/taktik/mpegts/Streamer.java` (fields, `stream()`, `internalStream()`, `getPCRPid()` removed, builder)
- Test: `src/test/java/org/taktik/mpegts/StreamerTimingTest.java`

**Interfaces:**
- Consumes: `OutputClock`, `Retimer`, `Retimer.Scheduled` (Task 3).
- Produces:
  - `StreamerBuilder.setDiscontinuityThreshold(java.time.Duration threshold)`, default `Duration.ofSeconds(1)`. Converted to ticks as `threshold.toNanos() * 27 / 1000`.
  - `StreamerBuilder.setClock(OutputClock clock)`, package-private and for tests. Defaults to `OutputClock.system()`.
- `internalStream` behaviour:
  - Record `startNanos` when streaming starts.
  - Keep the PAT/PMT parsing. After each PAT call `retainPrograms`; after each PMT call `updateProgram(pid, pmt.getPcrPid(), stream PIDs)`.
  - Wrap each PSI parse in `try/catch (RuntimeException)`: log a warning and keep the previous tables.
  - For each `Scheduled`, if `sendAtTicks != NO_WAIT`, sleep until `ticksNow() >= sendAtTicks`, then call `sink.send`.
  - Delete the `firstPcr…`/`lastPcr…`/`averageSleep`/`resetState` logic.
  - `Retimer`'s `maxHeldPackets` = `bufferSize`.

- [ ] **Step 1: Write the failing tests** in `StreamerTimingTest`. Use `FakeOutputClock` and a collecting sink that records `(clock ticks at send, serialized bytes)`. Source: `ProgMTSSource` of the sample file twice, `fixContinuity=true`.
  - `pcrMatchesClockWhenSent`: for every sent packet carrying a PCR, `|PCR − ticksAtSend| <= 27` (1 µs).
  - `timestampsNeverGoBackwardsAcrossSplice`: for every PID, PTS and DTS (from `TestPackets`) never decrease.
  - `spliceWaitsForLatestTimestamp`: the first PCR at or after packet 16216 is ≥ (the maximum PTS sent before it) × 300.
  - `missingPacketsKeepTiming`: a source that skips packets 4000–4100 of a single copy. The PCRs after the gap are still within 27 ticks of the clock when sent, and their offset equals the offset before the gap (no re-anchor; the gap is well under 1 s).
  - `thresholdIsConfigurable`: with `setDiscontinuityThreshold(Duration.ofMillis(10))` and the same skipping source, the offset after the gap differs from the one before (a re-anchor happened).
  - `malformedPsiDoesNotStopStreaming` (Review Focus 2): a source whose packet 0 (PAT) has a corrupted section length. All packets are still sent and `join()` returns.

- [ ] **Step 2: Run them and see them fail.** `mvn -B test -Dtest=StreamerTimingTest`. Expected: compile failure (no `setClock`).

- [ ] **Step 3: Implement the changes to `Streamer`** as described in Interfaces.

- [ ] **Step 4: Run the tests.** `mvn -B test -Dtest='StreamerTimingTest,RetimerTest'`. Expected: all pass.

- [ ] **Step 5: Commit.** `git commit -m "Pace and retime Streamer output on a global 27 MHz clock"`

---

### Task 5: ContinuityFixer keeps only continuity counters

**Files:**
- Modify: `src/main/java/org/taktik/mpegts/sources/ContinuityFixer.java` (remove `fixPTS`, `fixPCR`, `rewritePCR`, `getTimeGap` and the PCR/PTS maps)
- Modify: `src/test/java/org/taktik/mpegts/sources/ContinuityFixerTest.java`

**Interfaces:**
- `ContinuityFixer.fixContinuity(MTSPacket)` and `nextSource()` keep their signatures.

- [ ] **Step 1: Replace the timestamp test.** In `ContinuityFixerTest`, replace `spliceShiftsDtsWithPtsAndKeepsMarkers` with `spliceLeavesTimestampsUnchanged`: every PES header's PTS and DTS in the fixed splice equal those in the unfixed splice. Keep `spliceLeavesPacketsThatDoNotStartAPesUntouched`, and widen it to all packets: only byte 3's low nibble may differ. Add `continuityCountersAreContinuousAcrossSplice`: for each PID, the counter of each payload-carrying packet = previous + 1 (mod 16).

- [ ] **Step 2: Run it and see it fail.** `mvn -B test -Dtest=ContinuityFixerTest`. Expected: `spliceLeavesTimestampsUnchanged` fails (the fixer still shifts timestamps).

- [ ] **Step 3: Remove the timestamp rewriting from `ContinuityFixer`.** Update its class Javadoc to describe what it does now.

- [ ] **Step 4: Run the tests.** `mvn -B test -Dtest='ContinuityFixerTest,StreamerTimingTest,RetimerTest,SourceStartFlagTest,PesTimestampsTest,MTSPacketTest'`. Expected: all pass.

- [ ] **Step 5: Commit.** `git commit -m "Leave timestamp rewriting to Streamer; ContinuityFixer fixes counters only"`

---

### Task 6: End-to-end check

**Files:** none changed, unless a problem is found.

- [ ] **Step 1: Run the splice diagnostic through `Streamer`.** Use a `ByteChannelSink` writing to the scratchpad, the real clock, and the `StreamerTest` source setup. Then run `ffmpeg -hide_banner -nostats -v warning -i <out>.ts -f null -`. Expected: no `timestamp discontinuity` lines and no `corrupt decoded frame` lines.

- [ ] **Step 2: Run `StreamerTest`.** `mvn -B test -Dtest=StreamerTest`. Expected: pass, with the duration of the content plus the splice gap (about 1–2 s more than the 53 s it takes today). Tell the user before it starts, so they can watch `udp://@:1234` in VLC, including across the splice.

- [ ] **Step 3: Wait for the user to confirm VLC playback,** including that audio is in sync after the splice.
