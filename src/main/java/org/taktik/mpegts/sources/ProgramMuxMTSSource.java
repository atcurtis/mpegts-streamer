package org.taktik.mpegts.sources;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.google.common.base.Preconditions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PATSection;
import org.taktik.mpegts.PMTSection;
import org.taktik.mpegts.PROGSection;
import org.taktik.mpegts.PsiPackets;
import org.taktik.mpegts.SectionAssembler;

/**
 * Combines N single-programme sources into one multi-programme stream.
 *
 * <p>Input <i>i</i> (from 0) becomes programme <i>first</i>+<i>i</i> ({@code first} is 1 unless
 * {@link Builder#firstProgramNumber(int)} says otherwise), with its PMT on PID {@code 0x1000 + i}
 * and its elementary streams on {@code 0x100 + 0x20·i + j}, <i>j</i> counting its PIDs in the order
 * its PMTs first list them (the PCR PID last, if it is not a stream's). The mapping never changes.
 * Elementary-stream packets keep every byte but their PID, and the source-start flag; a flag on a
 * packet that is dropped or replaced moves to that input's next packet out. Packets on any other PID are dropped,
 * and so are an input's packets before its first PMT. From an input with several programmes, only
 * the first in its PAT is used.
 *
 * <p>The muxer sends its own PAT first, and again when an input sends one, at most once per 100 ms
 * of output time. Each input's PMT is rewritten and sent where the input sends it.
 *
 * <p>The next packet comes from the input whose "due time" (its latest PCR, counting the packet held
 * ahead, minus its first PCR) is earliest; ties go to the lower input. An input that ends or fails
 * drops out; the muxer ends when they all have.
 */
public class ProgramMuxMTSSource implements MTSSource {

	private static final Logger log = LoggerFactory.getLogger(ProgramMuxMTSSource.class);

	static final int MAX_INPUTS = 120;
	static final int PIDS_PER_INPUT = 0x20;
	private static final int FIRST_PMT_PID = 0x1000;
	private static final int FIRST_ES_PID = 0x100;
	private static final int NO_PCR_PID = 0x1fff;
	private static final int TRANSPORT_STREAM_ID = 1;
	/** 100 ms in 27 MHz ticks. */
	private static final long PAT_INTERVAL = 2_700_000;
	/** The highest programme number; 0 is the network PID's. */
	private static final int MAX_PROGRAM_NUMBER = 0xffff;

	private final List<MTSSource> sources;
	private final int firstProgramNumber;
	private final ArrayDeque<MTSPacket> queue = new ArrayDeque<>();
	private List<Input> inputs;
	private int patContinuity;
	private boolean patSent;
	private long outputTime;
	private long lastPatTime;

	private ProgramMuxMTSSource(List<MTSSource> sources, int firstProgramNumber) {
		this.sources = List.copyOf(sources);
		this.firstProgramNumber = firstProgramNumber;
		start();
	}

	private void start() {
		inputs = new ArrayList<>();
		for (int i = 0; i < sources.size(); i++) {
			inputs.add(new Input(i, firstProgramNumber + i, sources.get(i)));
		}
		queue.clear();
		patContinuity = 0;
		patSent = false;
		outputTime = 0;
		lastPatTime = 0;
	}

	@Override
	public MTSPacket nextPacket() throws Exception {
		if (!patSent) {
			queuePat();
			patSent = true;
		}
		while (queue.isEmpty()) {
			Input input = choose();
			if (input == null) {
				return null;
			}
			MTSPacket packet = input.next;
			input.next = null;
			input.readAhead();
			if (packet.isSourceStart()) {
				// Carried to the next packet this input sends out, should this one be dropped or replaced.
				input.pendingSourceStart = true;
			}
			Long pcr = pcr(packet);
			if (pcr != null) {
				if (input.firstPcr < 0) {
					input.firstPcr = pcr;
				}
				input.latestPcr = pcr;
				outputTime = Math.max(outputTime, pcr - input.firstPcr);
			}
			try {
				handle(input, packet);
			} catch (RuntimeException e) {
				log.warn("Input {} dropped: {}", input.index, e.toString());
				input.end();
			}
		}
		return queue.poll();
	}

	/** The input to take the next packet from, or null when all have ended. */
	private Input choose() {
		Input best = null;
		long bestDue = 0;
		for (Input input : inputs) {
			if (input.next == null && !input.ended) {
				input.readAhead();
			}
			if (input.next == null) {
				continue;
			}
			long due = input.due();
			if (best == null || due < bestDue) {
				best = input;
				bestDue = due;
			}
		}
		return best;
	}

	private void handle(Input input, MTSPacket packet) {
		int pid = packet.getPid();
		if (pid == 0) {
			for (SectionAssembler.Section section : input.sections.accept(packet)) {
				input.acceptPat(PATSection.parsePAT(section.data().duplicate()));
			}
			if (outputTime - lastPatTime >= PAT_INTERVAL) {
				queuePat();
			}
			return;
		}
		if (pid == input.pmtPid) {
			for (SectionAssembler.Section section : input.sections.accept(packet)) {
				ByteBuffer data = section.data().duplicate();
				if ((data.get(data.position()) & 0xff) == PMTSection.TABLE_ID) {
					input.acceptPmt(data);
					queueSection(FIRST_PMT_PID + input.index, input.rewrittenPmt, input);
				}
			}
			return;
		}
		Integer mapped = input.pidMap.get(pid);
		if (mapped != null && input.pmtSeen) {
			packet.setPid(mapped);
			queue.add(input.mark(packet));
		}
	}

	private void queuePat() {
		Map<Integer, Integer> programs = new LinkedHashMap<>();
		for (int i = 0; i < sources.size(); i++) {
			programs.put(firstProgramNumber + i, FIRST_PMT_PID + i);
		}
		for (byte[] b : PsiPackets.packets(0, PsiPackets.patSection(TRANSPORT_STREAM_ID, 0, programs), patContinuity)) {
			queue.add(new MTSPacket(ByteBuffer.wrap(b)));
			patContinuity++;
		}
		lastPatTime = outputTime;
	}

	private void queueSection(int pid, byte[] section, Input input) {
		for (byte[] b : PsiPackets.packets(pid, section, input.pmtContinuity)) {
			queue.add(input.mark(new MTSPacket(ByteBuffer.wrap(b))));
			input.pmtContinuity++;
		}
	}

	private static Long pcr(MTSPacket packet) {
		MTSPacket.AdaptationField field = packet.getAdaptationField();
		if (packet.isAdaptationFieldExist() && field != null && field.isPcrFlag() && field.getPcr() != null) {
			return field.getPcr().getValue();
		}
		return null;
	}

	/** Closes every input. */
	@Override
	public void close() throws Exception {
		Exception failure = null;
		for (MTSSource source : sources) {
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

	private static final class Input {
		final int index;
		final int programNumber;
		final MTSSource source;
		final SectionAssembler sections = new SectionAssembler();
		final Map<Integer, Integer> pidMap = new HashMap<>();
		int pmtPid = -1;
		boolean pmtSeen;
		byte[] lastPmt;
		byte[] rewrittenPmt;
		int pmtContinuity;
		long firstPcr = -1;
		long latestPcr = -1;
		MTSPacket next;
		boolean ended;
		/** A packet that started a new source was dropped or replaced: the next one sent out is marked. */
		boolean pendingSourceStart;

		Input(int index, int programNumber, MTSSource source) {
			this.index = index;
			this.programNumber = programNumber;
			this.source = source;
		}

		void readAhead() {
			try {
				next = source.nextPacket();
			} catch (Exception e) {
				log.warn("Input {} failed; its programme stops", index, e);
				next = null;
			}
			if (next == null) {
				ended = true;
			}
		}

		MTSPacket mark(MTSPacket packet) {
			if (pendingSourceStart) {
				packet.setSourceStart(true);
				pendingSourceStart = false;
			}
			return packet;
		}

		void end() {
			ended = true;
			next = null;
		}

		long due() {
			Long pcr = pcr(next);
			if (pcr != null) {
				return firstPcr < 0 ? 0 : pcr - firstPcr;
			}
			return firstPcr < 0 ? 0 : latestPcr - firstPcr;
		}

		void acceptPat(PATSection pat) {
			if (pmtPid >= 0) {
				return;
			}
			List<PROGSection> programs = Arrays.stream(pat.getPrograms()).filter(p -> p.getProgramNumber() != 0).toList();
			if (programs.isEmpty()) {
				return;
			}
			pmtPid = programs.get(0).getPmtPid();
			if (programs.size() > 1) {
				log.warn("Input {} carries {} programmes; only programme {} is used", index, programs.size(),
						programs.get(0).getProgramNumber());
			}
		}

		void acceptPmt(ByteBuffer data) {
			byte[] bytes = new byte[data.remaining()];
			data.duplicate().get(bytes);
			if (Arrays.equals(bytes, lastPmt)) {
				return;
			}
			PMTSection pmt = PMTSection.parse(data);
			List<PMTSection.PMTStream> streams = new ArrayList<>();
			for (PMTSection.PMTStream stream : pmt.getStreams()) {
				streams.add(new PMTSection.PMTStream(stream.getStreamTypeTag(), map(stream.getPid()), stream.getDescriptors()));
			}
			int pcrPid = pmt.getPcrPid() == NO_PCR_PID ? NO_PCR_PID : map(pmt.getPcrPid());
			rewrittenPmt = PsiPackets.pmtSection(programNumber, pmt.getVersionNumber(), pcrPid,
					pmt.getProgramDescriptors(), streams);
			lastPmt = bytes;
			pmtSeen = true;
		}

		private int map(int pid) {
			Integer mapped = pidMap.get(pid);
			if (mapped == null) {
				if (pidMap.size() >= PIDS_PER_INPUT) {
					throw new IllegalStateException("input " + index + " has more than " + PIDS_PER_INPUT + " PIDs");
				}
				mapped = FIRST_ES_PID + PIDS_PER_INPUT * index + pidMap.size();
				pidMap.put(pid, mapped);
			}
			return mapped;
		}
	}

	public static Builder builder() {
		return new Builder();
	}

	public static final class Builder {
		private final List<MTSSource> sources = new ArrayList<>();
		private int firstProgramNumber = 1;

		private Builder() {
		}

		/** The first input's programme number, the next input's one more, and so on; default 1. */
		public Builder firstProgramNumber(int number) {
			Preconditions.checkArgument(number >= 1 && number <= MAX_PROGRAM_NUMBER,
					"firstProgramNumber must be from 1 to %s, not %s", MAX_PROGRAM_NUMBER, number);
			this.firstProgramNumber = number;
			return this;
		}

		/** Adds the next input: the first added becomes programme {@link #firstProgramNumber(int)}. */
		public Builder addSource(MTSSource source) {
			sources.add(Objects.requireNonNull(source, "source"));
			return this;
		}

		/** A {@link ResettableMTSSource} when every input is one. */
		public ProgramMuxMTSSource build() {
			Preconditions.checkArgument(!sources.isEmpty(), "no inputs");
			Preconditions.checkArgument(sources.size() <= MAX_INPUTS, "at most %s inputs, not %s", MAX_INPUTS, sources.size());
			Preconditions.checkArgument(firstProgramNumber + sources.size() - 1 <= MAX_PROGRAM_NUMBER,
					"%s inputs from programme %s run past programme %s", sources.size(), firstProgramNumber, MAX_PROGRAM_NUMBER);
			if (sources.stream().allMatch(ResettableMTSSource.class::isInstance)) {
				return new Resettable(sources, firstProgramNumber);
			}
			return new ProgramMuxMTSSource(sources, firstProgramNumber);
		}
	}

	private static final class Resettable extends ProgramMuxMTSSource implements ResettableMTSSource {
		private Resettable(List<MTSSource> sources, int firstProgramNumber) {
			super(sources, firstProgramNumber);
		}

		/** Resets every input and starts again, with the PAT first. */
		@Override
		public void reset() throws Exception {
			for (MTSSource source : ((ProgramMuxMTSSource) this).sources) {
				((ResettableMTSSource) source).reset();
			}
			((ProgramMuxMTSSource) this).start();
		}
	}
}
