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

public class Streamer4Test {

	static final Logger LOGGER = LoggerFactory.getLogger(Streamer4Test.class);

	@Test
	public void testBasic() throws Exception {
		// Set up mts sink
		try (MTSSink transport = FFmpegHLSSink.builder()
				.hlsListSize(3)
				.hlsSize(1)
				.build()) {

			//InterruptableMTSSource base = InterruptableMTSSource.



			ByteSource spin = ByteSource.wrap(Files.readAllBytes(Path.of("D:/media/buffering3.ts")));
			ByteSource cdtv = ByteSource.wrap(Files.readAllBytes(Path.of("D:/media/cdtv.ts")));
			ByteSource bg = ByteSource.wrap(Files.readAllBytes(Path.of("D:/media/bg2.ts")));
			ByteSource bg2cdtv = ByteSource.wrap(Files.readAllBytes(Path.of("D:/media/bg2cdtv2.ts")));

			InterruptableMTSSource prog = InterruptableMTSSource.builder()
					.source(MTSSources.loop(URIMTSSource.builder()
							.setURI(new File("D:/media/testcard2.ts").toURI())
							.setBufferSize(0)
							.build()))
					//.source(MTSSources.loop(FileInputStreamMTSSource.builder()
					//		.setFile(new File("D:/media/testcard2.ts"))
					//		.build()))
					.build();
			prog.peekNextSourcePacket();

			//StrainReliefMTSSource source = StrainReliefMTSSource.builder()
			//		.relief(MTSSources.from(spin))
			//		.source(prog)
			//		.build();

			MTSSource source = prog;



			/*MTSSource source = MTSSources.program()
					.addSource("testcard", URIMTSSource.builder().setURI(new File("D:/media/testcard2.ts").toURI()).build())
					.mark("start")
					.addSource("background", bg)
					.addSource("bg2cdtv", bg2cdtv)
					.addSource("cdtv", cdtv)
					.loop()

					.addSource("source", StrainReliefMTSSource.builder()

							.relief(MTSSources.from(spin))
							.build()
					)
					.build();*/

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
