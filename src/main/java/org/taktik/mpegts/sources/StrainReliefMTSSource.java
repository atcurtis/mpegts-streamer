package org.taktik.mpegts.sources;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import com.google.common.base.Preconditions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.MTSPacket;

/**
 * Plays a source that may stall, a live network feed say, covering any stall with a relief clip
 * (a "please stand by" card, a spinner) instead of letting the output dry up.
 *
 * <p>The source is read ahead into a buffer of {@code queueSize} packets. When no packet arrives for
 * {@code pollMillis}, the relief plays from its start, again and again while the stall lasts. It
 * goes back to the source only at the end of a pass of the relief, and only once the source has a
 * key frame (see {@link InterruptableMTSSource}) followed by a full buffer. Source packets before
 * that key frame are dropped, and the source's latest PAT and PMTs are sent again ahead of it.
 *
 * <p>The first packet of every relief pass, and the first sent on going back to the source, are
 * marked {@link MTSPacket#isSourceStart() source starts}, so that the {@code Streamer} splices there.
 *
 * <p>When the source ends, so does this, at the end of the relief pass if one is playing. A source
 * that fails is logged and treated as ended. With an empty relief it simply waits for the source.
 *
 * <p>With several programmes, the key frame is the first in any of them.
 */
public class StrainReliefMTSSource extends AbstractMTSSource {

	private static final Logger log = LoggerFactory.getLogger(StrainReliefMTSSource.class);

	private final MTSBuffer source;
	private final ResettableMTSSource relief;
	private final long pollMillis;
	private final ProgramTables tables = new ProgramTables();
	/** Packets to send before reading on. */
	private final Deque<MTSPacket> pending = new ArrayDeque<>();

	private boolean onRelief;
	private boolean passStart;
	private int passPackets;
	/** On the relief: the source's key frame to go back at, once found. */
	private MTSPacket keyFrame;
	private boolean sourceEnded;
	private boolean ended;

	private StrainReliefMTSSource(MTSSource source, ResettableMTSSource relief, int queueSize, long pollMillis) {
		this.source = MTSBuffer.builder().source(Objects.requireNonNull(source, "source")).limit(queueSize).build();
		this.relief = Objects.requireNonNull(relief, "relief");
		this.pollMillis = pollMillis;
	}

	@Override
	protected MTSPacket nextPacketInternal() throws Exception {
		if (!pending.isEmpty()) {
			return pending.poll();
		}
		if (ended) {
			return null;
		}
		if (!onRelief) {
			if (source.awaitNext(pollMillis, TimeUnit.MILLISECONDS)) {
				MTSPacket packet = nextFromSource();
				if (packet == null) {
					ended = true;
					return null;
				}
				tables.accept(packet);
				return packet;
			}
			log.warn("Source stalled for {} ms: playing the relief", pollMillis);
			onRelief = true;
			startPass();
		}
		for (;;) {
			MTSPacket packet = relief.nextPacket();
			if (packet != null) {
				if (passStart) {
					packet.setSourceStart(true);
					passStart = false;
				}
				passPackets++;
				catchUp();
				return packet;
			}
			relief.reset();
			MTSPacket back = endOfPass();
			if (back != null || ended) {
				return back;
			}
			startPass();
		}
	}

	private void startPass() {
		passStart = true;
		passPackets = 0;
	}

	/** Reads what the source has ready, dropping it, until its next key frame. */
	private void catchUp() {
		try {
			while (keyFrame == null && !sourceEnded && source.awaitNext(0, TimeUnit.MILLISECONDS)) {
				takeFromSource();
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private void takeFromSource() {
		MTSPacket packet = nextFromSource();
		if (packet == null) {
			sourceEnded = true;
		} else if (KeyFrames.isKeyFrame(packet)) {
			keyFrame = packet;
		} else {
			tables.accept(packet);
		}
	}

	/**
	 * At the end of a relief pass: goes back to the source if it is ready, returning the first packet
	 * to send, or ends if it has ended; else returns null for another pass.
	 */
	private MTSPacket endOfPass() throws InterruptedException {
		catchUp();
		if (passPackets == 0) {
			// Nothing to play while waiting: wait for the source instead.
			while (keyFrame == null && !sourceEnded) {
				if (source.awaitNext(pollMillis, TimeUnit.MILLISECONDS)) {
					takeFromSource();
				}
			}
		}
		if (keyFrame == null && sourceEnded) {
			log.info("Source ended during the relief");
			ended = true;
			return null;
		}
		if (keyFrame == null || !(passPackets == 0 || source.isFull() || sourceEnded)) {
			return null;
		}
		log.info("Source caught up: back from the relief");
		onRelief = false;
		pending.addAll(tables.copies());
		pending.add(keyFrame);
		tables.accept(keyFrame);
		keyFrame = null;
		pending.peek().setSourceStart(true);
		return pending.poll();
	}

	private MTSPacket nextFromSource() {
		try {
			return source.nextPacket();
		} catch (Exception e) {
			log.error("Source failed: ending it", e);
			return null;
		}
	}

	/** Closes the source, without waiting long for a stalled read, and the relief. */
	@Override
	protected void closeInternal() throws Exception {
		try {
			source.close();
		} finally {
			relief.close();
		}
	}

	public static StrainReliefMTSSourceBuilder builder() {
		return new StrainReliefMTSSourceBuilder();
	}

	public static class StrainReliefMTSSourceBuilder {
		private MTSSource source;
		private ResettableMTSSource relief;
		private int queueSize = 20;
		private long pollMillis = 1000 / 30;

		private StrainReliefMTSSourceBuilder() {
		}

		/** The source that may stall. */
		public StrainReliefMTSSourceBuilder source(MTSSource source) {
			this.source = source;
			return this;
		}

		/** What to play while it is stalled. */
		public StrainReliefMTSSourceBuilder relief(ResettableMTSSource relief) {
			this.relief = relief;
			return this;
		}

		/** How many packets of the source to read ahead, and to have after its key frame before going back. Default 20. */
		public StrainReliefMTSSourceBuilder queueSize(int queueSize) {
			Preconditions.checkArgument(queueSize > 0, "queueSize must be positive");
			this.queueSize = queueSize;
			return this;
		}

		/** How long the source may go without a packet before the relief plays. Default 33 ms. */
		public StrainReliefMTSSourceBuilder pollMillis(long pollMillis) {
			Preconditions.checkArgument(pollMillis >= 0, "pollMillis must not be negative");
			this.pollMillis = pollMillis;
			return this;
		}

		public StrainReliefMTSSource build() {
			return new StrainReliefMTSSource(source, relief, queueSize, pollMillis);
		}
	}
}
