package org.taktik.mpegts;

import com.google.common.io.ByteSource;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.sinks.FFmpegHLSSink;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sinks.PCRDebugTransportFilter;
import org.taktik.mpegts.sinks.VTTCue;
import org.taktik.mpegts.sources.*;

import java.io.File;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Timer;
import java.util.TimerTask;
import java.util.function.IntPredicate;

public class Streamer4Test {

	static final Logger LOGGER = LoggerFactory.getLogger(Streamer4Test.class);

	@Test
	public void testBasic() throws Exception {
		// Set up mts sink
		try (FFmpegHLSSink transport = FFmpegHLSSink.builder()
				.hlsListSize(3)
				.hlsSize(1)
				.realTimePacing(true)
				.build()) {
			Timer timer = new Timer();


			//InterruptableMTSSource base = InterruptableMTSSource.



			ByteSource spin = ByteSource.wrap(Files.readAllBytes(Path.of("D:/media/buffering3.ts")));
			//ByteSource cdtv = ByteSource.wrap(Files.readAllBytes(Path.of("D:/media/cdtv.ts")));
			//ByteSource bg = ByteSource.wrap(Files.readAllBytes(Path.of("D:/media/bg2.ts")));
			//ByteSource bg2cdtv = ByteSource.wrap(Files.readAllBytes(Path.of("D:/media/bg2cdtv2.ts")));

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

			InterruptableMTSSource bg = InterruptableMTSSource.builder()
					.source(MTSSources.loop(URIMTSSource.builder()
							.setURI(new File("D:/media/background.ts").toURI())
							.setBufferSize(0)
							.build()))
					.build();
			bg.peekNextSourcePacket();

			//StrainReliefMTSSource source = StrainReliefMTSSource.builder()
			//		.relief(MTSSources.from(spin))
			//		.source(prog)
			//		.build();

			PlaceHolderMTSSource placeHolder = new PlaceHolderMTSSource();
			MTSSource source = MTSSources.program()
					.addSource(new File("D:/media/coutdown3.ts").toURI())
					.thenRun(() -> {
						LOGGER.info("Run test");
						timer.schedule(new TimerTask() {
							@Override
							public void run() {
                                try {
                                    placeHolder.setSource(MTSBuffer.builder().source(HLSMTSSource.builder()
                                            //.uri(URI.create("https://sbam.online/sbam/462a4eb2-9894-4e06-b626-aa656b908ce7/462a4eb2-9894-4e06-b626-aa656b908ce7.m3u8"))
                                            .uri(URI.create("http://10.40.1.179/sbam/462a4eb2-9894-4e06-b626-aa656b908ce7/462a4eb2-9894-4e06-b626-aa656b908ce7.m3u8"))
                                            .build())
													.limit((1 * 1024 * 1024) / 188)
											.build());
                                } catch (Exception e) {
									LOGGER.error("Error", e);
                                }
                            }
						}, 55_000L);
					})
					.addSource(new File("D:/media/coutdown3.ts").toURI())
					.addSource("content", placeHolder)
					.addSource(new File("D:/media/testcard2.ts").toURI())
					.build();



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

			PCRDebugTransportFilter transportFilter = PCRDebugTransportFilter.wrap(transport);

			// build streamer
			Streamer streamer = Streamer.builder()
					.setSource(source)
					//.setSink(ByteChannelSink.builder().setByteChannel(fc).build())
					.setSink(transportFilter)
					.setBufferSize(16)
					//.setContinuityFixer(new ContinuityFixerImpl())
					.build();

			// Start streaming
			streamer.stream();


			if (false)
			timer.schedule(new TimerTask() {

				Clock clock;

				@Override
				public void run() {
					clock = Clock.offset(Clock.systemUTC(), transportFilter.getEmitLatency());
					Duration vttTime = transportFilter.getLastDuration().plus(transportFilter.getEmitLatency());

					LOGGER.info("transport latency = {}", transportFilter.getEmitLatency());

					transport.writeWebVTT(new VTTCue(
							vttTime.plus(1, ChronoUnit.SECONDS),
							vttTime.plus(10, ChronoUnit.SECONDS),
							"transport latency = " + transportFilter.getEmitLatency().toMillis()));

					try {
						prog.enqueueInterrupt(MTSSources.from(new File("D:/media/countdown3.ts").toURI()));
						timer.schedule(new TimerTask() {
							@Override
							public void run() {
								try {
									prog.enqueueInterrupt(HLSMTSSource.builder()
											//.uri(URI.create("https://sbam.online/sbam/462a4eb2-9894-4e06-b626-aa656b908ce7/462a4eb2-9894-4e06-b626-aa656b908ce7.m3u8"))
											.uri(URI.create("http://10.40.1.179/sbam/462a4eb2-9894-4e06-b626-aa656b908ce7/462a4eb2-9894-4e06-b626-aa656b908ce7.m3u8"))
											.build());
								} catch (Exception ex) {
									LOGGER.error("fail", ex);
								}
							}
						}, 50_000L);
					} catch (Exception ex) {
						LOGGER.error("foo", ex);
					}

					if (false) {
						timer.schedule(new TimerTask() {
							@Override
							public void run() {

								prog.enqueueInterrupt(bg);

								timer.schedule(new TimerTask() {
									@Override
									public void run() {
										try {
											bg.enqueueInterrupt(ProgMTSSource.builder()
													.continuityFixer(new ContinuityFixerImpl())
													.addSource(new File("D:/media/bg2cdtv48.ts").toURI())
													.addSource(new File("D:/media/sbamcdtv.ts").toURI())
													.loopIf(null, _ -> {
														if (transportFilter.getLastDuration().toSeconds() > 60) {
															try {
																bg.enqueueInterrupt(MTSSources.from(new File("D:/media/countdown3.ts").toURI()));
																timer.schedule(new TimerTask() {
																	@Override
																	public void run() {
																		try {
																			bg.enqueueInterrupt(HLSMTSSource.builder()
																					//.uri(URI.create("https://sbam.online/sbam/462a4eb2-9894-4e06-b626-aa656b908ce7/462a4eb2-9894-4e06-b626-aa656b908ce7.m3u8"))
																					.uri(URI.create("http://10.40.1.179/sbam/462a4eb2-9894-4e06-b626-aa656b908ce7/462a4eb2-9894-4e06-b626-aa656b908ce7.m3u8"))
																					.build());
																		} catch (Exception ex) {
																			LOGGER.error("fail", ex);
																		}
																	}
																}, 50_000L);
																return false;
															} catch (Exception ex) {
																LOGGER.error("fail", ex);
															}
														}
														return true;
													})
													//.addSource(new File("D:/media/countdown3.ts").toURI())
													.build());

										} catch (Exception ex) {
											LOGGER.error("fail", ex);
										}
									}
								}, Date.from(clock.instant().plus(30, ChronoUnit.SECONDS)));
							}
						}, Date.from(clock.instant().plus(30, ChronoUnit.SECONDS)));

					}
				}

			}, 30_000L);





			streamer.join();
		}
	}
}
