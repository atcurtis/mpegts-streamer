# ReDubSource Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An `MTSSource` that passes a video input through with its audio replaced by a second
input's audio, re-timed onto the video's timeline.

**Architecture:** Three package-private helpers, each tested on its own:
- a per-clock timeline (`ReDubClock`);
- PMT rewriting with audio PID allocation (`ReDubPmts`);
- packet rewriting (`ReDubPackets`).

`ReDubSource` reads both inputs' PSI, matches programmes, and interleaves the two inputs by elapsed
time. The ADTS frame counter moves out of `Retimer` so both can use it.

**Tech Stack:** Java 25, JUnit 5, Maven; the project's own TS classes (`MTSPacket`, `PATSection`,
`PMTSection`, `SectionAssembler`, `PsiPackets`, `PesTimestamps`, `StreamTypes`).

**Spec:** `docs/superpowers/specs/2026-12-06-redub-source-design.md`

## Global Constraints

- Package `org.taktik.mpegts.sources`; public API is only `ReDubSource` and its `Builder`.
- Built with `ReDubSource.builder().video(src).audio(src).build()`.
- A `ResettableMTSSource` when both inputs are. `reset()` resets both and starts over.
- `close()` closes both inputs.
- Not thread-safe: one thread calls it.
- Output ends (`nextPacket()` returns null) as soon as either input returns null.
- Audio is `StreamTypes.isAudio(type)`; stream type `0x06` is never audio.
- Programmes are matched by PAT position:
  - one audio programme goes to every video programme;
  - otherwise *i* goes to *i*;
  - unmatched programmes are warned about once.
- Video packets pass through unchanged except for:
  - audio removed;
  - PMTs rewritten;
  - PCRs kept on a removed audio PID.
- The video input's source-start flags pass through; the audio input's are never passed on.
- Jump threshold: 1 s (27,000,000 ticks), as the Streamer's default.
- Trimming (`Streamer.setTrimAudioAtSplices(true)`) is not supported. ReDubSource's Javadoc says
  so, and no test turns it on.
- Commits end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Full-suite command, about 3 minutes, so run it in the background:
  `mvn -B test -Dtest='!Streamer2Test' -Dsurefire.failIfNoSpecifiedTests=false`.
- Single tests: `mvn -B test -Dtest=<Class>`. Don't pipe through `-q` and a grep: a compile error
  then reads as a pass.

## Decisions this plan makes (the spec left them to the builder)

- **Audio PIDs** are allocated upward from `0x1E00`, skipping any PID the video input uses. Keyed
  by (video programme position, audio stream position), and stable unless a clash appears.
- **Read-ahead before both inputs are ready:** at most 65,536 packets held per input. Beyond that,
  the oldest is dropped, with one warning per input.
- **The audio input's PCR on a copied packet** is removed by rebuilding the adaptation field:
  - the same length;
  - the PCR flag cleared;
  - later optional fields kept in order;
  - the freed bytes as `0xFF` stuffing.
- **At the end**, nothing queued is sent: `nextPacket()` returns null at once.
- **PMT version:** each output PMT PID has its own version number, starting at 0, increased mod 32
  whenever the rewritten section's bytes change.
- **Elapsed origin:** a video clock's first PCR maps to the current elapsed time. That is the
  latest elapsed of any anchored video clock, or 0 for the first.
- **A video jump** *(revised in the final fix wave; the first rule, "that clock's last PCR
  elapsed time plus its last PCR interval", re-based each clock on its own and let the programmes
  of a multi-programme video drift apart at every loop)*: the video input's programmes stay on one
  elapsed-time line, as the spec requires.
  - The first of the input's clocks to re-base opens the jump: its new PCR maps to the latest PCR
    elapsed time of any video clock plus that clock's last PCR interval (at least 1 tick).
  - Every other clock anchored when the jump opened, and any new clock while it is under way, maps
    its first PCR after the jump to the elapsed time current when that PCR comes (as at the start).
  - The line then moves on as one, if need be, so that each programme's first frame after the jump
    (by the earlier of PTS and DTS) comes no earlier than its last frame before it (by the later)
    plus its smallest decode step: the Streamer's Retimer's rule, so it adds no gap.
  - Audio waits until every receiving clock has re-based and every programme's first frame has
    been read, or the line has run on 1 s past the jump.
- **An audio jump:** the clock is re-anchored at the programme's next audio PES, so that its PTS
  maps to the end of the last audio sent for that programme. The end is the largest
  PTS + duration over its streams, the duration being ADTS frames or, failing that, the smallest
  PES step. Its packets are held until that PES arrives.

## Review Focus

1. **PTS wrap.** A shifted PTS or DTS past 2^33 must wrap (mask to 33 bits), not overflow into the
   marker bits. Test in Task 3.
2. **Shared copies.** When one audio packet is copied into several programmes, changing one copy
   (PID, CC, PTS) must not change another or the input's packet. Test in Task 3.
3. **The video input's PAT changing mid-stream** (a splice to a file with fewer programmes) must
   re-match programmes and drop PIDs no longer listed. Test in Task 6.
4. **An audio programme with two audio streams of different PES cadence:** the re-base after an
   audio jump follows the later-ending stream. Test in Task 5.
5. **An audio input that never sends audio** must not grow memory without bound while ReDubSource
   waits. Test in Task 4 (the hold limit).

---

### Task 1: Move the ADTS frame counter out of Retimer

**Files:**
- Create: `src/main/java/org/taktik/mpegts/AdtsCounter.java`
- Modify: `src/main/java/org/taktik/mpegts/Retimer.java` (the private `AdtsCounter` class and
  `countAdts`)
- Test: `src/test/java/org/taktik/mpegts/AdtsCounterTest.java`

**Interfaces:**
- Produces:
  ```java
  public final class AdtsCounter {
      /** A counter for the PES this packet starts, or null if its payload isn't ADTS. */
      public static AdtsCounter forPesStart(MTSPacket pesStart);
      /** Takes the next packet of the same PES; false if a frame header is malformed. */
      public boolean accept(MTSPacket continuation);
      /** Duration of the frames counted so far, 27 MHz ticks (samples × 27e6 / rate). */
      public long ticks();
  }
  ```

- [ ] **Step 1: Write the failing tests** in `AdtsCounterTest`. Move `RetimerTest.adtsPes` and
  `aacTicks` into `TestPackets` as `public static List<MTSPacket> adtsPes(int pid, long pts, int frames, int frameBytes)`
  and `public static long aacTicks(int frames)`, and make `RetimerTest` use them.
  - `countsFramesAcrossPackets`: `adtsPes(0x101, 90_000, 5, 167)`; feed the first packet to
    `forPesStart` and the rest to `accept`. Assert `ticks() == aacTicks(5)`.
  - `notAdtsIsNull`: `forPesStart(TestPackets.pes(0x101, 90_000, null))` is null.
  - `malformedHeaderIsRefused`: in the second packet of a 167-byte-frame PES, corrupt the sync
    byte of the straddling header. `accept` returns false.
- [ ] **Step 2: Run** `mvn -B test -Dtest=AdtsCounterTest`. Expected: compile failure, no
  `AdtsCounter`.
- [ ] **Step 3: Implement `AdtsCounter`** by moving the Retimer's private class and the header
  parsing in `countAdts`. The Retimer keeps its `adtsByPid` / `lastAdtsPtsByPid` bookkeeping and
  calls the new class.
- [ ] **Step 4: Run** `mvn -B test -Dtest='AdtsCounterTest,RetimerTest'`. Expected: all pass,
  `BUILD SUCCESS`.
- [ ] **Step 5: Commit:** "Move the ADTS frame counter out of the Retimer".

### Task 2: ReDubClock, one clock's map onto elapsed time

**Files:**
- Create: `src/main/java/org/taktik/mpegts/sources/ReDubClock.java`
- Test: `src/test/java/org/taktik/mpegts/sources/ReDubClockTest.java`

**Interfaces:**
- Produces:
  ```java
  final class ReDubClock {
      static final long JUMP_TICKS = 27_000_000L;
      enum Pcr { FIRST, CONTINUES, JUMP }
      /** Records a PCR (27 MHz) and says what it is; flagged = source start or discontinuity_indicator. */
      Pcr observe(long pcr27, boolean flagged);
      boolean anchored();
      void anchor(long source27, long elapsed27);   // offset = elapsed - source
      void unanchor();
      long toElapsed(long source27);                // requires anchored()
      long toSource(long elapsed27);
      /** Elapsed time of the latest PCR observed while anchored, or Long.MIN_VALUE. */
      long latestElapsed();
      /** The last interval between two PCRs observed without a jump, or 1 if none yet. */
      long lastInterval();
      void reset();
  }
  ```

- [ ] **Step 1: Write the failing tests**, one behaviour each:
  - `firstPcrIsFirst`
  - `steadyPcrsContinue`: 0, 2.7M, 5.4M → CONTINUES; `lastInterval() == 2_700_000`.
  - `backwardsIsAJump`
  - `leapOverASecondIsAJump`: +27,000,001 → JUMP; +27,000,000 → CONTINUES.
  - `flaggedIsAJump`
  - `mapsBothWays`: `anchor(1000, 50)`; `toElapsed(1100) == 150`, `toSource(150) == 1100`.
  - `latestElapsedFollowsPcrs`
  - `resetForgetsEverything`
- [ ] **Step 2: Run** `mvn -B test -Dtest=ReDubClockTest`. Expected: compile failure.
- [ ] **Step 3: Implement `ReDubClock`.** It only observes and maps. Anchoring decisions belong to
  `ReDubSource`.
- [ ] **Step 4: Run** the same command. Expected: pass.
- [ ] **Step 5: Commit:** "Add ReDubClock: one clock's map onto elapsed time".

### Task 3: ReDubPmts and ReDubPackets, the table and packet rewriting

**Files:**
- Create: `src/main/java/org/taktik/mpegts/sources/ReDubPmts.java`
- Create: `src/main/java/org/taktik/mpegts/sources/ReDubPackets.java`
- Test: `src/test/java/org/taktik/mpegts/sources/ReDubPmtsTest.java`
- Test: `src/test/java/org/taktik/mpegts/sources/ReDubPacketsTest.java`

**Interfaces:**
- Produces:
  ```java
  final class ReDubPmts {
      static final int FIRST_AUDIO_PID = 0x1E00;
      /** The audio streams of a PMT, in order (StreamTypes.isAudio). */
      static List<PMTSection.PMTStream> audioStreams(PMTSection pmt);
      /** Output PID for audio stream j of video programme i; stable, never in {@code used}. Reallocates (and logs) on a clash. */
      int audioPid(int programIndex, int streamIndex, BitSet used);
      /**
       * The rewritten PMT section (CRC included) for {@code pmtPid}: the video PMT's own audio
       * removed, {@code audio} added on {@code audioPids} with types and descriptors as given.
       * Version: per pmtPid, from 0, +1 mod 32 when the bytes change.
       */
      byte[] rewrite(int pmtPid, PMTSection video, List<PMTSection.PMTStream> audio, List<Integer> audioPids);
      void reset();
  }
  final class ReDubPackets {
      /** A new packet: a copy of an audio packet on {@code pid} with continuity counter {@code cc},
       *  PTS/DTS shifted by {@code shift90k} (mod 2^33), its PCR removed, not a source start. */
      static MTSPacket audioCopy(MTSPacket in, int pid, int cc, long shift90k);
      /** An adaptation-field-only packet carrying {@code in}'s PCR (and discontinuity_indicator), same PID, continuity counter {@code cc}. */
      static MTSPacket pcrOnly(MTSPacket in, int cc);
  }
  ```

- [ ] **Step 1: Write the failing tests.**
  - `ReDubPmtsTest`:
    - `audioStreamsKeepsOnlyAudio`: parse `TestPackets.pmtSection(1, 0x100, 0x101, 0)`; one
      stream, PID 0x101, type 0x0F.
    - `rewriteSwapsTheAudio`:
      - the video PMT is `pmtSection(1, 0x100, 0x101, 0)`;
      - the audio is two streams of type 0x0F, one with an ISO-639 descriptor (tag 0x0A,
        `"eng"` + 0) and one without;
      - the PIDs are `[0x1E00, 0x1E01]`.

      Parsed back: programme 1, PCR PID 0x100, streams `[0x100 type 0x1B, 0x1E00 0x0F + descriptor, 0x1E01 0x0F]`,
      CRC valid (`PMTSection.parse` succeeds), version 0.
    - `versionRisesOnlyWhenTheBytesChange`: the same inputs twice gives version 0 both times;
      changing the audio PIDs gives 1; 31 more changes wrap to 0.
    - `audioPidsAreStableAndAvoidUsed`:
      - (0,0) gives 0x1E00 and (0,1) gives 0x1E01;
      - the same calls again return the same PIDs;
      - with `used` containing 0x1E00, (0,0) moves to the next free PID and (0,1) keeps 0x1E01.
  - `ReDubPacketsTest`:
    - `audioCopyRewritesPidCcAndTimestamps`: from `pes(0x101, 90_000, 89_000L)`, `shift90k = 9_000`,
      pid 0x1E00, cc 5. PID 0x1E00, CC 5, PTS 99,000, DTS 98,000. The input packet's bytes are
      unchanged.
    - `audioCopyWrapsAt33Bits` (Review Focus 1): PTS `(1L << 33) - 100`, shift 200 gives PTS 100.
    - `audioCopyRemovesThePcr`: from `pcrWithPes(0x101, 27_000_000, 90_000, null)`.
      - The copy has no PCR flag.
      - Its adaptation field length is unchanged.
      - The PES still parses with PTS + shift.
      - `TestPackets.readPcr` is null.
    - `audioCopyIsNeverASourceStart`
    - `copiesAreIndependent` (Review Focus 2): two copies of one packet with different
      PIDs/CC/shift. Each has its own values, and the input is unchanged.
    - `pcrOnlyCarriesThePcr`: from `pcrWithPes(0x101, 27_000_000, 90_000, null)` with the
      discontinuity indicator set, cc 3.
      - adaptation_field_control is 2;
      - the PCR is 27,000,000;
      - the discontinuity indicator is set;
      - the PID is 0x101;
      - the CC is 3;
      - there is no payload.
- [ ] **Step 2: Run** `mvn -B test -Dtest='ReDubPmtsTest,ReDubPacketsTest'`. Expected: compile
  failure.
- [ ] **Step 3: Implement both classes.** `rewrite` builds with `PsiPackets.pmtSection`; the
  program descriptors, PCR PID and non-audio streams are kept in order, with the audio appended
  after them. `audioCopy` works on a byte copy. Timestamps go through `PesTimestamps.read` /
  `write` with the shift masked to `(1L << 33) - 1`.
- [ ] **Step 4: Run** the same command. Expected: pass.
- [ ] **Step 5: Commit:** "Add ReDub's PMT and packet rewriting".

### Task 4: ReDubSource, the core

**Files:**
- Create: `src/main/java/org/taktik/mpegts/sources/ReDubSource.java`
- Create: `src/test/java/org/taktik/mpegts/sources/ReDubStreams.java` (test fixture)
- Test: `src/test/java/org/taktik/mpegts/sources/ReDubSourceTest.java`

**Interfaces:**
- Consumes: `ReDubClock`, `ReDubPmts`, `ReDubPackets` (Tasks 2–3); `AdtsCounter` (Task 1).
- Produces:
  ```java
  public class ReDubSource implements MTSSource {
      public static Builder builder();
      public static final class Builder {
          public Builder video(MTSSource source);
          public Builder audio(MTSSource source);
          /** A ResettableMTSSource when both inputs are. */
          public ReDubSource build();
      }
      static final int MAX_HELD = 65_536;
  }
  ```
  The test fixture (package-private), `ReDubStreams`:
  - `static ResettableMTSSource video(int programmes, int frames)`: PAT, then PMTs from
    `TestPackets.pmtSection(i+1, 0x100+2i, 0x101+2i, 0)` on PMT PID 0x1000+i. Then, per 40 ms
    frame:
    - a `pcrWithPes` on the video PID, PCR = frame × 1,080,000 and PTS = PCR/300 + 63,000
      (0.7 s lead);
    - an audio `pes` on 0x101+2i with the same PTS.
  - `static ResettableMTSSource audio(int programmes, int frames, long firstPcr27)`: the same
    layout, with the audio as `TestPackets.adtsPes(..., 8 frames, 167)` every 8 × 1024 samples,
    and its own PCR base.
  - `static ResettableMTSSource of(List<MTSPacket> packets)`: a list source whose reset
    restarts it.

- [ ] **Step 1: Write the failing tests** in `ReDubSourceTest`, with `video(2, 50)` and
  `audio(1, 50, 900_000_000L)` unless stated otherwise:
  - `videoAudioIsRemoved`: no output packet is on 0x101 or 0x103.
  - `videoPacketsAreUnchanged`: every output packet on 0x100, 0x102 and 0x11 is byte-identical to
    the input's, in the same order.
  - `patPassesThrough`
  - `oneAudioProgrammeGoesToEvery`:
    - each output PMT (0x1000, 0x1001) lists its video and one 0x0F stream;
    - the audio PIDs differ between the PMTs;
    - packets on each audio PID carry the audio input's ES bytes, apart from the header fields
      rewritten;
    - each audio PID's CCs run 0,1,2… unbroken.
  - `programmesMatchByPosition`: `audio(2, 50, …)`. Programme *i*'s audio PID carries audio input
    programme *i*'s payloads.
  - `unmatchedProgrammesWarnOnce`:
    - `video(3, 50)` with `audio(2, 50, …)` gives one warning naming the third programme, whose
      PMT has no audio;
    - `video(1, 50)` with `audio(2, …)` gives one warning about the unused audio programme.
  - `firstAudioLinesUpWithTheFirstFrame`: the first output audio PTS equals the first output
    video PTS of the same programme (the fixture's 0.7 s lead on both sides).
  - `audioIsInterleavedByDueTime`: across the output, no audio packet appears more than 100 ms of
    elapsed time (by its input's PCR) before the video packet it follows.
  - `endsWhenEitherInputEnds`:
    - `video(1, 10)` with `audio(1, 100, …)` ends after video frame 10;
    - `video(1, 100)` with `audio(1, 10, …)` ends when the audio does, and returns null after.
  - `resettableOnlyWhenBothAre`, `resetStartsOver`: reset gives the same output again.
  - `closeClosesBoth`
  - `holdIsBounded` (Review Focus 5): the audio input is a PAT and PMT, then 200,000 null packets
    (PID 0x1FFF), then its first PCR. The source must not hold more than `MAX_HELD` per input
    (check via a package-private `int held()`). It logs one warning per input and still produces
    output once ready.
- [ ] **Step 2: Run** `mvn -B test -Dtest=ReDubSourceTest`. Expected: compile failure.
- [ ] **Step 3: Implement `ReDubSource`.** Per input:
  - a `SectionAssembler` for the PAT and PMTs;
  - a `ReDubClock` per PCR PID;
  - one packet held ahead.

  Choosing the next packet works like `ProgramMuxMTSSource`'s `choose()`, with the due time being
  the input's latest PCR elapsed, counting the packet held ahead. Ties go to video.

  Video packets:
  - audio PIDs are dropped;
  - PMT packets are replaced by the `ReDubPmts.rewrite` section's packets (`PsiPackets.packets`,
    each PMT PID's CC running on);
  - everything else passes through.

  Audio packets:
  - those of matched programmes' audio streams become `ReDubPackets.audioCopy` per receiving
    programme, with `shift90k = (videoClock.toSource(audioClock.toElapsed(x)) - x) / 300` for that
    pair;
  - everything else is dropped.

  Hold, with the limit, until both inputs are ready (see the spec).
- [ ] **Step 4: Run** the same command. Expected: pass.
- [ ] **Step 5: Run** the full suite in the background. Expected: 0 failures.
- [ ] **Step 6: Commit:** "Add ReDubSource: replace a stream's audio with another source's".

### Task 5: Jumps on either input

**Files:**
- Modify: `src/main/java/org/taktik/mpegts/sources/ReDubSource.java`
- Test: `src/test/java/org/taktik/mpegts/sources/ReDubSourceTest.java`

**Interfaces:**
- Consumes: Task 4's `ReDubSource`, `ReDubStreams`; `ReDubClock.Pcr`.

- [ ] **Step 1: Write the failing tests:**
  - `videoSourceStartPassesThrough`: the video input is a `ProgMTSSource` of `video(1, 20)` with
    `.loops(2)`. Exactly one output packet is marked as a source start, and it's a video-input
    packet.
  - `audioCarriesOnAcrossAVideoJump`: the same looped video.
    - After the source start, output audio PTSs are in the video's new timebase: within 1 s of the
      programme's next PCR.
    - The elapsed-time gap between the last audio before the jump and the first after it equals
      one audio PES duration ± 1 tick.
  - `audioJumpIsAbsorbed`: the audio input is `audio(1, 20, …)` looped twice.
    - No output packet from it is a source start.
    - Output audio PTS keeps rising by one PES duration across the loop.
  - `rebaseFollowsTheLaterEndingStream` (Review Focus 4): the audio programme has two audio
    streams, one with 8-frame and one with 5-frame PES. Looped, the first PTS after the jump on
    both is the later of the two streams' ends.
- [ ] **Step 2: Run** `mvn -B test -Dtest=ReDubSourceTest`. Expected: the four new tests fail.
- [ ] **Step 3: Implement**, as the "Decisions" section says:
  - video jump: re-anchor as the "Decisions" section says (one line per input), and pass the flag on
    (moving it to the next sent video packet if its own packet is dropped);
  - audio jump: unanchor, hold that programme's audio until its next PES, then anchor so its PTS
    maps to the programme's audio end;
  - track the audio end per programme from `AdtsCounter` or the smallest PES step.
- [ ] **Step 4: Run** the same command. Expected: pass.
- [ ] **Step 5: Commit:** "ReDubSource: absorb jumps on either input".

### Task 6: Table changes, and PCR on a removed audio PID

**Files:**
- Modify: `src/main/java/org/taktik/mpegts/sources/ReDubSource.java`
- Test: `src/test/java/org/taktik/mpegts/sources/ReDubSourceTest.java`

- [ ] **Step 1: Write the failing tests:**
  - `pcrOnARemovedAudioPidIsKept`:
    - the video input's PMT puts its PCR on its audio PID (build the section with
      `PsiPackets.pmtSection`, PCR PID 0x101);
    - the output has `pcrOnly` packets on 0x101 with the input's PCR values and no payload;
    - the rewritten PMT keeps PCR PID 0x101 and lists no stream on 0x101.
  - `audioPmtChangeKeepsPidsByPosition`: the audio input splices (via `ProgMTSSource`) to a copy
    with audio on 0x1A1 instead of 0x101. The output audio PID stays the same, and its CCs run on
    unbroken.
  - `extraAudioStreamIsAddedAndVersionBumps`: after the splice, the audio PMT has two audio
    streams. The output PMT gains a second audio PID, and its version is 1. A third splice back to
    one stream removes it again, and the version is 2.
  - `videoPidClashMovesTheAudio`: a video PMT that starts using 0x1E00 moves ReDub's audio to
    another PID, with one log line and the PMT version bumped.
  - `videoPatChangeRematches` (Review Focus 3): the video input splices from `video(2, …)` to
    `video(1, …)`. After the new PAT, only programme 1 gets audio, and no packets appear on
    programme 2's old audio PID.
- [ ] **Step 2: Run** `mvn -B test -Dtest=ReDubSourceTest`. Expected: the new tests fail.
- [ ] **Step 3: Implement**: re-match on every PAT; re-rewrite PMTs when either side's PMT or a
  PID changes; collect `used` PIDs from the video's PAT and PMTs for `ReDubPmts.audioPid`.
- [ ] **Step 4: Run** the same command. Expected: pass.
- [ ] **Step 5: Run** the full suite in the background. Expected: 0 failures.
- [ ] **Step 6: Commit:** "ReDubSource: follow table changes; keep PCRs on removed audio".

### Task 7: Through the Streamer, docs, and a manual experiment

**Files:**
- Test: `src/test/java/org/taktik/mpegts/ReDubStreamerTest.java` (in `org.taktik.mpegts`, for `FakeOutputClock`)
- Create: `src/test/java/org/taktik/mpegts/ReDubExperimentTest.java`
- Modify: `src/main/java/org/taktik/mpegts/sources/ReDubSource.java` (class Javadoc)
- Modify: `src/main/java/org/taktik/mpegts/sources/MTSSources.java`, adding
  `public static ReDubSource reDub(MTSSource video, MTSSource audio)`

- [ ] **Step 1: Write the failing tests** in `ReDubStreamerTest`. Each runs through `Streamer`
  with a `FakeOutputClock`. Two cases:
  - video `two_programs_h264_aac.ts` with audio `file_example_MP4_480_1_5MG.ts` (1 → 2);
  - the reverse (2 → 1, one programme left unmatched).

  Assert, per output audio PID:
  - every PTS is within 2 s of the programme's latest PCR (both after Streamer re-timing);
  - PTS never goes backwards;
  - CCs are unbroken;
  - the PMT lists every PID that carries packets.

  Also `mtsSourcesReDub`: `MTSSources.reDub(v, a)` builds the same as the builder.
- [ ] **Step 2: Run** `mvn -B test -Dtest=ReDubStreamerTest`. Expected: fails (no `reDub`).
- [ ] **Step 3: Add `MTSSources.reDub`, and write the class Javadoc:**
  - what is kept and replaced;
  - the programme matching;
  - start alignment;
  - that jumps are absorbed;
  - that it ends when either input does;
  - **"Don't use with `Streamer.setTrimAudioAtSplices(true)`: the trimmer would cut the redubbed
    audio at every video jump."**
- [ ] **Step 4: Run** the same command. Expected: pass.
- [ ] **Step 5: Add `ReDubExperimentTest`**, opt-in with `@EnabledIfSystemProperty(named = MediaExperiments.ENABLE, matches = "true")`:
  - video: `cdtv.ts` looped from memory (`ProgMTSSource` `mark`/`loop`);
  - audio: `countdown3.ts`;
  - `MediaExperiments.sinks(Duration.ofSeconds(1), 5)` and `run(...)`, with
    `setBufferSize(MediaExperiments.LOOK_AHEAD_PACKETS)` and no trimming.

  Check it skips: `mvn -B test -Dtest=ReDubExperimentTest` reports 1 skipped.
- [ ] **Step 6: Run** the full suite in the background. Expected: 0 failures.
- [ ] **Step 7: Commit:** "Run ReDubSource through the Streamer; add MTSSources.reDub and an
  opt-in experiment".
