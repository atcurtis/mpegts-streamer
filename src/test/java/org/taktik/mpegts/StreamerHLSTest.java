package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.sinks.TeeSink;
import org.taktik.mpegts.sinks.UDPTransport;
import org.taktik.mpegts.sinks.hls.HLSSink;
import org.taktik.mpegts.sources.MTSSource;
import org.taktik.mpegts.sources.MTSSources;
import org.taktik.mpegts.sources.ProgMTSSource;

/**
 * The {@link StreamerTest} media, looped several times, streamed in real time into an {@link HLSSink}.
 *
 * <p>Writes to {@code /dev/shm/hls_live} (or the {@code hls.dir} system property), so the live
 * output can be served and watched while the test runs: open {@code master.m3u8} in VLC. The same
 * stream also goes to UDP, as in {@link StreamerTest} ({@code udp://@:1234}), through a
 * {@link TeeSink}, so the two can be compared at each splice. Audio running past the last video
 * frame is trimmed at each splice ({@link Streamer.StreamerBuilder#setTrimAudioAtSplices}); run with
 * {@code -Dtrim.audio=false} to compare without. Splices whose timestamps carry on with at most a
 * 250 ms gap aren't marked {@code #EXT-X-DISCONTINUITY} in the HLS output ({@code -Dhls.seamless.ms}
 * sets the limit; -1 marks every splice). Takes about as long as the media plays,
 * {@value #LOOPS} × 30 s.
 */
public class StreamerHLSTest {

	static final Logger LOGGER = LoggerFactory.getLogger(StreamerHLSTest.class);

	private static final int LOOPS = 5;
	private static final int PLAYLIST_SIZE = 5;
	private static final int RETAINED = 5;
	private static final Duration SEGMENT = Duration.ofSeconds(2);
	private static final Pattern EXTINF = Pattern.compile("#EXTINF:([0-9.]+),\n(\\S+)");
	private static final Pattern MEDIA_SEQUENCE = Pattern.compile("#EXT-X-MEDIA-SEQUENCE:(\\d+)");
	private static final Pattern TARGET = Pattern.compile("#EXT-X-TARGETDURATION:(\\d+)");
	private static final Pattern OWN_FILES = Pattern.compile("master\\.m3u8|out_\\d+(_\\d+\\.ts|\\.m3u8)(\\.tmp)?");

	@Test
	public void loopedMediaToHls() throws Exception {
		Path dir = Path.of(System.getProperty("hls.dir", "/dev/shm/hls_live"));
		Files.createDirectories(dir);
		// Start afresh: the sink would otherwise resume a previous run's numbering.
		try (Stream<Path> files = Files.list(dir)) {
			for (Path file : files.filter(f -> OWN_FILES.matcher(f.getFileName().toString()).matches()).toList()) {
				Files.delete(file);
			}
		}
		LOGGER.info("Writing HLS to {}; play {}", dir, dir.resolve("master.m3u8"));

		File tsFile = new File(getClass().getResource("/file_example_MP4_480_1_5MG.ts").toURI());
		// Splices whose timestamps carry on with at most this gap aren't marked as discontinuities.
		long seamlessMillis = Long.parseLong(System.getProperty("hls.seamless.ms", "250"));
		LOGGER.info("Leaving seamless splices unmarked: {}", seamlessMillis < 0 ? "no" : "up to " + seamlessMillis + " ms gap");
		HLSSink.Builder hls = HLSSink.builder();
		if (seamlessMillis >= 0) {
			hls.maxSeamlessGap(Duration.ofMillis(seamlessMillis));
		}
		HLSSink sink = hls
				.outputDir(dir)
				.segmentDuration(SEGMENT)
				.playlistSize(PLAYLIST_SIZE)
				.retainedSegments(RETAINED)
				.variant(1, 1_000_000, 480, 270)
				.build();
		MTSSource source = ProgMTSSource.builder()
				.addSource(MTSSources.from(tsFile))
				.loops(LOOPS)
				.setFixContinuity(true)
				.build();
		UDPTransport udp = UDPTransport.builder()
				.setAddress("127.0.0.1")
				.setPort(1234)
				.setSoTimeout(5000)
				.setTtl(1)
				.build();
		TeeSink tee = TeeSink.of(sink, udp);
		boolean trim = Boolean.parseBoolean(System.getProperty("trim.audio", "true"));
		LOGGER.info("Trimming audio at splices: {}", trim);
		Streamer streamer = Streamer.builder().setSource(source).setSink(tee).setTrimAudioAtSplices(trim).build();
		streamer.stream();
		streamer.join();
		tee.close();

		String playlist = Files.readString(dir.resolve("out_0.m3u8"));
		LOGGER.info("Final playlist:\n{}", playlist);
		assertTrue(playlist.endsWith("#EXT-X-ENDLIST\n"), playlist);
		assertTrue(Files.readString(dir.resolve("master.m3u8")).contains("out_0.m3u8"));

		Matcher target = TARGET.matcher(playlist);
		assertTrue(target.find(), playlist);
		long targetSeconds = Long.parseLong(target.group(1));

		Matcher sequence = MEDIA_SEQUENCE.matcher(playlist);
		assertTrue(sequence.find(), playlist);
		long firstListed = Long.parseLong(sequence.group(1));

		List<String> listed = new ArrayList<>();
		Matcher extinf = EXTINF.matcher(playlist);
		while (extinf.find()) {
			double seconds = Double.parseDouble(extinf.group(1));
			String uri = extinf.group(2);
			assertTrue(seconds > 0 && seconds <= targetSeconds, uri + " lasts " + seconds + " s");
			assertEquals("out_0_" + (firstListed + listed.size()) + ".ts", uri, "sequence numbers have no gaps");
			assertSegmentStartsWithPatPmtKeyFrame(dir.resolve(uri));
			listed.add(uri);
		}
		assertEquals(PLAYLIST_SIZE, listed.size(), playlist);

		// About 30 s per loop in 2 s segments; allow for cuts that wait for a key frame.
		long produced = firstListed + listed.size();
		long expectedAtLeast = LOOPS * 30 / (2 * SEGMENT.toSeconds());
		assertTrue(produced >= expectedAtLeast, "segments produced: " + produced);

		// Old segments are deleted once they are past the playlist and the retained ones.
		try (Stream<Path> files = Files.list(dir)) {
			long onDisk = files.filter(f -> f.getFileName().toString().matches("out_0_\\d+\\.ts")).count();
			assertTrue(onDisk <= PLAYLIST_SIZE + RETAINED + 1, "segments on disk: " + onDisk);
		}
	}

	private static void assertSegmentStartsWithPatPmtKeyFrame(Path segment) throws IOException {
		byte[] all = Files.readAllBytes(segment);
		assertEquals(0, all.length % Constants.MPEGTS_PACKET_SIZE, segment.toString());
		List<byte[]> packets = new ArrayList<>();
		for (int i = 0; i < all.length && packets.size() < 3; i += Constants.MPEGTS_PACKET_SIZE) {
			packets.add(Arrays.copyOfRange(all, i, i + Constants.MPEGTS_PACKET_SIZE));
		}
		assertEquals(0, TestPackets.pid(packets.get(0)), segment + " starts with the PAT");
		assertEquals(4096, TestPackets.pid(packets.get(1)), segment + " then the PMT");
		byte[] p = packets.get(2);
		boolean keyFrameStart = (p[1] & 0x40) != 0 && (p[3] & 0x20) != 0 && (p[4] & 0xff) > 0 && (p[5] & 0x40) != 0;
		assertTrue(keyFrameStart, segment + " then a key frame");
	}
}
