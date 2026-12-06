package org.taktik.mpegts.sources;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.common.base.Preconditions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.MTSPacket;

/**
 * Reads a source ahead on its own virtual thread, holding up to a set number of packets, so that a
 * slow or bursty source (a network one, say) is ready when playout reaches it.
 *
 * <p>Reading starts at {@link #start()} or the first {@link #nextPacket()}. A failure in the source
 * is thrown from {@code nextPacket()} in its place, after the packets before it; the buffer then
 * ends. One thread at a time may call {@code nextPacket()}, {@code reset()} and {@code close()}.
 *
 * <p>A buffer of a {@link ResettableMTSSource} is itself resettable: see {@link #builder()}.
 */
public class MTSBuffer implements MTSSource {

	private static final Logger log = LoggerFactory.getLogger(MTSBuffer.class);
	private static final AtomicInteger SEQ = new AtomicInteger();
	private static final Object END = new Object();
	/** How often a reader waiting for room checks whether it should stop. */
	private static final long STOP_POLL_MILLIS = 10;
	/** How long close() waits for a read in progress before closing the source under it. */
	private static final Duration STOP_GRACE = Duration.ofMillis(200);

	private record Failure(Exception exception) {
	}

	protected final MTSSource source;
	private final BlockingQueue<Object> queue;
	private final String name = "MTSBuffer-" + SEQ.incrementAndGet();

	private Thread reader;
	private volatile boolean stopping;
	private volatile CountDownLatch filled = new CountDownLatch(1);
	/** The reader has queued the end, or a failure: it reads no more until a reset. */
	private volatile boolean readerDone;
	/** Taken from the queue by awaitNext(), for the next nextPacket(). */
	private Object peeked;
	/** The reader has been started since the last reset. */
	private boolean started;
	/** The end, or a failure, has been passed on: nextPacket() returns null from now on. */
	private boolean ended;
	private boolean closed;

	private MTSBuffer(MTSSource source, int limit) {
		this.source = Objects.requireNonNull(source, "source");
		this.queue = new ArrayBlockingQueue<>(limit);
	}

	/** Starts reading ahead, if it hasn't already. */
	public synchronized MTSBuffer start() {
		Preconditions.checkState(!closed, "buffer is closed");
		if (!started) {
			started = true;
			stopping = false;
			reader = Thread.ofVirtual().name(name).start(this::read);
		}
		return this;
	}

	/** Starts reading ahead and waits until the buffer is full, or holds the whole source. */
	public MTSBuffer awaitFilled() throws InterruptedException {
		start();
		filled.await();
		return this;
	}

	private void read() {
		CountDownLatch filled = this.filled;
		try {
			while (!stopping) {
				Object item;
				try {
					MTSPacket packet = source.nextPacket();
					item = packet != null ? packet : END;
				} catch (Exception e) {
					item = new Failure(e);
				}
				// Not interrupt(): that would close a FileChannel the source is reading.
				while (!queue.offer(item, STOP_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
					if (stopping) {
						return;
					}
				}
				if (!(item instanceof MTSPacket)) {
					readerDone = true;
					return;
				}
				if (queue.remainingCapacity() == 0) {
					filled.countDown();
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} finally {
			filled.countDown();
		}
	}

	@Override
	public MTSPacket nextPacket() throws Exception {
		Preconditions.checkState(!closed, "buffer is closed");
		if (ended) {
			return null;
		}
		start();
		Object item = peeked != null ? peeked : queue.take();
		peeked = null;
		if (item instanceof MTSPacket packet) {
			return packet;
		}
		ended = true;
		if (item instanceof Failure failure) {
			log.warn("{}: source failed", name, failure.exception());
			throw failure.exception();
		}
		return null;
	}

	/**
	 * Waits up to {@code timeout} for the next packet, or the end, to arrive. Returns true if it has,
	 * so that {@link #nextPacket()} will not wait.
	 */
	public boolean awaitNext(long timeout, TimeUnit unit) throws InterruptedException {
		Preconditions.checkState(!closed, "buffer is closed");
		if (ended || peeked != null) {
			return true;
		}
		start();
		peeked = queue.poll(timeout, unit);
		return peeked != null;
	}

	/** It holds as many packets as its limit allows, or the rest of the source up to its end. */
	public boolean isFull() {
		return readerDone || (started && queue.remainingCapacity() == 0);
	}

	/** Stops the reader, waiting for any read in progress, and empties the buffer. */
	private synchronized void stopReading() throws InterruptedException {
		stopping = true;
		if (reader != null) {
			reader.join();
			reader = null;
		}
		queue.clear();
		peeked = null;
		readerDone = false;
		started = false;
		ended = false;
		filled = new CountDownLatch(1);
	}

	/**
	 * Stops reading ahead, then closes the source. A read that is still going after a short wait, a
	 * stalled network read say, is not waited for: the source is closed under it to end it.
	 */
	@Override
	public void close() throws Exception {
		if (closed) {
			return;
		}
		closed = true;
		stopping = true;
		boolean sourceClosed = false;
		try {
			Thread running;
			synchronized (this) {
				running = reader;
			}
			if (running != null && !running.join(STOP_GRACE)) {
				log.debug("{}: closing the source under a read in progress", name);
				sourceClosed = true;
				source.close();
			}
			stopReading();
		} finally {
			if (!sourceClosed) {
				source.close();
			}
		}
	}

	/**
	 * A buffer of {@code source}, holding up to {@code limit} packets (default 1000). A buffer of a
	 * {@link ResettableMTSSource} is one too.
	 */
	public static MTSBufferBuilder builder() {
		return new MTSBufferBuilder();
	}

	public static final class MTSBufferBuilder {
		private int limit = 1000;
		private MTSSource source;

		private MTSBufferBuilder() {
		}

		public MTSBufferBuilder limit(int limit) {
			Preconditions.checkArgument(limit > 0, "Limit must be greater than 0");
			this.limit = limit;
			return this;
		}

		public MTSBufferBuilder source(MTSSource source) {
			Preconditions.checkArgument(this.source == null, "must not set source more than once");
			this.source = source;
			return this;
		}

		public MTSBuffer build() {
			Preconditions.checkNotNull(source, "source");
			if (source instanceof ResettableMTSSource resettable) {
				return new Resettable(resettable, limit);
			}
			return new MTSBuffer(source, limit);
		}
	}

	private static final class Resettable extends MTSBuffer implements ResettableMTSSource {

		private Resettable(ResettableMTSSource source, int limit) {
			super(source, limit);
		}

		/** Drops what was read ahead and resets the source. If it was reading ahead, it starts again. */
		@Override
		public void reset() throws Exception {
			boolean wasStarted;
			synchronized (this) {
				wasStarted = super.started;
				super.stopReading();
				((ResettableMTSSource) source).reset();
			}
			if (wasStarted) {
				start();
			}
		}
	}
}
