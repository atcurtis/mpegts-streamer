package org.taktik.mpegts.sources;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.google.common.base.Preconditions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.AdtsCounter;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PATSection;
import org.taktik.mpegts.PMTSection;
import org.taktik.mpegts.PROGSection;
import org.taktik.mpegts.PesTimestamps;
import org.taktik.mpegts.PsiPackets;
import org.taktik.mpegts.SectionAssembler;
import org.taktik.mpegts.StreamTypes;

/**
 * Re-dubs a stream: the first (video) input with its audio removed, and the second (audio) input's
 * audio put in its place, re-stamped onto the video's timeline.
 *
 * <p>Every packet of the video input passes through unchanged, in order, except its audio, which is
 * dropped, and its PMTs, which are rewritten to list the new audio on PIDs of ReDubSource's own
 * (from {@link ReDubPmts#FIRST_AUDIO_PID}). Of the audio input only the audio is used.
 *
 * <p>Programmes are matched by their position in each input's PAT: with one audio programme, every
 * video programme gets a copy of its audio; with several, video programme <i>i</i> gets audio
 * programme <i>i</i>. Programmes left without a partner are warned about once.
 *
 * <p>The audio is aligned so that its first PES plays with the first video frame of its programme,
 * and is sent interleaved with the video by elapsed time, as far ahead of its play time as the audio
 * input had it. Nothing is sent until both inputs' tables, first PCRs, first frames and first audio
 * have been read; up to {@link #MAX_HELD} packets per input are held meanwhile, the oldest dropped
 * beyond that. The output ends as soon as either input ends.
 *
 * <p>Jumps on either input (a source start, a PCR discontinuity_indicator, or a PCR that goes back
 * or leaps forward more than {@link ReDubClock#JUMP_TICKS}) are absorbed. At a video jump the video's
 * programmes stay on one elapsed-time line: the first of its clocks to re-base carries the line on one
 * PCR interval after the latest PCR of any, and the others join it where it is when their own PCR
 * comes. The line then moves on further if need be, so that each programme's first frame after the
 * jump comes at least one frame step after its last frame before it (by the later of PTS and DTS),
 * as the Streamer's Retimer requires: it then has no cause to push the picture, or the audio with it.
 * The video's source-start flags pass through. No audio goes out from the jump until the packet that
 * marks it has, nor until every receiving programme's clock has re-based and every programme's first
 * frame has been read (or the line has run on a second without them). At an audio jump the
 * programme's audio is held until its next PES, which then plays at the end of the audio sent before
 * the jump; the audio input's source-start flags are not passed on. An audio packet whose adaptation
 * field is malformed is dropped, with the rest of its PES.
 *
 * <p>Table changes on either input are followed. Every PAT re-matches the programmes by position; a
 * video programme the PAT drops gets no more audio. The audio streams of a programme are identified by
 * position: the <i>j</i>-th keeps its output PID, continuity counters and timeline when the audio
 * input's PMT changes; streams added get new PIDs, streams gone leave the PMT, and the rewritten PMT
 * is sent again, its version bumped. An audio PID that the video input starts using is moved to a
 * free one. Each video packet goes by the video's tables as of itself. A programme PCR carried on a
 * removed video audio PID is kept, on packets with an adaptation field only.
 *
 * <p>Don't use with {@code Streamer.setTrimAudioAtSplices(true)}: the trimmer would cut the redubbed
 * audio at every video jump.
 *
 * <p>Not thread-safe.
 */
public class ReDubSource implements MTSSource {
	private static final Logger log = LoggerFactory.getLogger(ReDubSource.class);

	/** The most packets held per input while waiting for both to be ready. */
	static final int MAX_HELD = 65_536;

	private final MTSSource videoSource;
	private final MTSSource audioSource;
	private final ArrayDeque<MTSPacket> out = new ArrayDeque<>();
	private Input video;
	private Input audio;
	private ReDubPmts pmts;
	/** Next continuity counter per output PID that ReDubSource writes (rewritten PMTs and audio copies). */
	private Map<Integer, Integer> counters;
	/** Audio streams (programme, stream) whose copies have started at a PES start. */
	private Set<Long> started;
	private Set<String> warned;
	private boolean ready;
	private boolean ended;
	/** A video packet that started a new source was dropped or replaced: the next one sent out is marked. */
	private boolean pendingSourceStart;
	/** Video clocks whose next PCR is a jump: a source start was read since their last PCR. */
	private Set<ReDubClock> videoFlagged;
	/** Clocks of video programmes with audio, waiting for their first PCR after a jump: audio waits too. */
	private Set<ReDubClock> videoAwaiting;
	/**
	 * Video clocks expected to re-base in the jump under way, onto the line a clock of the same input
	 * re-based first: their next PCR, if a jump, maps to the elapsed time current when it comes.
	 */
	private Set<ReDubClock> videoFollowing;
	/** Video clocks re-based in the jump under way (or the last one). */
	private Set<ReDubClock> videoRebased;
	/** A source start opened a jump that no clock has re-based yet. */
	private boolean jumpMarked;
	/** Where the jump under way re-based the line (elapsed); Long.MAX_VALUE if none. */
	private long jumpAt;
	/** Per video programme (PAT position): where its frames end, for the next jump. */
	private Map<Integer, FrameLine> frameLines;
	/** Video programmes whose first frame after the jump under way is still to be read: audio waits. */
	private Set<Integer> framesAwaited;
	/** Audio clocks re-based at a source start, whose next PCR is not a jump of its own. */
	private Set<ReDubClock> audioFlagged;
	/**
	 * Audio clocks unanchored at a jump, and the elapsed time their programmes' next PES must start at.
	 * The clock is anchored when that PES is read; until then none of the programme's audio can be sent
	 * (its clock is unanchored, and the rest of a PES cut off by the jump is dropped), so it is held
	 * back by construction, with no read-ahead.
	 */
	private Map<ReDubClock, Long> rebasing;
	/** Per audio stream (programme << 32 | position): where its audio read so far ends. */
	private Map<Long, AudioEnd> audioEnds;
	/**
	 * Audio programmes that became a video programme's partner after the start, in place of another, and
	 * the elapsed time their first PES must start at: the end of the audio that programme had.
	 */
	private Map<Integer, Long> pendingStart;
	/** The PIDs the video input used as of the last video packet sent: new audio PIDs avoid them. */
	private BitSet usedSent;
	/** The last video PMT sent per PMT PID, rewritten again when the audio side or a PID changes. */
	private Map<Integer, PMTSection> videoPmtSent;
	/** The last rewritten PMT section sent per PMT PID. */
	private Map<Integer, byte[]> pmtSent;

	private ReDubSource(MTSSource videoSource, MTSSource audioSource) {
		this.videoSource = videoSource;
		this.audioSource = audioSource;
		start();
	}

	private void start() {
		video = new Input("video", videoSource);
		audio = new Input("audio", audioSource);
		pmts = new ReDubPmts();
		out.clear();
		counters = new HashMap<>();
		started = new HashSet<>();
		warned = new HashSet<>();
		ready = false;
		ended = false;
		pendingSourceStart = false;
		videoFlagged = new HashSet<>();
		videoAwaiting = new HashSet<>();
		videoFollowing = new HashSet<>();
		videoRebased = new HashSet<>();
		jumpMarked = false;
		jumpAt = Long.MAX_VALUE;
		frameLines = new HashMap<>();
		framesAwaited = new HashSet<>();
		audioFlagged = new HashSet<>();
		rebasing = new HashMap<>();
		audioEnds = new HashMap<>();
		pendingStart = new HashMap<>();
		usedSent = null;
		videoPmtSent = new HashMap<>();
		pmtSent = new HashMap<>();
	}

	@Override
	public MTSPacket nextPacket() throws Exception {
		if (ended) {
			return null;
		}
		if (!ready && !waitUntilReady()) {
			return end();
		}
		while (out.isEmpty()) {
			if ((video.held.isEmpty() && !read(video)) || (audio.held.isEmpty() && !read(audio))) {
				return end();
			}
			// Ties go to the video.
			if (audioMayGo() && audio.due(audio.held.peekFirst()) < video.due(video.held.peekFirst())) {
				sendAudio(audio.held.pollFirst());
			} else {
				sendVideo(video.held.pollFirst());
			}
		}
		return out.poll();
	}

	/**
	 * Audio stamped from a video jump on must not go out before the packet that marks the jump: the
	 * Streamer's Retimer re-anchors there. So audio waits from a jump until every receiving clock's next
	 * PCR, and every programme's first frame, is read (the line may still move until then), while the
	 * mark waits for a video packet to carry it, and while a PCR that jumped is still to go out.
	 */
	private boolean audioMayGo() {
		return videoAwaiting.isEmpty() && framesAwaited.isEmpty() && !pendingSourceStart && !video.held.peekFirst().jump;
	}

	private MTSPacket end() {
		ended = true;
		out.clear();
		return null;
	}

	/** Reads both inputs in turn until both are ready; false if either ends first. */
	private boolean waitUntilReady() throws Exception {
		while (true) {
			if (!read(video)) {
				return false;
			}
			if (checkReady()) {
				return true;
			}
			if (!read(audio)) {
				return false;
			}
			if (checkReady()) {
				return true;
			}
		}
	}

	/** Reads one packet into {@code input}'s hold, noting what it carries; false at the input's end. */
	private boolean read(Input input) throws Exception {
		MTSPacket packet = input.source.nextPacket();
		if (packet == null) {
			return false;
		}
		Entry entry = input == video ? readVideo(packet) : readAudio(packet);
		input.hold(entry);
		return true;
	}

	/** Number of packets held by the input holding more. */
	int held() {
		return Math.max(video.held.size(), audio.held.size());
	}

	// ---- The video input -------------------------------------------------------------------------

	private Entry readVideo(MTSPacket packet) {
		Entry entry = new Entry(packet);
		int pid = packet.getPid();
		Set<ReDubClock> clocksBefore = video.programmeClocks();
		video.readPsi(packet, entry);
		if (entry.tables) {
			// A clock no programme uses any more gets no more PCRs: nothing may wait for it.
			Set<ReDubClock> gone = new HashSet<>(clocksBefore);
			gone.removeAll(video.programmeClocks());
			videoAwaiting.removeAll(gone);
			videoFlagged.removeAll(gone);
			videoFollowing.removeAll(gone);
			framesAwaited.removeIf(r -> r >= video.programmes.size());
		}
		// What becomes of the packet is decided by the tables as of this packet: a PMT applies from itself on.
		if (video.tablesKnown()) {
			entry.kind = classify(packet);
		}
		entry.used = video.usedPids();
		if (packet.isSourceStart()) {
			// Every clock's next PCR is a jump: the first to come re-bases the input's line.
			videoFlagged.addAll(video.clocks.values());
			openJump(null);
		}
		Long pcr = pcr(packet);
		if (pcr != null) {
			ReDubClock clock = video.clock(pid);
			boolean flagged = videoFlagged.remove(clock) | packet.isSourceStart() | discontinuity(packet);
			// Where the input's line is, before this PCR moves it.
			long carryOn = videoCarryOn();
			long elapsed = videoElapsed();
			switch (clock.observe(pcr, flagged)) {
				case FIRST -> {
					if (ready) {
						// A new clock after the start (a programme's PCR moved, or a new programme): a new
						// timebase, re-based as at a jump.
						rebase(clock, pcr, true, carryOn, elapsed);
						entry.jump = true;
					} else {
						clock.anchor(pcr, elapsed);
					}
				}
				case CONTINUES -> videoFollowing.remove(clock); // not part of the jump
				case JUMP -> {
					rebase(clock, pcr, false, carryOn, elapsed);
					entry.jump = true;
				}
			}
			videoAwaiting.remove(clock);
			video.notePcr(clock, pcr);
			giveUpWaiting();
		}
		entry.pcrs = video.pcrs;
		// A frame: a PES start on one of a programme's video streams.
		if (video.programmes != null && PesTimestamps.isPesStart(packet)) {
			for (int i = 0; i < video.programmes.size(); i++) {
				PMTSection pmt = video.programmes.get(i).pmt;
				if (pmt != null && isStream(pmt, pid, true)) {
					Long ts = earliestTimestamp(packet);
					if (ts != null) {
						entry.programme = i;
						entry.ts27 = ts * 300;
						if (!ready) {
							video.firsts.putIfAbsent(i, entry);
						}
						frame(i, packet);
					}
					break;
				}
			}
		}
		return entry;
	}

	/**
	 * Re-bases a video clock whose PCR jumped, or a new one, so that the input's programmes stay on one
	 * elapsed-time line. The first of the input's clocks to re-base opens a jump and carries the line on
	 * one PCR interval after the latest PCR of any ({@code carryOn}); the others, and new clocks while
	 * the jump is under way, join it where it then is ({@code elapsed}), as at the start.
	 */
	private void rebase(ReDubClock clock, long pcr, boolean isNew, long carryOn, long elapsed) {
		boolean underWay = jumpMarked || !videoFollowing.isEmpty() || !framesAwaited.isEmpty() || !videoAwaiting.isEmpty();
		if (!videoRebased.isEmpty() && (videoFollowing.remove(clock) || (isNew && underWay))) {
			clock.anchor(pcr, elapsed);
		} else {
			if (jumpMarked) {
				videoFollowing.remove(clock); // the source start opened the jump
			} else {
				openJump(clock);
			}
			jumpMarked = false;
			clock.anchor(pcr, carryOn);
			jumpAt = carryOn;
		}
		videoRebased.add(clock);
		// Frames that came before their clock's PCR can be placed now.
		for (int r : new ArrayList<>(framesAwaited)) {
			FrameLine line = frameLines.get(r);
			if (line.first != null && line.first.clock == clock) {
				settle(r, line);
			}
		}
	}

	/**
	 * A jump starts on the video input, at a source start ({@code opener} null) or at {@code opener}'s
	 * PCR: every other anchored programme clock is to follow, and audio waits for those of the
	 * programmes it goes to.
	 */
	private void openJump(ReDubClock opener) {
		videoRebased.clear();
		videoFollowing.clear();
		framesAwaited.clear();
		jumpMarked = false;
		jumpAt = Long.MAX_VALUE;
		if (video.programmes == null) {
			return;
		}
		for (int r = 0; r < video.programmes.size(); r++) {
			ReDubClock clock = video.programmeClock(r);
			if (clock == null || !clock.anchored()) {
				continue;
			}
			FrameLine line = frameLines.get(r);
			if (line != null && line.lastElapsed != Long.MIN_VALUE) {
				line.first = null;
				framesAwaited.add(r);
			}
			if (clock == opener) {
				continue;
			}
			videoFollowing.add(clock);
			if (ready && audioPartner(r) >= 0) {
				videoAwaiting.add(clock);
			}
		}
		// Opened by a source start: the first clock to re-base opens nothing more. (None anchored yet: no jump.)
		jumpMarked = opener == null && !videoFollowing.isEmpty();
	}

	/**
	 * A frame of video programme {@code r}. The first after a jump moves the line on, if need be, so
	 * that it comes no earlier than the frame before the jump (by its PTS or DTS, whichever is later)
	 * plus one frame step: the Streamer's Retimer requires as much, and would otherwise push the
	 * programme, and the audio with it, forward.
	 */
	private void frame(int r, MTSPacket packet) {
		ReDubClock clock = video.programmeClock(r);
		if (clock == null || !clock.anchored()) {
			return;
		}
		FrameLine line = frameLines.computeIfAbsent(r, k -> new FrameLine());
		FrameTimes times = FrameTimes.of(packet, clock);
		if (videoFollowing.contains(clock)) {
			// After the jump began, before its clock re-based: placed once it has.
			if (framesAwaited.contains(r) && line.first == null) {
				line.first = times;
			}
			return;
		}
		if (framesAwaited.contains(r)) {
			if (line.first == null) {
				line.first = times;
			}
			settle(r, line);
		}
		line.add(times);
	}

	/** Programme {@code r}'s first frame after the jump, on a re-based clock: moves the line on if need be. */
	private void settle(int r, FrameLine line) {
		framesAwaited.remove(r);
		FrameTimes first = line.first;
		line.first = null;
		// As the Retimer reckons it: the last frame lasts one step (at least a 90 kHz tick).
		long shortfall = line.lastElapsed + Math.max(line.step, 300) - first.clock.toElapsed(first.earliest27);
		if (shortfall > 0) {
			// The input's line moves on as one: every clock re-based so far, and the frames placed on it.
			for (ReDubClock clock : videoRebased) {
				clock.shift(shortfall);
			}
			for (Map.Entry<Integer, FrameLine> e : frameLines.entrySet()) {
				FrameLine other = e.getValue();
				if (other != line && other.lastElapsed != Long.MIN_VALUE && videoRebased.contains(other.clock)
						&& !framesAwaited.contains(e.getKey())) {
					other.lastElapsed += shortfall;
				}
			}
			jumpAt += shortfall;
		}
		line.lastElapsed = Long.MIN_VALUE;
		line.lastDecode27 = Long.MIN_VALUE; // no step across the jump
		line.add(first);
	}

	/**
	 * A programme that never sends its frame, or a clock its PCR, must not hold the audio for good: once
	 * the line has run on a second past the jump, the audio goes.
	 */
	private void giveUpWaiting() {
		if ((framesAwaited.isEmpty() && videoAwaiting.isEmpty()) || jumpAt == Long.MAX_VALUE
				|| videoElapsed() - jumpAt <= ReDubClock.JUMP_TICKS) {
			return;
		}
		warnOnce("Some video programme sent no frame or PCR within a second of a jump; its audio goes on regardless");
		framesAwaited.clear();
		videoAwaiting.clear();
		videoFollowing.clear();
	}

	/** One PCR interval after the latest PCR of any video clock, or 0. */
	private long videoCarryOn() {
		ReDubClock latest = null;
		for (ReDubClock clock : video.clocks.values()) {
			if (clock.anchored() && (latest == null || clock.latestElapsed() > latest.latestElapsed())) {
				latest = clock;
			}
		}
		return latest == null ? 0 : latest.latestElapsed() + Math.max(1, latest.lastInterval());
	}

	/** Where a new video clock starts: the latest elapsed time of any video clock, or 0. */
	private long videoElapsed() {
		long latest = Long.MIN_VALUE;
		for (ReDubClock clock : video.clocks.values()) {
			latest = Math.max(latest, clock.latestElapsed());
		}
		return latest == Long.MIN_VALUE ? 0 : latest;
	}

	/** What becomes of a video packet, by the video's tables. */
	private Kind classify(MTSPacket packet) {
		int pid = packet.getPid();
		if (video.isPmtPid(pid)) {
			return Kind.PMT;
		}
		if (video.audioPids().get(pid)) {
			return video.pcrPids().get(pid) && pcr(packet) != null ? Kind.PCR_ONLY : Kind.DROP;
		}
		return Kind.PASS;
	}

	private void sendVideo(Entry entry) {
		MTSPacket packet = entry.packet;
		int pid = packet.getPid();
		// Packets held before ready are sent after later tables were read: new audio avoids the PIDs in use
		// as of the packet sent, not as of the tables read.
		usedSent = entry.used;
		Kind kind = entry.kind != null ? entry.kind : classify(packet);
		if (kind != Kind.PASS && packet.isSourceStart()) {
			pendingSourceStart = true;
		}
		switch (kind) {
			case PMT -> {
				for (PMTSection pmt : entry.pmts) {
					sendPmt(pid, pmt);
				}
			}
			// The programme's clock is on an audio PID that is removed: keep its PCRs. A packet with no
			// payload doesn't advance the continuity counter.
			case PCR_ONLY -> out.add(mark(ReDubPackets.pcrOnly(packet, counters.getOrDefault(pid, 0))));
			case DROP -> {
			}
			case PASS -> out.add(mark(packet));
		}
		if (entry.tables) {
			warnUnmatched();
			refreshPmts();
		}
	}

	/** Sends the video PMT rewritten, whether or not it changed. */
	private void sendPmt(int pmtPid, PMTSection pmt) {
		videoPmtSent.put(pmtPid, pmt);
		byte[] section = rewrite(pmtPid, pmt);
		if (section != null) {
			emitPmt(pmtPid, section);
		}
	}

	/**
	 * Sends again every video PMT whose rewrite has changed since it was last sent: the audio input's
	 * tables, the matching, or the audio PIDs changed.
	 */
	private void refreshPmts() {
		if (video.programmes == null || audio.programmes == null) {
			return;
		}
		for (Programme programme : video.programmes) {
			PMTSection pmt = videoPmtSent.get(programme.pmtPid);
			if (pmt == null || pmt.getProgramNumber() != programme.number) {
				continue;
			}
			byte[] section = rewrite(programme.pmtPid, pmt);
			if (section != null && !Arrays.equals(section, pmtSent.get(programme.pmtPid))) {
				emitPmt(programme.pmtPid, section);
			}
		}
	}

	/** The video PMT rewritten with its matched audio, or null if it is no programme of the PAT. */
	private byte[] rewrite(int pmtPid, PMTSection pmt) {
		int index = video.programmeIndex(pmt.getProgramNumber());
		if (index < 0 || audio.programmes == null) {
			return null;
		}
		List<PMTSection.PMTStream> streams = List.of();
		int partner = audioPartner(index);
		if (partner >= 0 && audio.programmes.get(partner).known() != null) {
			streams = ReDubPmts.audioStreams(audio.programmes.get(partner).known());
		}
		List<Integer> pids = new ArrayList<>();
		for (int j = 0; j < streams.size(); j++) {
			pids.add(pmts.audioPid(index, j, used()));
		}
		return pmts.rewrite(pmtPid, pmt, streams, pids);
	}

	/** The PIDs new audio must avoid: the video's, as of the last video packet sent. */
	private BitSet used() {
		return usedSent != null ? usedSent : video.usedPids();
	}

	private void emitPmt(int pmtPid, byte[] section) {
		pmtSent.put(pmtPid, section);
		int cc = counters.getOrDefault(pmtPid, 0);
		for (byte[] b : PsiPackets.packets(pmtPid, section, cc)) {
			out.add(mark(new MTSPacket(ByteBuffer.wrap(b))));
			cc++;
		}
		counters.put(pmtPid, cc & 0x0f);
	}

	private MTSPacket mark(MTSPacket packet) {
		if (pendingSourceStart) {
			packet.setSourceStart(true);
			pendingSourceStart = false;
		}
		return packet;
	}

	// ---- The audio input -------------------------------------------------------------------------

	private Entry readAudio(MTSPacket packet) {
		Entry entry = new Entry(packet);
		int pid = packet.getPid();
		Map<Integer, Integer> pcrPidsBefore = audio.pcrPidsByPosition();
		// An audio PAT can change which audio programme each video programme gets: note where each
		// one's audio ends before it does.
		int[] partnersBefore = null;
		long[] endsBefore = null;
		if (ready && pid == 0) {
			partnersBefore = new int[video.programmes.size()];
			for (int r = 0; r < partnersBefore.length; r++) {
				partnersBefore[r] = audioPartner(r);
			}
			endsBefore = new long[audio.programmes.size()];
			for (int q = 0; q < endsBefore.length; q++) {
				endsBefore[q] = programmeEnd(q);
			}
		}
		audio.readPsi(packet, entry);
		if (entry.tables) {
			audioPcrPidsMoved(pcrPidsBefore);
			if (partnersBefore != null) {
				partnersChanged(partnersBefore, endsBefore);
			}
		}
		if (packet.isSourceStart() && !audio.clocks.isEmpty()) {
			// A jump on every clock, absorbed: the flag is not passed on.
			List<ReDubClock> clocks = new ArrayList<>(audio.clocks.values());
			for (ReDubClock clock : clocks) {
				audioJump(clock);
			}
			audioFlagged.addAll(clocks);
			audio.forgetPcrs(clocks);
		}
		Long pcr = pcr(packet);
		if (pcr != null) {
			ReDubClock clock = audio.clock(pid);
			boolean rebased = audioFlagged.remove(clock);
			ReDubClock.Pcr kind = clock.observe(pcr, rebased || discontinuity(packet));
			if (kind == ReDubClock.Pcr.JUMP && !rebased) {
				audioJump(clock);
			}
			if (ready && !clock.anchored() && !rebasing.containsKey(clock) && isUsed(clock) && !hasPendingStart(clock)) {
				// A programme newly matched after the start (or a clock never aligned): its audio goes out
				// as far ahead of its play time as in the audio input.
				clock.anchor(pcr, audioElapsed());
			}
			audio.notePcr(clock, pcr);
		}
		entry.pcrs = audio.pcrs;
		int[] stream = audio.streamOf(pid);
		if (stream != null) {
			entry.programme = stream[0];
			entry.stream = stream[1];
			// Audio before its programme's first PCR can't be timed.
			ReDubClock clock = audio.programmeClock(stream[0]);
			entry.timed = clock != null;
			AudioEnd end = audioEnds.computeIfAbsent(streamKey(stream[0], stream[1]), k -> new AudioEnd());
			if (entry.timed && PesTimestamps.isPesStart(packet) && PesTimestamps.hasPts(packet.getPayload())) {
				entry.ts27 = PesTimestamps.read(packet.getPayload(), PesTimestamps.PTS_OFFSET) * 300;
				end.pes(entry.ts27, packet);
				if (!ready) {
					audio.firsts.putIfAbsent(stream[0], entry);
				}
				Long at = rebasing.get(clock);
				if (at == null && !clock.anchored()) {
					at = pendingStart.get(stream[0]);
				}
				if (at != null && !receivers(stream[0]).isEmpty()) {
					// The programme's first PES after the jump (or since it became a partner) starts where the
					// audio before it ended.
					clock.anchor(entry.ts27, at);
					rebasing.remove(clock);
					pendingStart.remove(stream[0]);
				}
			} else if (entry.timed) {
				end.more(packet);
			}
		}
		return entry;
	}

	private static long streamKey(int programme, int stream) {
		return ((long) programme << 32) | stream;
	}

	/** Whether an audio programme on {@code clock} is to start where its receivers' audio ended. */
	private boolean hasPendingStart(ReDubClock clock) {
		for (int p : audioProgrammesOn(clock)) {
			if (pendingStart.containsKey(p)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Elapsed time where audio programme {@code q}'s audio ends: its streams' end through its clock, or
	 * the end its clock re-bases at after a jump; Long.MIN_VALUE if not known.
	 */
	private long programmeEnd(int q) {
		ReDubClock clock = audio.programmeClock(q);
		if (clock == null) {
			return Long.MIN_VALUE;
		}
		if (!clock.anchored()) {
			Long at = rebasing.get(clock);
			return at != null ? at : Long.MIN_VALUE;
		}
		long end = Long.MIN_VALUE;
		for (Map.Entry<Long, AudioEnd> e : audioEnds.entrySet()) {
			if ((int) (e.getKey() >> 32) == q && e.getValue().end() != Long.MIN_VALUE) {
				end = Math.max(end, clock.toElapsed(e.getValue().end()));
			}
		}
		return end;
	}

	/**
	 * The matching changed. A video programme that now gets another audio programme must hear it carry
	 * on where its audio so far ended: that programme, if not yet on the timeline, starts there.
	 */
	private void partnersChanged(int[] before, long[] ends) {
		for (int r = 0; r < Math.min(before.length, video.programmes.size()); r++) {
			int q = before[r];
			int p = audioPartner(r);
			if (q < 0 || p < 0 || p == q || q >= ends.length || ends[q] == Long.MIN_VALUE) {
				continue;
			}
			ReDubClock clock = audio.programmeClock(p);
			if (clock == null || !clock.anchored()) {
				pendingStart.merge(p, ends[q], Math::max);
			}
		}
	}

	/** Whether any audio programme on {@code clock} goes to a video programme. */
	private boolean isUsed(ReDubClock clock) {
		for (int p : audioProgrammesOn(clock)) {
			if (!receivers(p).isEmpty()) {
				return true;
			}
		}
		return false;
	}

	/** Where the audio input is on the elapsed-time line: its latest anchored PCR, else the video's. */
	private long audioElapsed() {
		long latest = Long.MIN_VALUE;
		for (ReDubClock clock : audio.clocks.values()) {
			latest = Math.max(latest, clock.latestElapsed());
		}
		return latest == Long.MIN_VALUE ? videoElapsed() : latest;
	}

	/**
	 * An audio PMT moved the PCR of the programme at a PAT position to another PID. The programme's audio carries on from where
	 * it ended on the old clock: the new clock is anchored by its next PES, as at a jump.
	 */
	private void audioPcrPidsMoved(Map<Integer, Integer> before) {
		for (int p = 0; p < audio.programmes.size(); p++) {
			Programme programme = audio.programmes.get(p);
			Integer oldPid = before.get(p);
			PMTSection pmt = programme.known();
			if (pmt == null || oldPid == null || oldPid == pmt.getPcrPid()) {
				continue;
			}
			ReDubClock old = audio.clocks.get(oldPid);
			ReDubClock now = audio.clock(pmt.getPcrPid());
			if (old == null || now.anchored() || rebasing.containsKey(now)) {
				continue;
			}
			Long end = rebasing.get(old);
			if (end == null && old.anchored()) {
				end = Long.MIN_VALUE;
				for (Map.Entry<Long, AudioEnd> e : audioEnds.entrySet()) {
					if ((int) (e.getKey() >> 32) == p && e.getValue().end() != Long.MIN_VALUE) {
						end = Math.max(end, old.toElapsed(e.getValue().end()));
					}
				}
				if (end == Long.MIN_VALUE) {
					end = old.latestElapsed();
				}
				forgetEnds(List.of(p));
				int moved = p;
				started.removeIf(key -> (int) (key >> 32) == moved);
			}
			if (end != null) {
				rebasing.put(now, end);
			}
			if (audioProgrammesOn(old).isEmpty()) {
				rebasing.remove(old);
				audioFlagged.remove(old);
			}
		}
	}

	/** The audio programmes whose PCR is on {@code clock}. */
	private List<Integer> audioProgrammesOn(ReDubClock clock) {
		List<Integer> on = new ArrayList<>();
		if (audio.programmes != null) {
			for (int p = 0; p < audio.programmes.size(); p++) {
				if (audio.programmeClock(p) == clock) {
					on.add(p);
				}
			}
		}
		return on;
	}

	/**
	 * A jump on an audio clock. Once aligned, the clock is unanchored until its programmes' next PES,
	 * which is to start at the end of their audio read so far. Before alignment, their audio starts
	 * afresh from that PES: what is held of it is dropped, and it is aligned instead.
	 */
	private void audioJump(ReDubClock clock) {
		List<Integer> programmes = audioProgrammesOn(clock);
		if (!clock.anchored()) {
			if (rebasing.containsKey(clock)) {
				return; // already waiting for its next PES; the end stays the same
			}
			for (int p : programmes) {
				audio.firsts.remove(p);
				for (Entry e : audio.held) {
					if (e.programme == p) {
						e.timed = false;
					}
				}
			}
			forgetEnds(programmes);
			return;
		}
		long end = Long.MIN_VALUE;
		for (Map.Entry<Long, AudioEnd> e : audioEnds.entrySet()) {
			if (programmes.contains((int) (e.getKey() >> 32)) && e.getValue().end() != Long.MIN_VALUE) {
				end = Math.max(end, clock.toElapsed(e.getValue().end()));
			}
		}
		if (end == Long.MIN_VALUE) {
			end = clock.latestElapsed();
		}
		forgetEnds(programmes);
		// The rest of a PES cut off by the jump is not sent.
		started.removeIf(key -> programmes.contains((int) (key >> 32)));
		clock.unanchor();
		rebasing.put(clock, end);
	}

	/** The PES read of these programmes' streams belong to a timeline that has ended. */
	private void forgetEnds(List<Integer> programmes) {
		for (Map.Entry<Long, AudioEnd> e : audioEnds.entrySet()) {
			if (programmes.contains((int) (e.getKey() >> 32))) {
				e.getValue().jumped();
			}
		}
	}

	private void sendAudio(Entry entry) {
		MTSPacket packet = entry.packet;
		if (entry.tables) {
			// The audio's tables changed: the video PMTs list its audio anew, from here on.
			warnUnmatched();
			refreshPmts();
		}
		if (entry.programme < 0 || !entry.timed || !packet.isContainsPayload()) {
			return;
		}
		ReDubClock audioClock = audio.programmeClock(entry.programme);
		if (audioClock == null || !audioClock.anchored()) {
			return; // re-basing after a jump: its next PES, when read, anchors it
		}
		long key = streamKey(entry.programme, entry.stream);
		if (!started.contains(key)) {
			if (!PesTimestamps.isPesStart(packet)) {
				return; // the rest of a PES whose start wasn't sent
			}
			started.add(key);
		}
		for (int receiver : receivers(entry.programme)) {
			ReDubClock videoClock = video.programmeClock(receiver);
			if (videoClock == null || !videoClock.anchored()) {
				continue;
			}
			// shift = videoClock.toSource(audioClock.toElapsed(x)) - x, the same for every x.
			long shift27 = videoClock.toSource(audioClock.toElapsed(0));
			int pid = pmts.audioPid(receiver, entry.stream, used());
			int cc = counters.getOrDefault(pid, 0);
			MTSPacket copy = ReDubPackets.audioCopy(packet, pid, cc, Math.floorDiv(shift27, 300));
			if (copy == null) {
				// A malformed adaptation field: the packet, and the rest of its PES, are dropped.
				warnOnce("Dropped an audio packet with a malformed adaptation field, and the rest of its PES");
				started.remove(key);
				return;
			}
			out.add(copy);
			counters.put(pid, (cc + 1) & 0x0f);
		}
	}

	// ---- Matching and the start -------------------------------------------------------------------

	/** The audio programme matched to video programme {@code index}, or -1. Requires both PATs. */
	private int audioPartner(int index) {
		int count = audio.programmes.size();
		if (count == 1) {
			return 0;
		}
		return index < count ? index : -1;
	}

	/** The video programmes that audio programme {@code index} goes to. Requires both PATs. */
	private List<Integer> receivers(int index) {
		int videoCount = video.programmes.size();
		List<Integer> receivers = new ArrayList<>();
		if (audio.programmes.size() == 1) {
			for (int i = 0; i < videoCount; i++) {
				receivers.add(i);
			}
		} else if (index < videoCount) {
			receivers.add(index);
		}
		return receivers;
	}

	/**
	 * Ready once both inputs' PATs and PMTs, and a PCR of each, are known; and the first frame of every
	 * video programme that receives audio, and the first audio PES of every audio programme used.
	 * When ready, aligns the audio and warns of programmes left unmatched.
	 */
	private boolean checkReady() {
		if (!video.tablesKnown() || !audio.tablesKnown() || video.clocks.isEmpty() || audio.clocks.isEmpty()) {
			return false;
		}
		for (int p = 0; p < audio.programmes.size(); p++) {
			if (receivers(p).isEmpty() || ReDubPmts.audioStreams(audio.programmes.get(p).pmt).isEmpty()) {
				continue;
			}
			if (!audio.firsts.containsKey(p)) {
				return false;
			}
			for (int r : receivers(p)) {
				ReDubClock clock = video.programmeClock(r);
				if (clock == null || !clock.anchored() || (hasVideo(r) && !video.firsts.containsKey(r))) {
					return false;
				}
			}
		}
		align();
		warnUnmatched();
		ready = true;
		return true;
	}

	private boolean hasVideo(int index) {
		for (PMTSection.PMTStream stream : video.programmes.get(index).pmt.getStreams()) {
			if (StreamTypes.isVideo(stream.getStreamTypeTag())) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Anchors each used audio programme's clock so that its first audio PES maps to the elapsed time of
	 * the earliest first frame among the video programmes it goes to.
	 */
	private void align() {
		for (Map.Entry<Integer, Entry> first : audio.firsts.entrySet()) {
			int p = first.getKey();
			List<Integer> receivers = receivers(p);
			ReDubClock clock = audio.programmeClock(p);
			if (receivers.isEmpty() || clock == null || clock.anchored()) {
				continue;
			}
			long elapsed = Long.MAX_VALUE;
			for (int r : receivers) {
				ReDubClock videoClock = video.programmeClock(r);
				Entry frame = video.firsts.get(r);
				long at = frame != null ? videoClock.toElapsed(frame.ts27) : videoClock.latestElapsed();
				elapsed = Math.min(elapsed, at);
			}
			clock.anchor(first.getValue().ts27, elapsed);
		}
	}

	private void warnUnmatched() {
		for (int i = 0; i < video.programmes.size(); i++) {
			if (audioPartner(i) < 0) {
				warnOnce("Video programme " + i + " (number " + video.programmes.get(i).number
						+ ") has no audio programme to match; it gets no audio");
			}
		}
		for (int p = 0; p < audio.programmes.size(); p++) {
			if (receivers(p).isEmpty()) {
				warnOnce("Audio programme " + p + " (number " + audio.programmes.get(p).number
						+ ") has no video programme to match; it is not used");
			}
		}
	}

	private void warnOnce(String message) {
		if (warned.add(message)) {
			log.warn(message);
		}
	}

	// ---- Packets ---------------------------------------------------------------------------------

	private static Long pcr(MTSPacket packet) {
		MTSPacket.AdaptationField field = packet.getAdaptationField();
		if (packet.isAdaptationFieldExist() && field != null && field.isPcrFlag() && field.getPcr() != null) {
			return field.getPcr().getValue();
		}
		return null;
	}

	private static boolean discontinuity(MTSPacket packet) {
		MTSPacket.AdaptationField field = packet.getAdaptationField();
		return packet.isAdaptationFieldExist() && field != null && field.isDiscontinuityIndicator();
	}

	/** The PES start's PTS or DTS, whichever is earlier (90 kHz), or null if it has no PTS. */
	private static Long earliestTimestamp(MTSPacket packet) {
		ByteBuffer payload = packet.getPayload();
		if (!PesTimestamps.hasPts(payload)) {
			return null;
		}
		long pts = PesTimestamps.read(payload, PesTimestamps.PTS_OFFSET);
		if (PesTimestamps.hasDts(payload)) {
			return Math.min(pts, PesTimestamps.read(payload, PesTimestamps.DTS_OFFSET));
		}
		return pts;
	}

	private static boolean isStream(PMTSection pmt, int pid, boolean videoStream) {
		for (PMTSection.PMTStream stream : pmt.getStreams()) {
			if (stream.getPid() == pid) {
				return videoStream ? StreamTypes.isVideo(stream.getStreamTypeTag()) : StreamTypes.isAudio(stream.getStreamTypeTag());
			}
		}
		return false;
	}

	/** Closes both inputs. */
	@Override
	public void close() throws Exception {
		Exception failure = null;
		for (MTSSource source : List.of(videoSource, audioSource)) {
			try {
				source.close();
			} catch (Exception e) {
				if (failure == null) {
					failure = e;
				} else {
					failure.addSuppressed(e);
				}
			}
		}
		if (failure != null) {
			throw failure;
		}
	}

	// ---- Per-input state -------------------------------------------------------------------------

	/** A packet read, and what was learnt of it when it was read. */
	private static final class Entry {
		final MTSPacket packet;
		/** The input's latest PCR per clock, as of this packet. Shared and never changed. */
		Map<ReDubClock, Long> pcrs;
		/** PMT sections this packet completed. */
		List<PMTSection> pmts = List.of();
		/** Video: the programme whose frame this starts. Audio: the programme of its audio stream. */
		int programme = -1;
		/** Audio: the position of its stream in the programme's audio streams. */
		int stream = -1;
		/** Audio: read after its programme's first PCR. */
		boolean timed;
		/** A frame's earliest timestamp, or an audio PES's PTS (27 MHz); -1 if neither. */
		long ts27 = -1;
		/** Video: carries a PCR at which its clock jumped. */
		boolean jump;
		/** This packet changed the input's PAT or PMTs. */
		boolean tables;
		/** Video: what becomes of it, by the tables as of this packet; null if they weren't known yet. */
		Kind kind;
		/** Video: the PIDs the video input used as of this packet. Never changed. */
		BitSet used;

		Entry(MTSPacket packet) {
			this.packet = packet;
		}
	}

	private enum Kind { PASS, PMT, DROP, PCR_ONLY }

	/**
	 * Where one audio stream's audio ends, in its clock's source time: the latest PES's PTS plus its
	 * duration, from its ADTS frames, or failing that the smallest step seen between PES.
	 */
	private static final class AudioEnd {
		private long lastPts27 = Long.MIN_VALUE;
		private long smallestStep;
		private AdtsCounter adts;

		/** A PES starts, at {@code pts27}. */
		void pes(long pts27, MTSPacket packet) {
			if (lastPts27 != Long.MIN_VALUE && pts27 > lastPts27) {
				long step = pts27 - lastPts27;
				smallestStep = smallestStep == 0 ? step : Math.min(smallestStep, step);
			}
			lastPts27 = pts27;
			adts = AdtsCounter.forPesStart(packet);
		}

		/** The rest of the PES. */
		void more(MTSPacket packet) {
			if (adts != null && !adts.accept(packet)) {
				adts = null;
			}
		}

		/** The jump ends this timeline: no step is measured across it. */
		void jumped() {
			lastPts27 = Long.MIN_VALUE;
			adts = null;
		}

		/** Long.MIN_VALUE if no PES was read since the last jump. */
		long end() {
			if (lastPts27 == Long.MIN_VALUE) {
				return Long.MIN_VALUE;
			}
			long ticks = adts != null ? adts.ticks() : 0;
			return lastPts27 + (ticks > 0 ? ticks : smallestStep);
		}
	}

	/** A frame's timestamps (27 MHz, source time), and the clock they are on. */
	private record FrameTimes(long earliest27, long latest27, long decode27, ReDubClock clock) {
		/** Requires a PES start with a PTS. */
		static FrameTimes of(MTSPacket packet, ReDubClock clock) {
			ByteBuffer payload = packet.getPayload();
			long pts = PesTimestamps.read(payload, PesTimestamps.PTS_OFFSET) * 300;
			long dts = PesTimestamps.hasDts(payload) ? PesTimestamps.read(payload, PesTimestamps.DTS_OFFSET) * 300 : pts;
			return new FrameTimes(Math.min(pts, dts), Math.max(pts, dts), dts, clock);
		}
	}

	/**
	 * Where one video programme's frames end, as the Retimer reckons it: the latest PTS/DTS on the
	 * current line, and the smallest step between decode times (one frame).
	 */
	private static final class FrameLine {
		/** Elapsed; Long.MIN_VALUE if none since the last jump. */
		long lastElapsed = Long.MIN_VALUE;
		/** The clock of the latest frame. */
		ReDubClock clock;
		long lastDecode27 = Long.MIN_VALUE;
		/** 0 until measured. */
		long step;
		/** The first frame after the jump under way, if read before it was placed. */
		FrameTimes first;

		void add(FrameTimes frame) {
			lastElapsed = Math.max(lastElapsed, frame.clock().toElapsed(frame.latest27()));
			clock = frame.clock();
			if (lastDecode27 != Long.MIN_VALUE) {
				long d = frame.decode27() - lastDecode27;
				if (d > 0 && d <= ReDubClock.JUMP_TICKS && (step == 0 || d < step)) {
					step = d;
				}
			}
			lastDecode27 = frame.decode27();
		}
	}

	private static final class Programme {
		final int number;
		final int pmtPid;
		/** Its PMT; null until read. */
		PMTSection pmt;
		/**
		 * The PMT of the programme at the same PAT position before this one replaced it (another number or
		 * PMT PID): it stands in until this programme's own PMT is read.
		 */
		final PMTSection previous;

		Programme(int number, int pmtPid, PMTSection previous) {
			this.number = number;
			this.pmtPid = pmtPid;
			this.previous = previous;
		}

		/** Its PMT, or else the one it stands in for; null if neither is known. */
		PMTSection known() {
			return pmt != null ? pmt : previous;
		}
	}

	private final class Input {
		final String name;
		final MTSSource source;
		final SectionAssembler sections = new SectionAssembler();
		final ArrayDeque<Entry> held = new ArrayDeque<>();
		/** One clock per PID that carries PCRs. */
		final Map<Integer, ReDubClock> clocks = new HashMap<>();
		/** The first frame (video) or first timed audio PES (audio) held, per programme. */
		final Map<Integer, Entry> firsts = new HashMap<>();
		Map<ReDubClock, Long> pcrs = Map.of();
		/** In PAT order, without programme 0; null until the first PAT. */
		List<Programme> programmes;
		/** Audio: (programme, position) of each audio PID. */
		Map<Integer, int[]> streams = Map.of();
		BitSet audioPids;
		BitSet pcrPids;
		BitSet usedPids;
		boolean warnedHeld;

		Input(String name, MTSSource source) {
			this.name = name;
			this.source = source;
		}

		void hold(Entry entry) {
			held.addLast(entry);
			if (held.size() > MAX_HELD) {
				if (!warnedHeld) {
					warnedHeld = true;
					log.warn("More than {} packets of the {} input held while waiting for both inputs; dropping the oldest",
							MAX_HELD, name);
				}
				Entry dropped = held.pollFirst();
				firsts.entrySet().removeIf(e -> e.getValue() == dropped);
				if (dropped.programme >= 0 && dropped.ts27 >= 0 && !firsts.containsKey(dropped.programme)) {
					for (Entry e : held) {
						if (e.programme == dropped.programme && e.ts27 >= 0) {
							firsts.put(e.programme, e);
							break;
						}
					}
				}
			}
		}

		ReDubClock clock(int pid) {
			return clocks.computeIfAbsent(pid, p -> new ReDubClock());
		}

		/** The clock of programme {@code index}'s PCR PID, or null. */
		ReDubClock programmeClock(int index) {
			PMTSection pmt = programmes.get(index).known();
			return pmt == null ? null : clocks.get(pmt.getPcrPid());
		}

		/** The clocks of the programmes' PCR PIDs (those that have seen a PCR). */
		Set<ReDubClock> programmeClocks() {
			Set<ReDubClock> set = new HashSet<>();
			if (programmes != null) {
				for (int i = 0; i < programmes.size(); i++) {
					ReDubClock clock = programmeClock(i);
					if (clock != null) {
						set.add(clock);
					}
				}
			}
			return set;
		}

		/** Each programme's PCR PID, by PAT position. */
		Map<Integer, Integer> pcrPidsByPosition() {
			Map<Integer, Integer> map = new HashMap<>();
			if (programmes != null) {
				for (int i = 0; i < programmes.size(); i++) {
					PMTSection pmt = programmes.get(i).known();
					if (pmt != null) {
						map.put(i, pmt.getPcrPid());
					}
				}
			}
			return map;
		}

		void notePcr(ReDubClock clock, long pcr27) {
			Map<ReDubClock, Long> next = new HashMap<>(pcrs);
			next.put(clock, pcr27);
			pcrs = next;
		}

		/** Their PCRs before a jump no longer say when what follows is due. */
		void forgetPcrs(List<ReDubClock> forgotten) {
			Map<ReDubClock, Long> next = new HashMap<>(pcrs);
			next.keySet().removeAll(forgotten);
			pcrs = next;
		}

		/** The elapsed time of the latest PCR as of {@code entry}, on any anchored clock; MIN_VALUE if none. */
		long due(Entry entry) {
			long due = Long.MIN_VALUE;
			for (Map.Entry<ReDubClock, Long> e : entry.pcrs.entrySet()) {
				if (e.getKey().anchored()) {
					due = Math.max(due, e.getKey().toElapsed(e.getValue()));
				}
			}
			return due;
		}

		boolean tablesKnown() {
			if (programmes == null) {
				return false;
			}
			for (Programme programme : programmes) {
				if (programme.pmt == null) {
					return false;
				}
			}
			return true;
		}

		boolean isPmtPid(int pid) {
			if (programmes != null) {
				for (Programme programme : programmes) {
					if (programme.pmtPid == pid) {
						return true;
					}
				}
			}
			return false;
		}

		int programmeIndex(int number) {
			for (int i = 0; i < programmes.size(); i++) {
				if (programmes.get(i).number == number) {
					return i;
				}
			}
			return -1;
		}

		int[] streamOf(int pid) {
			return streams.get(pid);
		}

		/** Reads the PAT and PMTs; a PMT section completed by {@code packet} is noted on {@code entry}. */
		void readPsi(MTSPacket packet, Entry entry) {
			int pid = packet.getPid();
			if (pid != 0 && !isPmtPid(pid)) {
				return;
			}
			List<PMTSection> completed = new ArrayList<>();
			for (SectionAssembler.Section section : sections.accept(packet)) {
				ByteBuffer data = section.data().duplicate();
				int tableId = data.get(data.position()) & 0xff;
				if (pid == 0 && tableId == 0) {
					entry.tables |= acceptPat(PATSection.parsePAT(data));
				} else if (pid != 0 && tableId == PMTSection.TABLE_ID) {
					PMTSection pmt = PMTSection.parse(data);
					int index = programmeIndex(pmt.getProgramNumber());
					if (index >= 0 && programmes.get(index).pmtPid == pid) {
						programmes.get(index).pmt = pmt;
						tablesChanged();
						completed.add(pmt);
						entry.tables = true;
					}
				}
			}
			if (!completed.isEmpty()) {
				entry.pmts = completed;
			}
		}

		/**
		 * Follows the PAT: its programmes, in order, are matched by position. A programme kept (same number
		 * and PMT PID) keeps its PMT; a new one goes by the PMT of the one at its position until its own is
		 * read. False if nothing changed. ({@code Programme} has no {@code equals}: kept ones compare by
		 * identity.)
		 */
		private boolean acceptPat(PATSection pat) {
			List<Programme> next = new ArrayList<>();
			for (PROGSection program : pat.getPrograms()) {
				if (program.getProgramNumber() == 0) {
					continue;
				}
				Programme kept = null;
				if (programmes != null) {
					for (Programme old : programmes) {
						if (old.number == program.getProgramNumber() && old.pmtPid == program.getPmtPid()) {
							kept = old;
						}
					}
				}
				// A programme is identified by its position: a new one stands on the PMT of the one it replaces.
				PMTSection previous = programmes != null && next.size() < programmes.size()
						? programmes.get(next.size()).known() : null;
				next.add(kept != null ? kept : new Programme(program.getProgramNumber(), program.getPmtPid(), previous));
			}
			if (next.equals(programmes)) {
				return false;
			}
			if (programmes != null) {
				for (Programme old : programmes) {
					if (!next.contains(old)) {
						sections.forget(old.pmtPid);
					}
				}
			}
			programmes = next;
			tablesChanged();
			return true;
		}

		private void tablesChanged() {
			Map<Integer, int[]> map = new HashMap<>();
			BitSet audioSet = new BitSet();
			BitSet pcrSet = new BitSet();
			BitSet used = new BitSet();
			used.set(0);
			for (int i = 0; i < programmes.size(); i++) {
				Programme programme = programmes.get(i);
				used.set(programme.pmtPid);
				PMTSection pmt = programme.known();
				if (pmt == null) {
					continue;
				}
				int position = 0;
				for (PMTSection.PMTStream stream : pmt.getStreams()) {
					used.set(stream.getPid());
					if (StreamTypes.isAudio(stream.getStreamTypeTag())) {
						audioSet.set(stream.getPid());
						map.put(stream.getPid(), new int[] {i, position++});
					}
				}
				used.set(pmt.getPcrPid());
				pcrSet.set(pmt.getPcrPid());
			}
			streams = map;
			audioPids = audioSet;
			pcrPids = pcrSet;
			usedPids = used;
		}

		BitSet audioPids() {
			return audioPids == null ? new BitSet() : audioPids;
		}

		BitSet pcrPids() {
			return pcrPids == null ? new BitSet() : pcrPids;
		}

		BitSet usedPids() {
			return usedPids == null ? new BitSet() : usedPids;
		}
	}

	public static Builder builder() {
		return new Builder();
	}

	public static final class Builder {
		private MTSSource video;
		private MTSSource audio;

		private Builder() {
		}

		/** The input whose picture, and everything but its audio, is kept. */
		public Builder video(MTSSource source) {
			this.video = Objects.requireNonNull(source, "source");
			return this;
		}

		/** The input whose audio replaces the video input's. */
		public Builder audio(MTSSource source) {
			this.audio = Objects.requireNonNull(source, "source");
			return this;
		}

		/** A {@link ResettableMTSSource} when both inputs are. */
		public ReDubSource build() {
			Preconditions.checkState(video != null, "no video input");
			Preconditions.checkState(audio != null, "no audio input");
			if (video instanceof ResettableMTSSource && audio instanceof ResettableMTSSource) {
				return new Resettable(video, audio);
			}
			return new ReDubSource(video, audio);
		}
	}

	private static final class Resettable extends ReDubSource implements ResettableMTSSource {
		private Resettable(MTSSource video, MTSSource audio) {
			super(video, audio);
		}

		/** Resets both inputs and starts over. */
		@Override
		public void reset() throws Exception {
			((ResettableMTSSource) ((ReDubSource) this).videoSource).reset();
			((ResettableMTSSource) ((ReDubSource) this).audioSource).reset();
			((ReDubSource) this).start();
		}
	}
}
