package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taktik.mpegts.sinks.VTTCue;
import org.taktik.mpegts.sinks.hls.HLSSink;
import org.taktik.mpegts.sources.MTSSource;
import org.taktik.mpegts.sources.MTSSources;
import org.taktik.mpegts.sources.ProgMTSSource;

/** The two-program asset, spliced to itself, through {@link Streamer} into an {@link HLSSink}. */
public class HLSSinkEndToEndTest {

	private static final Pattern EXTINF = Pattern.compile("#EXTINF:([0-9.]+),\n(\\S+)");

	@TempDir
	static Path dir;

	@BeforeAll
	static void streamOnce() throws Exception {
		File asset = new File(HLSSinkEndToEndTest.class.getResource("/two_programs_h264_aac.ts").toURI());
		HLSSink sink = HLSSink.builder()
				.outputDir(dir)
				.segmentDuration(Duration.ofSeconds(2))
				.playlistSize(20)
				.variant(1, 1_500_000, 640, 360).codecs("avc1.64001e,mp4a.40.2")
				.variant(2, 400_000, 320, 180).codecs("avc1.64000d,mp4a.40.2")
				.subtitles("en", "English")
				.build();
		for (int s = 0; s < 25; s++) {
			sink.addCue(new VTTCue(Duration.ofSeconds(s), Duration.ofSeconds(s + 1), "second " + s));
		}
		MTSSource source = ProgMTSSource.builder()
				.addSource(MTSSources.from(asset))
				.addSource(MTSSources.from(asset))
				.setFixContinuity(true)
				.build();
		Streamer streamer = Streamer.builder().setSource(source).setSink(sink).setClock(new FakeOutputClock(0)).build();
		streamer.stream();
		streamer.join();
		sink.close();
	}

	private static String read(String name) throws IOException {
		return Files.readString(dir.resolve(name));
	}

	/** (duration, uri) for each segment listed. */
	private static List<String[]> segments(String playlist) throws IOException {
		List<String[]> segments = new ArrayList<>();
		Matcher m = EXTINF.matcher(read(playlist));
		while (m.find()) {
			segments.add(new String[] {m.group(1), m.group(2)});
		}
		return segments;
	}

	private static List<byte[]> packets(String file) throws IOException {
		byte[] all = Files.readAllBytes(dir.resolve(file));
		assertEquals(0, all.length % 188, file);
		List<byte[]> packets = new ArrayList<>();
		for (int i = 0; i < all.length; i += 188) {
			packets.add(Arrays.copyOfRange(all, i, i + 188));
		}
		return packets;
	}

	private static boolean isKeyFrameStart(byte[] p) {
		boolean pusi = (p[1] & 0x40) != 0;
		boolean adaptation = (p[3] & 0x20) != 0;
		return pusi && adaptation && (p[4] & 0xff) > 0 && (p[5] & 0x40) != 0;
	}

	@Test
	public void everySegmentStartsWithPatPmtKeyFrame() throws Exception {
		int checked = 0;
		for (int v = 0; v < 2; v++) {
			for (String[] segment : segments("out_" + v + ".m3u8")) {
				List<byte[]> packets = packets(segment[1]);
				assertEquals(0, TestPackets.pid(packets.get(0)), segment[1]);
				assertEquals(4096 + v, TestPackets.pid(packets.get(1)), segment[1]);
				assertTrue(isKeyFrameStart(packets.get(2)), segment[1] + " third packet is a key frame start");
				checked++;
			}
		}
		assertTrue(checked >= 16, "segments checked: " + checked);
	}

	@Test
	public void seamlessSpliceIsNotMarkedWhenAllowed(@TempDir Path seamless) throws Exception {
		File asset = new File(HLSSinkEndToEndTest.class.getResource("/two_programs_h264_aac.ts").toURI());
		HLSSink sink = HLSSink.builder()
				.outputDir(seamless)
				.segmentDuration(Duration.ofSeconds(2))
				.playlistSize(20)
				.maxSeamlessGap(Duration.ofSeconds(1))
				.variant(1, 1_500_000, 640, 360)
				.variant(2, 400_000, 320, 180)
				.subtitles("en", "English")
				.build();
		MTSSource source = ProgMTSSource.builder()
				.addSource(MTSSources.from(asset))
				.addSource(MTSSources.from(asset))
				.setFixContinuity(true)
				.build();
		Streamer streamer = Streamer.builder().setSource(source).setSink(sink).setClock(new FakeOutputClock(0)).build();
		streamer.stream();
		streamer.join();
		sink.close();
		for (String playlist : List.of("out_0.m3u8", "out_1.m3u8", "subs.m3u8")) {
			String text = Files.readString(seamless.resolve(playlist));
			assertFalse(text.contains("#EXT-X-DISCONTINUITY\n"), playlist + ":\n" + text);
			assertTrue(text.endsWith("#EXT-X-ENDLIST\n"), playlist);
		}
		assertEquals(Files.readString(seamless.resolve("out_0.m3u8")).replace("out_0_", "out_1_"),
				Files.readString(seamless.resolve("out_1.m3u8")));
	}

	@Test
	public void variantsHaveIdenticalBoundaries() throws Exception {
		assertEquals(read("out_0.m3u8").replace("out_0_", "out_1_"), read("out_1.m3u8"));
	}

	@Test
	public void spliceIsMarkedDiscontinuity() throws Exception {
		for (String playlist : List.of("out_0.m3u8", "out_1.m3u8", "subs.m3u8")) {
			String text = read(playlist);
			assertEquals(1, text.split("#EXT-X-DISCONTINUITY\n", -1).length - 1, playlist + ":\n" + text);
			assertTrue(text.endsWith("#EXT-X-ENDLIST\n"), playlist);
		}
	}

	@Test
	public void subtitleSegmentsMatchVideoSequences() throws Exception {
		List<String[]> video = segments("out_0.m3u8");
		List<String[]> subs = segments("subs.m3u8");
		assertEquals(video.size(), subs.size());
		for (int i = 0; i < video.size(); i++) {
			assertEquals(video.get(i)[1].replace("out_0_", "subs_").replace(".ts", ".vtt"), subs.get(i)[1]);
			assertEquals(video.get(i)[0], subs.get(i)[0], subs.get(i)[1]);
		}
		String all = String.join("", subs.stream().map(s -> {
			try {
				return read(s[1]);
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		}).toList());
		assertTrue(all.startsWith("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000\n"), all);
		assertTrue(all.contains("second 5"), all);
		assertTrue(all.contains("second 15"), all);
	}

	@Test
	public void extinfNeverExceedsTargetDuration() throws Exception {
		for (String playlist : List.of("out_0.m3u8", "out_1.m3u8", "subs.m3u8")) {
			String text = read(playlist);
			assertTrue(text.contains("#EXT-X-TARGETDURATION:6\n"), text);
			List<String[]> segments = segments(playlist);
			assertFalse(segments.isEmpty(), playlist);
			for (String[] segment : segments) {
				assertTrue(Double.parseDouble(segment[0]) <= 6.0, playlist + " " + segment[1] + " " + segment[0]);
			}
		}
	}
}
