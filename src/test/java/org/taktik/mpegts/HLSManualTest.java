package org.taktik.mpegts;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import io.lindstrom.m3u8.model.MultivariantPlaylist;
import io.lindstrom.m3u8.model.Resolution;
import io.lindstrom.m3u8.model.Variant;
import io.lindstrom.m3u8.parser.MultivariantPlaylistParser;
import io.lindstrom.m3u8.parser.ParsingMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.sinks.TeeSink;
import org.taktik.mpegts.sinks.UDPTransport;
import org.taktik.mpegts.sinks.hls.HLSSink;
import org.taktik.mpegts.sources.MTSSources;

/**
 * Plays every variant of a real HLS stream, one programme each, to both UDP port 1234 (watch
 * {@code udp://@:1234} in VLC) and an {@link HLSSink} in {@code /dev/shm/hls_live} (or
 * {@code -Dhls.dir}; play its {@code master.m3u8}). The sink gets one variant per programme, with the
 * source's bandwidth, resolution and codecs.
 *
 * <p>Opt in with {@code -Dhls.url=<master playlist>}; {@code -Dhls.seconds} sets how long (default 60).
 */
public class HLSManualTest {

	private static final Logger LOGGER = LoggerFactory.getLogger(HLSManualTest.class);
	private static final Pattern OWN_FILES = Pattern.compile("master\\.m3u8|out_\\d+(_\\d+\\.ts|\\.m3u8)(\\.tmp)?");

	@Test
	@EnabledIfSystemProperty(named = "hls.url", matches = ".+")
	public void playsEveryVariantToUdpAndHls() throws Exception {
		URI master = URI.create(System.getProperty("hls.url"));
		Path dir = Path.of(System.getProperty("hls.dir", "/dev/shm/hls_live"));
		Files.createDirectories(dir);
		// Start afresh: the sink would otherwise resume a previous run's numbering.
		try (Stream<Path> files = Files.list(dir)) {
			for (Path file : files.filter(f -> OWN_FILES.matcher(f.getFileName().toString()).matches()).toList()) {
				Files.delete(file);
			}
		}
		HLSSink.Builder hls = HLSSink.builder().outputDir(dir);
		List<Variant> variants = variants(master);
		for (int i = 0; i < variants.size(); i++) {
			Variant v = variants.get(i);
			Resolution resolution = v.resolution().orElse(Resolution.of(0, 0));
			hls.variant(i + 1, v.bandwidth(), resolution.width(), resolution.height());
			if (!v.codecs().isEmpty()) {
				hls.codecs(String.join(",", v.codecs()));
			}
		}
		LOGGER.info("{} variants to udp://@:1234 and {}", variants.size(), dir.resolve("master.m3u8"));
		TeeSink tee = TeeSink.of(hls.build(), UDPTransport.builder()
				.setAddress("127.0.0.1")
				.setPort(1234)
				.setSoTimeout(5000)
				.setTtl(1)
				.build());
		try {
			Streamer streamer = Streamer.builder()
					.setSource(MTSSources.hlsAllVariants(master))
					.setSink(tee)
					.build();
			streamer.stream();
			Thread.sleep(Long.getLong("hls.seconds", 60) * 1000);
			streamer.stop(); // also waits for the streaming thread
		} finally {
			tee.close();
		}
	}

	private static List<Variant> variants(URI master) throws Exception {
		String text;
		if ("file".equalsIgnoreCase(master.getScheme())) {
			text = Files.readString(Path.of(master));
		} else {
			try (HttpClient client = HttpClient.newHttpClient()) {
				text = client.send(HttpRequest.newBuilder(master).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
			}
		}
		MultivariantPlaylist playlist = new MultivariantPlaylistParser(ParsingMode.LENIENT).readPlaylist(text);
		return playlist.variants();
	}
}
