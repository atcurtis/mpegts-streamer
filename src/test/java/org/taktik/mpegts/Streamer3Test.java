package org.taktik.mpegts;

import static org.taktik.mpegts.MediaExperiments.LOOK_AHEAD_PACKETS;
import static org.taktik.mpegts.MediaExperiments.media;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.function.IntPredicate;

import com.google.common.io.ByteSource;
import com.google.common.io.Files;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sources.MTSSource;
import org.taktik.mpegts.sources.MTSSources;
import org.taktik.mpegts.sources.ProgMTSSource;
import org.taktik.mpegts.sources.URIMTSSource;

/**
 * Experiment from {@code wip}: a countdown, then the CDTV ident from memory, repeated; then the
 * ident from a file, repeated while under a minute has passed, read ahead in a buffer; then another
 * countdown. As on {@code wip}, the first ident repeats for ever, so what follows it never plays;
 * stop it with {@code -Dexperiment.seconds}. ({@code wip}'s {@code loop()} and
 * {@code loopIf(null, …)} repeated the last source; here each gets a {@code mark} first.)
 * See {@link MediaExperiments} for how to run it and where the output goes.
 */
public class Streamer3Test {

	@Test
	@EnabledIfSystemProperty(named = MediaExperiments.ENABLE, matches = "true")
	public void testBasic() throws Exception {
		ByteSource cdtv = ByteSource.wrap(Files.toByteArray(media("cdtv.ts")));
		MTSSource source = ProgMTSSource.builder()
				.addSource("Countdown", URIMTSSource.builder().setURI(media("countdown3.ts").toURI()).build())
				.mark("cdtv in memory")
				.addSource("cdtv", MTSSources.from(cdtv))
				.loop()
				.mark("cdtv from file")
				.addSource("cdtv", URIMTSSource.builder().setURI(media("CDTV_v1.0_PALx1.ts").toURI()).build())
				.loopIf(new IntPredicate() {
					private Instant start;

					@Override
					public boolean test(int count) {
						if (start == null) {
							start = Instant.now();
						}
						return Duration.between(start.plus(60, ChronoUnit.SECONDS), Instant.now()).isNegative();
					}
				})
				.buffer(65536)
				.addSource(media("countdown2.ts"))
				.setFixContinuity(true)
				.build();
		try (MTSSink sink = MediaExperiments.sinks(Duration.ofSeconds(1), 5)) {
			MediaExperiments.run(Streamer.builder()
					.setSource(source)
					.setSink(sink)
					.setBufferSize(LOOK_AHEAD_PACKETS)
					.build());
		}
	}
}
