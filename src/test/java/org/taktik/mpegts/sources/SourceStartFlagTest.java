package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.MTSPacket;

public class SourceStartFlagTest {

	private static final int PACKETS_PER_COPY = 16216;

	private File sample() throws Exception {
		return new File(getClass().getResource("/file_example_MP4_480_1_5MG.ts").toURI());
	}

	@Test
	public void flagsFirstPacketOfEachSourceInProgMTSSource() throws Exception {
		MTSSource source = ProgMTSSource.builder()
				.addSource(MTSSources.from(sample()))
				.addSource(MTSSources.from(sample()))
				.setFixContinuity(false)
				.build();
		checkFlags(source);
	}

	@Test
	public void flagsFirstPacketOfEachSourceInMultiMTSSource() throws Exception {
		MTSSource source = MultiMTSSource.builder()
				.setSources(MTSSources.from(sample()), MTSSources.from(sample()))
				.setFixContinuity(false)
				.build();
		checkFlags(source);
	}

	private void checkFlags(MTSSource source) throws Exception {
		List<Integer> flagged = new ArrayList<>();
		List<byte[]> flaggedBytes = new ArrayList<>();
		try {
			MTSPacket packet;
			int index = 0;
			while ((packet = source.nextPacket()) != null) {
				if (packet.isSourceStart()) {
					flagged.add(index);
					flaggedBytes.add(bytes(packet));
				}
				index++;
			}
		} finally {
			source.close();
		}
		assertEquals(List.of(0, PACKETS_PER_COPY), flagged);

		// The flag is not written to the stream: a flagged packet serializes like the plain file's first packet.
		MTSSource plain = MTSSources.from(sample());
		byte[] first = bytes(plain.nextPacket());
		plain.close();
		for (byte[] b : flaggedBytes) {
			assertArrayEquals(first, b);
		}
	}

	private static byte[] bytes(MTSPacket packet) {
		byte[] b = new byte[188];
		packet.getBuffer().duplicate().rewind().get(b);
		return b;
	}
}
