package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.Constants;
import org.taktik.mpegts.MTSPacket;

/** With continuity fixing on, counters run on across every splice, including a nested source's own. */
public class ProgMTSSourceContinuityTest {

	private static File resource(String name) throws Exception {
		return new File(ProgMTSSourceContinuityTest.class.getResource(name).toURI());
	}

	/** Reads it all, returning how many packets broke their PID's counter sequence. */
	private static int breaks(MTSSource source) throws Exception {
		int[] last = new int[Constants.PID_COUNT];
		Arrays.fill(last, -1);
		int breaks = 0;
		int packets = 0;
		MTSPacket packet;
		while ((packet = source.nextPacket()) != null) {
			packets++;
			int pid = packet.getPid();
			int cc = packet.getContinuityCounter();
			if (pid != Constants.NULL_PID && last[pid] >= 0) {
				int expected = packet.isContainsPayload() ? (last[pid] + 1) % 16 : last[pid];
				if (cc != expected) {
					breaks++;
				}
			}
			last[pid] = cc;
		}
		source.close();
		assertTrue(packets > 20_000, "read it all");
		return breaks;
	}

	@Test
	public void countersRunOnAcrossAnInterrupt() throws Exception {
		InterruptableMTSSource interruptable = InterruptableMTSSource.builder()
				.source(MTSSources.from(resource("/two_programs_h264_aac.ts")))
				.build();
		interruptable.enqueueInterrupt(MTSSources.from(resource("/file_example_MP4_480_1_5MG.ts")));
		MTSSource source = ProgMTSSource.builder()
				.addSource(interruptable)
				.addSource(MTSSources.from(resource("/two_programs_h264_aac.ts")))
				.setFixContinuity(true)
				.build();
		assertEquals(0, breaks(source));
	}
}
