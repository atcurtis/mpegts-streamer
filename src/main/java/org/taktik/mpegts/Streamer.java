package org.taktik.mpegts;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.common.base.Preconditions;
import com.google.common.collect.Maps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.sinks.Discontinuity;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sources.MTSSource;

public class Streamer {
	static final Logger log = LoggerFactory.getLogger("streamer");

	private static final long POLL_TIMEOUT_MILLIS = 1;
	/**
	 * At a new source, how long to wait at most for the buffer to fill, so the retimer can look far
	 * enough ahead to splice it on without a gap. The player is still playing out the previous
	 * source meanwhile.
	 */
	private static final long SPLICE_LOOK_AHEAD_WAIT_NANOS = 500_000_000L;

	private MTSSource source;
	private MTSSink sink;
	//private final List<ProgramChangeListener> programChangeListenerList;

	private ArrayBlockingQueue<MTSPacket> buffer;
	private int bufferSize;
	// Written and read across the caller, buffering and streaming threads.
	private volatile boolean endOfSourceReached;
	private volatile boolean streamingShouldStop;

	private PATSection patSection;
	private SectionAssembler sections = new SectionAssembler();
	private TreeMap<Integer,PMTSection> pmtSection;

	private final OutputClock clock;
	private final long discontinuityThresholdTicks;
	private final long maxTimestampLeadTicks;
	private Retimer retimer;
	private final boolean trimAudioAtSplices;
	private SpliceAudioTrimmer trimmer;
	/** Source-start packets in the buffer: a splice is coming, and the trimmer may look for it. */
	private final AtomicInteger queuedSourceStarts = new AtomicInteger();
	private volatile long startNanos;
	private volatile boolean started;

	private Thread bufferingThread;
	private Thread streamingThread;

	private Streamer(MTSSource source, MTSSink sink, int bufferSize, OutputClock clock, Duration discontinuityThreshold,
			Duration maxTimestampLead, boolean trimAudioAtSplices) {
		this.trimAudioAtSplices = trimAudioAtSplices;
		this.source = source;
		this.sink = sink;
		this.bufferSize = bufferSize;
		this.clock = clock;
		this.discontinuityThresholdTicks = discontinuityThreshold.toNanos() * 27 / 1000;
		this.maxTimestampLeadTicks = maxTimestampLead.toNanos() * 27 / 1000;
	}

	public void stream() {
		buffer = new ArrayBlockingQueue<>(bufferSize);
		patSection = null;
		sections = new SectionAssembler();
		pmtSection = Maps.newTreeMap();
		endOfSourceReached = false;
		streamingShouldStop = false;
		retimer = new Retimer(discontinuityThresholdTicks, maxTimestampLeadTicks, bufferSize);
		trimmer = trimAudioAtSplices ? new SpliceAudioTrimmer() : null;
		queuedSourceStarts.set(0);
		startNanos = clock.nanoTime();
		Instant outputTimeZero = Instant.now();
		started = true;
		sink.start(outputTimeZero);
		log.info("PreBuffering {} packets", bufferSize);
		try {
			preBuffer();
		} catch (Exception e) {
			throw new IllegalStateException("Error while bufering", e);
		}
		log.info("Done PreBuffering");

		bufferingThread = Thread.ofVirtual().name("buffering").start(this::fillBuffer);
		//bufferingThread = Thread.startVirtualThread(this::fillBuffer);
		//bufferingThread = new Thread(this::fillBuffer, "buffering");
		//bufferingThread.start();

		//streamingThread = new Thread(this::internalStream, "streaming");
		//streamingThread = Thread.startVirtualThread(this::internalStream);
		streamingThread = Thread.ofVirtual().name("streaming").start(this::internalStream);
		//streamingThread.start();
	}

	public void stop() {
		streamingShouldStop = true;
		buffer.clear();
		// Wake the streaming thread if it is waiting for a packet's send time.
		streamingThread.interrupt();
		try {
			bufferingThread.join();
			streamingThread.join();
		} catch (InterruptedException e) {
			log.error("stop exception", e);
		}
		buffer = null;
		bufferingThread = streamingThread = null;
	}

	public void join() throws InterruptedException {
		streamingThread.join();
	}


	/** The output clock now: the time since {@link #stream()} was called, or zero before that. */
	public Duration getOutputTime() {
		if (!started) {
			return Duration.ZERO;
		}
		return Duration.ofNanos(clock.nanoTime() - startNanos);
	}

	private void internalStream() {
		long packetCount = 0;
		long anchorsSeen = 0;
		while (!streamingShouldStop) {
			MTSPacket packet;
			// Wait briefly rather than spin when the buffer is empty.
			try {
				packet = buffer.poll(POLL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
			} catch (InterruptedException e) {
				// Loop round to re-check streamingShouldStop.
				continue;
			}

			if (packet == null) {
				if (endOfSourceReached) {
					packet = buffer.poll();
					if (packet == null) {
						break;
					}
				} else {
					continue;
				}
			}

			if (packet.isSourceStart()) {
				queuedSourceStarts.decrementAndGet();
				awaitLookAhead();
			}

			readProgramTables(packet);

			if (trimmer != null && trimmer.drop(packet, queuedSourceStarts.get() > 0, buffer)) {
				continue;
			}

			for (Retimer.Scheduled scheduled : retimer.process(packet, ticksNow(), buffer)) {
				if (scheduled.sendAtTicks() != Retimer.NO_WAIT) {
					sleepUntil(scheduled.sendAtTicks());
				}
				if (streamingShouldStop) {
					break;
				}
				if (retimer.anchorCount() != anchorsSeen) {
					// The clocks were anchored: the first time, or again after a discontinuity.
					anchorsSeen = retimer.anchorCount();
					Long gap = retimer.lastAnchorGapTicks();
					try {
						sink.discontinuity(gap == null ? Discontinuity.BREAK : new Discontinuity(Duration.ofNanos(gap * 1000 / 27)));
					} catch (RuntimeException e) {
						log.error("Error notifying sink of a discontinuity", e);
					}
				}
				try {
					sink.send(scheduled.packet());
				} catch (Exception e) {
					log.error("Error sending packet to sink", e);
				}
				packetCount++;
			}
		}
		retimer.discardHeld();
		log.info("Sent {} MPEG-TS packets", packetCount);
	}

	/**
	 * Parses the PAT and PMTs, put together from however many packets they span, and keeps the
	 * retimer's program map in step with them.
	 */
	private void readProgramTables(MTSPacket packet) {
		int pid = packet.getPid();
		if (pid != 0 && (patSection == null || !patSection.containsProgram(pid))) {
			return;
		}
		for (SectionAssembler.Section section : sections.accept(packet)) {
			int tableId = section.data().get(0) & 0xff;
			try {
				if (pid == 0 && tableId == 0x00) {
					PATSection pat = PATSection.parsePAT(section.data().duplicate());
					patSection = pat;
					pmtSection.keySet().removeIf(pmtPid -> !pat.containsProgram(pmtPid));
					sections.retain(p -> p == 0 || pat.containsProgram(p));
					retimer.retainPrograms(pat.getProgramPids());
					if (trimmer != null) {
						trimmer.retainPrograms(pat.getProgramPids());
					}
					notifyPatSection(packet, pat);
				} else if (pid != 0 && tableId == PMTSection.TABLE_ID) {
					PMTSection pmt = PMTSection.parse(section.data().duplicate());
					pmtSection.put(pid, pmt);
					PMTSection.PMTStream[] streams = pmt.getStreams();
					int[] esPids = new int[streams.length];
					for (int i = 0; i < streams.length; i++) {
						esPids[i] = streams[i].getPid();
					}
					retimer.updateProgram(pid, pmt.getPcrPid(), esPids);
					if (trimmer != null) {
						trimmer.updateProgram(pid, pmt);
					}
					notifyPmtSection(packet, pmt);
				}
			} catch (RuntimeException e) {
				log.warn("Ignoring malformed PSI section on PID {}; keeping the previous tables", pid, e);
			}
		}
	}

	/** Waits, briefly, until the buffer is full or the source has ended. Real time: this waits for the buffering thread. */
	private void awaitLookAhead() {
		long deadline = System.nanoTime() + SPLICE_LOOK_AHEAD_WAIT_NANOS;
		while (!streamingShouldStop && !endOfSourceReached && buffer.remainingCapacity() > 0
				&& System.nanoTime() < deadline) {
			try {
				Thread.sleep(1);
			} catch (InterruptedException e) {
				// Loop round to re-check streamingShouldStop.
			}
		}
	}

	/** The output clock: 27 MHz ticks since {@link #stream()} was called. */
	private long ticksNow() {
		return (clock.nanoTime() - startNanos) * 27 / 1000;
	}

	private void sleepUntil(long ticks) {
		long remaining;
		while (!streamingShouldStop && (remaining = ticks - ticksNow()) > 0) {
			try {
				clock.sleepNanos((remaining * 1000 + 26) / 27);
			} catch (InterruptedException e) {
				if (!streamingShouldStop) {
					log.warn("Streaming sleep interrupted!");
				}
			}
		}
	}

	protected void notifyPmtSection(MTSPacket packet, PMTSection pmtSection) {
		sink.notifyPmtSection(packet, pmtSection);
	}

	protected void notifyPatSection(MTSPacket packet, PATSection patSection) {
		sink.notifyPatSection(packet, patSection);
	}

	//private void notifyProgramChangeListener(PATSection patSection, TreeMap<Integer, PMTSection> pmtSection) {
	//	if (!programChangeListenerList.isEmpty()) {
	//		for (ProgramChangeListener listener : programChangeListenerList) {
	//			listener.notify(patSection, pmtSection);
	//		}
	//	}
	//}

	private void preBuffer() throws Exception {
		MTSPacket packet;
		int packetNumber = 0;
		while ((packetNumber < bufferSize) && (packet = source.nextPacket()) != null) {
			if (packet.isSourceStart()) {
				queuedSourceStarts.incrementAndGet();
			}
			buffer.add(packet);
			packetNumber++;
		}
	}

	private void fillBuffer() {
		try {
			MTSPacket packet;
			while (!streamingShouldStop && (packet = source.nextPacket()) != null) {
				if (packet.isSourceStart()) {
					queuedSourceStarts.incrementAndGet(); // before it can be taken
				}
				boolean put = false;
				while (!put) {
					try {
						buffer.put(packet);
						put = true;
					} catch (InterruptedException ignored) {

					}
				}
			}
		} catch (Exception e) {
			log.error("Error reading from source", e);
		} finally {
			endOfSourceReached = true;
		}
	}

	public static StreamerBuilder builder() {
		return new StreamerBuilder();
	}

	public static class StreamerBuilder {
		private MTSSink sink;
		private MTSSource source;
		private int bufferSize;
		private OutputClock clock = OutputClock.system();
		private Duration discontinuityThreshold = Duration.ofSeconds(1);
		private Duration maxTimestampLead = Duration.ofSeconds(10);
		private boolean trimAudioAtSplices;

		public StreamerBuilder() {
			setBufferSize(1000);
		}

		public StreamerBuilder setSink(MTSSink sink) {
			this.sink = sink;
			return this;
		}

		public StreamerBuilder setSource(MTSSource source) {
			this.source = source;
			return this;
		}

		public StreamerBuilder setBufferSize(int bufferSize) {
			this.bufferSize = bufferSize;
			return this;
		}

		/**
		 * Sets how far a source's PCR may jump forward, or how far the output may fall behind
		 * real time, before the output timebase is re-anchored. Shorter jumps are treated as
		 * missing packets and waited out. Defaults to 1 second.
		 */
		public StreamerBuilder setDiscontinuityThreshold(Duration discontinuityThreshold) {
			Preconditions.checkArgument(discontinuityThreshold != null && !discontinuityThreshold.isNegative(),
					"discontinuity threshold must not be negative");
			this.discontinuityThreshold = discontinuityThreshold;
			return this;
		}

		/**
		 * Sets how far ahead of its PCR a PTS or DTS may be and still be trusted when choosing
		 * where to re-anchor after a splice. Timestamps further ahead are treated as corrupt, so
		 * one bad value cannot delay the output. Defaults to 10 seconds.
		 */
		public StreamerBuilder setMaxTimestampLead(Duration maxTimestampLead) {
			Preconditions.checkArgument(maxTimestampLead != null && !maxTimestampLead.isNegative(),
					"max timestamp lead must not be negative");
			this.maxTimestampLead = maxTimestampLead;
			return this;
		}

		/**
		 * Drops the audio that runs on past a source's last video frame, just before the next source
		 * starts, so the next source's video follows straight on from the last frame instead of
		 * after a freeze as long as the overrun. Up to that much audio (usually silence or encoder
		 * padding) is lost at each splice. The audio PES that straddles the last frame's end is kept.
		 * Defaults to false.
		 */
		public StreamerBuilder setTrimAudioAtSplices(boolean trimAudioAtSplices) {
			this.trimAudioAtSplices = trimAudioAtSplices;
			return this;
		}

		/** Replaces the clock, for tests. */
		StreamerBuilder setClock(OutputClock clock) {
			this.clock = Preconditions.checkNotNull(clock);
			return this;
		}

		public Streamer build() {
			Preconditions.checkNotNull(sink);
			Preconditions.checkNotNull(source);
			return new Streamer(source, sink, bufferSize, clock, discontinuityThreshold, maxTimestampLead,
					trimAudioAtSplices);
		}
	}
}