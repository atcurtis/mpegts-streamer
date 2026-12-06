package org.taktik.mpegts;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Drops the audio that runs on past a source's last video frame, just before a splice.
 *
 * <p>The output re-anchors so that each stream follows on from its own last PES. When a source's
 * audio runs on past its video, the audio decides where the next source starts, and the video
 * freezes for the difference. Dropping the audio PES that start at or after the end of the last
 * video frame lets the next source start straight after it instead; the audio PES that straddles
 * that point is kept, so audio stays continuous.
 *
 * <p>It works on source timestamps, so it must see packets before the retimer rewrites them. It
 * looks ahead for the next source start; with none queued nothing is dropped. Continuity counters on
 * a PID it has dropped from are shifted on every later packet, so the gap doesn't show as loss.
 *
 * <p>Not thread-safe.
 */
final class SpliceAudioTrimmer {
	private static final Logger log = LoggerFactory.getLogger(SpliceAudioTrimmer.class);
	private static final long NONE = Long.MIN_VALUE;

	private record Program(int videoPid, BitSet audioPids) {
	}

	private final Map<Integer, Program> programsByPmtPid = new HashMap<>();
	/** Indexed by audio PID: the video PID of its program, or -1. */
	private final int[] videoPidByAudioPid = IntArrays.filled(Constants.PID_COUNT, -1);
	private final BitSet videoPids = new BitSet();

	/** Indexed by video PID, in this source: the highest PTS seen and the last decode time (90 kHz), or NONE. */
	private final long[] maxVideoPts = new long[Constants.PID_COUNT];
	private final long[] lastVideoDecode = new long[Constants.PID_COUNT];
	/** Indexed by video PID: the smallest step between successive decode times, a frame, or 0. */
	private final long[] videoFrame = new long[Constants.PID_COUNT];
	/** Indexed by video PID: where this source's last frame ends, once planned; or NONE. */
	private final long[] videoEnd = new long[Constants.PID_COUNT];
	private boolean planned;

	private final BitSet dropping = new BitSet();
	/** Indexed by PID: how many packets have been dropped, mod 16. */
	private final int[] counterShift = new int[Constants.PID_COUNT];
	private int droppedPes;
	private long furthestDropped = NONE;
	private long trimmedFrom = NONE;

	SpliceAudioTrimmer() {
		Arrays.fill(maxVideoPts, NONE);
		Arrays.fill(lastVideoDecode, NONE);
		Arrays.fill(videoEnd, NONE);
	}

	/** Takes the video PID (the first video stream) and audio PIDs of the program on {@code pmtPid}. */
	void updateProgram(int pmtPid, PMTSection pmt) {
		int videoPid = -1;
		BitSet audioPids = new BitSet();
		for (PMTSection.PMTStream stream : pmt.getStreams()) {
			if (videoPid < 0 && StreamTypes.isVideo(stream.getStreamTypeTag())) {
				videoPid = stream.getPid();
			} else if (StreamTypes.isAudio(stream.getStreamTypeTag())) {
				audioPids.set(stream.getPid());
			}
		}
		programsByPmtPid.put(pmtPid, new Program(videoPid, audioPids));
		rebuild();
	}

	/** Forgets programs whose PMT PID is not in {@code pmtPids}. */
	void retainPrograms(BitSet pmtPids) {
		if (programsByPmtPid.keySet().removeIf(pmtPid -> !pmtPids.get(pmtPid))) {
			rebuild();
		}
	}

	private void rebuild() {
		Arrays.fill(videoPidByAudioPid, -1);
		videoPids.clear();
		for (Program program : programsByPmtPid.values()) {
			if (program.videoPid() < 0) {
				continue; // no video to trim to
			}
			videoPids.set(program.videoPid());
			BitSet audio = program.audioPids();
			for (int pid = audio.nextSetBit(0); pid >= 0; pid = audio.nextSetBit(pid + 1)) {
				videoPidByAudioPid[pid] = program.videoPid();
			}
		}
	}

	/**
	 * Returns true if {@code packet} is to be dropped; otherwise fixes up its continuity counter.
	 *
	 * @param spliceQueued whether a source start is among {@code upcoming}
	 * @param upcoming     the packets that follow, in order; only read
	 */
	boolean drop(MTSPacket packet, boolean spliceQueued, Iterable<MTSPacket> upcoming) {
		if (packet.isSourceStart()) {
			newSource();
		}
		int pid = packet.getPid();
		if (videoPids.get(pid)) {
			noteVideo(pid, packet);
		} else if (videoPidByAudioPid[pid] >= 0 && packet.isPayloadUnitStartIndicator()) {
			Long pts = pts(packet);
			if (pts != null && spliceQueued && !planned) {
				plan(upcoming);
			}
			long end = planned ? videoEnd[videoPidByAudioPid[pid]] : NONE;
			boolean drop = pts != null && end != NONE && pts >= end;
			dropping.set(pid, drop);
			if (drop) {
				droppedPes++;
				furthestDropped = Math.max(furthestDropped, pts);
				trimmedFrom = trimmedFrom == NONE ? end : Math.min(trimmedFrom, end);
			}
		}
		if (dropping.get(pid)) {
			counterShift[pid] = (counterShift[pid] + 1) % 16;
			return true;
		}
		if (counterShift[pid] != 0) {
			packet.setContinuityCounter(Math.floorMod(packet.getContinuityCounter() - counterShift[pid], 16));
		}
		return false;
	}

	private void newSource() {
		if (droppedPes > 0) {
			log.info("Trimmed {} audio PES, starting up to {} ms after the last video frame ended, before the new source",
					droppedPes, (furthestDropped - trimmedFrom) / 90);
		}
		droppedPes = 0;
		furthestDropped = NONE;
		trimmedFrom = NONE;
		planned = false;
		dropping.clear();
		Arrays.fill(maxVideoPts, NONE);
		Arrays.fill(lastVideoDecode, NONE);
		Arrays.fill(videoEnd, NONE);
	}

	private void noteVideo(int pid, MTSPacket packet) {
		if (!packet.isPayloadUnitStartIndicator()) {
			return;
		}
		Long pts = pts(packet);
		if (pts == null) {
			return;
		}
		maxVideoPts[pid] = Math.max(maxVideoPts[pid], pts);
		long decode = decodeTime(packet, pts);
		long last = lastVideoDecode[pid];
		lastVideoDecode[pid] = decode;
		long step = decode - last;
		if (last != NONE && step > 0 && (videoFrame[pid] == 0 || step < videoFrame[pid])) {
			videoFrame[pid] = step;
		}
	}

	/** Works out where each program's last video frame before the queued source start ends. */
	private void plan(Iterable<MTSPacket> upcoming) {
		long[] latest = maxVideoPts.clone();
		long[] frame = videoFrame.clone();
		long[] lastDecode = lastVideoDecode.clone();
		for (MTSPacket next : upcoming) {
			if (next.isSourceStart()) {
				break;
			}
			int pid = next.getPid();
			if (!videoPids.get(pid) || !next.isPayloadUnitStartIndicator()) {
				continue;
			}
			Long pts = pts(next);
			if (pts == null) {
				continue;
			}
			latest[pid] = Math.max(latest[pid], pts);
			long decode = decodeTime(next, pts);
			long step = decode - lastDecode[pid];
			if (lastDecode[pid] != NONE && step > 0 && (frame[pid] == 0 || step < frame[pid])) {
				frame[pid] = step;
			}
			lastDecode[pid] = decode;
		}
		for (int pid = videoPids.nextSetBit(0); pid >= 0; pid = videoPids.nextSetBit(pid + 1)) {
			videoEnd[pid] = latest[pid] == NONE ? NONE : latest[pid] + frame[pid];
		}
		planned = true;
	}

	private static Long pts(MTSPacket packet) {
		if (!PesTimestamps.isPesStart(packet)) {
			return null;
		}
		ByteBuffer payload = packet.getPayload();
		return PesTimestamps.hasPts(payload) ? PesTimestamps.read(payload, PesTimestamps.PTS_OFFSET) : null;
	}

	private static long decodeTime(MTSPacket packet, long pts) {
		ByteBuffer payload = packet.getPayload();
		return PesTimestamps.hasDts(payload) ? PesTimestamps.read(payload, PesTimestamps.DTS_OFFSET) : pts;
	}
}
