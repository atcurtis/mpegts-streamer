package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.sources.MTSSource;
import org.taktik.mpegts.sources.MTSSources;

public class PMTSectionTest {

	/**
	 * A PMT section, table_id onwards, with a zero CRC: program 1, PCR on 256, a program-level
	 * descriptor of {@code infoBytes} bytes (none if 0), H.264 on 256 and AAC on 257 with a
	 * 2-byte ISO 639 descriptor-like payload.
	 */
	private static byte[] section(int infoBytes) {
		int programInfoLength = infoBytes == 0 ? 0 : 2 + infoBytes;
		int streamsLength = 5 + 5 + 4;
		int sectionLength = 9 + programInfoLength + streamsLength + 4;
		byte[] s = new byte[3 + sectionLength];
		s[0] = 0x02;
		s[1] = (byte) (0xb0 | (sectionLength >> 8));
		s[2] = (byte) sectionLength;
		s[3] = 0x00;
		s[4] = 0x01; // program_number 1
		s[5] = (byte) 0xc3; // version 1, current
		s[8] = (byte) 0xe1;
		s[9] = 0x00; // PCR PID 256
		s[10] = (byte) (0xf0 | (programInfoLength >> 8));
		s[11] = (byte) programInfoLength;
		int o = 12;
		if (infoBytes > 0) {
			s[o] = (byte) 0xc0;
			s[o + 1] = (byte) infoBytes;
			Arrays.fill(s, o + 2, o + 2 + infoBytes, (byte) 0x5a);
			o += programInfoLength;
		}
		s[o++] = 0x1b;
		s[o++] = (byte) 0xe1;
		s[o++] = 0x00;
		s[o++] = (byte) 0xf0;
		s[o++] = 0x00;
		s[o++] = 0x0f;
		s[o++] = (byte) 0xe1;
		s[o++] = 0x01;
		s[o++] = (byte) 0xf0;
		s[o++] = 0x04;
		s[o++] = 0x0a; // ISO_639_language_descriptor
		s[o++] = 0x02;
		s[o++] = 'e';
		s[o++] = 'n';
		return s; // last 4 bytes: CRC, left zero
	}

	@Test
	public void parsesHeaderStreamsAndDescriptors() {
		PMTSection pmt = PMTSection.parse(ByteBuffer.wrap(section(0)));
		assertEquals(2, pmt.getTableId());
		assertEquals(1, pmt.getProgramNumber());
		assertEquals(1, pmt.getVersionNumber());
		assertEquals(256, pmt.getPcrPid());
		assertEquals(0, pmt.getProgramDescriptors().size());
		assertEquals(2, pmt.getStreams().length);
		assertEquals(0x1b, pmt.getStreams()[0].getStreamTypeTag());
		assertEquals(256, pmt.getStreams()[0].getPid());
		assertEquals(0, pmt.getStreams()[0].getDescriptors().size());
		assertEquals(0x0f, pmt.getStreams()[1].getStreamTypeTag());
		assertEquals(257, pmt.getStreams()[1].getPid());
		PMTSection.Descriptor language = pmt.getStreams()[1].getDescriptors().get(0);
		assertEquals(0x0a, language.tag());
		assertArrayEquals(new byte[] {'e', 'n'}, language.data());
	}

	@Test
	public void descriptorLongerThan127BytesIsRead() {
		PMTSection pmt = PMTSection.parse(ByteBuffer.wrap(section(200)));
		assertEquals(1, pmt.getProgramDescriptors().size());
		assertEquals(0xc0, pmt.getProgramDescriptors().get(0).tag());
		assertEquals(200, pmt.getProgramDescriptors().get(0).data().length);
		assertEquals(2, pmt.getStreams().length);
	}

	@Test
	public void stuffingAfterTheSectionIsIgnored() {
		byte[] s = section(0);
		byte[] padded = Arrays.copyOf(s, s.length + 40);
		Arrays.fill(padded, s.length, padded.length, (byte) 0xff);
		assertEquals(2, PMTSection.parse(ByteBuffer.wrap(padded)).getStreams().length);
	}

	@Test
	public void truncatedSectionIsRejected() {
		byte[] s = section(0);
		assertThrows(IllegalArgumentException.class,
				() -> PMTSection.parse(ByteBuffer.wrap(Arrays.copyOf(s, s.length - 10))));
	}

	@Test
	public void overrunningDescriptorIsRejected() {
		byte[] s = section(0);
		s[s.length - 4 - 3] = 0x7f; // the language descriptor claims 127 bytes
		assertThrows(IllegalArgumentException.class, () -> PMTSection.parse(ByteBuffer.wrap(s)));
	}

	@Test
	public void otherTableIsRejected() {
		byte[] s = section(0);
		s[0] = 0x00;
		assertThrows(IllegalArgumentException.class, () -> PMTSection.parse(ByteBuffer.wrap(s)));
	}

	@Test
	public void parsesTheTestAssetsPmt() throws Exception {
		File asset = new File(getClass().getResource("/two_programs_h264_aac.ts").toURI());
		MTSSource source = MTSSources.from(asset);
		MTSPacket packet;
		while ((packet = source.nextPacket()) != null) {
			if (packet.getPid() == 4097 && packet.isPayloadUnitStartIndicator()) {
				break;
			}
		}
		source.close();
		ByteBuffer payload = packet.getPayload().duplicate();
		payload.rewind();
		payload.position(payload.position() + 1 + (payload.get(payload.position()) & 0xff));
		PMTSection pmt = PMTSection.parse(payload);
		assertEquals(2, pmt.getProgramNumber());
		assertEquals(258, pmt.getPcrPid());
		assertEquals(2, pmt.getStreams().length);
		assertEquals(0x1b, pmt.getStreams()[0].getStreamTypeTag());
		assertEquals(258, pmt.getStreams()[0].getPid());
		assertEquals(0x0f, pmt.getStreams()[1].getStreamTypeTag());
		assertEquals(259, pmt.getStreams()[1].getPid());
	}
}
