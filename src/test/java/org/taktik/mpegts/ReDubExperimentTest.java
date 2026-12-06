package org.taktik.mpegts;

import static org.taktik.mpegts.MediaExperiments.LOOK_AHEAD_PACKETS;
import static org.taktik.mpegts.MediaExperiments.media;

import java.nio.file.Files;
import java.time.Duration;

import com.google.common.io.ByteSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sources.MTSSource;
import org.taktik.mpegts.sources.MTSSources;

/**
 * Experiment: the test card ({@code cdtv.ts}) loops in memory as the video, and the countdown's audio
 * ({@code countdown3.ts}) is put in place of the test card's, so the picture jumps back at every loop
 * while the audio plays on. See {@link MediaExperiments} for how to run it, and watch
 * {@code udp://@:1234} in VLC.
 */
public class ReDubExperimentTest {

	@Test
	@EnabledIfSystemProperty(named = MediaExperiments.ENABLE, matches = "true")
	public void testBasic() throws Exception {
		ByteSource cdtv = ByteSource.wrap(Files.readAllBytes(media("cdtv.ts").toPath()));
		MTSSource video = MTSSources.program()
				.addSource(MTSSources.from(cdtv))
				.loop()
				.build();
		MTSSource audio = MTSSources.from(media("countdown3.ts"));
		try (MTSSink sink = MediaExperiments.sinks(Duration.ofSeconds(1), 5)) {
			MediaExperiments.run(Streamer.builder()
					.setSource(MTSSources.reDub(video, audio))
					.setSink(sink)
					.setBufferSize(LOOK_AHEAD_PACKETS)
					.build());
		}
	}
}
