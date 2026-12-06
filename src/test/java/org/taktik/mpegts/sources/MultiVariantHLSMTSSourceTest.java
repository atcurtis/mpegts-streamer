package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taktik.mpegts.HLSFixture;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PATSection;
import org.taktik.mpegts.SectionAssembler;

public class MultiVariantHLSMTSSourceTest {

	@TempDir
	static Path dir;
	static URI master;

	@BeforeAll
	static void fixture() throws Exception {
		master = HLSFixture.write(dir);
	}

	private static List<byte[]> variantEs(int variant) throws Exception {
		HLSMTSSource source = HLSMTSSource.builder().uri(master).variant(variant).build();
		List<byte[]> es = ProgramMuxMTSSourceTest.expectedEs(HLSMTSSourceTest.drain(source));
		source.close();
		return es;
	}

	private static int programmes(List<MTSPacket> output) {
		SectionAssembler assembler = new SectionAssembler();
		return PATSection.parsePAT(assembler.accept(output.get(0)).get(0).data().duplicate()).getPrograms().length;
	}

	/** The output's packets on input {@code input}'s PIDs, with the PID bits cleared. */
	private static List<byte[]> esOf(List<MTSPacket> output, int input) {
		int low = 0x100 + 0x20 * input;
		return output.stream().filter(p -> p.getPid() >= low && p.getPid() < low + 0x20)
				.map(HLSMTSSourceTest::bytes).map(MultiVariantHLSMTSSourceTest::withoutPid).toList();
	}

	private static byte[] withoutPid(byte[] b) {
		b = b.clone();
		b[1] &= (byte) 0xe0;
		b[2] = 0;
		return b;
	}

	private static void assertSame(List<byte[]> expected, List<byte[]> actual) {
		assertEquals(expected.size(), actual.size(), "packet count");
		for (int i = 0; i < expected.size(); i++) {
			assertArrayEquals(withoutPid(expected.get(i)), actual.get(i), "packet " + i);
		}
	}

	@Test
	public void oneProgrammePerVariant() throws Exception {
		MultiVariantHLSMTSSource source = MultiVariantHLSMTSSource.builder().uri(master).build();
		assertInstanceOf(ResettableMTSSource.class, source);
		List<MTSPacket> output = HLSMTSSourceTest.drain(source);
		source.close();
		assertEquals(2, programmes(output));
		assertSame(variantEs(0), esOf(output, 0));
		assertSame(variantEs(1), esOf(output, 1));
	}

	@Test
	public void variantsSubsetInOrder() throws Exception {
		MultiVariantHLSMTSSource source = MultiVariantHLSMTSSource.builder().uri(master).variants(1).build();
		List<MTSPacket> output = HLSMTSSourceTest.drain(source);
		source.close();
		assertEquals(1, programmes(output));
		assertSame(variantEs(1), esOf(output, 0));
	}

	@Test
	public void firstProgramNumberIsPassedToTheMux() throws Exception {
		MultiVariantHLSMTSSource source = MultiVariantHLSMTSSource.builder().uri(master).firstProgramNumber(101).build();
		List<MTSPacket> output = HLSMTSSourceTest.drain(source);
		source.close();
		List<SectionAssembler.Section> pats = ProgramMuxMTSSourceTest.sections(output, java.util.Set.of(0)).get(0);
		PATSection pat = PATSection.parsePAT(pats.get(0).data().duplicate());
		assertEquals(List.of(101, 102),
				java.util.Arrays.stream(pat.getPrograms()).map(p -> p.getProgramNumber()).toList());
	}

	@Test
	public void mediaPlaylistIsRefused() {
		assertThrows(IOException.class,
				() -> MultiVariantHLSMTSSource.builder().uri(dir.resolve("out_0.m3u8").toUri()).build());
	}

	@Test
	public void mtsSourcesHlsAllVariants() throws Exception {
		MultiVariantHLSMTSSource source = MTSSources.hlsAllVariants(master);
		assertEquals(2, programmes(HLSMTSSourceTest.drain(source)));
		source.close();
	}
}
