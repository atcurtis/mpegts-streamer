package org.taktik.mpegts.sinks.hls;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.Constants;
import org.taktik.mpegts.IntArrays;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PATSection;
import org.taktik.mpegts.PMTSection;
import org.taktik.mpegts.PROGSection;
import org.taktik.mpegts.SectionAssembler;
import org.taktik.mpegts.StreamTypes;
import org.taktik.mpegts.sinks.Discontinuity;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sinks.VTTCue;

/**
 * Publishes the stream as live adaptive HLS: one variant per declared program, each cut into
 * {@code .ts} segments at its own key frames, plus an optional WebVTT subtitle track.
 *
 * <p>Playlists left in the output directory by a run that died are continued, after a
 * discontinuity; ones a run finished with {@code #EXT-X-ENDLIST} are replaced, unless the sink is in
 * {@linkplain Builder#append(boolean) append mode}, which continues them too and leaves them open at
 * close.
 *
 * <p>Packets are repackaged, not re-muxed. {@link #addCue} may be called from any thread; every
 * other method from the streaming thread.
 */
public final class HLSSink implements MTSSink {
	private static final Logger log = LoggerFactory.getLogger(HLSSink.class);
	private static final Pattern OWN_FILES = Pattern.compile(
			"master\\.m3u8|out_\\d+\\.m3u8|out_\\d+_\\d+\\.ts|subs\\.m3u8|subs_\\d+\\.vtt|(master|out_\\d+|subs)\\.m3u8\\.tmp");

	/** One variant as declared on the builder. */
	private record Variant(int programNumber, long bandwidth, int width, int height, String codecs) {
		Variant withCodecs(String codecs) {
			return new Variant(programNumber, bandwidth, width, height, codecs);
		}
	}

	private final HLSSinkStore store;
	private final long segmentTicks;
	private final long maxSegmentTicks;
	private final int playlistSize;
	private final int retainedSegments;
	private final int targetDurationSeconds;
	private final long subtitleDelayTicks;
	private final List<Variant> variants;
	private final String subtitleLanguage;
	private final String subtitleName;
	/** Re-anchors whose timestamps continue with at most this gap aren't marked; null: all are. */
	private final Duration maxSeamlessGap;
	/** Continue the playlists found at start, finished or not, and leave them open at close. */
	private final boolean append;
	/** Indexed by variant: its program's streams (PID and type) as of its last PMT, or null. */
	private final List<String> streamsByVariant = new ArrayList<>();
	/** Variants whose streams changed since the last re-anchor. */
	private final BitSet streamsChanged = new BitSet();

	private final Object cueLock = new Object();
	private final List<VTTCue> earlyCues = new ArrayList<>();
	private SubtitleTrack subtitles;

	private List<VariantSegmenter> segmenters;
	/** PMT PID to variant index, from the latest PAT. */
	/** Indexed by PID: the variant whose PMT is on that PID in the latest PAT, or -1. */
	private final int[] variantByPmtPid = IntArrays.filled(Constants.PID_COUNT, -1);
	private final SectionAssembler pmtSections = new SectionAssembler();
	/** Indices of the variants whose program the latest PAT lists. */
	private final BitSet present = new BitSet();
	private final BitSet warnedMissing = new BitSet();
	private final BitSet warnedNoVideo = new BitSet();
	private int transportStreamId;
	private boolean masterWritten;
	private boolean closed;

	private HLSSink(Builder b, HLSSinkStore store) {
		this.store = store;
		this.segmentTicks = ticks(b.segmentDuration);
		this.maxSegmentTicks = ticks(b.maxSegmentDuration);
		this.playlistSize = b.playlistSize;
		this.retainedSegments = b.retainedSegments;
		this.targetDurationSeconds = (int) Math.ceil(b.maxSegmentDuration.toNanos() / 1e9);
		this.subtitleDelayTicks = ticks(b.subtitleDelay);
		this.variants = List.copyOf(b.variants);
		this.subtitleLanguage = b.subtitleLanguage;
		this.subtitleName = b.subtitleName;
		this.maxSeamlessGap = b.maxSeamlessGap;
		this.append = b.append;
	}

	public static Builder builder() {
		return new Builder();
	}

	/**
	 * Adds a subtitle cue; its times are presentation times on the output clock. A cue whose time
	 * has already been written is dropped.
	 *
	 * @throws IllegalStateException if the sink was built without {@code subtitles(...)}
	 */
	public void addCue(VTTCue cue) {
		if (subtitleLanguage == null) {
			throw new IllegalStateException("This HLS sink has no subtitle track");
		}
		synchronized (cueLock) {
			if (subtitles == null) {
				earlyCues.add(cue);
				return;
			}
		}
		subtitles.addCue(cue);
	}

	@Override
	public void start(Instant outputTimeZero) {
		if (segmenters != null) {
			return;
		}
		// Playlists left by a run that died are continued. One that was closed is finished: it is
		// replaced, unless appending.
		boolean resuming = exists("out_0.m3u8") && (append || !ended("out_0.m3u8"));
		if (!resuming) {
			deleteOwnFiles(name -> true);
		}
		List<MediaPlaylist> playlists = new ArrayList<>();
		for (int i = 0; i < variants.size(); i++) {
			int index = i;
			playlists.add(playlist("out_" + i + ".m3u8", resuming,
					name -> name.startsWith("out_" + index + "_") || name.equals("out_" + index + ".m3u8")));
		}
		// Every variant continues from the same number, even if one got further than another before
		// the restart or its playlist could not be read, so segment N is the same moment in each.
		long next = playlists.stream().mapToLong(MediaPlaylist::nextSequence).max().orElse(0);
		List<VariantSegmenter> created = new ArrayList<>();
		for (int i = 0; i < variants.size(); i++) {
			playlists.get(i).skipTo(next);
			created.add(new VariantSegmenter(i, store, variants.get(i).programNumber(), segmentTicks, maxSegmentTicks,
					new RandomAccessKeyFrameDetector(), playlists.get(i), outputTimeZero));
		}
		segmenters = List.copyOf(created);
		if (subtitleLanguage != null) {
			MediaPlaylist playlist = playlist("subs.m3u8", resuming, name -> name.startsWith("subs"));
			SubtitleTrack track = new SubtitleTrack(store, playlist, subtitleDelayTicks, outputTimeZero);
			synchronized (cueLock) {
				earlyCues.forEach(track::addCue);
				earlyCues.clear();
				subtitles = track;
			}
		}
	}

	private boolean exists(String name) {
		try {
			return store.stat(name).isPresent();
		} catch (IOException e) {
			log.warn("Can't look for {} in {}: {}", name, store, e.toString());
			return false;
		}
	}

	private String readText(String name) throws IOException {
		return new String(HLSSinkStores.readAll(store, name), StandardCharsets.UTF_8);
	}

	/** Whether the playlist was ended with {@code #EXT-X-ENDLIST}; false if it can't be read. */
	private boolean ended(String playlist) {
		try {
			return readText(playlist).lines().anyMatch(line -> line.strip().equals("#EXT-X-ENDLIST"));
		} catch (IOException e) {
			return false;
		}
	}

	/** The playlist to continue from {@code name}, or a new one after deleting the track's old files. */
	private MediaPlaylist playlist(String name, boolean resuming, java.util.function.Predicate<String> trackFiles) {
		if (resuming) {
			try {
				if (exists(name)) {
					Optional<MediaPlaylist> resumed = MediaPlaylist.resume(readText(name), playlistSize,
							retainedSegments, targetDurationSeconds);
					if (resumed.isPresent()) {
						return resumed.get();
					}
				}
			} catch (IOException e) {
				log.warn("Can't read the existing HLS playlist {} in {}; starting it afresh: {}", name, store,
						e.toString());
			}
			deleteOwnFiles(trackFiles);
		}
		return new MediaPlaylist(playlistSize, retainedSegments, targetDurationSeconds);
	}

	private void deleteOwnFiles(java.util.function.Predicate<String> which) {
		List<String> names;
		try {
			names = store.list();
		} catch (IOException e) {
			log.warn("Can't list the HLS files in {}: {}", store, e.toString());
			return;
		}
		for (String name : names) {
			if (OWN_FILES.matcher(name).matches() && which.test(name)) {
				try {
					store.deleteIfExists(name);
				} catch (IOException e) {
					log.warn("Can't delete old HLS file {} in {}: {}", name, store, e.toString());
				}
			}
		}
	}

	@Override
	public void discontinuity(Discontinuity discontinuity) {
		if (segmenters == null) {
			return;
		}
		boolean changed = !streamsChanged.isEmpty();
		streamsChanged.clear();
		if (maxSeamlessGap != null && discontinuity.timestampsContinue() && !changed
				&& discontinuity.timestampGap().compareTo(maxSeamlessGap) <= 0) {
			log.info("Timestamps continue across the re-anchor (largest gap {} ms): no discontinuity marked",
					discontinuity.timestampGap().toMillis());
			return;
		}
		for (VariantSegmenter segmenter : segmenters) {
			segmenter.forceCutAtNextKeyFrame();
		}
	}

	@Override
	public void notifyPatSection(MTSPacket packet, PATSection pat) {
		transportStreamId = pat.getSpecificId();
		Map<Integer, Integer> pmtPidByProgram = new HashMap<>();
		for (PROGSection program : pat.getPrograms()) {
			pmtPidByProgram.put(program.getProgramNumber(), program.getPmtPid());
		}
		Arrays.fill(variantByPmtPid, -1);
		present.clear();
		for (int i = 0; i < variants.size(); i++) {
			Integer pmtPid = pmtPidByProgram.get(variants.get(i).programNumber());
			if (pmtPid == null) {
				if (!warnedMissing.get(i)) {
					warnedMissing.set(i);
					log.warn("HLS variant {} wants program {}, which the PAT does not list; it is left out",
							i, variants.get(i).programNumber());
				}
				continue;
			}
			variantByPmtPid[pmtPid] = i;
			present.set(i);
		}
		pmtSections.retain(pid -> variantByPmtPid[pid] >= 0);
	}

	@Override
	public void notifyPmtSection(MTSPacket packet, PMTSection pmt) {
		int index = variantByPmtPid[packet.getPid()];
		if (index >= 0) {
			applyPmt(index, packet.getPid(), pmt);
		}
	}

	private void applyPmt(int index, int pmtPid, PMTSection pmt) {
		if (segmenters == null) {
			return;
		}
		int videoPid = -1;
		BitSet pids = new BitSet();
		pids.set(pmtPid);
		if (pmt.getPcrPid() != Constants.NULL_PID) {
			pids.set(pmt.getPcrPid());
		}
		StringBuilder streams = new StringBuilder();
		for (PMTSection.PMTStream stream : pmt.getStreams()) {
			streams.append(stream.getPid()).append(':').append(stream.getStreamTypeTag()).append(' ');
			pids.set(stream.getPid());
			if (videoPid < 0 && StreamTypes.isVideo(stream.getStreamTypeTag())) {
				videoPid = stream.getPid();
			}
		}
		if (videoPid < 0 && !warnedNoVideo.get(index)) {
			warnedNoVideo.set(index);
			log.warn("Program {} has no video stream; HLS variant {} can't be cut into segments",
					variants.get(index).programNumber(), index);
		}
		segmenters.get(index).setProgram(transportStreamId, pmtPid, videoPid, pids);
		while (streamsByVariant.size() <= index) {
			streamsByVariant.add(null);
		}
		String previous = streamsByVariant.set(index, streams.toString());
		if (previous != null && !previous.equals(streams.toString())) {
			streamsChanged.set(index);
		}
	}

	@Override
	public void send(MTSPacket packet) {
		if (segmenters == null) {
			start(Instant.now());
		}
		int pid = packet.getPid();
		int pmtVariant = variantByPmtPid[pid];
		if (pmtVariant >= 0) {
			collectPmt(pmtVariant, packet);
		}
		for (int i = 0; i < segmenters.size(); i++) {
			VariantSegmenter.Cut cut = segmenters.get(i).accept(packet);
			if (cut != null && i == 0 && subtitles != null) {
				subtitles.onCut(cut);
			}
		}
		if (subtitles != null && packet.isAdaptationFieldExist()) {
			MTSPacket.AdaptationField field = packet.getAdaptationField();
			if (field != null && field.isPcrFlag() && field.getPcr() != null) {
				subtitles.onOutputTime(field.getPcr().getValue());
			}
		}
		maybeWriteMaster();
	}

	/** Gathers a PMT section's packets; once whole, they go to the variant and its PIDs are set from it. */
	private void collectPmt(int index, MTSPacket packet) {
		for (SectionAssembler.Section section : pmtSections.accept(packet)) {
			if ((section.data().get(0) & 0xff) != PMTSection.TABLE_ID) {
				continue;
			}
			segmenters.get(index).setPmtPackets(section.packets());
			try {
				applyPmt(index, packet.getPid(), PMTSection.parse(section.data().duplicate()));
			} catch (RuntimeException e) {
				log.warn("Ignoring a malformed PMT on PID {}: {}", packet.getPid(), e.toString());
			}
		}
	}

	private void maybeWriteMaster() {
		if (masterWritten || present.isEmpty()) {
			return;
		}
		List<PlaylistFiles.VariantEntry> entries = new ArrayList<>();
		for (int i = 0; i < variants.size(); i++) {
			if (!present.get(i)) {
				continue;
			}
			if (!segmenters.get(i).hasCompletedSegment()) {
				return;
			}
			Variant v = variants.get(i);
			entries.add(new PlaylistFiles.VariantEntry("out_" + i + ".m3u8", v.bandwidth(), v.width(), v.height(),
					v.codecs()));
		}
		PlaylistFiles.SubtitleEntry subs = subtitleLanguage == null ? null
				: new PlaylistFiles.SubtitleEntry("subs.m3u8", subtitleLanguage, subtitleName);
		try {
			PlaylistFiles.writeAtomically(store, "master.m3u8", PlaylistFiles.renderMaster(entries, subs));
			masterWritten = true;
		} catch (IOException e) {
			log.warn("Can't write the HLS master playlist; will retry: {}", e.toString());
		}
	}

	@Override
	public void close() {
		if (segmenters == null || closed) {
			return;
		}
		closed = true;
		for (VariantSegmenter segmenter : segmenters) {
			segmenter.close(!append);
		}
		if (subtitles != null) {
			subtitles.close(segmenters.get(0).lastEndPts90k(), !append);
		}
		maybeWriteMaster();
	}

	private static long ticks(Duration duration) {
		return duration.toNanos() * 9 / 100_000;
	}

	/** Configures an {@link HLSSink}. */
	public static final class Builder {
		private static final Path DEFAULT_OUTPUT_DIR = Path.of("/dev/shm/hls_live/");
		/** Null until set: build() then uses the default directory. */
		private HLSSinkStore store;
		private Duration segmentDuration = Duration.ofSeconds(2);
		private int playlistSize = 5;
		private Integer retainedSegments;
		private Duration maxSegmentDuration;
		private Duration subtitleDelay = Duration.ofSeconds(2);
		private Duration maxSeamlessGap;
		private final List<Variant> variants = new ArrayList<>();
		private String subtitleLanguage;
		private String subtitleName;
		private boolean append;

		private Builder() {
		}

		/**
		 * The directory playlists and segments are written to: the same as
		 * {@code store(new HLSSinkFileStore(outputDir))}, so the directory is created now. Default
		 * {@code /dev/shm/hls_live/}, created by {@link #build()}. Only one of this and {@link #store} may be
		 * set, once.
		 *
		 * @throws IllegalStateException       if a store or directory is already set
		 * @throws java.io.UncheckedIOException if the directory can't be created
		 */
		public Builder outputDir(Path outputDir) {
			requireNoStore();
			if (outputDir == null) {
				throw new IllegalArgumentException("outputDir is required");
			}
			return store(new HLSSinkFileStore(outputDir));
		}

		/**
		 * Where playlists and segments are kept, in place of a directory. Only one of this and
		 * {@link #outputDir} may be set, once.
		 *
		 * @throws IllegalStateException if a store or directory is already set
		 */
		public Builder store(HLSSinkStore store) {
			requireNoStore();
			if (store == null) {
				throw new IllegalArgumentException("store is required");
			}
			this.store = store;
			return this;
		}

		private void requireNoStore() {
			if (store != null) {
				throw new IllegalStateException("The store is already set, to " + store);
			}
		}

		/** The target segment length: a cut happens at the first key frame at or after it. Default 2 s. */
		public Builder segmentDuration(Duration segmentDuration) {
			this.segmentDuration = segmentDuration;
			return this;
		}

		/** Segments listed in each media playlist; at least 3. Default 5. */
		public Builder playlistSize(int playlistSize) {
			this.playlistSize = playlistSize;
			return this;
		}

		/** Segments kept on disk after leaving the playlist. Default: the playlist size. */
		public Builder retainedSegments(int retainedSegments) {
			this.retainedSegments = retainedSegments;
			return this;
		}

		/** The longest segment expected; sets {@code EXT-X-TARGETDURATION}. Default 3 × the segment duration. */
		public Builder maxSegmentDuration(Duration maxSegmentDuration) {
			this.maxSegmentDuration = maxSegmentDuration;
			return this;
		}

		/** How long after its interval ends a subtitle segment is written. Default 2 s. */
		public Builder subtitleDelay(Duration subtitleDelay) {
			this.subtitleDelay = subtitleDelay;
			return this;
		}

		/**
		 * Append mode: at start, continue the playlists already in the output directory, even ones a
		 * previous run finished, after a discontinuity; at {@link HLSSink#close()}, complete the last
		 * segment but leave {@code #EXT-X-ENDLIST} out, so the next run can carry on. Default false:
		 * a finished playlist is replaced, and close ends each playlist. Playlists left by a run
		 * that died, never closed, are continued either way.
		 */
		public Builder append(boolean append) {
			this.append = append;
			return this;
		}

		/**
		 * Doesn't mark a re-anchor with {@code #EXT-X-DISCONTINUITY} (nor cut a segment for it) when
		 * every stream's timestamps carry on across it, none with a gap longer than
		 * {@code maxSeamlessGap}, and no variant's streams changed. Players then play straight on
		 * instead of resetting their decoders. HLS requires the tag when encoding parameters
		 * change, which this can't see: only use it when all sources are encoded alike. Default:
		 * not set, every re-anchor is marked.
		 */
		public Builder maxSeamlessGap(Duration maxSeamlessGap) {
			this.maxSeamlessGap = maxSeamlessGap;
			return this;
		}

		/** Publishes a program as the next variant. */
		public Builder variant(int programNumber, long bandwidthBps, int width, int height) {
			variants.add(new Variant(programNumber, bandwidthBps, width, height, null));
			return this;
		}

		/** Sets the {@code CODECS} attribute of the variant declared last. */
		public Builder codecs(String codecs) {
			if (variants.isEmpty()) {
				throw new IllegalStateException("codecs() applies to the last variant; declare one first");
			}
			variants.set(variants.size() - 1, variants.getLast().withCodecs(codecs));
			return this;
		}

		/** Adds a WebVTT subtitle track, e.g. {@code ("en", "English")}. */
		public Builder subtitles(String language, String name) {
			this.subtitleLanguage = language;
			this.subtitleName = name;
			return this;
		}

		/**
		 * @throws java.io.UncheckedIOException if no store or directory was set and the default directory
		 *                                      can't be created
		 */
		public HLSSink build() {
			if (variants.isEmpty()) {
				throw new IllegalStateException("Declare at least one variant");
			}
			requirePositive("segmentDuration", segmentDuration);
			if (playlistSize < 3) {
				throw new IllegalArgumentException("playlistSize must be at least 3, was " + playlistSize);
			}
			if (retainedSegments == null) {
				retainedSegments = playlistSize;
			}
			if (retainedSegments < 0) {
				throw new IllegalArgumentException("retainedSegments must not be negative, was " + retainedSegments);
			}
			if (maxSegmentDuration == null) {
				maxSegmentDuration = segmentDuration.multipliedBy(3);
			}
			requirePositive("maxSegmentDuration", maxSegmentDuration);
			if (maxSegmentDuration.compareTo(segmentDuration) < 0) {
				throw new IllegalArgumentException("maxSegmentDuration must be at least segmentDuration");
			}
			if (subtitleDelay == null || subtitleDelay.isNegative()) {
				throw new IllegalArgumentException("subtitleDelay must not be negative");
			}
			if (maxSeamlessGap != null && maxSeamlessGap.isNegative()) {
				throw new IllegalArgumentException("maxSeamlessGap must not be negative");
			}
			Set<Integer> programs = new HashSet<>();
			for (Variant v : variants) {
				if (v.programNumber() < 1 || v.programNumber() > 0xffff || !programs.add(v.programNumber())) {
					throw new IllegalArgumentException("Bad or repeated program number " + v.programNumber());
				}
				if (v.bandwidth() <= 0 || v.width() <= 0 || v.height() <= 0) {
					throw new IllegalArgumentException("Variant for program " + v.programNumber()
							+ " needs a positive bandwidth, width and height");
				}
			}
			if (subtitleLanguage != null && (subtitleLanguage.isBlank() || subtitleName == null || subtitleName.isBlank())) {
				throw new IllegalArgumentException("subtitles need a language and a name");
			}
			return new HLSSink(this, store != null ? store : new HLSSinkFileStore(DEFAULT_OUTPUT_DIR));
		}

		private static void requirePositive(String name, Duration value) {
			if (value == null || value.isNegative() || value.isZero()) {
				throw new IllegalArgumentException(name + " must be positive, was " + value);
			}
		}
	}
}
