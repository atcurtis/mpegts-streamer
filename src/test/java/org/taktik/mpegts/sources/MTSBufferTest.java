package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.taktik.mpegts.MTSPacket;

public class MTSBufferTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(10);
	private static final List<MTSPacket> PACKETS = new ArrayList<>();

	@BeforeAll
	static void load() throws Exception {
		MTSSource file = MTSSources.from(new File(MTSBufferTest.class.getResource("/two_programs_h264_aac.ts").toURI()));
		for (int i = 0; i < 100; i++) {
			PACKETS.add(file.nextPacket());
		}
		file.close();
	}

	/** Serves {@code count} of the sample packets, counting reads; fails at {@code failAt}, if set. */
	private static final class Counting implements ResettableMTSSource {
		final int count;
		final int failAt;
		final AtomicInteger reads = new AtomicInteger();
		volatile int position;
		volatile boolean closed;

		Counting(int count, int failAt) {
			this.count = count;
			this.failAt = failAt;
		}

		Counting(int count) {
			this(count, -1);
		}

		@Override
		public MTSPacket nextPacket() {
			reads.incrementAndGet();
			if (position == failAt) {
				position++;
				throw new IllegalStateException("boom");
			}
			return position < count ? PACKETS.get(position++) : null;
		}

		@Override
		public void reset() {
			position = 0;
		}

		@Override
		public void close() {
			closed = true;
		}
	}

	/** A source that is not resettable. */
	private static MTSSource once(Counting counting) {
		return new MTSSource() {
			@Override
			public MTSPacket nextPacket() {
				return counting.nextPacket();
			}

			@Override
			public void close() {
				counting.close();
			}
		};
	}

	@Test
	public void passesThePacketsOnInOrder() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			MTSBuffer buffer = MTSBuffer.builder().source(new Counting(50)).limit(8).build();
			for (int i = 0; i < 50; i++) {
				assertSame(PACKETS.get(i), buffer.nextPacket());
			}
			assertNull(buffer.nextPacket());
			assertNull(buffer.nextPacket());
			buffer.close();
		});
	}

	@Test
	public void readsAheadUpToItsLimit() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			Counting source = new Counting(100);
			MTSBuffer buffer = MTSBuffer.builder().source(source).limit(10).build().start().awaitFilled();
			Thread.sleep(50);
			// One more than the limit: the read waiting for room.
			assertTrue(source.reads.get() >= 10 && source.reads.get() <= 11, "reads " + source.reads);
			buffer.nextPacket();
			buffer.nextPacket();
			Thread.sleep(50);
			assertTrue(source.reads.get() >= 12 && source.reads.get() <= 13, "reads " + source.reads);
			buffer.close();
		});
	}

	@Test
	public void awaitFilledReturnsWhenTheSourceIsShorterThanTheLimit() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			MTSBuffer buffer = MTSBuffer.builder().source(new Counting(3)).limit(10).build().start().awaitFilled();
			buffer.nextPacket();
			buffer.nextPacket();
			buffer.nextPacket();
			assertNull(buffer.nextPacket());
			buffer.close();
		});
	}

	@Test
	public void passesOnTheSourcesFailureInItsPlace() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			MTSBuffer buffer = MTSBuffer.builder().source(new Counting(50, 5)).limit(8).build();
			for (int i = 0; i < 5; i++) {
				assertSame(PACKETS.get(i), buffer.nextPacket());
			}
			IllegalStateException thrown = assertThrows(IllegalStateException.class, buffer::nextPacket);
			assertEquals("boom", thrown.getMessage());
			assertNull(buffer.nextPacket());
			buffer.close();
		});
	}

	@Test
	public void closeDoesNotWaitForAFullBufferToDrain() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			Counting source = new Counting(100);
			MTSBuffer buffer = MTSBuffer.builder().source(source).limit(4).build().start().awaitFilled();
			buffer.close();
			assertTrue(source.closed);
			assertThrows(IllegalStateException.class, buffer::nextPacket);
		});
	}

	@Test
	public void closeBeforeStartClosesTheSource() throws Exception {
		Counting source = new Counting(10);
		MTSBuffer.builder().source(source).build().close();
		assertTrue(source.closed);
	}

	@Test
	public void resetDropsWhatWasReadAheadAndStartsAgain() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			MTSBuffer buffer = MTSBuffer.builder().source(new Counting(30)).limit(8).build().start().awaitFilled();
			ResettableMTSSource resettable = assertInstanceOf(ResettableMTSSource.class, buffer);
			buffer.nextPacket();
			buffer.nextPacket();
			resettable.reset();
			for (int i = 0; i < 30; i++) {
				assertSame(PACKETS.get(i), buffer.nextPacket());
			}
			assertNull(buffer.nextPacket());
			resettable.reset();
			assertSame(PACKETS.get(0), buffer.nextPacket());
			buffer.close();
		});
	}

	/** Serves the sample packets, one per permit; closing it frees a read stuck waiting, as closing a socket would. */
	private static final class Gated implements MTSSource {
		final java.util.concurrent.Semaphore permits = new java.util.concurrent.Semaphore(0);
		volatile boolean closed;
		int position;

		@Override
		public MTSPacket nextPacket() throws Exception {
			permits.acquire();
			if (closed) {
				throw new java.io.IOException("closed");
			}
			return PACKETS.get(position++ % PACKETS.size());
		}

		@Override
		public void close() {
			closed = true;
			permits.release(1000);
		}
	}

	@Test
	public void awaitNextWaitsNoLongerThanItIsTold() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			Gated gated = new Gated();
			MTSBuffer buffer = MTSBuffer.builder().source(gated).limit(8).build();
			assertFalse(buffer.awaitNext(50, java.util.concurrent.TimeUnit.MILLISECONDS));
			gated.permits.release();
			assertTrue(buffer.awaitNext(5, java.util.concurrent.TimeUnit.SECONDS));
			assertSame(PACKETS.get(0), buffer.nextPacket());
			assertFalse(buffer.awaitNext(0, java.util.concurrent.TimeUnit.MILLISECONDS));
			buffer.close();
		});
	}

	@Test
	public void awaitNextIsTrueAtTheEnd() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			MTSBuffer buffer = MTSBuffer.builder().source(new Counting(1)).limit(8).build();
			assertTrue(buffer.awaitNext(5, java.util.concurrent.TimeUnit.SECONDS));
			assertSame(PACKETS.get(0), buffer.nextPacket());
			assertTrue(buffer.awaitNext(5, java.util.concurrent.TimeUnit.SECONDS));
			assertNull(buffer.nextPacket());
			assertTrue(buffer.awaitNext(0, java.util.concurrent.TimeUnit.MILLISECONDS));
			buffer.close();
		});
	}

	@Test
	public void isFullOnceItHoldsItsLimitOrTheWholeSource() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			MTSBuffer longer = MTSBuffer.builder().source(new Counting(100)).limit(5).build();
			assertFalse(longer.isFull());
			longer.start().awaitFilled();
			assertTrue(longer.isFull());
			longer.close();

			Gated gated = new Gated();
			MTSBuffer stalled = MTSBuffer.builder().source(gated).limit(5).build().start();
			gated.permits.release(3);
			Thread.sleep(50);
			assertFalse(stalled.isFull());
			stalled.close();

			MTSBuffer shorter = MTSBuffer.builder().source(new Counting(2)).limit(5).build().start().awaitFilled();
			assertTrue(shorter.isFull());
			shorter.close();
		});
	}

	@Test
	public void closeDoesNotWaitForASourceStuckInARead() throws Exception {
		assertTimeoutPreemptively(TIMEOUT, () -> {
			Gated gated = new Gated();
			MTSBuffer buffer = MTSBuffer.builder().source(gated).limit(5).build().start();
			Thread.sleep(20);
			buffer.close();
			assertTrue(gated.closed);
		});
	}

	@Test
	public void bufferOfAnUnresettableSourceIsNotResettable() throws Exception {
		MTSBuffer buffer = MTSBuffer.builder().source(once(new Counting(3))).build();
		assertFalse(buffer instanceof ResettableMTSSource);
		buffer.close();
	}
}
