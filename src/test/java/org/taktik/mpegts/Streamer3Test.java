package org.taktik.mpegts;

import com.google.common.io.ByteSource;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.sinks.FFmpegHLSSink;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sinks.PCRDebugTransportFilter;
import org.taktik.mpegts.sources.*;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.function.IntPredicate;

public class Streamer3Test {

	static final Logger LOGGER = LoggerFactory.getLogger(Streamer3Test.class);

	@Test
	public void testBasic() throws Exception {
		// Set up mts sink
		try (MTSSink transport = FFmpegHLSSink.builder()
				.hlsListSize(5)
				.hlsSize(1)
				//.setAddress("239.222.1.1")
				.build()) {

			//ByteSource cdtv = ByteSource.wrap(Files.readAllBytes(Path.of("D:/media/CDTV_v1.0_PALx1.ts")));
			ByteSource cdtv = ByteSource.wrap(Files.readAllBytes(Path.of("D:/media/cdtv.ts")));

			Thread.sleep(5000L);

			MTSSource ts1 = MTSSources.from(cdtv);
			MTSSource ts2 = MTSSources.from(new File("D:/media/countdown2.ts"));
			//MTSSource ts1 = MTSBuffer.builder().source(MTSSources.from(new File("D:/media/testcard.ts"))).build().start().awaitFilled();
			//MTSSource ts1 = MTSBuffer.builder().source(MTSSources.from(new File("D:/media/CDTV_v1.0_PALx1.ts"))).build().start().awaitFilled();
			//MTSSource ts2 = MTSBuffer.builder().source(MTSSources.from(new File("D:/media/CDTV_v1.0_PALx1.ts"))).build().start().awaitFilled();

			//LinkedList<MTSSource> ts = new LinkedList<>();
			//for (int i = 0; i < 100; i++) {
			//	ts.add(MTSBuffer.builder().source(MTSSources.from(new File("D:/media/CDTV_v1.0_PALx1.ts"))).build().start().awaitFilled());
			//}

			//MTSSource ts1 = MTSBuffer.builder().source(
			//		MTSSources.loop(
			//		MTSSources.from(new File("D:/media/CDTV_v1.0_PALx1.ts"))))
			//		.build().start().awaitFilled();
			//MTSSource ts1 = HTTPMTSSource.builder().setURI("https://filesamples.com/samples/video/ts/sample_640x360.ts").build();
			//MTSSource ts2 = HTTPMTSSource.builder().setURI("https://filesamples.com/samples/video/ts/sample_640x360.ts").build();
			//MTSSource ts2 = MTSBuffer.builder().source(HTTPMTSSource.builder().setURI("https://ott.dolby.com/OnDelKits/DDP/Dolby_Digital_Plus_Online_Delivery_Kit_v1.4.1/Test_Signals/muxed_streams/MPEG2TS/Example/ChID_voices_1280x720p_25fps_h264_6ch_256kbps_ddp.ts").build()).build().start();

			// media132, media133 --> ok
			// media133, media132 --> ok
			// media123, media132 --> ko


			// Build source
			//Instant start = Instant.now();

			MTSSource source = ProgMTSSource.builder()
					//.addSource(ts1)
					//.addSource(ts2)
					//.addSources(ts)
					//.mark("start")
					.addSource("Countdown", URIMTSSource.builder().setURI(new File("D:/media/countdown3.ts").toURI()).build())
					//.loop()
					//.addSource("TestCard", URIMTSSource.builder().setURI(new File("D:/media/testcard.ts").toURI()).build())
					//.loop()
					//.addSource(new File("D:/media/countdown3.ts"))
					//.addSource(new File("D:/media/testcard.ts"))
					.addSource("cdtv", cdtv)
					.loop()
					.addSource("cdtv", URIMTSSource.builder().setURI(new File("D:/media/CDTV_v1.0_PALx1.ts").toURI()).build())
					.loopIf(null, new IntPredicate() {
						private Instant start;
                        @Override
                        public boolean test(int count) {
							if (start == null) {
								start = Instant.now();
							}
                            //LOGGER.info("woo {}", count);
                            boolean isDone = Duration.between(start.plus(60, ChronoUnit.SECONDS), Instant.now()).isNegative();
							//if (!isDone) {
							//	start = null;
							//}
							return isDone;
                        }
                    })
					.buffer(65536)
					.addSource(new File("D:/media/countdown2.ts"))
					.build();

			// build streamer
			Streamer streamer = Streamer.builder()
					.setSource(source)
					//.setSink(ByteChannelSink.builder().setByteChannel(fc).build())
					.setSink(PCRDebugTransportFilter.wrap(transport))
					.setBufferSize(16)
					.setContinuityFixer(new ContinuityFixerImpl())
					.build();

			// Start streaming
			streamer.stream();
			streamer.join();
		}
	}
}
