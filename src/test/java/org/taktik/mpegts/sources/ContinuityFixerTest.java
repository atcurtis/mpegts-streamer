package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.MTSPacket;

/**
 * Splices the sample file onto itself and checks the PES timestamps that
 * {@link ContinuityFixer} writes, comparing them with an unfixed splice of the same packets.
 */
public class ContinuityFixerTest {

	private static final long NO_TS = -1;

	/** The PES header fields of one packet that starts a PES, as serialized. */
	private record Pes(int index, int pid, int ptsDtsFlags, long pts, long dts, int ptsMarker, int dtsMarker) {
	}

	@Test
	public void spliceShiftsDtsWithPtsAndKeepsMarkers() throws Exception {
		List<Pes> unfixed = splice(false);
		List<Pes> fixed = splice(true);

		assertEquals(unfixed.size(), fixed.size(), "same PES headers in both splices");
		int withDts = 0;
		for (int i = 0; i < fixed.size(); i++) {
			Pes before = unfixed.get(i);
			Pes after = fixed.get(i);
			String where = "packet " + after.index() + " pid " + after.pid();

			assertEquals(before.ptsDtsFlags(), after.ptsDtsFlags(), where + ": PTS_DTS_flags changed");
			assertEquals(before.ptsMarker(), after.ptsMarker(), where + ": PTS marker nibble changed");
			if (after.ptsDtsFlags() == 3) {
				withDts++;
				assertEquals(before.dtsMarker(), after.dtsMarker(), where + ": DTS marker nibble changed");
				assertEquals(after.pts() - before.pts(), after.dts() - before.dts(),
						where + ": DTS was not shifted by the same amount as PTS");
			}
		}
		assertTrue(withDts > 0, "sample file should contain PES headers with a DTS");

		// Decode order must keep moving forward across the splice.
		Map<Integer, Long> lastDts = new HashMap<>();
		for (Pes pes : fixed) {
			if (pes.ptsDtsFlags() == 3) {
				Long last = lastDts.put(pes.pid(), pes.dts());
				if (last != null) {
					assertTrue(pes.dts() > last, "packet " + pes.index() + " pid " + pes.pid()
							+ ": DTS went backwards from " + last + " to " + pes.dts());
				}
			}
		}
	}

	@Test
	public void spliceLeavesPacketsThatDoNotStartAPesUntouched() throws Exception {
		// Video data often contains 00 00 01 start codes; a packet that does not start a PES
		// must not be mistaken for a PES header and have its payload rewritten.
		List<byte[]> unfixed = splicePackets(false);
		List<byte[]> fixed = splicePackets(true);

		assertEquals(unfixed.size(), fixed.size());
		for (int i = 0; i < fixed.size(); i++) {
			byte[] before = unfixed.get(i);
			byte[] after = fixed.get(i);
			boolean unitStart = (after[1] & 0x40) != 0;
			if (!unitStart) {
				// Only the continuity counter (low nibble of byte 3) and PCR may differ.
				int adaptationFieldControl = (after[3] >> 4) & 3;
				int payloadStart = (adaptationFieldControl & 2) != 0 ? 5 + (after[4] & 0xff) : 4;
				assertTrue(Arrays.equals(before, payloadStart, 188, after, payloadStart, 188),
						"packet " + i + " pid " + (((after[1] & 0x1f) << 8) | (after[2] & 0xff))
								+ ": payload of a packet that does not start a PES was changed");
			}
		}
	}

	private List<byte[]> splicePackets(boolean fixContinuity) throws Exception {
		MTSSource source = spliceSource(fixContinuity);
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

	private MTSSource spliceSource(boolean fixContinuity) throws Exception {
		File file = new File(getClass().getResource("/file_example_MP4_480_1_5MG.ts").toURI());
		return ProgMTSSource.builder()
				.addSource(MTSSources.from(file))
				.addSource(MTSSources.from(file))
				.setFixContinuity(fixContinuity)
				.build();
	}

	private List<Pes> splice(boolean fixContinuity) throws Exception {
		MTSSource source = spliceSource(fixContinuity);
		List<Pes> result = new ArrayList<>();
		try {
			MTSPacket packet;
			int index = 0;
			while ((packet = source.nextPacket()) != null) {
				Pes pes = parsePes(index++, packet.getBuffer());
				if (pes != null) {
					result.add(pes);
				}
			}
		} finally {
			source.close();
		}
		return result;
	}

	/** Parses the PES header at the start of a serialized TS packet, or returns null if there is none. */
	private static Pes parsePes(int index, ByteBuffer buffer) {
		byte[] p = new byte[188];
		buffer.duplicate().rewind().get(p);
		int pid = ((p[1] & 0x1f) << 8) | (p[2] & 0xff);
		boolean unitStart = (p[1] & 0x40) != 0;
		int adaptationFieldControl = (p[3] >> 4) & 3;
		if (!unitStart || (adaptationFieldControl & 1) == 0) {
			return null;
		}
		int o = (adaptationFieldControl & 2) != 0 ? 5 + (p[4] & 0xff) : 4;
		if (o + 19 > p.length || p[o] != 0 || p[o + 1] != 0 || p[o + 2] != 1) {
			return null;
		}
		int flags = (p[o + 7] >> 6) & 3;
		long pts = (flags & 2) != 0 ? timestamp(p, o + 9) : NO_TS;
		long dts = flags == 3 ? timestamp(p, o + 14) : NO_TS;
		int ptsMarker = (p[o + 9] >> 4) & 0xf;
		int dtsMarker = flags == 3 ? (p[o + 14] >> 4) & 0xf : 0;
		return new Pes(index, pid, flags, pts, dts, ptsMarker, dtsMarker);
	}

	private static long timestamp(byte[] p, int o) {
		return ((p[o] & 0x0eL) << 29) | ((p[o + 1] & 0xffL) << 22) | ((p[o + 2] & 0xfeL) << 14)
				| ((p[o + 3] & 0xffL) << 7) | ((p[o + 4] & 0xfeL) >> 1);
	}
}
