package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taktik.mpegts.HLSFixture;
import org.taktik.mpegts.MTSPacket;

public class HLSMTSSourceTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(10);

	@TempDir
	static Path dir;
	static URI master;

	@TempDir
	Path scratch;

	@BeforeAll
	static void fixture() throws Exception {
		master = HLSFixture.write(dir);
	}

	static byte[] bytes(MTSPacket packet) {
		ByteBuffer buffer = packet.getBuffer().duplicate();
		buffer.rewind();
		byte[] b = new byte[188];
		buffer.get(b);
		return b;
	}

	static List<MTSPacket> drain(MTSSource source) throws Exception {
		List<MTSPacket> packets = new ArrayList<>();
		for (MTSPacket p; (p = source.nextPacket()) != null; ) {
			packets.add(p);
		}
		return packets;
	}

	private static byte[] concat(List<Path> files) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		for (Path f : files) {
			out.writeBytes(Files.readAllBytes(f));
		}
		return out.toByteArray();
	}

	private static long total(List<Path> files) throws IOException {
		long n = 0;
		for (Path f : files) {
			n += Files.size(f);
		}
		return n;
	}

	private static List<Integer> marked(List<MTSPacket> packets) {
		List<Integer> marked = new ArrayList<>();
		for (int i = 0; i < packets.size(); i++) {
			if (packets.get(i).isSourceStart()) {
				marked.add(i);
			}
		}
		return marked;
	}

	@Test
	public void playsEverySegmentInOrder() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			HLSMTSSource source = HLSMTSSource.builder().uri(master).build();
			List<MTSPacket> packets = drain(source);
			source.close();
			List<Path> files = HLSFixture.segmentFiles(dir, 0);
			byte[] expected = concat(files);
			assertEquals(expected.length / 188, packets.size());
			for (int i = 0; i < packets.size(); i++) {
				assertArrayEquals(Arrays.copyOfRange(expected, i * 188, i * 188 + 188), bytes(packets.get(i)), "packet " + i);
			}
			assertEquals(List.of(), marked(packets));
		});
	}

	@Test
	public void choosesTheVariant() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			HLSMTSSource source = HLSMTSSource.builder().uri(master).variant(1).build();
			assertEquals(total(HLSFixture.segmentFiles(dir, 1)) / 188, drain(source).size());
			source.close();
		});
	}

	@Test
	public void discontinuityMarksASourceStart() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			List<Path> files = HLSFixture.segmentFiles(dir, 0);
			Path playlist = dir.resolve("disc.m3u8");
			Files.writeString(playlist, "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:2.0,\n" + files.get(0).getFileName()
					+ "\n#EXT-X-DISCONTINUITY\n#EXTINF:2.0,\n" + files.get(1).getFileName() + "\n#EXT-X-ENDLIST\n");
			HLSMTSSource source = HLSMTSSource.builder().uri(playlist.toUri()).build();
			List<MTSPacket> packets = drain(source);
			source.close();
			assertEquals(List.of((int) (Files.size(files.get(0)) / 188)), marked(packets));
		});
	}

	@Test
	public void missingSegmentIsSkippedAndMarked() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			List<Path> files = HLSFixture.segmentFiles(dir, 0);
			Files.copy(dir.resolve("out_0.m3u8"), scratch.resolve("out_0.m3u8"));
			for (Path f : files) {
				Files.copy(f, scratch.resolve(f.getFileName()));
			}
			Files.delete(scratch.resolve(files.get(1).getFileName()));
			HLSMTSSource source = HLSMTSSource.builder().uri(scratch.resolve("out_0.m3u8").toUri()).build();
			List<MTSPacket> packets = drain(source);
			source.close();
			assertEquals((total(files) - Files.size(files.get(1))) / 188, packets.size());
			assertEquals(List.of((int) (Files.size(files.get(0)) / 188)), marked(packets));
		});
	}

	@Test
	public void resetPlaysFromTheStart() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			HLSMTSSource source = HLSMTSSource.builder().uri(master).build();
			assertInstanceOf(ResettableMTSSource.class, source);
			for (int i = 0; i < 1000; i++) {
				source.nextPacket();
			}
			source.reset();
			byte[] first = Arrays.copyOf(Files.readAllBytes(HLSFixture.segmentFiles(dir, 0).get(0)), 188);
			assertArrayEquals(first, bytes(source.nextPacket()));
			source.close();
		});
	}

	@Test
	public void readAheadFetchesTheNextSegmentOnly() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			List<URI> requested = new CopyOnWriteArrayList<>();
			HLSMTSSource.SegmentFetcher recording = uri -> {
				requested.add(uri);
				return HLSMTSSource.DEFAULT_FETCHER.fetch(uri);
			};
			HLSMTSSource source = HLSMTSSource.builder().uri(master).readAhead(1).fetcher(recording).build();
			source.nextPacket();
			List<URI> segments = HLSFixture.segmentFiles(dir, 0).stream().map(Path::toUri).toList();
			long deadline = System.nanoTime() + 2_000_000_000L;
			while (requested.size() < 2 && System.nanoTime() < deadline) {
				Thread.sleep(10);
			}
			Thread.sleep(100);
			// Segment 0 and the read-ahead of segment 1 start together: their order is not fixed.
			assertEquals(java.util.Set.copyOf(segments.subList(0, 2)), java.util.Set.copyOf(requested));
			assertEquals(2, requested.size());
			source.close();
		});
	}

	@Test
	public void closeDuringAFetchReturnsPromptly() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			URI second = HLSFixture.segmentFiles(dir, 0).get(1).toUri();
			CountDownLatch never = new CountDownLatch(1);
			HLSMTSSource.SegmentFetcher blocking = uri -> {
				if (uri.equals(second)) {
					never.await();
				}
				return HLSMTSSource.DEFAULT_FETCHER.fetch(uri);
			};
			HLSMTSSource source = HLSMTSSource.builder().uri(master).fetcher(blocking).build();
			source.nextPacket();
			long start = System.nanoTime();
			source.close();
			assertTrue(System.nanoTime() - start < 1_000_000_000L, "close took too long");
			assertThrows(IllegalStateException.class, source::nextPacket);
		});
	}

	@Test
	public void refusesAtBuild() throws Exception {
		Path live = scratch.resolve("live.m3u8");
		Files.writeString(live, "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:2.0,\na.ts\n");
		IOException e = assertThrows(IOException.class, () -> HLSMTSSource.builder().uri(live.toUri()).build());
		assertTrue(e.getMessage().contains("#EXT-X-ENDLIST"), e.getMessage());
	}

	@Test
	public void mtsSourcesHls() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			HLSMTSSource source = MTSSources.hls(master);
			assertEquals(total(HLSFixture.segmentFiles(dir, 0)) / 188, drain(source).size());
			source.close();
		});
	}

	@Test
	public void readAheadMustNotBeNegative() {
		assertThrows(IllegalArgumentException.class, () -> HLSMTSSource.builder().readAhead(-1));
		assertFalse(HLSMTSSource.builder() == null);
	}
}
