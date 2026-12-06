package org.taktik.mpegts.sources;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.PMTSection;
import org.taktik.mpegts.PsiPackets;
import org.taktik.mpegts.StreamTypes;

/** Table rewriting for {@link ReDubSource}: new audio PIDs, and PMTs that list the new audio. */
final class ReDubPmts {
	private static final Logger log = LoggerFactory.getLogger(ReDubPmts.class);

	/** The first PID tried for a replacement audio stream. */
	static final int FIRST_AUDIO_PID = 0x1E00;
	private static final int MAX_PID = 0x1FFE;

	/** Allocated PIDs, keyed by (programIndex, streamIndex). */
	private final Map<Long, Integer> allocated = new HashMap<>();
	/** The last section written, and its version, per PMT PID. */
	private final Map<Integer, byte[]> lastSection = new HashMap<>();
	private final Map<Integer, Integer> versions = new HashMap<>();

	/** The audio streams of a PMT, in order (StreamTypes.isAudio). */
	static List<PMTSection.PMTStream> audioStreams(PMTSection pmt) {
		List<PMTSection.PMTStream> audio = new ArrayList<>();
		for (PMTSection.PMTStream stream : pmt.getStreams()) {
			if (StreamTypes.isAudio(stream.getStreamTypeTag())) {
				audio.add(stream);
			}
		}
		return audio;
	}

	/**
	 * Output PID for audio stream {@code streamIndex} of video programme {@code programIndex}: stable
	 * while it is not in {@code used}. On a clash it moves to the next PID that is neither in
	 * {@code used} nor allocated to another stream, and logs.
	 */
	int audioPid(int programIndex, int streamIndex, BitSet used) {
		long key = ((long) programIndex << 32) | streamIndex;
		Integer current = allocated.get(key);
		if (current != null && !used.get(current)) {
			return current;
		}
		int pid = FIRST_AUDIO_PID;
		while (pid <= MAX_PID && (used.get(pid) || allocated.containsValue(pid))) {
			pid++;
		}
		if (pid > MAX_PID) {
			throw new IllegalStateException("No free PID for audio stream " + streamIndex + " of programme " + programIndex);
		}
		if (current != null) {
			log.warn("PID 0x{} for audio stream {} of programme {} is now in use; moving it to 0x{}",
					Integer.toHexString(current), streamIndex, programIndex, Integer.toHexString(pid));
		}
		allocated.put(key, pid);
		return pid;
	}

	/**
	 * The rewritten PMT section (CRC included) for {@code pmtPid}: the video PMT's own audio removed,
	 * {@code audio} added after the rest on {@code audioPids}, with types and descriptors as given.
	 * Version: per {@code pmtPid}, from 0, +1 mod 32 when the bytes change.
	 */
	byte[] rewrite(int pmtPid, PMTSection video, List<PMTSection.PMTStream> audio, List<Integer> audioPids) {
		List<PMTSection.PMTStream> streams = new ArrayList<>();
		for (PMTSection.PMTStream stream : video.getStreams()) {
			if (!StreamTypes.isAudio(stream.getStreamTypeTag())) {
				streams.add(stream);
			}
		}
		for (int i = 0; i < audio.size(); i++) {
			PMTSection.PMTStream a = audio.get(i);
			streams.add(new PMTSection.PMTStream(a.getStreamTypeTag(), audioPids.get(i), a.getDescriptors()));
		}
		int version = versions.getOrDefault(pmtPid, 0);
		byte[] section = PsiPackets.pmtSection(video.getProgramNumber(), version, video.getPcrPid(),
				video.getProgramDescriptors(), streams);
		byte[] last = lastSection.get(pmtPid);
		if (last != null && !Arrays.equals(withVersion(last, version), withVersion(section, version))) {
			version = (version + 1) & 0x1f;
			section = PsiPackets.pmtSection(video.getProgramNumber(), version, video.getPcrPid(),
					video.getProgramDescriptors(), streams);
		} else if (last != null) {
			section = last;
		}
		versions.put(pmtPid, version);
		lastSection.put(pmtPid, section);
		return section;
	}

	/** Forgets every allocation and every per-PMT-PID version. */
	void reset() {
		allocated.clear();
		lastSection.clear();
		versions.clear();
	}

	/** The section with its version set to {@code version}, ignoring the CRC. */
	private static byte[] withVersion(byte[] section, int version) {
		byte[] copy = Arrays.copyOf(section, section.length - 4);
		copy[5] = (byte) ((copy[5] & 0xc1) | ((version & 0x1f) << 1));
		return copy;
	}
}
