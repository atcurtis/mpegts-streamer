package org.taktik.mpegts.sinks;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PATSection;
import org.taktik.mpegts.PMTSection;
import org.taktik.mpegts.TestPackets;

public class TeeSinkTest {

	/** Records every call, by name, in a log shared between sinks. */
	private static final class Recorder implements MTSSink {
		private final String name;
		private final List<String> log;
		RuntimeException failSend;
		Exception failClose;

		Recorder(String name, List<String> log) {
			this.name = name;
			this.log = log;
		}

		@Override
		public void start(Instant outputTimeZero) {
			log.add(name + " start " + outputTimeZero);
		}

		@Override
		public void discontinuity(Discontinuity discontinuity) {
			log.add(name + " discontinuity");
		}

		@Override
		public void send(MTSPacket packet) {
			log.add(name + " send " + packet.getPid());
			if (failSend != null) {
				throw failSend;
			}
		}

		@Override
		public void notifyPatSection(MTSPacket packet, PATSection patSection) {
			log.add(name + " pat");
		}

		@Override
		public void notifyPmtSection(MTSPacket packet, PMTSection pmtSection) {
			log.add(name + " pmt");
		}

		@Override
		public void close() throws Exception {
			log.add(name + " close");
			if (failClose != null) {
				throw failClose;
			}
		}
	}

	/** A channel that keeps what is written to it. */
	private static final class Collecting implements ByteChannel {
		final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();

		@Override
		public int write(ByteBuffer src) {
			int n = src.remaining();
			while (src.hasRemaining()) {
				bytes.write(src.get());
			}
			return n;
		}

		@Override
		public int read(ByteBuffer dst) {
			return -1;
		}

		@Override
		public boolean isOpen() {
			return true;
		}

		@Override
		public void close() {
		}
	}

	@Test
	public void everyCallReachesEverySinkInOrder() throws Exception {
		List<String> log = new ArrayList<>();
		Instant zero = Instant.parse("2026-12-06T00:00:00Z");
		MTSPacket packet = TestPackets.payload(256);
		try (TeeSink tee = TeeSink.of(new Recorder("a", log), new Recorder("b", log))) {
			tee.start(zero);
			tee.notifyPatSection(packet, null);
			tee.notifyPmtSection(packet, null);
			tee.discontinuity(Discontinuity.BREAK);
			tee.send(packet);
		}
		assertEquals(List.of(
				"a start " + zero, "b start " + zero,
				"a pat", "b pat",
				"a pmt", "b pmt",
				"a discontinuity", "b discontinuity",
				"a send 256", "b send 256",
				"a close", "b close"), log);
	}

	@Test
	public void aSinkThatConsumesTheBufferDoesNotStarveTheNext() throws Exception {
		Collecting first = new Collecting();
		Collecting second = new Collecting();
		MTSPacket packet = TestPackets.payload(256);
		byte[] expected = TestPackets.bytes(packet);
		try (TeeSink tee = TeeSink.of(
				ByteChannelSink.builder().setByteChannel(first).build(),
				ByteChannelSink.builder().setByteChannel(second).build())) {
			tee.send(packet);
		}
		assertArrayEquals(expected, first.bytes.toByteArray());
		assertArrayEquals(expected, second.bytes.toByteArray());
		assertEquals(0, packet.getBuffer().position(), "the packet is left as it came");
	}

	@Test
	public void aFailingSinkDoesNotStopTheOthers() throws Exception {
		List<String> log = new ArrayList<>();
		Recorder a = new Recorder("a", log);
		Recorder b = new Recorder("b", log);
		Recorder c = new Recorder("c", log);
		a.failSend = new IllegalStateException("a failed");
		b.failSend = new IllegalStateException("b failed");
		TeeSink tee = TeeSink.of(a, b, c);
		IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> tee.send(TestPackets.payload(256)));
		assertSame(a.failSend, thrown, "the first failure is thrown");
		assertSame(b.failSend, thrown.getSuppressed()[0], "later ones are attached");
		assertEquals(List.of("a send 256", "b send 256", "c send 256"), log);
	}

	@Test
	public void closeClosesEverySinkEvenIfOneFails() {
		List<String> log = new ArrayList<>();
		Recorder a = new Recorder("a", log);
		Recorder b = new Recorder("b", log);
		a.failClose = new IOException("a won't close");
		TeeSink tee = TeeSink.of(a, b);
		IOException thrown = assertThrows(IOException.class, tee::close);
		assertSame(a.failClose, thrown);
		assertEquals(List.of("a close", "b close"), log);
	}

	@Test
	public void needsAtLeastOneSink() {
		assertThrows(IllegalArgumentException.class, TeeSink::of);
		assertThrows(NullPointerException.class, () -> TeeSink.of((MTSSink) null));
	}
}
