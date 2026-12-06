package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.PMTSection;
import org.taktik.mpegts.TestPackets;

import static org.taktik.mpegts.TestPackets.bits;

public class ReDubPmtsTest {

	private static PMTSection parse(byte[] section) {
		return PMTSection.parse(ByteBuffer.wrap(section));
	}

	private static PMTSection videoPmt() {
		return parse(TestPackets.withCrc(TestPackets.pmtSection(1, 0x100, 0x101, 0)));
	}

	private static List<PMTSection.PMTStream> audio() {
		return List.of(
				new PMTSection.PMTStream(0x0F, 0x500,
						List.of(new PMTSection.Descriptor(0x0A, new byte[] {'e', 'n', 'g', 0}))),
				new PMTSection.PMTStream(0x0F, 0x501, List.of()));
	}

	@Test
	public void audioStreamsKeepsOnlyAudio() {
		List<PMTSection.PMTStream> streams = ReDubPmts.audioStreams(videoPmt());
		assertEquals(1, streams.size());
		assertEquals(0x101, streams.get(0).getPid());
		assertEquals(0x0F, streams.get(0).getStreamTypeTag());
	}

	@Test
	public void rewriteSwapsTheAudio() {
		ReDubPmts pmts = new ReDubPmts();
		PMTSection out = parse(pmts.rewrite(0x1000, videoPmt(), audio(), List.of(0x1E00, 0x1E01)));
		assertEquals(1, out.getProgramNumber());
		assertEquals(0x100, out.getPcrPid());
		assertEquals(0, out.getVersionNumber());
		PMTSection.PMTStream[] s = out.getStreams();
		assertEquals(3, s.length);
		assertEquals(0x100, s[0].getPid());
		assertEquals(0x1B, s[0].getStreamTypeTag());
		assertEquals(0x1E00, s[1].getPid());
		assertEquals(0x0F, s[1].getStreamTypeTag());
		assertEquals(1, s[1].getDescriptors().size());
		assertEquals(0x0A, s[1].getDescriptors().get(0).tag());
		assertArrayEquals(new byte[] {'e', 'n', 'g', 0}, s[1].getDescriptors().get(0).data());
		assertEquals(0x1E01, s[2].getPid());
		assertEquals(0x0F, s[2].getStreamTypeTag());
		assertEquals(0, s[2].getDescriptors().size());
	}

	@Test
	public void versionRisesOnlyWhenTheBytesChange() {
		ReDubPmts pmts = new ReDubPmts();
		assertEquals(0, parse(pmts.rewrite(0x1000, videoPmt(), audio(), List.of(0x1E00, 0x1E01))).getVersionNumber());
		assertEquals(0, parse(pmts.rewrite(0x1000, videoPmt(), audio(), List.of(0x1E00, 0x1E01))).getVersionNumber());
		assertEquals(1, parse(pmts.rewrite(0x1000, videoPmt(), audio(), List.of(0x1E02, 0x1E01))).getVersionNumber());
		int version = 1;
		for (int i = 0; i < 31; i++) {
			int pid = i % 2 == 0 ? 0x1E00 : 0x1E02;
			version = parse(pmts.rewrite(0x1000, videoPmt(), audio(), List.of(pid, 0x1E01))).getVersionNumber();
		}
		assertEquals(0, version); // 1 + 31 changes wraps mod 32
	}

	@Test
	public void audioPidsAreStableAndAvoidUsed() {
		ReDubPmts pmts = new ReDubPmts();
		assertEquals(0x1E00, pmts.audioPid(0, 0, bits()));
		assertEquals(0x1E01, pmts.audioPid(0, 1, bits()));
		assertEquals(0x1E00, pmts.audioPid(0, 0, bits()));
		assertEquals(0x1E01, pmts.audioPid(0, 1, bits()));
		assertEquals(0x1E02, pmts.audioPid(0, 0, bits(0x1E00)));
		assertEquals(0x1E01, pmts.audioPid(0, 1, bits(0x1E00)));
	}

	@Test
	public void resetForgetsAllocationsAndVersions() {
		ReDubPmts pmts = new ReDubPmts();
		pmts.audioPid(0, 0, bits(0x1E00));
		pmts.rewrite(0x1000, videoPmt(), audio(), List.of(0x1E00, 0x1E01));
		pmts.rewrite(0x1000, videoPmt(), audio(), List.of(0x1E02, 0x1E01));
		pmts.reset();
		assertEquals(0x1E00, pmts.audioPid(0, 0, bits()));
		assertEquals(0, parse(pmts.rewrite(0x1000, videoPmt(), audio(), List.of(0x1E02, 0x1E01))).getVersionNumber());
	}
}
