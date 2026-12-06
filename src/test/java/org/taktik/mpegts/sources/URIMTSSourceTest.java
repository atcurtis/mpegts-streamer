package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.taktik.mpegts.Constants;
import org.taktik.mpegts.MTSPacket;

public class URIMTSSourceTest {

	private static final int PACKET = Constants.MPEGTS_PACKET_SIZE;

	private static File sample;
	private static byte[] bytes;

	private HttpServer server;
	/** The Range header of each GET, or "" when there was none. */
	private final List<String> ranges = new CopyOnWriteArrayList<>();

	@BeforeAll
	static void load() throws Exception {
		sample = new File(URIMTSSourceTest.class.getResource("/two_programs_h264_aac.ts").toURI());
		bytes = Files.readAllBytes(sample.toPath());
		assertEquals(0, bytes.length % PACKET);
	}

	@AfterEach
	void stop() {
		if (server != null) {
			server.stop(0);
		}
	}

	private enum Drop {
		/** The response ends early but cleanly: a chunked body that just stops. */
		CLEAN,
		/** The response promises the whole length, then the connection closes early. */
		PREMATURE
	}

	/**
	 * Serves {@code body}. Each of the first {@code drops} GETs sends only {@code dropAfter} bytes
	 * from where it starts, then ends as {@code drop} says.
	 */
	private URI serve(byte[] body, boolean ranges, int drops, int dropAfter, Drop drop) throws IOException {
		AtomicInteger dropsLeft = new AtomicInteger(drops);
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/media.ts", exchange -> {
			try (exchange) {
				handle(exchange, body, ranges, dropsLeft, dropAfter, drop);
			} catch (IOException expected) {
				// a deliberately short PREMATURE response
			}
		});
		server.start();
		return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/media.ts");
	}

	private void handle(HttpExchange exchange, byte[] body, boolean rangesOk, AtomicInteger dropsLeft,
						int dropAfter, Drop drop) throws IOException {
		if (rangesOk) {
			exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
		}
		if (exchange.getRequestMethod().equals("HEAD")) {
			exchange.getResponseHeaders().set("Content-Length", Integer.toString(body.length));
			exchange.sendResponseHeaders(200, -1);
			return;
		}
		String range = exchange.getRequestHeaders().getFirst("Range");
		ranges.add(range == null ? "" : range);
		int from = 0;
		int status = 200;
		if (range != null && rangesOk) {
			from = Integer.parseInt(range.substring("bytes=".length(), range.indexOf('-')));
			status = 206;
			exchange.getResponseHeaders().set("Content-Range",
					"bytes " + from + "-" + (body.length - 1) + "/" + body.length);
		}
		int length = body.length - from;
		boolean dropping = dropsLeft.getAndDecrement() > 0;
		exchange.sendResponseHeaders(status, dropping && drop == Drop.CLEAN ? 0 : length);
		OutputStream out = exchange.getResponseBody();
		out.write(body, from, dropping ? Math.min(dropAfter, length) : length);
		out.flush();
	}

	private static byte[] bytesOf(MTSPacket packet) {
		ByteBuffer buffer = packet.getBuffer().duplicate();
		buffer.position(0).limit(PACKET);
		byte[] out = new byte[PACKET];
		buffer.get(out);
		return out;
	}

	/** Reads every packet, then checks they are the file's bytes, in order. */
	private static byte[] readAll(MTSSource source) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		MTSPacket packet;
		while ((packet = source.nextPacket()) != null && out.size() <= 2 * bytes.length) {
			out.write(bytesOf(packet));
		}
		return out.toByteArray();
	}

	@Test
	public void readsAFileUri() throws Exception {
		MTSSource source = MTSSources.from(sample.toURI());
		assertArrayEquals(bytes, readAll(source));
		source.close();
	}

	@Test
	public void readsOverHttp() throws Exception {
		MTSSource source = MTSSources.from(serve(bytes, true, 0, 0, Drop.CLEAN));
		assertArrayEquals(bytes, readAll(source));
		assertEquals(List.of(""), ranges);
		source.close();
	}

	@Test
	public void resumesWithARangeRequestWhenTheResponseEndsEarly() throws Exception {
		int dropAfter = 1000 * PACKET + 50;
		MTSSource source = MTSSources.from(serve(bytes, true, 1, dropAfter, Drop.CLEAN));
		assertArrayEquals(bytes, readAll(source));
		assertEquals(List.of("", "bytes=" + 1000 * PACKET + "-"), ranges);
		source.close();
	}

	@Test
	public void resumesAfterAPrematureEndOfStream() throws Exception {
		int dropAfter = 500 * PACKET + 7;
		MTSSource source = MTSSources.from(serve(bytes, true, 1, dropAfter, Drop.PREMATURE));
		assertArrayEquals(bytes, readAll(source));
		assertEquals(List.of("", "bytes=" + 500 * PACKET + "-"), ranges);
		source.close();
	}

	@Test
	public void resumesBySkippingWhenTheServerIgnoresRanges() throws Exception {
		int dropAfter = 700 * PACKET;
		MTSSource source = MTSSources.from(serve(bytes, false, 1, dropAfter, Drop.CLEAN));
		assertArrayEquals(bytes, readAll(source));
		assertEquals(2, ranges.size());
		source.close();
	}

	@Test
	public void givesUpWhenTheServerMakesNoProgress() throws Exception {
		// Every GET ends at once, with no bytes.
		MTSSource source = MTSSources.from(serve(bytes, true, Integer.MAX_VALUE, 0, Drop.CLEAN));
		byte[] read = readAll(source);
		assertEquals(0, read.length);
		assertTrue(ranges.size() > 1 && ranges.size() <= 1 + URIMTSSource.MAX_RETRIES, ranges.toString());
		source.close();
	}

	@Test
	public void ignoresATrailingPartialPacket() throws Exception {
		byte[] ragged = Arrays.copyOf(bytes, bytes.length - PACKET + 50);
		MTSSource source = MTSSources.from(serve(ragged, true, 0, 0, Drop.CLEAN));
		assertArrayEquals(Arrays.copyOf(bytes, bytes.length - PACKET), readAll(source));
		assertNull(source.nextPacket());
		source.close();
	}

	@Test
	public void resetStartsAgainFromTheBeginning() throws Exception {
		ResettableMTSSource source = MTSSources.from(serve(bytes, true, 0, 0, Drop.CLEAN));
		for (int i = 0; i < 300; i++) {
			source.nextPacket();
		}
		source.reset();
		assertArrayEquals(bytes, readAll(source));
		source.close();
	}

	@Test
	public void resetStartsAgainFromTheBeginningOfAFile() throws Exception {
		ResettableMTSSource source = MTSSources.from(sample.toURI());
		for (int i = 0; i < 300; i++) {
			source.nextPacket();
		}
		source.reset();
		assertArrayEquals(bytes, readAll(source));
		source.close();
	}
}
