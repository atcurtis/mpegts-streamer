package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;

import com.google.common.io.ByteSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.taktik.mpegts.Constants;
import org.taktik.mpegts.MTSPacket;

public class StrainReliefMTSSourceTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(20);
	private static final int PACKET = Constants.MPEGTS_PACKET_SIZE;
	/** Live key frames (video PID 0x100) in two_programs_h264_aac.ts are at packets 4, 529, 1212, … */
	private static final int KEY_FRAME = 529;
	private static final int RELIEF_PACKETS = 200;
	private static final int QUEUE = 50;
	private static final long POLL_MILLIS = 50;

	private static List<byte[]> livePackets;
	private static byte[] reliefBytes;

	@BeforeAll
	static void load() throws Exception {
		byte[] live = Files.readAllBytes(resource("/two_programs_h264_aac.ts").toPath());
		livePackets = new ArrayList<>();
		for (int i = 0; i < live.length; i += PACKET) {
			livePackets.add(Arrays.copyOfRange(live, i, i + PACKET));
		}
		byte[] other = Files.readAllBytes(resource("/file_example_MP4_480_1_5MG.ts").toPath());
		reliefBytes = Arrays.copyOf(other, RELIEF_PACKETS * PACKET);
	}

	private static File resource(String name) throws Exception {
		return new File(StrainReliefMTSSourceTest.class.getResource(name).toURI());
	}

	private static byte[] bytesOf(MTSPacket packet) {
		ByteBuffer buffer = packet.getBuffer().duplicate();
		buffer.position(0).limit(PACKET);
		byte[] out = new byte[PACKET];
		buffer.get(out);
		return out;
	}

	/**
	 * The live source: serves the first {@code count} packets, one per permit, then ends; fails at
	 * {@code failAt}, if set. Closing it frees a read stuck waiting, as closing a socket would.
	 */
	private static final class Gated implements MTSSource {
		final Semaphore permits = new Semaphore(0);
		final int count;
		final int failAt;
		volatile boolean closed;
		int position;

		Gated(int count, int failAt) {
			this.count = count;
			this.failAt = failAt;
		}

		Gated() {
			this(livePackets.size(), -1);
		}

		void releaseAll() {
			permits.release(1_000_000);
		}

		@Override
		public MTSPacket nextPacket() throws Exception {
			permits.acquire();
			if (closed) {
				throw new IOException("closed");
			}
			if (position == failAt) {
				throw new IOException("lost the connection");
			}
			return position < count ? new MTSPacket(ByteBuffer.wrap(livePackets.get(position++).clone())) : null;
		}

		@Override
		public void close() {
			closed = true;
			permits.release(1_000_000);
		}
	}

	/** The relief clip: records what it hands out, its passes and whether it was closed. */
	private static final class Relief implements ResettableMTSSource {
		final ResettableMTSSource inner;
		final Set<MTSPacket> handedOut = Collections.newSetFromMap(new IdentityHashMap<>());
		int resets;
		boolean closed;

		Relief() throws IOException {
			inner = MTSSources.from(ByteSource.wrap(reliefBytes));
		}

		@Override
		public MTSPacket nextPacket() throws Exception {
			MTSPacket packet = inner.nextPacket();
			if (packet != null) {
				handedOut.add(packet);
			}
			return packet;
		}

		@Override
		public void reset() throws Exception {
			resets++;
			inner.reset();
		}

		@Override
		public void close() throws Exception {
			closed = true;
			inner.close();
		}
	}

	private static StrainReliefMTSSource strainRelief(MTSSource live, ResettableMTSSource relief) {
		return StrainReliefMTSSource.builder()
				.source(live)
				.relief(relief)
				.queueSize(QUEUE)
				.pollMillis(POLL_MILLIS)
				.build();
	}

	private static List<MTSPacket> read(MTSSource source, int count) throws Exception {
		List<MTSPacket> out = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			out.add(source.nextPacket());
		}
		return out;
	}

	@Test
	public void aSourceThatKeepsUpPassesStraightThrough() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			Gated live = new Gated();
			live.releaseAll();
			Relief relief = new Relief();
			StrainReliefMTSSource source = StrainReliefMTSSource.builder()
					.source(live).relief(relief).queueSize(QUEUE).pollMillis(5_000).build();
			for (byte[] expected : livePackets) {
				MTSPacket packet = source.nextPacket();
				assertArrayEquals(expected, bytesOf(packet));
				assertFalse(packet.isSourceStart());
			}
			assertNull(source.nextPacket());
			assertTrue(relief.handedOut.isEmpty());
			source.close();
		});
	}

	@Test
	public void theReliefLoopsWhileTheSourceIsStalled() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			Gated live = new Gated();
			live.permits.release(100);
			Relief relief = new Relief();
			StrainReliefMTSSource source = strainRelief(live, relief);
			List<MTSPacket> first = read(source, 100);
			for (int i = 0; i < 100; i++) {
				assertArrayEquals(livePackets.get(i), bytesOf(first.get(i)));
			}
			List<MTSPacket> stalled = read(source, 3 * RELIEF_PACKETS);
			for (int i = 0; i < stalled.size(); i++) {
				assertTrue(relief.handedOut.contains(stalled.get(i)), "relief at " + i);
				assertEquals(i % RELIEF_PACKETS == 0, stalled.get(i).isSourceStart(), "source start at " + i);
			}
			source.close();
		});
	}

	@Test
	public void itGoesBackToTheSourceAtAKeyFrameOnceItHasCaughtUp() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			Gated live = new Gated();
			live.permits.release(100);
			Relief relief = new Relief();
			StrainReliefMTSSource source = strainRelief(live, relief);
			read(source, 100);
			assertTrue(relief.handedOut.contains(source.nextPacket()));
			live.releaseAll();

			int reliefPackets = 1;
			MTSPacket packet;
			while (relief.handedOut.contains(packet = source.nextPacket())) {
				reliefPackets++;
			}
			assertEquals(0, reliefPackets % RELIEF_PACKETS, "back at the end of a relief pass");

			// The latest PAT and both PMTs, then the key frame, then the rest of the source.
			assertEquals(0, packet.getPid());
			assertTrue(packet.isSourceStart());
			assertEquals(0x1000, source.nextPacket().getPid());
			assertEquals(0x1001, source.nextPacket().getPid());
			for (int i = KEY_FRAME; i < livePackets.size(); i++) {
				packet = source.nextPacket();
				assertArrayEquals(livePackets.get(i), bytesOf(packet), "live packet " + i);
				assertFalse(packet.isSourceStart());
			}
			assertNull(source.nextPacket());
			source.close();
		});
	}

	@Test
	public void itStaysOnTheReliefUntilTheSourceHasCaughtUp() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			Gated live = new Gated();
			live.permits.release(100);
			Relief relief = new Relief();
			StrainReliefMTSSource source = strainRelief(live, relief);
			read(source, 100);
			assertTrue(relief.handedOut.contains(source.nextPacket()), "stalled");
			// Past the key frame, but not a full queue past it.
			live.permits.release(KEY_FRAME - 100 + QUEUE / 2);
			for (MTSPacket packet : read(source, 5 * RELIEF_PACKETS)) {
				assertTrue(relief.handedOut.contains(packet));
			}
			live.releaseAll();
			MTSPacket packet;
			while (relief.handedOut.contains(packet = source.nextPacket())) {
				// still on the relief
			}
			assertEquals(0, packet.getPid());
			source.nextPacket();
			source.nextPacket();
			assertArrayEquals(livePackets.get(KEY_FRAME), bytesOf(source.nextPacket()));
			source.close();
		});
	}

	@Test
	public void itEndsAfterTheReliefPassWhenTheSourceEndsDuringIt() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			Gated live = new Gated(150, -1);
			live.permits.release(100);
			Relief relief = new Relief();
			StrainReliefMTSSource source = strainRelief(live, relief);
			read(source, 100);
			assertTrue(relief.handedOut.contains(source.nextPacket()), "stalled");
			live.permits.release(51);
			int reliefPackets = 1;
			MTSPacket packet;
			while ((packet = source.nextPacket()) != null) {
				assertTrue(relief.handedOut.contains(packet));
				reliefPackets++;
			}
			assertTrue(reliefPackets > 0 && reliefPackets % RELIEF_PACKETS == 0, "ended at the end of a pass");
			assertNull(source.nextPacket());
			source.close();
		});
	}

	@Test
	public void aFailingSourceEndsIt() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			Gated live = new Gated(livePackets.size(), 300);
			live.releaseAll();
			StrainReliefMTSSource source = StrainReliefMTSSource.builder()
					.source(live).relief(new Relief()).queueSize(QUEUE).pollMillis(5_000).build();
			assertEquals(300, read(source, 300).size());
			assertNull(source.nextPacket());
			assertNull(source.nextPacket());
			source.close();
		});
	}

	@Test
	public void anEmptyReliefWaitsForTheSource() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			Gated live = new Gated();
			live.permits.release(100);
			StrainReliefMTSSource source = strainRelief(live, MTSSources.nullSource());
			read(source, 100);
			Thread.ofVirtual().start(() -> {
				try {
					Thread.sleep(300);
				} catch (InterruptedException e) {
					return;
				}
				live.releaseAll();
			});
			MTSPacket packet = source.nextPacket();
			assertEquals(0, packet.getPid());
			assertTrue(packet.isSourceStart());
			source.nextPacket();
			source.nextPacket();
			assertArrayEquals(livePackets.get(KEY_FRAME), bytesOf(source.nextPacket()));
			source.close();
		});
	}

	@Test
	public void closeClosesBothWhileTheSourceIsStalled() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			Gated live = new Gated();
			live.permits.release(10);
			Relief relief = new Relief();
			StrainReliefMTSSource source = strainRelief(live, relief);
			read(source, 20);
			source.close();
			assertTrue(live.closed);
			assertTrue(relief.closed);
			assertThrows(IllegalStateException.class, source::nextPacket);
		});
	}

	@Test
	public void builderNeedsBothSources() throws Exception {
		assertThrows(NullPointerException.class,
				() -> StrainReliefMTSSource.builder().relief(MTSSources.nullSource()).build());
		assertThrows(NullPointerException.class,
				() -> StrainReliefMTSSource.builder().source(MTSSources.nullSource()).build());
	}
}
