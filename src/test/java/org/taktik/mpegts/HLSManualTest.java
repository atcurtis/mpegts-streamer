package org.taktik.mpegts;

import java.net.URI;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sinks.UDPTransport;
import org.taktik.mpegts.sources.MTSSources;

/**
 * Plays every variant of a real HLS stream to UDP port 1234, to watch in VLC ({@code udp://@:1234}).
 * Opt in with {@code -Dhls.url=<master playlist>}; {@code -Dhls.seconds} sets how long (default 60).
 */
public class HLSManualTest {

	@Test
	@EnabledIfSystemProperty(named = "hls.url", matches = ".+")
	public void playsEveryVariantToUdp() throws Exception {
		try (MTSSink transport = UDPTransport.builder()
				.setAddress("127.0.0.1")
				.setPort(1234)
				.setSoTimeout(5000)
				.setTtl(1)
				.build()) {
			Streamer streamer = Streamer.builder()
					.setSource(MTSSources.hlsAllVariants(URI.create(System.getProperty("hls.url"))))
					.setSink(transport)
					.build();
			streamer.stream();
			Thread.sleep(Long.getLong("hls.seconds", 60) * 1000);
			streamer.stop(); // also waits for the streaming thread
		}
	}
}
