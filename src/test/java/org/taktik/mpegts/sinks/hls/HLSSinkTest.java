package org.taktik.mpegts.sinks.hls;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PATSection;
import org.taktik.mpegts.PMTSection;
import org.taktik.mpegts.TestPackets;

public class HLSSinkTest {

	private static final int PMT1 = 4096;
	private static final int PMT2 = 4097;
	private static final int VIDEO1 = 256;
	private static final int AUDIO1 = 257;
	private static final int VIDEO2 = 512;
	private static final int AUDIO2 = 513;
	private static final long FRAME = 3600; // 25 fps
	private static final long ONE_S = 90_000;
	private static final long TWO_S = 180_000;
	private static final Instant T0 = Instant.parse("2026-12-06T10:00:00Z");

	@TempDir
	Path dir;

	private HLSSink.Builder twoVariants() {
		return HLSSink.builder()
				.outputDir(dir)
				.segmentDuration(Duration.ofSeconds(2))
				.variant(1, 1_500_000, 640, 360).codecs("avc1.64001f,mp4a.40.2")
				.variant(2, 400_000, 320, 180)
				.subtitles("en", "English");
	}

	// ---- PSI builders ----

	/** Splits a section (table_id onwards, CRC appended here) into TS packets on {@code pid}. */
	private static List<MTSPacket> psiPackets(int pid, byte[] sectionNoCrc) {
		byte[] section = Arrays.copyOf(sectionNoCrc, sectionNoCrc.length + 4);
		int crc = Crc32Mpeg2.compute(sectionNoCrc, 0, sectionNoCrc.length);
		section[section.length - 4] = (byte) (crc >>> 24);
		section[section.length - 3] = (byte) (crc >>> 16);
		section[section.length - 2] = (byte) (crc >>> 8);
		section[section.length - 1] = (byte) crc;
		List<MTSPacket> packets = new ArrayList<>();
		int offset = 0;
		for (int cc = 0; offset < section.length; cc++) {
			byte[] p = new byte[188];
			Arrays.fill(p, (byte) 0xff);
			p[0] = 0x47;
			p[1] = (byte) ((cc == 0 ? 0x40 : 0) | ((pid >> 8) & 0x1f));
			p[2] = (byte) pid;
			p[3] = (byte) (0x10 | (cc & 0x0f));
			int start = 4;
			if (cc == 0) {
				p[4] = 0; // pointer_field
				start = 5;
			}
			int n = Math.min(188 - start, section.length - offset);
			System.arraycopy(section, offset, p, start, n);
			offset += n;
			packets.add(new MTSPacket(ByteBuffer.wrap(p)));
		}
		return packets;
	}

	private static byte[] patSection(int... programAndPmtPid) {
		int entries = programAndPmtPid.length / 2;
		int sectionLength = 5 + 4 * entries + 4;
		byte[] s = new byte[3 + sectionLength - 4];
		s[0] = 0x00;
		s[1] = (byte) (0xb0 | (sectionLength >> 8));
		s[2] = (byte) sectionLength;
		s[3] = 0x00;
		s[4] = 0x01; // transport_stream_id 1
		s[5] = (byte) 0xc1;
		for (int i = 0; i < entries; i++) {
			int o = 8 + 4 * i;
			s[o] = (byte) (programAndPmtPid[2 * i] >> 8);
			s[o + 1] = (byte) programAndPmtPid[2 * i];
			s[o + 2] = (byte) (0xe0 | (programAndPmtPid[2 * i + 1] >> 8));
			s[o + 3] = (byte) programAndPmtPid[2 * i + 1];
		}
		return s;
	}

	/** A PMT with H.264 video (PCR on it) and AAC audio, and {@code infoBytes} of program-level descriptor. */
	private static byte[] pmtSection(int programNumber, int videoPid, int audioPid, int infoBytes) {
		int programInfoLength = infoBytes == 0 ? 0 : infoBytes + 2;
		int sectionLength = 9 + programInfoLength + 2 * 5 + 4;
		byte[] s = new byte[3 + sectionLength - 4];
		s[0] = 0x02;
		s[1] = (byte) (0xb0 | (sectionLength >> 8));
		s[2] = (byte) sectionLength;
		s[3] = (byte) (programNumber >> 8);
		s[4] = (byte) programNumber;
		s[5] = (byte) 0xc1;
		s[8] = (byte) (0xe0 | (videoPid >> 8));
		s[9] = (byte) videoPid;
		s[10] = (byte) (0xf0 | (programInfoLength >> 8));
		s[11] = (byte) programInfoLength;
		int o = 12;
		if (infoBytes > 0) {
			s[o] = (byte) 0xc0; // a private descriptor, to make the section long
			s[o + 1] = (byte) infoBytes;
			Arrays.fill(s, o + 2, o + 2 + infoBytes, (byte) 0x5a);
			o += programInfoLength;
		}
		int[][] streams = {{0x1b, videoPid}, {0x0f, audioPid}};
		for (int[] stream : streams) {
			s[o] = (byte) stream[0];
			s[o + 1] = (byte) (0xe0 | (stream[1] >> 8));
			s[o + 2] = (byte) stream[1];
			s[o + 3] = (byte) 0xf0;
			s[o + 4] = 0;
			o += 5;
		}
		return s;
	}

	private static PATSection parsePat(MTSPacket packet) {
		ByteBuffer payload = packet.getPayload().duplicate();
		payload.rewind();
		payload.position(payload.position() + 1 + (payload.get(payload.position()) & 0xff));
		return PATSection.parsePAT(payload);
	}

	private static PMTSection parsePmt(MTSPacket packet) {
		ByteBuffer payload = packet.getPayload().duplicate();
		payload.rewind();
		payload.position(payload.position() + 1 + (payload.get(payload.position()) & 0xff));
		return PMTSection.parse(payload);
	}

	// ---- stream driving ----

	private static final class Driver {
		final HLSSink sink;
		final List<MTSPacket> pmt1;
		final List<MTSPacket> pmt2;
		final MTSPacket pat;

		Driver(HLSSink sink, int pmt1InfoBytes, int... patEntries) {
			this.sink = sink;
			this.pat = psiPackets(0, patSection(patEntries)).get(0);
			this.pmt1 = psiPackets(PMT1, pmtSection(1, VIDEO1, AUDIO1, pmt1InfoBytes));
			this.pmt2 = psiPackets(PMT2, pmtSection(2, VIDEO2, AUDIO2, 0));
		}

		/** Sends the PAT and PMTs, notifying the sink as {@code Streamer} does: only for sections it can parse from one packet. */
		void tables() throws Exception {
			sink.notifyPatSection(pat, parsePat(pat));
			sink.send(pat);
			for (List<MTSPacket> pmt : List.of(pmt1, pmt2)) {
				if (pmt.size() == 1) {
					sink.notifyPmtSection(pmt.get(0), parsePmt(pmt.get(0)));
				}
				for (MTSPacket packet : pmt) {
					sink.send(packet);
				}
			}
		}

		void frame(int video, int audio, long pts, long keyEvery) throws Exception {
			if (pts % keyEvery == 0) {
				sink.send(TestPackets.pcr(video, pts * 300));
				sink.send(TestPackets.keyFrame(video, pts));
			} else {
				sink.send(TestPackets.pes(video, pts, pts));
			}
			sink.send(TestPackets.payload(video));
			sink.send(TestPackets.pes(audio, pts, null));
		}

		/** Frames from {@code from} to {@code to} inclusive in both programs, program 1's first unless {@code twoFirst}. */
		void frames(long from, long to, boolean twoFirst) throws Exception {
			for (long pts = from; pts <= to; pts += FRAME) {
				if (twoFirst) {
					frame(VIDEO2, AUDIO2, pts, ONE_S);
					frame(VIDEO1, AUDIO1, pts, ONE_S);
				} else {
					frame(VIDEO1, AUDIO1, pts, ONE_S);
					frame(VIDEO2, AUDIO2, pts, ONE_S);
				}
			}
		}

		void program(int video, int audio, long from, long to) throws Exception {
			for (long pts = from; pts <= to; pts += FRAME) {
				frame(video, audio, pts, ONE_S);
			}
		}
	}

	private Driver started(HLSSink sink, int pmt1InfoBytes, int... patEntries) throws Exception {
		sink.start(T0);
		sink.discontinuity();
		Driver driver = new Driver(sink, pmt1InfoBytes, patEntries);
		driver.tables();
		return driver;
	}

	private String read(String name) throws IOException {
		return Files.readString(dir.resolve(name));
	}

	private List<byte[]> packets(String file) throws IOException {
		byte[] all = Files.readAllBytes(dir.resolve(file));
		assertEquals(0, all.length % 188);
		List<byte[]> packets = new ArrayList<>();
		for (int i = 0; i < all.length; i += 188) {
			packets.add(Arrays.copyOfRange(all, i, i + 188));
		}
		return packets;
	}

	private Set<Integer> pids(String file) throws IOException {
		Set<Integer> pids = new HashSet<>();
		for (byte[] p : packets(file)) {
			pids.add(TestPackets.pid(p));
		}
		return pids;
	}

	private List<String> files() throws IOException {
		try (Stream<Path> list = Files.list(dir)) {
			return list.map(p -> p.getFileName().toString()).sorted().toList();
		}
	}

	// ---- tests ----

	@Test
	public void writesMasterAfterFirstSegments() throws Exception {
		Driver driver = started(twoVariants().build(), 0, 1, PMT1, 2, PMT2);
		driver.program(VIDEO1, AUDIO1, 0, TWO_S);
		assertFalse(Files.exists(dir.resolve("master.m3u8")), "program 2 has no segment yet");
		driver.program(VIDEO2, AUDIO2, 0, TWO_S);
		assertEquals("""
				#EXTM3U
				#EXT-X-VERSION:6
				#EXT-X-INDEPENDENT-SEGMENTS
				#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",LANGUAGE="en",DEFAULT=YES,AUTOSELECT=YES,URI="subs.m3u8"
				#EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=640x360,CODECS="avc1.64001f,mp4a.40.2",SUBTITLES="subs"
				out_0.m3u8
				#EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=320x180,SUBTITLES="subs"
				out_1.m3u8
				""", read("master.m3u8"));
	}

	@Test
	public void routesEachProgramToItsVariant() throws Exception {
		Driver driver = started(twoVariants().build(), 0, 1, PMT1, 2, PMT2);
		driver.frames(0, TWO_S, false);
		driver.sink.close();
		assertEquals(Set.of(0, PMT1, VIDEO1, AUDIO1), pids("out_0_0.ts"));
		assertEquals(Set.of(0, PMT2, VIDEO2, AUDIO2), pids("out_1_0.ts"));
	}

	@Test
	public void alignedKeyFramesGiveAlignedSegments() throws Exception {
		Driver driver = started(twoVariants().build(), 0, 1, PMT1, 2, PMT2);
		driver.frames(0, 3 * TWO_S + 5 * FRAME, true);
		driver.sink.close();
		String zero = read("out_0.m3u8");
		assertTrue(zero.contains("out_0_3.ts"), zero);
		assertEquals(zero.replace("out_0_", "out_1_"), read("out_1.m3u8"));
	}

	@Test
	public void discontinuityCutsAllVariants() throws Exception {
		Driver driver = started(twoVariants().build(), 0, 1, PMT1, 2, PMT2);
		driver.frames(0, ONE_S - FRAME, false);
		driver.sink.discontinuity();
		driver.frames(50 * ONE_S, 50 * ONE_S + TWO_S, false);
		driver.sink.close();
		for (String name : List.of("out_0", "out_1")) {
			String text = read(name + ".m3u8");
			assertTrue(text.contains("#EXTINF:1.000,\n" + name + "_0.ts"), text);
			int disc = text.indexOf("#EXT-X-DISCONTINUITY\n");
			assertTrue(disc > text.indexOf(name + "_0.ts") && disc < text.indexOf(name + "_1.ts"), text);
		}
		String subs = read("subs.m3u8");
		int disc = subs.indexOf("#EXT-X-DISCONTINUITY\n");
		assertTrue(disc > subs.indexOf("subs_0.vtt") && disc < subs.indexOf("subs_1.vtt"), subs);
	}

	@Test
	public void undeclaredProgramIsNotWritten() throws Exception {
		HLSSink sink = HLSSink.builder().outputDir(dir).variant(1, 1_500_000, 640, 360).build();
		Driver driver = started(sink, 0, 1, PMT1, 2, PMT2);
		driver.frames(0, TWO_S, false);
		sink.close();
		assertEquals(Set.of(0, PMT1, VIDEO1, AUDIO1), pids("out_0_0.ts"));
		assertTrue(files().stream().noneMatch(f -> f.startsWith("out_1")), files().toString());
		assertEquals(1, read("master.m3u8").split("#EXT-X-STREAM-INF", -1).length - 1);
	}

	@Test
	public void missingDeclaredProgramIsLeftOutOfMaster() throws Exception {
		HLSSink sink = HLSSink.builder().outputDir(dir)
				.variant(1, 1_500_000, 640, 360)
				.variant(3, 400_000, 320, 180)
				.build();
		Driver driver = started(sink, 0, 1, PMT1, 2, PMT2);
		driver.frames(0, TWO_S, false);
		String master = read("master.m3u8");
		assertTrue(master.contains("out_0.m3u8"), master);
		assertFalse(master.contains("out_1.m3u8"), master);
		sink.close();
	}

	@Test
	public void multiPacketPmtIsCopiedWhole() throws Exception {
		Driver driver = started(twoVariants().build(), 200, 1, PMT1, 2, PMT2);
		assertEquals(2, driver.pmt1.size());
		driver.frames(0, 2 * TWO_S, false);
		driver.sink.close();
		for (String file : List.of("out_0_0.ts", "out_0_1.ts", "out_0_2.ts")) {
			List<byte[]> packets = packets(file);
			assertEquals(0, TestPackets.pid(packets.get(0)), file);
			for (int i = 0; i < 2; i++) {
				byte[] expected = TestPackets.bytes(driver.pmt1.get(i));
				byte[] actual = packets.get(1 + i).clone();
				actual[3] = (byte) ((actual[3] & 0xf0) | (expected[3] & 0x0f));
				assertArrayEquals(expected, actual, file + " PMT packet " + i);
			}
			assertEquals(VIDEO1, TestPackets.pid(packets.get(3)), file);
		}
	}

	@Test
	public void restartContinuesSequences() throws Exception {
		Driver first = started(twoVariants().playlistSize(10).build(), 0, 1, PMT1, 2, PMT2);
		first.frames(0, 3 * TWO_S, false);
		// No close: the process died. Segments 0-2 are listed, 3 was open.

		Driver second = started(twoVariants().playlistSize(10).build(), 0, 1, PMT1, 2, PMT2);
		second.frames(0, 2 * TWO_S, false);
		second.sink.close();

		for (String name : List.of("out_0", "out_1")) {
			String text = read(name + ".m3u8");
			assertTrue(text.contains("#EXT-X-MEDIA-SEQUENCE:0\n"), text);
			assertTrue(text.contains(name + "_0.ts"), text);
			int disc = text.indexOf("#EXT-X-DISCONTINUITY\n");
			assertTrue(disc > text.indexOf(name + "_2.ts") && disc < text.indexOf(name + "_3.ts"), text);
			assertEquals(disc, text.lastIndexOf("#EXT-X-DISCONTINUITY\n"), text);
		}
		String subs = read("subs.m3u8");
		int disc = subs.indexOf("#EXT-X-DISCONTINUITY\n");
		assertTrue(disc > subs.indexOf("subs_1.vtt") && disc < subs.indexOf("subs_3.vtt"), subs);
	}

	@Test
	public void restartGivesEveryVariantTheSameNextNumber() throws Exception {
		Driver first = started(twoVariants().playlistSize(10).build(), 0, 1, PMT1, 2, PMT2);
		first.frames(0, 3 * TWO_S, false);
		// The crash came after variant 0 listed segment 2 but before variant 1 did.
		String one = read("out_1.m3u8");
		String lagging = one.replaceAll("#EXT-X-PROGRAM-DATE-TIME:[^\n]*\n#EXTINF:[^\n]*\nout_1_2\\.ts\n", "");
		assertFalse(lagging.contains("out_1_2.ts"), lagging);
		Files.writeString(dir.resolve("out_1.m3u8"), lagging);

		Driver second = started(twoVariants().playlistSize(10).build(), 0, 1, PMT1, 2, PMT2);
		second.frames(0, TWO_S, false);
		second.sink.close();
		assertTrue(read("out_0.m3u8").contains("out_0_3.ts"), read("out_0.m3u8"));
		String text = read("out_1.m3u8");
		assertTrue(text.contains("#EXT-X-DISCONTINUITY\n#EXTINF:2.000,\nout_1_3.ts\n"), text);
		assertFalse(text.contains("out_1_2.ts"), text);
	}

	@Test
	public void unreadablePlaylistRestartsAtTheSharedNumber() throws Exception {
		Driver first = started(twoVariants().playlistSize(10).build(), 0, 1, PMT1, 2, PMT2);
		first.frames(0, 3 * TWO_S, false);
		Files.writeString(dir.resolve("out_1.m3u8"), "not a playlist");

		Driver second = started(twoVariants().playlistSize(10).build(), 0, 1, PMT1, 2, PMT2);
		second.frames(0, TWO_S, false);
		second.sink.close();
		String text = read("out_1.m3u8");
		assertTrue(text.contains("#EXT-X-MEDIA-SEQUENCE:0\n"), text);
		assertTrue(text.startsWith("#EXTM3U") && text.indexOf("out_1_") == text.indexOf("out_1_3.ts"), text);
		assertFalse(Files.exists(dir.resolve("out_1_0.ts")), "the unreadable track's old files are gone");
		assertTrue(read("out_0.m3u8").contains("out_0_3.ts"), read("out_0.m3u8"));
	}

	@Test
	public void freshStartDeletesLeftovers() throws Exception {
		for (String name : List.of("out_7_3.ts", "out_7.m3u8", "subs_9.vtt", "subs.m3u8", "master.m3u8", "notes.txt")) {
			Files.writeString(dir.resolve(name), "x");
		}
		twoVariants().build().start(T0);
		assertEquals(List.of("notes.txt"), files());
	}

	@Test
	public void builderRejectsInvalidSettings() {
		assertThrows(IllegalArgumentException.class,
				() -> twoVariants().playlistSize(2).build());
		assertThrows(IllegalArgumentException.class,
				() -> twoVariants().segmentDuration(Duration.ofSeconds(-1)).build());
		assertThrows(IllegalArgumentException.class,
				() -> twoVariants().retainedSegments(-1).build());
		assertThrows(IllegalArgumentException.class,
				() -> twoVariants().maxSegmentDuration(Duration.ofSeconds(1)).build());
		assertThrows(IllegalStateException.class,
				() -> HLSSink.builder().outputDir(dir).build());
		assertThrows(IllegalStateException.class,
				() -> HLSSink.builder().codecs("avc1.64001f"));
	}

	@Test
	public void addCueWithoutSubtitlesIsRejected() {
		HLSSink sink = HLSSink.builder().outputDir(dir).variant(1, 1, 1, 1).build();
		assertThrows(IllegalStateException.class,
				() -> sink.addCue(new org.taktik.mpegts.sinks.VTTCue(Duration.ZERO, Duration.ofSeconds(1), "hi")));
	}
}
