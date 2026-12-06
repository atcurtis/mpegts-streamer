package org.taktik.mpegts;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Maps the timestamps of each program onto one 27 MHz output clock.
 *
 * <p>Each program clock (one per PCR PID, shared by every program that uses that PID) has an
 * offset, {@code outputTime = sourceTime + offset}, set when its first PCR is seen (it is then
 * <em>anchored</em>). A discontinuity unanchors every clock.
 *
 * <p>Clocks re-anchor together at the earliest output time that keeps every stream continuous: no
 * first PCR in the past, and each stream's first new PTS/DTS at least one PES step after that
 * stream's last one (a stream not sent before comes after every timestamp sent). The first new
 * timestamps are found by looking ahead at the packets the caller has queued, up to
 * {@link #LOOK_AHEAD_TICKS} of source time; a stream not found there is assumed to start no
 * earlier than its PCR. A stream's last PES is taken to last one PES step (the smallest seen), or,
 * for ADTS audio, as long as the AAC frames it carries. So a splice leaves no gap beyond the sources' own, and nothing goes
 * backwards.
 *
 * <p>This class only decides; it never sleeps. {@link #process} rewrites packets in place and
 * returns those to send now, each with the output time it must not be sent before.
 */
final class Retimer {
	private static final Logger log = LoggerFactory.getLogger(Retimer.class);

	/** {@link Scheduled#sendAtTicks()} of a packet that can be sent immediately. */
	static final long NO_WAIT = Long.MIN_VALUE;

	/** How far past a clock's first PCR to look ahead for its streams' first timestamps: 1 s. */
	static final long LOOK_AHEAD_TICKS = 27_000_000L;

	/** Default for how far a PTS/DTS may lead its clock's PCR and still count as sent: 10 s. */
	static final long DEFAULT_MAX_LEAD_TICKS = 10 * 27_000_000L;


	/** A packet to send, and the output clock time (27 MHz ticks) to wait for first. */
	record Scheduled(MTSPacket packet, long sendAtTicks) {
	}

	/** A program as described by its PMT. */
	private static final class Program {
		int pcrPid;
		int[] esPids = new int[0];
	}

	/** The timing state of one PCR PID, shared by every program whose PCR is on that PID. */
	private static final class Clock {
		final int pcrPid;
		Long offset;
		long lastSourcePcr;
		boolean warnedAboutDrops;
		boolean warnedAboutLead;
		/** The elementary stream PIDs of the programs on this clock. */
		final BitSet esPids = new BitSet();
		final ArrayDeque<MTSPacket> held = new ArrayDeque<>();

		Clock(int pcrPid) {
			this.pcrPid = pcrPid;
		}

		/** The output time of the last PCR seen on this clock. */
		long lastOutputPcr() {
			return lastSourcePcr + offset;
		}
	}

	private final long thresholdTicks;
	private final long maxLeadTicks;
	private final int maxHeldPackets;
	private final Map<Integer, Program> programsByPmtPid = new HashMap<>();
	private final Map<Integer, Clock> clocksByPcrPid = new HashMap<>();
	/** Indexed by PID: the clock of each PID in a known program, or null. */
	private final Clock[] clocksByPid = new Clock[Constants.PID_COUNT];
	private long latestSentTicks;
	/** {@link #latestSentTicks} at the last discontinuity: what re-anchoring streams with no history must follow. */
	private long latestSentBeforeAnchoring;
	/** Indexed by PID: the latest PTS/DTS sent (27 MHz ticks), or NONE. */
	private final long[] latestSentByPid = new long[Constants.PID_COUNT];
	/** Indexed by PID: the smallest step seen between successive PES decode times, or 0. */
	private final long[] pesStepByPid = new long[Constants.PID_COUNT];
	/** Indexed by PID: the decode time of the last PES sent since the last discontinuity, or NONE. */
	private final long[] lastDecodeByPid = new long[Constants.PID_COUNT];
	/** Indexed by PID: the ADTS frames of the PES being sent, while they parse; null otherwise. */
	private final AdtsCounter[] adtsByPid = new AdtsCounter[Constants.PID_COUNT];
	/** Indexed by PID: the PTS of the last PES sent with ADTS frames that all parsed, or NONE. */
	private final long[] lastAdtsPtsByPid = new long[Constants.PID_COUNT];
	private Long sharedAnchor;
	private long reanchorCount;
	private long anchorCount;
	private Long lastAnchorGapTicks;
	/** The latest output time any packet was scheduled for. */
	private long lastScheduledTicks;
	/** The reason for the discontinuity not yet followed by an anchoring, or null. */
	private String pendingReason;
	/** Whether a look-ahead too short to find a stream has been warned about; later ones are logged at debug. */
	private boolean warnedShortLookAhead;
	/** {@link #lastScheduledTicks} at that discontinuity: where the pause began. */
	private long pausedFromTicks;
	private static final long NONE = Long.MIN_VALUE;

	Retimer(long thresholdTicks, int maxHeldPackets) {
		this(thresholdTicks, DEFAULT_MAX_LEAD_TICKS, maxHeldPackets);
	}

	/**
	 * @param thresholdTicks how far a PCR may jump, or the output fall behind, before re-anchoring
	 * @param maxLeadTicks how far a PTS/DTS may lead its clock's PCR and still count towards the
	 *                     latest timestamp sent; beyond that it is treated as corrupt for anchoring
	 * @param maxHeldPackets how many packets to hold per clock while waiting for its first PCR
	 */
	Retimer(long thresholdTicks, long maxLeadTicks, int maxHeldPackets) {
		this.thresholdTicks = thresholdTicks;
		this.maxLeadTicks = maxLeadTicks;
		this.maxHeldPackets = maxHeldPackets;
		Arrays.fill(latestSentByPid, NONE);
		Arrays.fill(lastDecodeByPid, NONE);
		Arrays.fill(lastAdtsPtsByPid, NONE);
	}

	/** How many times the clocks have been anchored: once at the start, then once after each discontinuity. */
	long anchorCount() {
		return anchorCount;
	}

	/**
	 * At the last anchoring, the largest gap any stream's timestamps were left with: how much later
	 * than its last timestamp plus one PES step its first new one came, in 27 MHz ticks. Null when it
	 * can't be known, or the timestamps don't continue: at the start, when a stream is new or wasn't
	 * found in the look-ahead.
	 */
	Long lastAnchorGapTicks() {
		return lastAnchorGapTicks;
	}

	/** How many times the output timebase has been re-anchored, including at the first new source. */
	long reanchorCount() {
		return reanchorCount;
	}

	/** Sets the PCR PID and elementary stream PIDs of the program described by the PMT on {@code pmtPid}. */
	void updateProgram(int pmtPid, int pcrPid, int[] esPids) {
		Program program = programsByPmtPid.computeIfAbsent(pmtPid, k -> new Program());
		program.pcrPid = pcrPid;
		program.esPids = esPids.clone();
		rebuildPidMap();
	}

	/** Forgets programs whose PMT PID is not in {@code pmtPids}, e.g. after a new PAT. */
	void retainPrograms(BitSet pmtPids) {
		if (programsByPmtPid.keySet().removeIf(pmtPid -> !pmtPids.get(pmtPid))) {
			rebuildPidMap();
		}
	}

	/** Discards every held packet, e.g. at the end of the stream, and returns how many there were. */
	int discardHeld() {
		int count = 0;
		for (Clock clock : clocksByPcrPid.values()) {
			count += clock.held.size();
			clock.held.clear();
		}
		if (count > 0) {
			log.debug("Discarded {} packets still waiting for their program's first PCR", count);
		}
		return count;
	}

	private void rebuildPidMap() {
		Map<Integer, Clock> clocks = new HashMap<>();
		Arrays.fill(clocksByPid, null);
		for (Program program : programsByPmtPid.values()) {
			Clock clock = null;
			if (program.pcrPid != Constants.NULL_PID) {
				boolean first = !clocks.containsKey(program.pcrPid);
				clock = clocks.computeIfAbsent(program.pcrPid,
						pid -> clocksByPcrPid.getOrDefault(pid, new Clock(pid)));
				if (first) {
					clock.esPids.clear();
				}
				clocksByPid[program.pcrPid] = clock;
			}
			for (int pid : program.esPids) {
				if (clock != null) {
					clocksByPid[pid] = clock;
					clock.esPids.set(pid);
				}
			}
		}
		for (Clock gone : clocksByPcrPid.values()) {
			if (!clocks.containsKey(gone.pcrPid) && !gone.held.isEmpty()) {
				log.debug("Discarded {} packets of PCR PID {}, which is no longer in any program",
						gone.held.size(), gone.pcrPid);
			}
		}
		clocksByPcrPid.clear();
		clocksByPcrPid.putAll(clocks);
	}

	/**
	 * Rewrites {@code packet} onto the output clock and returns the packets to send now, in source order.
	 * Packets of a clock that is not yet anchored are held, and released with its first PCR.
	 */
	List<Scheduled> process(MTSPacket packet, long nowTicks) {
		return process(packet, nowTicks, List.of());
	}

	/**
	 * As {@link #process(MTSPacket, long)}, with the packets that will follow, in order, for looking
	 * ahead when re-anchoring. They are only read, never changed.
	 */
	List<Scheduled> process(MTSPacket packet, long nowTicks, Iterable<MTSPacket> upcoming) {
		List<Scheduled> out = schedule(packet, nowTicks, upcoming);
		for (Scheduled scheduled : out) {
			long at = scheduled.sendAtTicks() == NO_WAIT ? nowTicks : scheduled.sendAtTicks();
			lastScheduledTicks = Math.max(lastScheduledTicks, at);
		}
		return out;
	}

	private List<Scheduled> schedule(MTSPacket packet, long nowTicks, Iterable<MTSPacket> upcoming) {
		if (packet.isSourceStart()) {
			discontinuity("new source");
		}
		Clock clock = clocksByPid[packet.getPid()];
		if (clock == null) {
			if (hasTimestamps(packet)) {
				// Its clock is not mapped onto ours (e.g. media before its PAT/PMT): drop it.
				return Collections.emptyList();
			}
			return List.of(new Scheduled(packet, NO_WAIT));
		}
		MTSPacket.AdaptationField field = packet.getAdaptationField();
		if (packet.getPid() == clock.pcrPid && field != null && field.isPcrFlag() && field.getPcr() != null) {
			long sourcePcr = field.getPcr().getValue();
			if (clock.offset != null) {
				checkDiscontinuity(clock, field.isDiscontinuityIndicator(), sourcePcr, nowTicks);
			}
			clock.lastSourcePcr = sourcePcr;
			if (clock.offset == null) {
				// Clocks anchoring together share one anchor; one anchoring later starts afresh.
				Map<Clock, AnchorPlan> plans = plan(clock, sourcePcr, packet, upcoming);
				if (sharedAnchor == null || nowTicks - sharedAnchor > thresholdTicks) {
					long anchor = nowTicks;
					long loosest = Long.MAX_VALUE;
					boolean known = true;
					for (AnchorPlan plan : plans.values()) {
						anchor = Math.max(anchor, plan.earliestAnchor());
						loosest = Math.min(loosest, plan.loosest);
						known &= !plan.gapUnknown;
					}
					sharedAnchor = anchor;
					anchorCount++;
					lastAnchorGapTicks = known && loosest != Long.MAX_VALUE ? anchor - loosest : null;
					logReanchor(anchor);
				}
				long anchor = Math.max(sharedAnchor, plans.get(clock).earliestAnchor());
				if (anchor != sharedAnchor) {
					log.debug("PCR PID {} anchors {} ms after the others to keep its streams continuous",
							clock.pcrPid, (anchor - sharedAnchor) / 27_000);
				}
				clock.offset = anchor - sourcePcr;
				clock.warnedAboutDrops = false;
				clock.warnedAboutLead = false;
			}
			long sendAt = clock.lastOutputPcr();
			List<Scheduled> out = new ArrayList<>(clock.held.size() + 1);
			for (MTSPacket held : clock.held) {
				rewrite(held, clock);
				out.add(new Scheduled(held, sendAt));
			}
			clock.held.clear();
			rewrite(packet, clock);
			out.add(new Scheduled(packet, sendAt));
			return out;
		}
		if (clock.offset != null && nowTicks - clock.lastOutputPcr() > thresholdTicks) {
			// The source stalled since this clock's last PCR: its offset is stale.
			discontinuity("source stalled before the next PCR on PID " + clock.pcrPid);
		}
		if (clock.offset == null) {
			if (clock.held.size() >= maxHeldPackets) {
				clock.held.removeFirst();
				if (!clock.warnedAboutDrops) {
					clock.warnedAboutDrops = true;
					log.warn("Dropping packets on PID {} while waiting for its program's first PCR (PID {})",
							packet.getPid(), clock.pcrPid);
				}
			}
			clock.held.addLast(packet);
			return Collections.emptyList();
		}
		rewrite(packet, clock);
		return List.of(new Scheduled(packet, NO_WAIT));
	}

	private void checkDiscontinuity(Clock clock, boolean flagged, long sourcePcr, long nowTicks) {
		if (flagged) {
			discontinuity("PCR discontinuity_indicator on PID " + clock.pcrPid);
		} else if (sourcePcr < clock.lastSourcePcr) {
			discontinuity("PCR went backwards on PID " + clock.pcrPid);
		} else if (sourcePcr - clock.lastSourcePcr > thresholdTicks) {
			discontinuity("PCR jumped forward on PID " + clock.pcrPid);
		} else if (sourcePcr + clock.offset < nowTicks - thresholdTicks) {
			discontinuity("output fell behind on PID " + clock.pcrPid);
		}
	}

	/** Logs the first anchoring after a discontinuity, with its reason and how long the output paused for it. */
	private void logReanchor(long anchorTicks) {
		if (pendingReason == null) {
			return; // the very first anchoring, with no discontinuity before it
		}
		log.info("Re-anchored output timebase ({}): output paused {} ms", pendingReason,
				Math.max(0, anchorTicks - pausedFromTicks) / 27_000);
		pendingReason = null;
	}

	private void discontinuity(String reason) {
		log.debug("Output timebase discontinuity: {}", reason);
		if (pendingReason == null) {
			// Several discontinuities before the next anchoring count as one pause, from the first.
			pendingReason = reason;
			pausedFromTicks = lastScheduledTicks;
		}
		reanchorCount++;
		for (Clock clock : clocksByPcrPid.values()) {
			clock.offset = null;
		}
		sharedAnchor = null;
		latestSentBeforeAnchoring = latestSentTicks;
		Arrays.fill(lastDecodeByPid, NONE);
	}

	/** What one unanchored clock needs: its first PCR, and the earliest new PTS/DTS on each of its PIDs. */
	private static final class AnchorPlan {
		final long firstPcr;
		final Map<Integer, Long> earliest = new HashMap<>();
		long anchor = Long.MIN_VALUE;
		/** The least any one stream needs the anchor to be: the stream left with the biggest gap. */
		long loosest = Long.MAX_VALUE;
		/** Whether some stream's gap can't be known: new to the output, or not found ahead. */
		boolean gapUnknown;

		AnchorPlan(long firstPcr) {
			this.firstPcr = firstPcr;
		}

		long earliestAnchor() {
			return anchor;
		}
	}

	/**
	 * Plans the anchoring of {@code clock}, whose first PCR is in {@code packet}, and of every other
	 * unanchored clock whose first PCR is among the packets looked ahead at.
	 */
	private Map<Clock, AnchorPlan> plan(Clock clock, long sourcePcr, MTSPacket packet, Iterable<MTSPacket> upcoming) {
		Map<Clock, AnchorPlan> plans = new HashMap<>();
		AnchorPlan own = new AnchorPlan(sourcePcr);
		plans.put(clock, own);
		for (MTSPacket held : clock.held) {
			noteEarliest(own, held);
		}
		noteEarliest(own, packet);
		Map<Clock, List<MTSPacket>> beforeFirstPcr = new HashMap<>();
		int examined = 0;
		boolean ranOut = true;
		for (MTSPacket next : upcoming) {
			if (next.isSourceStart()) {
				ranOut = false;
				break; // the next splice: another anchoring
			}
			examined++;
			Clock nextClock = clocksByPid[next.getPid()];
			if (nextClock == null || nextClock.offset != null) {
				continue;
			}
			Long pcr = pcrOf(next, nextClock);
			if (pcr != null && pcr - own.firstPcr > LOOK_AHEAD_TICKS && nextClock == clock) {
				ranOut = false;
				break; // far enough
			}
			AnchorPlan plan = plans.get(nextClock);
			if (plan == null) {
				if (pcr == null) {
					beforeFirstPcr.computeIfAbsent(nextClock, k -> new ArrayList<>()).add(next);
					continue;
				}
				plan = new AnchorPlan(pcr);
				plans.put(nextClock, plan);
				for (MTSPacket held : nextClock.held) {
					noteEarliest(plan, held);
				}
				for (MTSPacket early : beforeFirstPcr.getOrDefault(nextClock, List.of())) {
					noteEarliest(plan, early);
				}
			}
			if (pcr != null && pcr - plan.firstPcr > LOOK_AHEAD_TICKS) {
				continue;
			}
			noteEarliest(plan, next);
		}
		for (Map.Entry<Clock, AnchorPlan> entry : plans.entrySet()) {
			AnchorPlan plan = entry.getValue();
			BitSet pids = (BitSet) entry.getKey().esPids.clone();
			plan.earliest.keySet().forEach(pids::set);
			boolean foundAny = !plan.earliest.isEmpty();
			for (int pid = pids.nextSetBit(0); pid >= 0; pid = pids.nextSetBit(pid + 1)) {
				Long earliest = plan.earliest.get(pid);
				long mustFollow;
				if (latestSentByPid[pid] != NONE) {
					AdtsCounter adts = adtsByPid[pid];
					if (adts != null && adts.ticks() > 0 && lastAdtsPtsByPid[pid] != NONE) {
						// The last PES's own frames say when the audio ends.
						mustFollow = Math.max(lastAdtsPtsByPid[pid] + adts.ticks(), latestSentByPid[pid] + 300);
					} else {
						mustFollow = latestSentByPid[pid] + Math.max(pesStepByPid[pid], 300);
					}
				} else if (earliest != null || !foundAny) {
					// A stream new to the output follows everything sent before. With nothing found
					// ahead at all, that is all we can go on.
					mustFollow = latestSentBeforeAnchoring + (latestSentBeforeAnchoring > 0 ? 300 : 0);
				} else {
					continue; // found nothing for a stream never timed before (e.g. data): don't wait for it
				}
				// Not found: a valid stream never stamps a frame before its PCR. Found: at most 1 s
				// before the PCR counts, so one corrupt value cannot hold the output up for long.
				long lead = earliest == null ? 0 : Math.max(earliest - plan.firstPcr, -LOOK_AHEAD_TICKS);
				long needed = mustFollow - lead;
				plan.anchor = Math.max(plan.anchor, needed);
				if (earliest == null && ranOut && latestSentByPid[pid] != NONE) {
					warnShortLookAhead(pid, examined);
				}
				if (earliest == null || latestSentByPid[pid] == NONE) {
					plan.gapUnknown = true; // a guess, or a stream with nothing to continue from
				} else {
					plan.loosest = Math.min(plan.loosest, needed);
				}
			}
		}
		return plans;
	}

	/**
	 * A stream that was playing wasn't found before the look-ahead ran out: it is assumed to start at
	 * its PCR, which leaves a gap if it really starts later.
	 */
	private void warnShortLookAhead(int pid, int examined) {
		String message = "At a splice, the {} packet(s) looked ahead at ran out before PID {}'s first timestamp; "
				+ "assuming it starts at its PCR, which may leave a gap. A larger Streamer buffer looks further ahead.";
		if (warnedShortLookAhead) {
			log.debug(message, examined, pid);
		} else {
			warnedShortLookAhead = true;
			log.warn(message, examined, pid);
		}
	}

	private static Long pcrOf(MTSPacket packet, Clock clock) {
		MTSPacket.AdaptationField field = packet.getAdaptationField();
		if (packet.getPid() == clock.pcrPid && field != null && field.isPcrFlag() && field.getPcr() != null) {
			return field.getPcr().getValue();
		}
		return null;
	}

	private static void noteEarliest(AnchorPlan plan, MTSPacket packet) {
		if (!PesTimestamps.isPesStart(packet)) {
			return;
		}
		ByteBuffer payload = packet.getPayload();
		if (!PesTimestamps.hasPts(payload)) {
			return;
		}
		long earliest = PesTimestamps.read(payload, PesTimestamps.PTS_OFFSET) * 300;
		if (PesTimestamps.hasDts(payload)) {
			earliest = Math.min(earliest, PesTimestamps.read(payload, PesTimestamps.DTS_OFFSET) * 300);
		}
		plan.earliest.merge(packet.getPid(), earliest, Math::min);
	}

	private static boolean hasTimestamps(MTSPacket packet) {
		MTSPacket.AdaptationField field = packet.getAdaptationField();
		if (field != null && field.isPcrFlag() && field.getPcr() != null) {
			return true;
		}
		return PesTimestamps.isPesStart(packet) && PesTimestamps.hasPts(packet.getPayload());
	}

	private void rewrite(MTSPacket packet, Clock clock) {
		long offset = clock.offset;
		MTSPacket.AdaptationField field = packet.getAdaptationField();
		if (field != null && field.isPcrFlag() && field.getPcr() != null) {
			field.getPcr().setValue(field.getPcr().getValue() + offset);
		}
		if (PesTimestamps.isPesStart(packet)) {
			ByteBuffer payload = packet.getPayload();
			if (PesTimestamps.hasPts(payload)) {
				PesTimestamps.shift(payload, offset / 300);
				int pid = packet.getPid();
				long decode = PesTimestamps.read(payload, PesTimestamps.PTS_OFFSET) * 300;
				noteSent(clock, pid, decode);
				if (PesTimestamps.hasDts(payload)) {
					decode = PesTimestamps.read(payload, PesTimestamps.DTS_OFFSET) * 300;
					noteSent(clock, pid, decode);
				}
				notePesStep(pid, decode);
			}
		}
		countAdts(packet); // after the shift: its PTS is on the output clock
	}

	/**
	 * Follows the ADTS frames of each audio PES as its packets are sent, so the last PES before a
	 * splice is known to end after its frames rather than after a whole PES step.
	 */
	private void countAdts(MTSPacket packet) {
		if (!packet.isContainsPayload() || packet.getPayload() == null) {
			return;
		}
		int pid = packet.getPid();
		ByteBuffer payload = packet.getPayload();
		int from = 0;
		if (PesTimestamps.isPesStart(packet)) {
			adtsByPid[pid] = null;
			lastAdtsPtsByPid[pid] = NONE;
			if (!PesTimestamps.hasPts(payload)) {
				return;
			}
			from = 9 + (payload.get(8) & 0xff);
			if (from + 2 > payload.limit() || !AdtsCounter.isSync(payload.get(from), payload.get(from + 1))) {
				return;
			}
			adtsByPid[pid] = new AdtsCounter();
			lastAdtsPtsByPid[pid] = PesTimestamps.read(payload, PesTimestamps.PTS_OFFSET) * 300;
		}
		AdtsCounter adts = adtsByPid[pid];
		if (adts != null && !adts.accept(payload, from)) {
			adtsByPid[pid] = null; // not ADTS after all: fall back to the PES step
		}
	}

	/** Counts the AAC samples in a run of ADTS frames, given a packet's payload at a time. */
	private static final class AdtsCounter {
		private static final int[] RATES = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000,
				11025, 8000, 7350};
		private final byte[] header = new byte[7];
		private int headerBytes;
		private int skip;
		/** Ticks of frames at an earlier sampling rate, should it change. */
		private long earlierTicks;
		private long samples;
		private int rate;

		static boolean isSync(byte b0, byte b1) {
			return (b0 & 0xff) == 0xff && (b1 & 0xf6) == 0xf0;
		}

		/** The duration of the frames counted so far, in 27 MHz ticks. */
		long ticks() {
			return earlierTicks + (rate == 0 ? 0 : samples * 27_000_000L / rate);
		}

		/** Reads {@code payload} from {@code from}; false if what should be a frame header isn't one. */
		boolean accept(ByteBuffer payload, int from) {
			int i = from;
			int end = payload.limit();
			while (i < end) {
				if (skip > 0) {
					int n = Math.min(skip, end - i);
					skip -= n;
					i += n;
					continue;
				}
				header[headerBytes++] = payload.get(i++);
				if (headerBytes < header.length) {
					continue;
				}
				headerBytes = 0;
				int rateIndex = (header[2] >> 2) & 0xf;
				int length = ((header[3] & 3) << 11) | ((header[4] & 0xff) << 3) | ((header[5] & 0xff) >> 5);
				if (!isSync(header[0], header[1]) || rateIndex >= RATES.length || length < header.length) {
					return false;
				}
				if (RATES[rateIndex] != rate) {
					earlierTicks = ticks();
					samples = 0;
					rate = RATES[rateIndex];
				}
				samples += ((header[6] & 3) + 1) * 1024L;
				skip = length - header.length;
			}
			return true;
		}
	}

	/** Counts a sent PTS/DTS towards the latest timestamp sent, unless it leads its clock too far to be real. */
	private void noteSent(Clock clock, int pid, long timestampTicks) {
		if (timestampTicks - clock.lastOutputPcr() > maxLeadTicks) {
			if (!clock.warnedAboutLead) {
				clock.warnedAboutLead = true;
				log.warn("Ignoring a timestamp {} s ahead of the PCR on PID {} for anchoring; it looks corrupt",
						(timestampTicks - clock.lastOutputPcr()) / 27_000_000L, clock.pcrPid);
			}
			return;
		}
		latestSentTicks = Math.max(latestSentTicks, timestampTicks);
		latestSentByPid[pid] = Math.max(latestSentByPid[pid], timestampTicks);
	}

	/** Keeps the smallest positive step between a PID's successive PES decode times: one PES's duration. */
	private void notePesStep(int pid, long decode) {
		long last = lastDecodeByPid[pid];
		lastDecodeByPid[pid] = decode;
		if (last == NONE) {
			return;
		}
		long step = decode - last;
		if (step > 0 && step <= LOOK_AHEAD_TICKS && (pesStepByPid[pid] == 0 || step < pesStepByPid[pid])) {
			pesStepByPid[pid] = step;
		}
	}
}
