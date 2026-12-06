package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.MTSPacket;

/**
 * Splices the sample file onto itself with and without {@link ContinuityFixer}. The fixer only
 * rewrites continuity counters; timestamps are left to {@link org.taktik.mpegts.Streamer}.
 */
public class ContinuityFixerTest {

	@Test
	public void spliceLeavesTimestampsUnchanged() throws Exception {
		List<byte[]> unfixed = splicePackets(false);
		List<byte[]> fixed = splicePackets(true);
		assertEquals(unfixed.size(), fixed.size());
		for (int i = 0; i < fixed.size(); i++) {
			byte[] before = unfixed.get(i).clone();
			byte[] after = fixed.get(i).clone();
			before[3] &= (byte) 0xf0;
			after[3] &= (byte) 0xf0;
			assertArrayEquals(before, after, "packet " + i + " changed beyond its continuity counter");
		}
	}

	@Test
	public void spliceLeavesPacketsThatDoNotStartAPesUntouched() throws Exception {
		// Video data often contains 00 00 01 start codes; a packet that does not start a PES
		// must not be mistaken for a PES header and have its payload rewritten.
		List<byte[]> unfixed = splicePackets(false);
		List<byte[]> fixed = splicePackets(true);
		for (int i = 0; i < fixed.size(); i++) {
			byte[] after = fixed.get(i);
			if ((after[1] & 0x40) == 0) {
				byte[] before = unfixed.get(i);
				assertArrayEquals(java.util.Arrays.copyOfRange(before, 4, 188), java.util.Arrays.copyOfRange(after, 4, 188),
						"packet " + i + ": payload of a packet that does not start a PES was changed");
			}
		}
	}

	@Test
	public void continuityCountersAreContinuousAcrossSplice() throws Exception {
		Map<Integer, Integer> last = new HashMap<>();
		List<byte[]> fixed = splicePackets(true);
		for (int i = 0; i < fixed.size(); i++) {
			byte[] p = fixed.get(i);
			boolean hasPayload = (p[3] & 0x10) != 0;
			if (!hasPayload) {
				continue;
			}
			int pid = ((p[1] & 0x1f) << 8) | (p[2] & 0xff);
			int cc = p[3] & 0x0f;
			Integer previous = last.put(pid, cc);
			if (previous != null) {
				assertEquals((previous + 1) % 16, cc, "packet " + i + " pid " + pid + ": continuity counter");
			}
		}
	}

	private List<byte[]> splicePackets(boolean fixContinuity) throws Exception {
		File file = new File(getClass().getResource("/file_example_MP4_480_1_5MG.ts").toURI());
		MTSSource source = ProgMTSSource.builder()
				.addSource(MTSSources.from(file))
				.addSource(MTSSources.from(file))
				.setFixContinuity(fixContinuity)
				.build();
		List<byte[]> result = new ArrayList<>();
		try {
			MTSPacket packet;
			while ((packet = source.nextPacket()) != null) {
				byte[] bytes = new byte[188];
				packet.getBuffer().duplicate().rewind().get(bytes);
				result.add(bytes);
			}
		} finally {
			source.close();
		}
		return result;
	}
}
