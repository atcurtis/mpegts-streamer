package org.taktik.mpegts;

import static org.taktik.mpegts.MediaExperiments.LOOK_AHEAD_PACKETS;
import static org.taktik.mpegts.MediaExperiments.media;

import java.net.URI;
import java.time.Duration;
import java.util.Timer;
import java.util.TimerTask;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sources.MTSBuffer;
import org.taktik.mpegts.sources.MTSSource;
import org.taktik.mpegts.sources.MTSSources;
import org.taktik.mpegts.sources.MultiVariantHLSMTSSource;
import org.taktik.mpegts.sources.PlaceHolderMTSSource;

/**
 * Experiment from {@code wip}: a countdown, and 55 s after it ends (during a second countdown), an
 * HLS stream is put into a placeholder, read ahead 1 MB; it plays after the second countdown, then
 * the test card. Every variant of the HLS stream plays, one programme each.
 *
 * <p>The HLS stream is {@code -Dhls.url}, by default the LAN stream {@code wip} used. Its variants
 * are numbered from programme 101, like the media's, so each HLS output variant carries on through
 * the splice. See {@link MediaExperiments} for how to run it.
 */
public class Streamer4Test {

	private static final Logger LOGGER = LoggerFactory.getLogger(Streamer4Test.class);
	private static final String DEFAULT_HLS =
			"http://10.40.1.179/sbam/462a4eb2-9894-4e06-b626-aa656b908ce7/462a4eb2-9894-4e06-b626-aa656b908ce7.m3u8";

	@Test
	@EnabledIfSystemProperty(named = MediaExperiments.ENABLE, matches = "true")
	public void testBasic() throws Exception {
		URI hls = URI.create(System.getProperty("hls.url", DEFAULT_HLS));
		URI countdown = media("coutdown3.ts").toURI();
		URI testcard = media("testcard2.ts").toURI();
		Timer timer = new Timer("Streamer4Test", true);
		PlaceHolderMTSSource placeHolder = new PlaceHolderMTSSource();
		MTSSource source = MTSSources.program()
				.addSource(countdown)
				.thenRun(() -> {
					LOGGER.info("Run test");
					timer.schedule(new TimerTask() {
						@Override
						public void run() {
							try {
								placeHolder.setSource(MTSBuffer.builder()
										.source(MultiVariantHLSMTSSource.builder()
												.uri(hls)
												.firstProgramNumber(MediaExperiments.FIRST_PROGRAM)
												.build())
										.limit((1024 * 1024) / 188)
										.build());
							} catch (Exception e) {
								LOGGER.error("Error", e);
							}
						}
					}, 55_000L);
				})
				.addSource(countdown)
				.addSource("content", placeHolder)
				.addSource(testcard)
				.build();
		try (MTSSink sink = MediaExperiments.sinks(Duration.ofSeconds(1), 3)) {
			MediaExperiments.run(Streamer.builder()
					.setSource(source)
					.setSink(sink)
					.setBufferSize(LOOK_AHEAD_PACKETS)
					.build());
		} finally {
			timer.cancel();
		}
	}
}
