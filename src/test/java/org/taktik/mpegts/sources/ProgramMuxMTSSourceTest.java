package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PATSection;
import org.taktik.mpegts.PMTSection;
import org.taktik.mpegts.PsiPackets;
import org.taktik.mpegts.SectionAssembler;

public class ProgramMuxMTSSourceTest {

	private static File resource(String name) throws Exception {
		return new File(ProgramMuxMTSSourceTest.class.getResource(name).toURI());
	}

	private static ResettableMTSSource f() throws Exception {
		return MTSSources.from(resource("/file_example_MP4_480_1_5MG.ts"));
	}

	private static ResettableMTSSource t() throws Exception {
		return MTSSources.from(resource("/two_programs_h264_aac.ts"));
	}

	private static byte[] bytes(MTSPacket packet) {
		return HLSMTSSourceTest.bytes(packet);
	}

	private static List<MTSPacket> drain(MTSSource source) throws Exception {
		return HLSMTSSourceTest.drain(source);
	}

	/** A source of the given packets, then of {@code then} if not null. */
	private static MTSSource of(List<MTSPacket> packets, MTSSource then) {
		return new MTSSource() {
			int i;

			@Override
			public MTSPacket nextPacket() throws Exception {
				if (i < packets.size()) {
					return packets.get(i++);
				}
				return then == null ? null : then.nextPacket();
			}

			@Override
			public void close() throws Exception {
				if (then != null) {
					then.close();
				}
			}
		};
	}

	/** {@code source} cut to {@code count} packets; then it ends, or throws if {@code fail}. */
	private static MTSSource cut(MTSSource source, int count, boolean fail) {
		return new MTSSource() {
			int i;

			@Override
			public MTSPacket nextPacket() throws Exception {
				if (i++ < count) {
					return source.nextPacket();
				}
				if (fail) {
					throw new IllegalStateException("boom");
				}
				return null;
			}

			@Override
			public void close() throws Exception {
				source.close();
			}
		};
	}

	/**
	 * The elementary-stream packets the muxer should pass on from {@code packets}: those on a PID of
	 * the first programme's PMT (or its PCR PID), from the first PMT on.
	 */
	static List<byte[]> expectedEs(List<MTSPacket> packets) {
		SectionAssembler sections = new SectionAssembler();
		int pmtPid = -1;
		Set<Integer> pids = new HashSet<>();
		List<byte[]> es = new ArrayList<>();
		for (MTSPacket p : packets) {
			int pid = p.getPid();
			if (pid == 0 || pid == pmtPid) {
				for (SectionAssembler.Section s : sections.accept(p)) {
					if (pid == 0 && pmtPid < 0) {
						pmtPid = PATSection.parsePAT(s.data().duplicate()).getPrograms()[0].getPmtPid();
					} else if (pid == pmtPid) {
						PMTSection pmt = PMTSection.parse(s.data().duplicate());
						for (PMTSection.PMTStream stream : pmt.getStreams()) {
							pids.add(stream.getPid());
						}
						pids.add(pmt.getPcrPid());
					}
				}
			} else if (pids.contains(pid)) {
				es.add(bytes(p));
			}
		}
		return es;
	}

	private static List<MTSPacket> read(MTSSource source, int max) throws Exception {
		List<MTSPacket> packets = new ArrayList<>();
		for (MTSPacket p; packets.size() < max && (p = source.nextPacket()) != null; ) {
			packets.add(p);
		}
		source.close();
		return packets;
	}

	/** The output packets on input {@code input}'s elementary-stream PIDs, in order. */
	private static List<MTSPacket> esOf(List<MTSPacket> output, int input) {
		int low = 0x100 + 0x20 * input;
		return output.stream().filter(p -> p.getPid() >= low && p.getPid() < low + 0x20).toList();
	}

	/** Compares, packet by packet, everything but the 13-bit PID field. */
	private static void assertSameButPid(List<byte[]> expected, List<MTSPacket> actual) {
		assertEquals(expected.size(), actual.size(), "packet count");
		for (int i = 0; i < expected.size(); i++) {
			byte[] e = expected.get(i).clone();
			byte[] a = bytes(actual.get(i));
			e[1] &= (byte) 0xe0;
			e[2] = 0;
			a[1] &= (byte) 0xe0;
			a[2] = 0;
			assertArrayEquals(e, a, "packet " + i);
		}
	}

	static Map<Integer, List<SectionAssembler.Section>> sections(List<MTSPacket> output, Set<Integer> pids) {
		SectionAssembler assembler = new SectionAssembler();
		Map<Integer, List<SectionAssembler.Section>> found = new LinkedHashMap<>();
		for (MTSPacket p : output) {
			if (pids.contains(p.getPid())) {
				for (SectionAssembler.Section s : assembler.accept(p)) {
					found.computeIfAbsent(s.pid(), k -> new ArrayList<>()).add(s);
				}
			}
		}
		return found;
	}

	private static List<MTSPacket> muxFT() throws Exception {
		return drain(ProgramMuxMTSSource.builder().addSource(f()).addSource(t()).build());
	}

	@Test
	public void patListsEveryProgramme() throws Exception {
		List<MTSPacket> output = muxFT();
		assertEquals(0, output.get(0).getPid());
		List<SectionAssembler.Section> pats = sections(output, Set.of(0)).get(0);
		assertFalse(pats.isEmpty());
		for (SectionAssembler.Section s : pats) {
			PATSection pat = PATSection.parsePAT(s.data().duplicate());
			assertEquals(2, pat.getPrograms().length);
			assertEquals(1, pat.getPrograms()[0].getProgramNumber());
			assertEquals(0x1000, pat.getPrograms()[0].getPmtPid());
			assertEquals(2, pat.getPrograms()[1].getProgramNumber());
			assertEquals(0x1001, pat.getPrograms()[1].getPmtPid());
		}
	}

	@Test
	public void pmtsAreRewrittenWithValidCrc() throws Exception {
		Map<Integer, List<SectionAssembler.Section>> pmts = sections(muxFT(), Set.of(0x1000, 0x1001));
		assertEquals(Set.of(0x1000, 0x1001), pmts.keySet());
		for (int i = 0; i < 2; i++) {
			assertFalse(pmts.get(0x1000 + i).isEmpty());
			for (SectionAssembler.Section s : pmts.get(0x1000 + i)) {
				PMTSection pmt = PMTSection.parse(s.data().duplicate());
				assertEquals(i + 1, pmt.getProgramNumber());
				assertEquals(0x100 + 0x20 * i, pmt.getPcrPid());
				assertEquals(List.of(0x100 + 0x20 * i, 0x101 + 0x20 * i),
						Arrays.stream(pmt.getStreams()).map(PMTSection.PMTStream::getPid).toList());
			}
		}
	}

	@Test
	public void firstProgramNumberNumbersThePatAndPmts() throws Exception {
		List<MTSPacket> output = drain(ProgramMuxMTSSource.builder().firstProgramNumber(101)
				.addSource(f()).addSource(t()).build());
		for (SectionAssembler.Section s : sections(output, Set.of(0)).get(0)) {
			PATSection pat = PATSection.parsePAT(s.data().duplicate());
			assertEquals(101, pat.getPrograms()[0].getProgramNumber());
			assertEquals(0x1000, pat.getPrograms()[0].getPmtPid());
			assertEquals(102, pat.getPrograms()[1].getProgramNumber());
			assertEquals(0x1001, pat.getPrograms()[1].getPmtPid());
		}
		Map<Integer, List<SectionAssembler.Section>> pmts = sections(output, Set.of(0x1000, 0x1001));
		for (int i = 0; i < 2; i++) {
			assertFalse(pmts.get(0x1000 + i).isEmpty());
			for (SectionAssembler.Section s : pmts.get(0x1000 + i)) {
				assertEquals(101 + i, PMTSection.parse(s.data().duplicate()).getProgramNumber());
			}
		}
	}

	@Test
	public void firstProgramNumberMustLeaveRoomForEveryInput() {
		assertThrows(IllegalArgumentException.class, () -> ProgramMuxMTSSource.builder().firstProgramNumber(0));
		assertThrows(IllegalArgumentException.class,
				() -> ProgramMuxMTSSource.builder().firstProgramNumber(0xffff).addSource(f()).addSource(t()).build());
	}

	@Test
	public void pidsFollowTheLayout() throws Exception {
		Set<Integer> pids = new TreeSet<>();
		muxFT().forEach(p -> pids.add(p.getPid()));
		assertEquals(new TreeSet<>(Set.of(0, 0x1000, 0x1001, 0x100, 0x101, 0x120, 0x121)), pids);
	}

	@Test
	public void esPacketsAreUnchangedButForThePid() throws Exception {
		List<MTSPacket> output = muxFT();
		assertSameButPid(expectedEs(read(f(), Integer.MAX_VALUE)), esOf(output, 0));
		assertSameButPid(expectedEs(read(t(), Integer.MAX_VALUE)), esOf(output, 1));
	}

	@Test
	public void pcrDueTimesNeverGoBack() throws Exception {
		long[] first = {-1, -1};
		long last = Long.MIN_VALUE;
		int pcrs = 0;
		for (MTSPacket p : muxFT()) {
			if (p.getPid() < 0x100 || p.getPid() >= 0x140 || p.getAdaptationField() == null
					|| !p.getAdaptationField().isPcrFlag()) {
				continue;
			}
			int input = (p.getPid() - 0x100) / 0x20;
			long pcr = p.getAdaptationField().getPcr().getValue();
			if (first[input] < 0) {
				first[input] = pcr;
			}
			long due = pcr - first[input];
			assertTrue(due >= last, "due time went back from " + last + " to " + due);
			last = due;
			pcrs++;
		}
		assertTrue(pcrs > 100, "pcrs " + pcrs);
	}

	@Test
	public void inputThatFailsDropsOut() throws Exception {
		MTSSource mux = ProgramMuxMTSSource.builder().addSource(f()).addSource(cut(t(), 500, true)).build();
		List<MTSPacket> output = drain(mux);
		assertNull(mux.nextPacket());
		mux.close();
		assertSameButPid(expectedEs(read(f(), Integer.MAX_VALUE)), esOf(output, 0));
		assertSameButPid(expectedEs(read(t(), 500)), esOf(output, 1));
	}

	@Test
	public void shorterInputEnds() throws Exception {
		List<MTSPacket> output = drain(ProgramMuxMTSSource.builder().addSource(f()).addSource(cut(t(), 300, false)).build());
		assertSameButPid(expectedEs(read(f(), Integer.MAX_VALUE)), esOf(output, 0));
		assertSameButPid(expectedEs(read(t(), 300)), esOf(output, 1));
	}

	@Test
	public void resetStartsAgainWithThePat() throws Exception {
		MTSSource mux = ProgramMuxMTSSource.builder().addSource(f()).addSource(t()).build();
		ResettableMTSSource resettable = assertInstanceOf(ResettableMTSSource.class, mux);
		List<byte[]> firstRun = new ArrayList<>();
		for (int i = 0; i < 2000; i++) {
			MTSPacket p = mux.nextPacket();
			if (i < 200) {
				firstRun.add(bytes(p));
			}
		}
		resettable.reset();
		for (int i = 0; i < 200; i++) {
			MTSPacket p = mux.nextPacket();
			if (i == 0) {
				assertEquals(0, p.getPid());
			}
			assertArrayEquals(firstRun.get(i), bytes(p), "packet " + i);
		}
		mux.close();
	}

	@Test
	public void notResettableWithAPlainInput() throws Exception {
		MTSSource mux = ProgramMuxMTSSource.builder().addSource(f()).addSource(cut(t(), 10, false)).build();
		assertFalse(mux instanceof ResettableMTSSource);
		mux.close();
	}

	@Test
	public void packetsBeforeTheFirstPmtAreDropped() throws Exception {
		List<MTSPacket> early = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			early.add(packet(0x100, i, false));
		}
		List<MTSPacket> output = drain(ProgramMuxMTSSource.builder().addSource(of(early, f())).build());
		assertSameButPid(expectedEs(read(f(), Integer.MAX_VALUE)), esOf(output, 0));
	}

	@Test
	public void pcrOnlyPidIsMapped() throws Exception {
		List<MTSPacket> input = new ArrayList<>();
		for (byte[] b : PsiPackets.packets(0, PsiPackets.patSection(1, 0, Map.of(1, 0x1000)), 0)) {
			input.add(new MTSPacket(ByteBuffer.wrap(b)));
		}
		byte[] pmt = PsiPackets.pmtSection(1, 0, 0x1FF, List.of(), List.of(new PMTSection.PMTStream(0x1B, 0x100, List.of())));
		for (byte[] b : PsiPackets.packets(0x1000, pmt, 0)) {
			input.add(new MTSPacket(ByteBuffer.wrap(b)));
		}
		input.add(packet(0x1FF, 0, true));
		List<MTSPacket> output = drain(ProgramMuxMTSSource.builder().addSource(of(input, null)).build());
		PMTSection rewritten = PMTSection.parse(sections(output, Set.of(0x1000)).get(0x1000).get(0).data().duplicate());
		assertEquals(0x101, rewritten.getPcrPid());
		MTSPacket last = output.get(output.size() - 1);
		assertEquals(0x101, last.getPid());
		assertTrue(last.getAdaptationField().isPcrFlag());
	}

	@Test
	public void sourceStartsAreCarriedToTheInputsNextPacket() throws Exception {
		List<MTSPacket> input = read(f(), Integer.MAX_VALUE);
		input.get(0).setSourceStart(true); // the PAT, which the muxer replaces
		input.get(5000).setSourceStart(true);
		List<MTSPacket> output = drain(ProgramMuxMTSSource.builder().addSource(of(input, null)).build());
		List<MTSPacket> marked = output.stream().filter(MTSPacket::isSourceStart).toList();
		assertEquals(2, marked.size(), "marked packets");
		for (MTSPacket p : marked) {
			assertTrue(p.getPid() == 0x1000 || (p.getPid() >= 0x100 && p.getPid() < 0x120), "on input 0: " + p.getPid());
		}
		assertTrue(output.indexOf(marked.get(0)) < 5, "the first mark comes at the start");
	}

	@Test
	public void refusesTooManyInputs() {
		ProgramMuxMTSSource.Builder builder = ProgramMuxMTSSource.builder();
		for (int i = 0; i < 121; i++) {
			builder.addSource(MTSSources.nullSource());
		}
		assertThrows(IllegalArgumentException.class, builder::build);
		assertThrows(IllegalArgumentException.class, () -> ProgramMuxMTSSource.builder().build());
	}

	/** A packet on {@code pid}: with an adaptation field carrying a PCR if {@code pcr}, else a payload of 0xab. */
	private static MTSPacket packet(int pid, int cc, boolean pcr) {
		byte[] b = new byte[188];
		Arrays.fill(b, (byte) 0xab);
		b[0] = 0x47;
		b[1] = (byte) ((pid >> 8) & 0x1f);
		b[2] = (byte) pid;
		if (pcr) {
			b[3] = (byte) (0x20 | (cc & 0x0f)); // adaptation field only
			b[4] = (byte) 183;
			b[5] = 0x10; // PCR flag
			Arrays.fill(b, 6, 12, (byte) 0);
			b[10] = 0x7e; // reserved bits of the PCR extension
			Arrays.fill(b, 12, 188, (byte) 0xff);
		} else {
			b[3] = (byte) (0x10 | (cc & 0x0f));
		}
		return new MTSPacket(ByteBuffer.wrap(b));
	}
}
