package org.taktik.mpegts;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import com.google.common.base.Preconditions;
import com.google.common.collect.Maps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sources.MTSSource;

public class Streamer {
	static final Logger log = LoggerFactory.getLogger("streamer");

	private final MTSSource source;
	private final MTSSink sink;
	private final ContinuityFixer continuityFixer;

	private ArrayBlockingQueue<MTSPacket> buffer;
	private final int bufferSize;
	private boolean streamingShouldStop;

	private PATSection patSection;
	private TreeMap<Integer,PMTSection> pmtSection;

	private Thread bufferingThread;
	private Thread streamingThread;

	private final Semaphore bufferFull;

	private Streamer(MTSSource source, MTSSink sink, int bufferSize, ContinuityFixer continuityFixer) {
		this.source = source;
		this.sink = sink;
		this.bufferSize = bufferSize;
		this.continuityFixer = continuityFixer;
		bufferFull = new Semaphore(0);
	}

	public void stream() {
		buffer = new ArrayBlockingQueue<>(bufferSize);
		patSection = null;
		pmtSection = Maps.newTreeMap();
		streamingShouldStop = false;

		bufferingThread = Thread.ofVirtual().name("buffering").start(this::fillBuffer);
		//bufferingThread = Thread.startVirtualThread(this::fillBuffer);
		//bufferingThread = new Thread(this::fillBuffer, "buffering");
		//bufferingThread.start();
		streamingThread = Thread.ofVirtual().name("streaming").unstarted(this::internalStream);

		log.info("Waiting for buffers to fill");
        try {
            waitForBufferFull();
        } catch (InterruptedException e) {
            log.error("interrupted", e);
        }

        //streamingThread = new Thread(this::internalStream, "streaming");
		//streamingThread = Thread.startVirtualThread(this::internalStream);
		//streamingThread = Thread.ofVirtual().name("streaming").start(this::internalStream);
		streamingThread.start();
	}

	public void stop() {
		streamingShouldStop = true;
		buffer.clear();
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


	private void internalStream() {
		try {
			internalStream0();
		} catch (Exception ex) {
			log.error("internalStream interrupted", ex);
		} finally {
			log.info("internalStream ended");
		}
	}
	private void internalStream0() throws InterruptedException {
		boolean resetState = false;
		MTSPacket packet;
		long packetCount = 0;
		long pcrCount = 0;
		//long pcrPidPacketCount = 0;
		Long firstPcrValue = null;
		Long firstPcrTime = null;
		//Long firstPcrPacketCount = null;
		Long lastPcrValue = null;
		Long lastPcrTime = null;
		//Long lastPcrPacketCount = null;
		Long averageSleep = null;
		boolean isNextSource = true;
		while (!streamingShouldStop) {
			if (resetState) {
				pcrCount = 0;
				firstPcrValue = null;
				firstPcrTime = null;
				lastPcrValue = null;
				lastPcrTime = null;
				averageSleep = null;
				resetState = false;
			}

			// Initialize time to sleep
			long sleepNanos = 0;

			packet = buffer.poll(1, TimeUnit.SECONDS);

			if (packet == null) {
				continue;
			}
			if (packet instanceof EndOfStream) {
				log.info("EndOfStream");
				if (sink.canHandleMTSMarkerPackets()) {
                    try {
                        sink.send(packet);
                    } catch (Exception e) {
						log.error("Error", e);
                    }
                }
				break;
			}
			if (packet instanceof EndOfSource) {
				log.info("EndOfSource {}", isNextSource);
				if (!isNextSource) {
					continuityFixer.nextSource();
					isNextSource = true;
					if (sink.canHandleMTSMarkerPackets()) {
						try {
							sink.send(packet);
						} catch (Exception e) {
							log.error("Error", e);
						}
					}
				}
				continue;
			}

			int pid = packet.getPid();

			if (pid == 0 && packet.isPayloadUnitStartIndicator()) {
				ByteBuffer payload = packet.getPayload();
				payload.rewind();
				int pointer = payload.get() & 0xff;
				payload.position(payload.position() + pointer);
				patSection = PATSection.parse(payload);
				ArrayList<Integer> remove = new ArrayList<>();
				for (Integer pmtPid : pmtSection.keySet()) {
					if (patSection == null || !patSection.getPrograms().containsValue(pmtPid)) {
						remove.add(pmtPid);
					}
				}
				remove.forEach(pmtSection::remove);
			}

			if (pid != 0 && patSection!=null) {
				if (patSection.getPrograms().containsValue(pid)) {
					if (packet.isPayloadUnitStartIndicator()) {
						ByteBuffer payload = packet.getPayload();
						payload.rewind();
						int pointer = payload.get() & 0xff;
						payload.position(payload.position() + pointer);
						pmtSection.put(pid, PMTSection.parse(payload));
					}
				}
			}

			isNextSource = false;
			continuityFixer.fixContinuity(packet);

			// Check PID matches PCR PID
			if (true) {//mtsPacket.pid == pmt.getPcrPid()) {
				//pcrPidPacketCount++;

				if (averageSleep != null) {
					sleepNanos = averageSleep;
				} else {
//						if (pcrPidPacketCount < 2) {
//							if (pcrPidPacketCount % 10 == 0) {
//								sleepNanos = 15;
//							}
//						}
				}
			}

			if (!sink.hasRealTimePacing()) {
				// Check for PCR
				if (packet.getAdaptationField() != null) {
					if (packet.getAdaptationField().getPcr() != null) {
						if (packet.getPid() == getPCRPid()) {
							if (!packet.getAdaptationField().isDiscontinuityIndicator()) {
								// Get PCR and current nano time
								long pcrValue = packet.getAdaptationField().getPcr().getValue();
								long pcrTime = System.nanoTime();
								pcrCount++;

								// Compute sleepNanosOrig
								Long sleepNanosOrig = null;
								if (firstPcrValue == null || firstPcrTime == null) {
									firstPcrValue = pcrValue;
									firstPcrTime = pcrTime;
									//firstPcrPacketCount = pcrPidPacketCount;
								} else if (pcrValue > firstPcrValue) {
									sleepNanosOrig = ((pcrValue - firstPcrValue) / 27 * 1000) - (pcrTime - firstPcrTime);
								}

								// Compute sleepNanosPrevious
								Long sleepNanosPrevious = null;
								if (lastPcrValue != null && lastPcrTime != null) {
									if (pcrValue <= lastPcrValue) {
										System.err.println("PCR discontinuity ! " + packet.getPid());
										resetState = true;
									} else {
										sleepNanosPrevious = ((pcrValue - lastPcrValue) / 27 * 1000) - (pcrTime - lastPcrTime);
									}
								}
								log.atDebug().log("pcrValue={}, lastPcrValue={}, sleepNanosPrevious={}, sleepNanosOrig={}",
										pcrValue, lastPcrValue, sleepNanosPrevious, sleepNanosOrig);

								// Set sleep time based on PCR if possible
								if (sleepNanosPrevious != null) {
									// Safety : We should never have to wait more than 100ms
									if (sleepNanosPrevious > 100000000) {
										log.warn("PCR sleep ignored, too high !");
										resetState = true;
									} else {
										sleepNanos = sleepNanosPrevious;
//										averageSleep = sleepNanosPrevious / (pcrPidPacketCount - lastPcrPacketCount - 1);
									}
								}

								// Set lastPcrValue/lastPcrTime
								lastPcrValue = pcrValue;
								lastPcrTime = pcrTime + sleepNanos;
								//lastPcrPacketCount = pcrPidPacketCount;
							} else {
								log.warn("Skipped PCR - Discontinuity indicator");
							}
						} else {
							log.debug("Skipped PCR - PID does not match");
						}
					}
				}

				// Sleep if needed
				if (sleepNanos > 0) {
					long millis = sleepNanos / 1000000;
					int nanos = Math.toIntExact(sleepNanos % 1000000);
					log.trace("Sleeping {} millis, {} nanos", millis, nanos);
					//noinspection BusyWait
					Thread.sleep(millis, nanos);
				}
			}

			// Stream packet
			// System.out.println("Streaming packet #" + packetCount + ", PID=" + mtsPacket.getPid() + ", pcrCount=" + pcrCount + ", continuityCounter=" + mtsPacket.getContinuityCounter());

			try {
				sink.send(packet);
			} catch (Exception e) {
				log.error("Error sending packet to sink", e);
			}

			packetCount++;
		}
		log.info("Sent {} MPEG-TS packets", packetCount);
	}

	public void waitForBufferFull() throws InterruptedException {
		bufferFull.drainPermits();
		if (buffer.remainingCapacity() > 0) {
			bufferFull.acquire();
		}
	}

	private void fillBuffer() {
		try {
			MTSPacket packet;
			while (!streamingShouldStop && (packet = source.nextPacket()) != null) {
				boolean put = false;
				do {
					try {
						if (!buffer.offer(packet)) {
							bufferFull.release();
							buffer.put(packet);
						}
						put = true;
					} catch (InterruptedException ignored) {

					}
				} while (!put);
			}
		} catch (Exception e) {
			log.error("Error reading from source", e);
		} finally {
			for (;;) {
				try {
					buffer.put(EndOfStream.INSTANCE);
					break;
				} catch (InterruptedException ex) {
					log.warn("EndOfSource interrupted", ex);
				}
			}
		}
	}

	private int getPCRPid() {
		if ((!pmtSection.isEmpty())) {
			// TODO change this
			return pmtSection.values().iterator().next().getPcrPid();
		}
		return -1;
	}

	public static StreamerBuilder builder() {
		return new StreamerBuilder();
	}

	public static class StreamerBuilder {
		private MTSSink sink;
		private MTSSource source;
		private int bufferSize = 64;
		private ContinuityFixer continuityFixer = NopContinuityFixer.INSTANCE;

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

		public StreamerBuilder setContinuityFixer(ContinuityFixer continuityFixer) {
			this.continuityFixer = Objects.requireNonNull(continuityFixer);
			return this;
		}

		public Streamer build() {
			Preconditions.checkNotNull(sink);
			Preconditions.checkNotNull(source);
			return new Streamer(source, sink, bufferSize, continuityFixer);
		}
	}

	private static final class NopContinuityFixer implements ContinuityFixer {

		private static final ContinuityFixer INSTANCE = new NopContinuityFixer();

		@Override
		public void nextSource() {
		}

		@Override
		public void fixContinuity(MTSPacket tsPacket) {

		}
	}
}