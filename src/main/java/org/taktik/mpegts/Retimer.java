package org.taktik.mpegts;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Maps the timestamps of each program onto one 27 MHz output clock.
 *
 * <p>Each program has an offset, {@code outputTime = sourceTime + offset}, set when its first PCR
 * is seen (it is then <em>anchored</em>). A discontinuity unanchors every program; they re-anchor
 * at {@code max(now, latest PTS/DTS sent)}, so no stream's timestamps go backwards.
 *
 * <p>This class only decides; it never sleeps. {@link #process} rewrites packets in place and
 * returns those to send now, each with the output time it must not be sent before.
 */
final class Retimer {
	private static final Logger log = LoggerFactory.getLogger(Retimer.class);

	/** {@link Scheduled#sendAtTicks()} of a packet that can be sent immediately. */
	static final long NO_WAIT = Long.MIN_VALUE;

	/** The null packet PID; as a PCR_PID it means the program has no PCR. */
	private static final int NULL_PID = 0x1FFF;

	/** A packet to send, and the output clock time (27 MHz ticks) to wait for first. */
	record Scheduled(MTSPacket packet, long sendAtTicks) {
	}

	private static final class Program {
		int pcrPid;
		int[] esPids = new int[0];
		Long offset;
		long lastSourcePcr;
		boolean warnedAboutDrops;
		final ArrayDeque<MTSPacket> held = new ArrayDeque<>();
	}

	private final long thresholdTicks;
	private final int maxHeldPackets;
	private final Map<Integer, Program> programsByPmtPid = new HashMap<>();
	private final Map<Integer, Program> programsByPid = new HashMap<>();
	private long latestSentTicks;
	private Long sharedAnchor;

	Retimer(long thresholdTicks, int maxHeldPackets) {
		this.thresholdTicks = thresholdTicks;
		this.maxHeldPackets = maxHeldPackets;
	}

	/** Sets the PCR PID and elementary stream PIDs of the program described by the PMT on {@code pmtPid}. */
	void updateProgram(int pmtPid, int pcrPid, int[] esPids) {
		Program program = programsByPmtPid.computeIfAbsent(pmtPid, k -> new Program());
		if (program.offset != null && program.pcrPid != pcrPid) {
			program.offset = null;
		}
		program.pcrPid = pcrPid;
		program.esPids = esPids.clone();
		rebuildPidMap();
	}

	/** Forgets programs whose PMT PID is not in {@code pmtPids}, e.g. after a new PAT. */
	void retainPrograms(Set<Integer> pmtPids) {
		if (programsByPmtPid.keySet().retainAll(pmtPids)) {
			rebuildPidMap();
		}
	}

	private void rebuildPidMap() {
		programsByPid.clear();
		for (Program program : programsByPmtPid.values()) {
			for (int pid : program.esPids) {
				programsByPid.put(pid, program);
			}
			if (program.pcrPid != NULL_PID) {
				programsByPid.put(program.pcrPid, program);
			}
		}
	}

	/**
	 * Rewrites {@code packet} onto the output clock and returns the packets to send now, in source order.
	 * Packets of a program that is not yet anchored are held, and released with its first PCR.
	 */
	List<Scheduled> process(MTSPacket packet, long nowTicks) {
		if (packet.isSourceStart()) {
			discontinuity("new source");
		}
		Program program = programsByPid.get(packet.getPid());
		if (program == null) {
			if (hasTimestamps(packet)) {
				// Its clock is not mapped onto ours (e.g. media before its PAT/PMT): drop it.
				return Collections.emptyList();
			}
			return List.of(new Scheduled(packet, NO_WAIT));
		}
		MTSPacket.AdaptationField field = packet.getAdaptationField();
		if (packet.getPid() == program.pcrPid && field != null && field.isPcrFlag() && field.getPcr() != null) {
			long sourcePcr = field.getPcr().getValue();
			if (program.offset != null) {
				checkDiscontinuity(program, field.isDiscontinuityIndicator(), sourcePcr, nowTicks);
			}
			program.lastSourcePcr = sourcePcr;
			if (program.offset == null) {
				// Programs anchoring together share one anchor; one anchoring later starts afresh.
				if (sharedAnchor == null || nowTicks - sharedAnchor > thresholdTicks) {
					sharedAnchor = Math.max(nowTicks, latestSentTicks);
				}
				program.offset = sharedAnchor - sourcePcr;
				program.warnedAboutDrops = false;
			}
			long sendAt = sourcePcr + program.offset;
			List<Scheduled> out = new ArrayList<>(program.held.size() + 1);
			for (MTSPacket held : program.held) {
				rewrite(held, program.offset);
				out.add(new Scheduled(held, sendAt));
			}
			program.held.clear();
			rewrite(packet, program.offset);
			out.add(new Scheduled(packet, sendAt));
			return out;
		}
		if (program.offset == null) {
			if (program.held.size() >= maxHeldPackets) {
				program.held.removeFirst();
				if (!program.warnedAboutDrops) {
					program.warnedAboutDrops = true;
					log.warn("Dropping packets on PID {} while waiting for its program's first PCR (PID {})",
							packet.getPid(), program.pcrPid);
				}
			}
			program.held.addLast(packet);
			return Collections.emptyList();
		}
		rewrite(packet, program.offset);
		return List.of(new Scheduled(packet, NO_WAIT));
	}

	private void checkDiscontinuity(Program program, boolean flagged, long sourcePcr, long nowTicks) {
		if (flagged) {
			discontinuity("PCR discontinuity_indicator on PID " + program.pcrPid);
		} else if (sourcePcr < program.lastSourcePcr) {
			discontinuity("PCR went backwards on PID " + program.pcrPid);
		} else if (sourcePcr - program.lastSourcePcr > thresholdTicks) {
			discontinuity("PCR jumped forward on PID " + program.pcrPid);
		} else if (sourcePcr + program.offset < nowTicks - thresholdTicks) {
			discontinuity("output fell behind on PID " + program.pcrPid);
		}
	}

	private void discontinuity(String reason) {
		log.info("Re-anchoring output timebase: {}", reason);
		for (Program program : programsByPmtPid.values()) {
			program.offset = null;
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

	private void rewrite(MTSPacket packet, long offset) {
		MTSPacket.AdaptationField field = packet.getAdaptationField();
		if (field != null && field.isPcrFlag() && field.getPcr() != null) {
			field.getPcr().setValue(field.getPcr().getValue() + offset);
		}
		if (PesTimestamps.isPesStart(packet)) {
			ByteBuffer payload = packet.getPayload();
			if (PesTimestamps.hasPts(payload)) {
				PesTimestamps.shift(payload, offset / 300);
				latestSentTicks = Math.max(latestSentTicks, PesTimestamps.read(payload, PesTimestamps.PTS_OFFSET) * 300);
				if (PesTimestamps.hasDts(payload)) {
					latestSentTicks = Math.max(latestSentTicks, PesTimestamps.read(payload, PesTimestamps.DTS_OFFSET) * 300);
				}
			}
		}
	}
}
