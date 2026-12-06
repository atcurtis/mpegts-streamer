package org.taktik.mpegts.sinks;

import static java.time.Duration.ofMillis;
import static java.time.Duration.ofSeconds;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

public class VTTCueTest {

	@Test
	public void formatsLikeWip() {
		String nl = System.lineSeparator();
		VTTCue cue = new VTTCue(ofMillis(1500), ofSeconds(3723), "hi");
		assertEquals("00:00:01.500 --> 01:02:03.000" + nl + "hi" + nl, cue.toString());
		assertEquals(ofMillis(1500), cue.start());
		assertEquals(ofSeconds(3723), cue.end());
		assertEquals("hi", cue.text());
	}
}
