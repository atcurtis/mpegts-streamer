package org.taktik.mpegts;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;

import org.taktik.mpegts.sinks.hls.HLSSink;
import org.taktik.mpegts.sources.MTSSources;

/**
 * An on-demand HLS ladder on disk for tests: {@code two_programs_h264_aac.ts} streamed once through
 * {@link Streamer} into {@link HLSSink}, every segment kept, and {@code #EXT-X-ENDLIST} appended to
 * each media playlist (the sink writes live playlists only).
 */
public final class HLSFixture {
	private HLSFixture() {
	}

	/** Writes master.m3u8, out_0.m3u8, out_1.m3u8 and their segments under {@code dir}; returns the master's URI. */
	public static URI write(Path dir) throws Exception {
		File asset = new File(HLSFixture.class.getResource("/two_programs_h264_aac.ts").toURI());
		HLSSink sink = sink(dir);
		Streamer streamer = Streamer.builder()
				.setSource(MTSSources.from(asset))
				.setSink(sink)
				.setClock(new FakeOutputClock(0))
				.build();
		streamer.stream();
		streamer.join();
		sink.close();
		for (int v = 0; v < 2; v++) {
			Files.writeString(dir.resolve("out_" + v + ".m3u8"), "#EXT-X-ENDLIST\n", StandardOpenOption.APPEND);
		}
		return dir.resolve("master.m3u8").toUri();
	}

	/** A sink with the fixture's settings, keeping every segment. */
	public static HLSSink sink(Path dir) {
		return HLSSink.builder()
				.outputDir(dir)
				.segmentDuration(Duration.ofSeconds(2))
				.playlistSize(1000)
				.retainedSegments(1000)
				.variant(1, 1_500_000, 640, 360)
				.variant(2, 400_000, 320, 180)
				.build();
	}

	/** The segment files listed in out_{variant}.m3u8, in order. */
	public static List<Path> segmentFiles(Path dir, int variant) throws IOException {
		return Files.readAllLines(dir.resolve("out_" + variant + ".m3u8")).stream()
				.map(String::strip)
				.filter(line -> !line.isEmpty() && !line.startsWith("#"))
				.map(dir::resolve)
				.toList();
	}
}
