# ReDubSource: replace a stream's audio with another source's

## Intent

A new `MTSSource`, `ReDubSource`, takes two inputs. Its output is the first input with its audio
removed and the second input's audio put in its place, as if the programme had been re-dubbed. The
picture, and everything else of the first input, is unchanged.

It is a building block. It doesn't loop, pad, mix or re-encode. Anything like that is done to its
inputs with the existing sources (`ProgMTSSource`, `LoopingMTSSource`, `MTSBuffer`, …).

## Goals

- **Video input** (the first): every packet passes through unchanged, except:
  - its audio is dropped;
  - its PMTs are rewritten to list the new audio.
- **Audio input** (the second): only its audio is used. Its video, its PSI and anything else are
  dropped.
- **Programme mapping** (decided):
  - If the audio input has **one** programme, its audio goes into **every** programme of the video
    input, as a separate copy in each.
  - If it has **several**, they are matched **one to one**.
- **Ending** (decided): the output ends as soon as **either** input ends.
- **Looping** (decided): not ReDubSource's job. A loop, or a splice in a `ProgMTSSource`, on either
  input is just a jump in that input's timeline, which ReDubSource absorbs (see Timing).
- **Start:** the first audio sample plays with the first video frame. *My call, proposed and not
  objected to.*
- The output is one continuous soundtrack under the picture, whatever either input does.

## Non-goals

- Mixing the two inputs' audio, or keeping any of the video input's audio.
- Re-encoding, resampling, or changing the audio in any way but its PID, timestamps and continuity
  counters.
- An audio delay or lip-sync offset option. It can be added later; nothing here should make that
  hard.
- Matching audio to programmes by language or by anything else in the PMT.
- Working with the Streamer's `setTrimAudioAtSplices(true)` (decided). The trimmer drops audio
  that runs past the last video frame at a splice. ReDubSource sends its audio ahead of play time,
  so at every video jump the trimmer would cut the soundtrack, leaving a gap about as long as that
  lead. ReDubSource's Javadoc says to leave trimming off, and its tests and the manual test do.
  This may be revisited: making it work means ReDubSource holding audio back before a video
  jump it sees coming, or the trimmer learning to leave redubbed audio alone.
- Audio carried as private data (stream type `0x06`, e.g. AC-3 in DVB): it is not recognised as
  audio on either input. The video input's `0x06` streams pass through; the audio input's are not
  used. This matches `StreamTypes.isAudio`.

## Anti-goals

- Audio that drifts out of step with the picture over a long run, or jumps at every loop of an
  input. Within one unbroken stretch of both inputs, audio and video must keep the time relation
  they started with.
- An output a player rejects: a PMT listing a PID that never comes, two streams on one PID, a
  stream with broken continuity counters, or audio timestamps far from the programme's PCR.

## Constraints

- Lives in `org.taktik.mpegts.sources`, like the other sources. Java 25, the project's existing
  dependencies only.
- Built with a builder, as the other new sources are:
  `ReDubSource.builder().video(src).audio(src).build()`.
- When both inputs are `ResettableMTSSource`, the built source is one too. `reset()` resets both
  inputs and starts over. This is the same rule `ProgramMuxMTSSource` follows.
- `close()` closes both inputs.
- Not thread-safe, like the other sources: one thread calls it.
- Output goes on to the `Streamer`, whose Retimer re-anchors at source-start flags and checks that
  timestamps continue. ReDubSource's output must look like one ordinary programme set to it.

## Approaches

Three were considered.

1. **A self-contained `ReDubSource`: chosen.** It does its own work:
   - reads both inputs' PSI;
   - strips and replaces the audio;
   - re-stamps the audio onto the video's timeline, re-basing at jumps on either side;
   - interleaves the two inputs by elapsed time.

   It reuses `PsiPackets`, `SectionAssembler` and `PMTSection`, and follows
   `ProgramMuxMTSSource`'s patterns.
2. **Generalise `ProgramMuxMTSSource`** to take streams, not whole programmes, from its inputs.
   Rejected: that class only maps whole programmes and never touches timestamps. Bending it to do
   both would complicate working code for little gain.
3. **Leave the timing to the Streamer's Retimer**, by giving the audio its own clock. Rejected: a
   programme has exactly one PCR, so its audio can't run on a separate clock. The audio has to be
   on the video's timeline before the Streamer sees it.

## Design

### Programmes

- The video input's **PAT is passed through unchanged**. Its programmes are the output's
  programmes, in PAT order. Programme number 0 (the network PID) is not a programme.
- **Matching** is by position in each input's PAT, not by programme number. Real streams number
  programmes differently: this project's media uses 101–104, its HLS content 1–4.
  - With one audio programme, every video programme gets it.
  - With several, video programme *i* gets audio programme *i*.
  - A video programme left without a partner gets **no audio**, and a warning is logged once.
  - Audio programmes left without a partner are ignored, and also warned about once.
- **A programme's audio is all of its audio streams**, in PMT order (`StreamTypes.isAudio`). An
  audio programme with English and French brings both. A video programme's audio streams are all
  removed, however many there were.

### PIDs and PMTs

- **Audio streams are identified by position**, not by PID. *My call*, because it keeps the
  soundtrack continuous: the *j*-th audio stream of an audio programme keeps its output PID,
  continuity counters and timeline when the audio input's PMT changes, for example when a
  `ProgMTSSource` on the audio side splices to a file with different PIDs.
  - If the number of audio streams grows, the new ones get new PIDs and are added to the PMT.
  - If it shrinks, the missing ones are removed from the PMT.
  - Either change bumps the version.

- **The new audio PIDs** are allocated by ReDubSource and must not clash with any PID the video
  input uses: its PAT, PMT PIDs, every stream in its PMTs, and its PCR PIDs.
  - A PID stays the same for the life of the source, as long as no clash appears.
  - If a later video PMT starts using a PID that ReDubSource allocated, ReDubSource moves its audio
    to a free PID, rewrites the PMT, and logs it.
  - The allocation scheme is the builder's call.
- **Each video PMT is rewritten**, whenever the video input sends it:
  - its audio streams are removed;
  - the matched programme's audio streams are added, with their stream types and descriptors
    (language, AAC descriptors and so on) copied from the audio input's PMT, on their new PIDs.
- **Version numbers:** a rewritten PMT keeps a version number of its own per PMT PID, increased
  each time its content changes. Content changes when the video PMT changes, the audio PMT changes,
  or the PIDs move. The CRC is recomputed (`PsiPackets`).
- **Continuity counters:** rewritten PMTs and every copied audio packet get continuity counters
  that run on per output PID. A programme's own copy of a shared audio stream counts on its own.
- **PCR on an audio PID.** If a video programme's PCR is carried on one of its audio PIDs, removing
  that audio would remove the programme's clock. ReDubSource must then keep sending that PID's PCRs
  on packets with no payload: adaptation field only. The PMT keeps that PCR PID, which now lists no
  stream.
- **Audio packets that carried the audio input's own PCR** must not carry it into the output, where
  it would be a second clock on a PID that isn't the programme's PCR PID. How to drop it, keeping
  the packet a valid 188 bytes, is the builder's call.

### Timing

This is the heart of it.

- **Elapsed time.** ReDubSource keeps one elapsed-time line for the output, in 27 MHz ticks,
  starting at 0. It is advanced by the video input's PCRs.
- **The video timeline.** Each video programme's clock (its PCR PID) maps onto elapsed time by an
  offset. It is fixed while the video's timeline is unbroken, and re-based at each jump so that
  elapsed time carries on.
- **A jump** is recognised the way the Retimer recognises one:
  - a packet marked as a source start;
  - a PCR with its discontinuity indicator set;
  - a PCR that goes backwards;
  - a PCR that leaps forward by more than a threshold (1 s, the Streamer's default).
- **The audio timeline.** Each audio programme's clock (its PCR PID) maps onto elapsed time the
  same way, by an offset of its own. *My call:* there is one offset per audio programme, not one
  for the whole audio input, because a multi-programme input can carry its programmes on separate
  clocks, as `two_programs_h264_aac.ts` does. It is re-based at that clock's own jumps, so that the
  programme's elapsed time carries on from the end of the last audio played.
  - "The end" is the last PES's timestamp plus its duration. For ADTS, count its frames, as the
    Retimer now does. Otherwise use the smallest step between PES.
- **At the start**, each audio programme's offset is chosen so that its first audio PES's PTS
  maps to the elapsed time of the first video frame of the video programme it is matched to: its
  PTS or DTS, whichever is earlier.
  - *My call:* when one audio programme is copied into every video programme, it is aligned once,
    to the earliest first frame among them. It then has one offset, shared by every copy.
  - The video programmes of one input share one elapsed-time line, so their relative timing, and
    each copy's sync with its picture, is kept as the video input had it.
- **Output timestamps.** Each copied audio PES's PTS (and DTS, if present) is set to its elapsed
  time mapped through **the receiving programme's current video offset**. So audio sent after a
  video jump is stamped in the video's new timebase, and continues the soundtrack.
- **The video input's source-start flags pass through** on its packets, so the Streamer re-anchors
  where the picture jumps. The audio input's flags are **not** passed on: its jumps are absorbed.
- **Interleaving.** The next output packet comes from whichever input's elapsed "due time" is
  earlier. The due time is that input's latest PCR, counting a packet held ahead, mapped to elapsed
  time, as `ProgramMuxMTSSource.Input.due()` does. Ties go to the video input.
  - Audio is therefore sent about as far ahead of its play time as it was in the audio input, which
    keeps decoder buffers sane.
- **Before both inputs are ready**, nothing is sent: until the video input's PAT, its PMTs, and its
  first PCR, and the audio input's PAT, PMTs and first PCR, have been read.
  - Packets read ahead while waiting are kept, up to a bound (the builder's call). Beyond it, they
    are dropped with a warning.
  - Video packets before the first PCR are sent once it's known.
  - Audio packets before the audio input's first PCR are dropped: their time can't be known.

### Ending, reset, errors

- **Ending:** `nextPacket()` returns null once either input has returned null. The other input is
  not drained. Packets already queued may be sent first; whether to do so is the builder's call,
  but nothing new is read.
- **Errors:** an exception from an input propagates from `nextPacket()`, as from any source.
- **Reset:** see Constraints.

## Testing

- **Unit tests on synthetic streams** (`TestPackets`), one behaviour each:
  - audio stripped from the video input;
  - one audio programme duplicated into each of N video programmes, each copy with its own PIDs
    and continuity counters;
  - N-to-N matching by PAT position;
  - unmatched programmes warned about;
  - rewritten PMTs, with descriptors copied and a valid CRC;
  - version bumps;
  - a PCR on a stripped audio PID kept;
  - the audio input's PCR not copied;
  - start alignment;
  - audio continuing across a video jump, in the new timebase;
  - an audio input jump absorbed;
  - interleaving by due time;
  - ending when either input ends;
  - reset.
- **Integration:** `two_programs_h264_aac.ts` (two programmes) and the single-programme
  `file_example_MP4_480_1_5MG.ts` (both in `src/test/resources`) redubbed one into the other in both
  directions, through the `Streamer`.
  - Check every audio PTS stays within a sane distance of its programme's PCR.
  - Check timestamps never go backwards per PID.
  - Check continuity counters run unbroken.
- **Manual (opt-in, like the media experiments):** a ReDub of the looping cdtv clip over a long
  audio file, to UDP and HLS, watched in VLC.

## Left to the builder

- The PID allocation scheme.
- The read-ahead bound before both inputs are ready.
- How to drop the audio input's PCR from a copied packet.
- Whether to send already-queued packets at the end.
- Class layout: e.g. a package-private helper per input, or a timeline class shared by both. The
  code should be split where it helps testing.
