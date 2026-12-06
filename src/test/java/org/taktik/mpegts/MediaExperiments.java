package org.taktik.mpegts;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sinks.PCRDebugTransportFilter;
import org.taktik.mpegts.sinks.TeeSink;
import org.taktik.mpegts.sinks.UDPTransport;
import org.taktik.mpegts.sinks.hls.HLSSink;

/**
 * Shared set-up for the playout experiments ported from {@code wip} ({@link Streamer3Test},
 * {@link Streamer4Test}). They play local media that is not in git, so they run only with
 * {@code -Dmedia.experiments=true}, and each one skips if a file it needs is missing.
 *
 * <ul>
 * <li>{@code -Dmedia.dir}: where the media is (default {@code media}, the git-ignored folder at the
 *     project root, holding copies of {@code wip}'s {@code D:/media}).</li>
 * <li>{@code -Dhls.dir}: where the HLS output goes (default {@code /dev/shm/hls_live}).</li>
 * <li>{@code -Dexperiment.seconds}: stop after this long; by default an experiment runs until its
 *     programme ends, which may be never.</li>
 * <li>{@code -Dpcr.debug=true}: log every PCR sent to UDP, as {@code wip} did (about 120 lines a
 *     second).</li>
 * </ul>
 *
 * Output goes to UDP port 1234 (watch {@code udp://@:1234} in VLC) and to an {@link HLSSink} (play
 * {@code master.m3u8} in the HLS directory).
 */
final class MediaExperiments {
	static final String ENABLE = "media.experiments";

	/** The media's first programme number; the rest follow on. */
	static final int FIRST_PROGRAM = 101;

	/**
	 * The Streamer's buffer, which is also how far it looks ahead at a splice. It covers about 2.5 s of
	 * the media (about 10 Mbit/s), more than the 1 s the Retimer looks for each stream's first
	 * timestamp in. {@code wip}'s 16 packets were too few: streams not seen ahead were assumed to
	 * start at their PCR, which put every splice of the short cdtv loop about 0.75 s late.
	 */
	static final int LOOK_AHEAD_PACKETS = 16_384;

	private static final Logger LOGGER = LoggerFactory.getLogger(MediaExperiments.class);
	private static final Pattern OWN_FILES = Pattern.compile("master\\.m3u8|out_\\d+(_\\d+\\.ts|\\.m3u8)(\\.tmp)?");
	/** The media's four programmes, all on the same ladder: number, bandwidth, width, height. */
	private static final int[][] LADDER = {
			{101, 6_740_800, 1920, 1080},
			{102, 2_340_817, 1280, 720},
			{103, 803_739, 768, 432},
			{104, 314_846, 640, 360}};

	private MediaExperiments() {
	}

	/** A media file, or the test is skipped if it is missing. */
	static File media(String name) {
		File file = Path.of(System.getProperty("media.dir", "media"), name).toFile();
		assumeTrue(file.isFile(), "media file missing: " + file);
		return file;
	}

	/**
	 * UDP port 1234 (through wip's PCR logging if {@code -Dpcr.debug=true}) and an HLSSink with one variant per programme of the
	 * media's ladder, in a directory cleared of an earlier run's files.
	 */
	static MTSSink sinks(Duration segmentDuration, int playlistSize) throws IOException {
		Path dir = Path.of(System.getProperty("hls.dir", "/dev/shm/hls_live"));
		Files.createDirectories(dir);
		try (Stream<Path> files = Files.list(dir)) {
			for (Path file : files.filter(f -> OWN_FILES.matcher(f.getFileName().toString()).matches()).toList()) {
				Files.delete(file);
			}
		}
		HLSSink.Builder hls = HLSSink.builder()
				.outputDir(dir)
				.segmentDuration(segmentDuration)
				.playlistSize(playlistSize);
		for (int[] v : LADDER) {
			hls.variant(v[0], v[1], v[2], v[3]);
		}
		LOGGER.info("Playing to udp://@:1234 and {}", dir.resolve("master.m3u8"));
		MTSSink udp = UDPTransport.builder()
				.setAddress("127.0.0.1")
				.setPort(1234)
				.setSoTimeout(5000)
				.setTtl(1)
				.build();
		if (Boolean.getBoolean("pcr.debug")) {
			udp = PCRDebugTransportFilter.wrap(udp);
		}
		return TeeSink.of(hls.build(), udp);
	}

	/** Streams until the programme ends, or for {@code -Dexperiment.seconds} if set. */
	static void run(Streamer streamer) throws InterruptedException {
		streamer.stream();
		Long seconds = Long.getLong("experiment.seconds");
		if (seconds == null) {
			streamer.join();
		} else {
			Thread.sleep(seconds * 1000);
			streamer.stop(); // also waits for the streaming thread
		}
	}
}
