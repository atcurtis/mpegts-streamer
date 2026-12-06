package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taktik.mpegts.HLSFixture;
import org.taktik.mpegts.MTSPacket;

/** HLSMTSSource over HTTP: failing, stalling and HEAD-refusing segment servers. */
public class HLSMTSSourceHttpTest {

	@TempDir
	static Path dir;
	static List<Path> segments;

	private HttpServer server;
	private URI playlist;
	/** Segment names answered with 503. */
	private final Set<String> failing = ConcurrentHashMap.newKeySet();
	/** Segment names whose response never comes. */
	private final Set<String> stalling = ConcurrentHashMap.newKeySet();
	private final CountDownLatch release = new CountDownLatch(1);

	@BeforeAll
	static void fixture() throws Exception {
		HLSFixture.write(dir);
		segments = HLSFixture.segmentFiles(dir, 0);
	}

	@BeforeEach
	void serve() throws Exception {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
		server.createContext("/", exchange -> {
			String name = exchange.getRequestURI().getPath().substring(1);
			try {
				if (exchange.getRequestMethod().equals("HEAD")) {
					exchange.sendResponseHeaders(405, -1); // refuses HEAD, as some CDNs do
				} else if (failing.contains(name)) {
					exchange.sendResponseHeaders(503, -1);
				} else if (stalling.contains(name)) {
					release.await();
				} else {
					byte[] body = Files.readAllBytes(dir.resolve(name));
					exchange.sendResponseHeaders(200, body.length);
					exchange.getResponseBody().write(body);
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} finally {
				exchange.close();
			}
		});
		server.start();
		playlist = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/out_0.m3u8");
	}

	@AfterEach
	void stop() {
		release.countDown();
		server.stop(0);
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

	private static long total() throws Exception {
		long n = 0;
		for (Path f : segments) {
			n += Files.size(f);
		}
		return n;
	}

	@Test
	public void playsFromAServerThatRefusesHead() throws Exception {
		assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
			HLSMTSSource source = HLSMTSSource.builder().uri(playlist).build();
			List<MTSPacket> packets = HLSMTSSourceTest.drain(source);
			source.close();
			assertEquals(total() / 188, packets.size());
			assertEquals(List.of(), marked(packets));
		});
	}

	@Test
	public void failingSegmentIsSkippedAndMarked() throws Exception {
		assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
			failing.add(segments.get(1).getFileName().toString());
			HLSMTSSource source = HLSMTSSource.builder().uri(playlist).build();
			List<MTSPacket> packets = HLSMTSSourceTest.drain(source);
			source.close();
			assertEquals((total() - Files.size(segments.get(1))) / 188, packets.size());
			assertEquals(List.of((int) (Files.size(segments.get(0)) / 188)), marked(packets));
		});
	}

	@Test
	public void stalledSegmentTimesOutAndIsSkipped() throws Exception {
		assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
			stalling.add(segments.get(1).getFileName().toString());
			HLSMTSSource source = HLSMTSSource.builder().uri(playlist).segmentTimeout(Duration.ofMillis(300)).build();
			List<MTSPacket> packets = HLSMTSSourceTest.drain(source);
			source.close();
			assertEquals((total() - Files.size(segments.get(1))) / 188, packets.size());
			assertEquals(List.of((int) (Files.size(segments.get(0)) / 188)), marked(packets));
		});
	}

	@Test
	public void closeDuringAStalledFetchReturnsPromptly() throws Exception {
		assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
			stalling.add(segments.get(1).getFileName().toString());
			HLSMTSSource source = HLSMTSSource.builder().uri(playlist).build();
			source.nextPacket();
			Thread.sleep(200); // segment 1's fetch is now waiting on the server
			long start = System.nanoTime();
			source.close();
			assertTrue(System.nanoTime() - start < 1_000_000_000L, "close took too long");
			assertThrows(IllegalStateException.class, source::nextPacket);
		});
	}
}
