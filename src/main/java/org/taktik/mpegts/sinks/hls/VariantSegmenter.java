package org.taktik.mpegts.sinks.hls;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.BitSet;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.Constants;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PesTimestamps;

/**
 * Cuts one program's packets into {@code .ts} segments, each starting with a PAT for that program,
 * its PMT and a video key frame, and keeps the program's media playlist up to date.
 *
 * <p>Not thread-safe: called from the streaming thread only.
 */
final class VariantSegmenter {
	private static final Logger log = LoggerFactory.getLogger(VariantSegmenter.class);

	/**
	 * A segment boundary just made: the new segment's number, its first video PTS, whether it follows
	 * a discontinuity, and where the segment before it ended (its first PTS plus its duration; equal to
	 * {@code startPts90k} when there was none). After a discontinuity the previous end comes before the
	 * new start, so the gap between them belongs to neither segment.
	 */
	record Cut(long sequence, long startPts90k, boolean discontinuity, long previousEndPts90k) {
	}

	private final int index;
	private final Path dir;
	private final int programNumber;
	private final long segmentDurationTicks;
	private final long maxSegmentDurationTicks;
	private final KeyFrameDetector detector;
	private final MediaPlaylist playlist;
	private final Instant outputTimeZero;

	private int transportStreamId;
	private int pmtPid = -1;
	private int videoPid = -1;
	private BitSet pids = new BitSet();
	private List<byte[]> pmtPackets = List.of();
	private int patCounter;
	private int pmtCounter;

	private FileChannel open;
	private long openSequence;
	private long openStartPts;
	private boolean openDiscontinuity;
	private boolean everOpened;
	private boolean forceCut;
	private boolean nextIsDiscontinuity;
	private long maxVideoPts = Long.MIN_VALUE;
	private long lastDecodeTime = Long.MIN_VALUE;
	private long frameInterval;
	private boolean completedSegment;
	private boolean warnedOverlong;
	private long lastEndPts = -1;

	VariantSegmenter(int index, Path dir, int programNumber, long segmentDurationTicks90k,
			long maxSegmentDurationTicks90k, KeyFrameDetector detector, MediaPlaylist playlist,
			Instant outputTimeZero) {
		this.index = index;
		this.dir = dir;
		this.programNumber = programNumber;
		this.segmentDurationTicks = segmentDurationTicks90k;
		this.maxSegmentDurationTicks = maxSegmentDurationTicks90k;
		this.detector = detector;
		this.playlist = playlist;
		this.outputTimeZero = outputTimeZero;
	}

	int programNumber() {
		return programNumber;
	}

	/** Sets the program's PIDs, from its PAT entry and PMT. {@code pids} includes the PMT PID. */
	void setProgram(int transportStreamId, int pmtPid, int videoPid, BitSet pids) {
		this.transportStreamId = transportStreamId;
		this.pmtPid = pmtPid;
		this.videoPid = videoPid;
		this.pids = (BitSet) pids.clone();
	}

	/** The packets of the program's latest PMT section, written at the start of each segment. */
	void setPmtPackets(List<byte[]> pmtPackets) {
		this.pmtPackets = List.copyOf(pmtPackets);
	}

	/** Cuts at the next key frame whatever the duration, and tags the new segment as a discontinuity. */
	void forceCutAtNextKeyFrame() {
		forceCut = true;
		if (everOpened) {
			nextIsDiscontinuity = true;
		}
	}

	boolean hasCompletedSegment() {
		return completedSegment;
	}

	/** Where the last completed segment ended (first PTS plus duration), or -1 before any. */
	long lastEndPts90k() {
		return lastEndPts;
	}

	/** Writes {@code packet} if it belongs to this program; returns the cut it caused, or null. */
	Cut accept(MTSPacket packet) {
		int pid = packet.getPid();
		if (!pids.get(pid)) {
			return null;
		}
		Cut cut = null;
		if (pid == videoPid) {
			Long pts = videoPts(packet);
			if (pts != null && detector.isKeyFrameStart(packet)
					&& (!everOpened || forceCut || pts - openStartPts >= segmentDurationTicks)) {
				cut = cut(pts);
			}
			if (pts != null && open != null) {
				noteVideoTimestamps(packet, pts);
			}
		}
		if (open != null) {
			write(packet);
		}
		return cut;
	}

	/** Completes the open segment and ends the playlist. */
	void close() {
		close(true);
	}

	/** Completes the open segment, and ends the playlist if {@code end}; otherwise it is left open to continue. */
	void close(boolean end) {
		if (open != null) {
			closeSegment(null);
		}
		if (end) {
			playlist.end();
		}
		writePlaylist();
	}

	private static Long videoPts(MTSPacket packet) {
		if (!PesTimestamps.isPesStart(packet)) {
			return null;
		}
		ByteBuffer payload = packet.getPayload();
		return PesTimestamps.hasPts(payload) ? PesTimestamps.read(payload, PesTimestamps.PTS_OFFSET) : null;
	}

	private void noteVideoTimestamps(MTSPacket packet, long pts) {
		maxVideoPts = Math.max(maxVideoPts, pts);
		ByteBuffer payload = packet.getPayload();
		// Decode times rise one frame at a time; PTS jumps about with B-frames.
		long decode = PesTimestamps.hasDts(payload) ? PesTimestamps.read(payload, PesTimestamps.DTS_OFFSET) : pts;
		if (lastDecodeTime != Long.MIN_VALUE && decode > lastDecodeTime) {
			frameInterval = decode - lastDecodeTime;
		}
		lastDecodeTime = decode;
	}

	private Cut cut(long pts) {
		boolean forced = forceCut;
		long previousEnd = pts;
		if (open != null && closeSegment(forced ? null : pts)) {
			previousEnd = lastEndPts;
		}
		forceCut = false;
		boolean discontinuity = nextIsDiscontinuity;
		nextIsDiscontinuity = false;
		long sequence = playlist.nextSequence();
		// The schedule moves on even if this segment can't be written, so the next cut lands where
		// the other variants cut, and the cut is still reported so the subtitles stay numbered alike.
		openStartPts = pts;
		everOpened = true;
		Cut cut = new Cut(sequence, pts, discontinuity, previousEnd);
		Path file = dir.resolve(fileName(sequence));
		try {
			open = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
					StandardOpenOption.WRITE);
		} catch (IOException e) {
			log.warn("Can't open HLS segment {}; skipping it: {}", file, e.toString());
			abandon(file);
			return cut;
		}
		openSequence = sequence;
		openDiscontinuity = discontinuity;
		maxVideoPts = pts;
		lastDecodeTime = Long.MIN_VALUE;
		writeRaw(PatPacket.build(transportStreamId, programNumber, pmtPid, patCounter++));
		for (byte[] pmt : pmtPackets) {
			writeRaw(withCounter(pmt, pmtCounter++));
		}
		return cut;
	}

	private String fileName(long sequence) {
		return "out_" + index + "_" + sequence + ".ts";
	}

	/**
	 * @param nextStartPts the next segment's first video PTS, or null to measure by this segment's content
	 * @return whether the segment was completed and listed
	 */
	private boolean closeSegment(Long nextStartPts) {
		try {
			open.close();
		} catch (IOException e) {
			log.warn("Can't complete HLS segment {}: {}", fileName(openSequence), e.toString());
			abandon(dir.resolve(fileName(openSequence)));
			return false;
		}
		open = null;
		long end = nextStartPts != null ? nextStartPts : maxVideoPts + frameInterval;
		long duration = Math.max(0, end - openStartPts);
		if (duration > maxSegmentDurationTicks && !warnedOverlong) {
			warnedOverlong = true;
			log.warn("HLS segment {} lasts {} s, longer than the target duration; key frames are too far apart",
					fileName(openSequence), duration / 90_000.0);
		}
		Instant dateTime = outputTimeZero.plusNanos(openStartPts * 100_000 / 9);
		playlist.add(new SegmentInfo(openSequence, fileName(openSequence), duration / 90_000.0,
				openDiscontinuity, dateTime));
		completedSegment = true;
		lastEndPts = openStartPts + duration;
		for (String gone : playlist.takeFilesToDelete()) {
			try {
				Files.deleteIfExists(dir.resolve(gone));
			} catch (IOException e) {
				log.warn("Can't delete old HLS segment {}: {}", gone, e.toString());
			}
		}
		writePlaylist();
		return true;
	}

	private void writePlaylist() {
		Path file = dir.resolve("out_" + index + ".m3u8");
		try {
			PlaylistFiles.writeAtomically(file, playlist.render());
		} catch (IOException e) {
			log.warn("Can't write HLS playlist {}: {}", file, e.toString());
		}
	}

	private void write(MTSPacket packet) {
		ByteBuffer buffer = packet.getBuffer().duplicate();
		buffer.rewind();
		if (packet.getPid() == pmtPid) {
			byte[] bytes = new byte[Constants.MPEGTS_PACKET_SIZE];
			buffer.get(bytes);
			writeRaw(withCounter(bytes, pmtCounter++));
			return;
		}
		writeBuffer(buffer);
	}

	private void writeRaw(byte[] bytes) {
		writeBuffer(ByteBuffer.wrap(bytes));
	}

	private void writeBuffer(ByteBuffer buffer) {
		if (open == null) {
			return;
		}
		try {
			while (buffer.hasRemaining()) {
				open.write(buffer);
			}
		} catch (IOException e) {
			Path file = dir.resolve(fileName(openSequence));
			log.warn("Can't write HLS segment {}; skipping the rest of it: {}", file, e.toString());
			try {
				open.close();
			} catch (IOException ignored) {
				// Already failing.
			}
			open = null;
			abandon(file);
		}
	}

	/**
	 * Gives up on a segment: its number is never used again, and the next segment starts at the next
	 * scheduled cut, as a discontinuity, so cuts stay where the other variants make theirs.
	 */
	private void abandon(Path file) {
		open = null;
		playlist.abandonSequence();
		nextIsDiscontinuity = true;
		try {
			Files.deleteIfExists(file);
		} catch (IOException ignored) {
			// Nothing more to do; it is never listed.
		}
	}

	private static byte[] withCounter(byte[] packet, int counter) {
		byte[] copy = packet.clone();
		copy[3] = (byte) ((copy[3] & 0xf0) | (counter & 0x0f));
		return copy;
	}
}
