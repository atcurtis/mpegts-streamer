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
 * <em>anchored</em>). A discontinuity unanchors every clock; they re-anchor at
 * {@code max(now, latest PTS/DTS sent)}, so no stream's timestamps go backwards.
 *
 * <p>This class only decides; it never sleeps. {@link #process} rewrites packets in place and
 * returns those to send now, each with the output time it must not be sent before.
 */
final class Retimer {
	private static final Logger log = LoggerFactory.getLogger(Retimer.class);

	/** {@link Scheduled#sendAtTicks()} of a packet that can be sent immediately. */
	static final long NO_WAIT = Long.MIN_VALUE;

	/** Default for how far a PTS/DTS may lead its clock's PCR and still count as sent: 10 s. */
	static final long DEFAULT_MAX_LEAD_TICKS = 10 * 27_000_000L;

	/** The null packet PID; as a PCR_PID it means the program has no PCR. */
	private static final int NULL_PID = 0x1FFF;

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
	private final Clock[] clocksByPid = new Clock[0x2000];
	private long latestSentTicks;
	private Long sharedAnchor;
	private long reanchorCount;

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
			if (program.pcrPid != NULL_PID) {
				clock = clocks.computeIfAbsent(program.pcrPid,
						pid -> clocksByPcrPid.getOrDefault(pid, new Clock(pid)));
				clocksByPid[program.pcrPid] = clock;
			}
			for (int pid : program.esPids) {
				if (clock != null) {
					clocksByPid[pid] = clock;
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
				if (sharedAnchor == null || nowTicks - sharedAnchor > thresholdTicks) {
					sharedAnchor = Math.max(nowTicks, latestSentTicks);
				}
				clock.offset = sharedAnchor - sourcePcr;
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

	private void discontinuity(String reason) {
		log.info("Re-anchoring output timebase: {}", reason);
		reanchorCount++;
		for (Clock clock : clocksByPcrPid.values()) {
			clock.offset = null;
		}
		sharedAnchor = null;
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
				noteSent(clock, PesTimestamps.read(payload, PesTimestamps.PTS_OFFSET) * 300);
				if (PesTimestamps.hasDts(payload)) {
					noteSent(clock, PesTimestamps.read(payload, PesTimestamps.DTS_OFFSET) * 300);
				}
			}
		}
	}

	/** Counts a sent PTS/DTS towards the latest timestamp sent, unless it leads its clock too far to be real. */
	private void noteSent(Clock clock, long timestampTicks) {
		if (timestampTicks - clock.lastOutputPcr() > maxLeadTicks) {
			if (!clock.warnedAboutLead) {
				clock.warnedAboutLead = true;
				log.warn("Ignoring a timestamp {} s ahead of the PCR on PID {} for anchoring; it looks corrupt",
						(timestampTicks - clock.lastOutputPcr()) / 27_000_000L, clock.pcrPid);
			}
			return;
		}
		latestSentTicks = Math.max(latestSentTicks, timestampTicks);
	}
}
