package org.taktik.mpegts.sources;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.MTSPacket;

/**
 * Plays a source that other sources can interrupt: for example a channel's schedule, broken into by
 * an announcement.
 *
 * <p>An interrupt queued with {@link #enqueueInterrupt} starts at the source's next key frame: the
 * next packet with the payload start, random access and PCR flags all set. Queued interrupts play
 * one after another, then the source carries on from that key frame. Before it does, its latest
 * PAT and PMTs are sent again, so that whatever is downstream knows its PIDs straight away. An
 * interrupt queued once the source has ended still plays.
 *
 * <p>The first packet of each interrupt, and the first packet sent when the source carries on, are
 * marked {@link MTSPacket#isSourceStart() source starts}, so that the {@code Streamer} splices there.
 *
 * <p>{@link #cancel()} stops what is playing at its next key frame: an interrupt, after which the
 * source carries on, or else the source itself, which then ends.
 *
 * <p>{@code enqueueInterrupt} and {@code cancel} may be called from any thread; reading and
 * closing must stay on one.
 */
public class InterruptableMTSSource extends AbstractMTSSource {

	private static final Logger log = LoggerFactory.getLogger(InterruptableMTSSource.class);

	private final MTSSource source;
	private final Queue<MTSSource> queue = new ConcurrentLinkedQueue<>();
	private final ProgramTables tables = new ProgramTables();
	/** Packets to send before reading on. */
	private final Deque<MTSPacket> pending = new ArrayDeque<>();

	/** The interrupt playing now, if any. */
	private volatile MTSSource intermission;
	/** The source's key frame that an interrupt broke in before; null if the source had ended. */
	private MTSPacket held;
	private boolean sourceEnded;
	private volatile boolean wantCancel;
	private volatile boolean cancelled;

	protected InterruptableMTSSource(MTSSource source) {
		this.source = Objects.requireNonNull(source, "source");
	}

	public MTSSource getSource() {
		return source;
	}

	/** Plays {@code interrupt} from the source's next key frame, after any already queued. */
	public void enqueueInterrupt(MTSSource interrupt) {
		queue.add(Objects.requireNonNull(interrupt, "interrupt"));
	}

	/** An interrupt is playing or queued. */
	public boolean isInterrupted() {
		return intermission != null || !queue.isEmpty();
	}

	/** Stops what is playing at its next key frame: see the class description. */
	public void cancel() {
		wantCancel = true;
	}

	/** The source was cancelled, so it has ended. */
	public boolean isCancelled() {
		return cancelled;
	}

	@Override
	protected MTSPacket nextPacketInternal() throws Exception {
		if (!pending.isEmpty()) {
			return pending.poll();
		}
		if (cancelled) {
			return null;
		}
		if (intermission != null) {
			MTSPacket packet = intermission.nextPacket();
			if (packet != null && !(wantCancel && KeyFrames.isKeyFrame(packet))) {
				return packet;
			}
			if (wantCancel) {
				// Cancelled, or it ended by itself before a key frame came: either way the cancel is spent.
				wantCancel = false;
				log.info("Interrupt cancelled");
			}
			closeQuietly(intermission);
			intermission = null;
			MTSPacket next = startInterrupt();
			return next != null ? next : resume();
		}
		if (sourceEnded) {
			return startInterrupt();
		}
		MTSPacket packet = source.nextPacket();
		if (packet == null) {
			sourceEnded = true;
			return startInterrupt();
		}
		if (KeyFrames.isKeyFrame(packet)) {
			if (wantCancel) {
				wantCancel = false;
				cancelled = true;
				log.info("Cancelled");
				return null;
			}
			if (!queue.isEmpty()) {
				MTSPacket first = startInterrupt();
				if (first != null) {
					held = packet;
					return first;
				}
			}
		}
		tables.accept(packet);
		return packet;
	}

	/** Starts the next queued interrupt that has packets; returns its first, or null if none does. */
	private MTSPacket startInterrupt() {
		MTSSource next;
		while ((next = queue.poll()) != null) {
			try {
				MTSPacket first = next.nextPacket();
				if (first != null) {
					intermission = next;
					first.setSourceStart(true);
					log.info("Interrupt started");
					return first;
				}
			} catch (Exception e) {
				log.error("Interrupt failed to start", e);
			}
			closeQuietly(next);
		}
		return null;
	}

	/** Carries on with the source after an interrupt: its tables again, then the key frame. */
	private MTSPacket resume() {
		if (held == null) {
			return null; // the source had ended
		}
		pending.addAll(tables.copies());
		pending.add(held);
		held = null;
		pending.peek().setSourceStart(true);
		log.info("Interrupt ended");
		return pending.poll();
	}

	private static void closeQuietly(MTSSource source) {
		try {
			source.close();
		} catch (Exception e) {
			log.warn("Error closing a source", e);
		}
	}

	@Override
	protected void closeInternal() throws Exception {
		try {
			source.close();
		} finally {
			MTSSource playing = intermission;
			intermission = null;
			if (playing != null) {
				closeQuietly(playing);
			}
			MTSSource queued;
			while ((queued = queue.poll()) != null) {
				closeQuietly(queued);
			}
		}
	}

	public static InterruptableMTSSourceBuilder builder() {
		return new InterruptableMTSSourceBuilder();
	}

	public static class InterruptableMTSSourceBuilder {
		private MTSSource source;

		private InterruptableMTSSourceBuilder() {
		}

		public InterruptableMTSSourceBuilder source(MTSSource source) {
			this.source = source;
			return this;
		}

		public InterruptableMTSSource build() {
			return new InterruptableMTSSource(source);
		}
	}
}
