package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

public class PsiPacketsTest {

	/** Reassembles the packets with SectionAssembler, which checks the CRC, and returns the one section. */
	private static ByteBuffer reassemble(List<byte[]> packets) {
		SectionAssembler assembler = new SectionAssembler();
		List<SectionAssembler.Section> sections = new ArrayList<>();
		for (byte[] p : packets) {
			assertEquals(Constants.MPEGTS_PACKET_SIZE, p.length);
			sections.addAll(assembler.accept(new MTSPacket(ByteBuffer.wrap(p))));
		}
		assertEquals(1, sections.size());
		return sections.get(0).data();
	}

	@Test
	public void patRoundTrips() {
		Map<Integer, Integer> programs = new LinkedHashMap<>();
		programs.put(1, 0x1000);
		programs.put(2, 0x1001);
		List<byte[]> packets = PsiPackets.packets(0, PsiPackets.patSection(1, 0, programs), 5);
		assertEquals(1, packets.size());
		MTSPacket first = new MTSPacket(ByteBuffer.wrap(packets.get(0)));
		assertEquals(5, first.getContinuityCounter());
		assertEquals(0, first.getPid());
		assertTrue(first.isPayloadUnitStartIndicator());
		PATSection pat = PATSection.parsePAT(reassemble(packets));
		assertEquals(2, pat.getPrograms().length);
		assertEquals(1, pat.getPrograms()[0].getProgramNumber());
		assertEquals(0x1000, pat.getPrograms()[0].getPmtPid());
		assertEquals(2, pat.getPrograms()[1].getProgramNumber());
		assertEquals(0x1001, pat.getPrograms()[1].getPmtPid());
	}

	@Test
	public void pmtRoundTrips() {
		byte[] hdmv = "HDMV".getBytes(StandardCharsets.US_ASCII);
		byte[] eng = "eng\0".getBytes(StandardCharsets.US_ASCII);
		byte[] section = PsiPackets.pmtSection(3, 7, 0x140, List.of(new PMTSection.Descriptor(0x05, hdmv)),
				List.of(new PMTSection.PMTStream(0x1B, 0x140, List.of()),
						new PMTSection.PMTStream(0x0F, 0x141, List.of(new PMTSection.Descriptor(0x0A, eng)))));
		PMTSection pmt = PMTSection.parse(reassemble(PsiPackets.packets(0x1000, section, 0)));
		assertEquals(3, pmt.getProgramNumber());
		assertEquals(7, pmt.getVersionNumber());
		assertEquals(0x140, pmt.getPcrPid());
		assertEquals(1, pmt.getProgramDescriptors().size());
		assertEquals(0x05, pmt.getProgramDescriptors().get(0).tag());
		assertArrayEquals(hdmv, pmt.getProgramDescriptors().get(0).data());
		PMTSection.PMTStream[] streams = pmt.getStreams();
		assertEquals(2, streams.length);
		assertEquals(0x1B, streams[0].getStreamTypeTag());
		assertEquals(0x140, streams[0].getPid());
		assertEquals(0, streams[0].getDescriptors().size());
		assertEquals(0x0F, streams[1].getStreamTypeTag());
		assertEquals(0x141, streams[1].getPid());
		assertEquals(0x0A, streams[1].getDescriptors().get(0).tag());
		assertArrayEquals(eng, streams[1].getDescriptors().get(0).data());
	}

	@Test
	public void pmtSpanningTwoPacketsRoundTrips() {
		List<PMTSection.PMTStream> streams = new ArrayList<>();
		for (int i = 0; i < 20; i++) {
			streams.add(new PMTSection.PMTStream(0x0F, 0x100 + i, List.of(new PMTSection.Descriptor(0x0A, new byte[] {'e', 'n', 'g', 0}))));
		}
		byte[] section = PsiPackets.pmtSection(1, 0, 0x100, List.of(), streams);
		assertTrue(section.length > 183, "section is " + section.length + " bytes");
		List<byte[]> packets = PsiPackets.packets(0x1000, section, 15);
		assertEquals(2, packets.size());
		MTSPacket first = new MTSPacket(ByteBuffer.wrap(packets.get(0)));
		MTSPacket second = new MTSPacket(ByteBuffer.wrap(packets.get(1)));
		assertEquals(15, first.getContinuityCounter());
		assertEquals(0, second.getContinuityCounter());
		assertTrue(first.isPayloadUnitStartIndicator());
		assertFalse(second.isPayloadUnitStartIndicator());
		assertEquals(0x1000, second.getPid());
		assertEquals(20, PMTSection.parse(reassemble(packets)).getStreams().length);
	}
}
