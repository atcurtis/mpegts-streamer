package org.taktik.mpegts;

import java.nio.ByteBuffer;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.google.common.base.Preconditions;
import com.google.common.collect.Maps;
import org.jcodec.containers.mps.psi.PMTSection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.sinks.MTSSink;
import org.taktik.mpegts.sources.MTSSource;

public class Streamer {
	static final Logger log = LoggerFactory.getLogger("streamer");

	private static final long POLL_TIMEOUT_MILLIS = 1;

	private MTSSource source;
	private MTSSink sink;
	//private final List<ProgramChangeListener> programChangeListenerList;

	private ArrayBlockingQueue<MTSPacket> buffer;
	private int bufferSize;
	// Written and read across the caller, buffering and streaming threads.
	private volatile boolean endOfSourceReached;
	private volatile boolean streamingShouldStop;

	private PATSection patSection;
	private TreeMap<Integer,PMTSection> pmtSection;

	private Thread bufferingThread;
	private Thread streamingThread;

	private Streamer(MTSSource source, MTSSink sink, int bufferSize) {
		this.source = source;
		this.sink = sink;
		this.bufferSize = bufferSize;
	}

	public void stream() {
		buffer = new ArrayBlockingQueue<>(bufferSize);
		patSection = null;
		pmtSection = Maps.newTreeMap();
		endOfSourceReached = false;
		streamingShouldStop = false;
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

			int pid = packet.getPid();
			boolean changed = false;

			if (pid == 0 && packet.isPayloadUnitStartIndicator()) {
				ByteBuffer payload = packet.getPayload();
				payload.rewind();
				int pointer = payload.get() & 0xff;
				payload.position(payload.position() + pointer);
				patSection = PATSection.parsePAT(payload);
				for (Integer pmtPid : pmtSection.keySet()) {
					if (patSection != null && pmtPid != null && !patSection.containsProgram(pmtPid)) {
						pmtSection.remove(pmtPid);
			//			changed = true;
					}
				}
				notifyPatSection(packet, patSection);
			}

			if (pid != 0 && patSection!=null) {
				PROGSection prog;
				if ((prog = patSection.getProgramByPID(pid)) != null) {
					if (packet.isPayloadUnitStartIndicator()) {
						ByteBuffer payload = packet.getPayload();
						payload.rewind();
						int pointer = payload.get() & 0xff;
						payload.position(payload.position() + pointer);
						PMTSection pmt = PMTSection.parsePMT(payload);
						pmtSection.put(pid, pmt);
			//			changed = true;
						notifyPmtSection(packet, pmt);
					}
				}
			}

			//if (changed) {
			//	notifyProgramChangeListener(patSection, pmtSection);
			//}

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
								sleepNanosOrig = (((pcrValue - firstPcrValue) * 1000) / 27) - (pcrTime - firstPcrTime);
							}

							// Compute sleepNanosPrevious
							Long sleepNanosPrevious = null;
							if (lastPcrValue != null && lastPcrTime != null) {
								if (pcrValue <= lastPcrValue) {
									log.warn("PCR discontinuity ! {}", packet.getPid());
									resetState = true;
								} else {
									sleepNanosPrevious = (((pcrValue - lastPcrValue) * 1000) / 27) - (pcrTime - lastPcrTime);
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
				log.atTrace().setMessage("Sleeping {} millis, {} nanos")
						.addArgument(sleepNanos / 1000000)
						.addArgument(sleepNanos % 1000000)
						.log();
				try {
					Thread.sleep(sleepNanos / 1000000, (int) (sleepNanos % 1000000));
				} catch (InterruptedException e) {
					log.warn("Streaming sleep interrupted!");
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
			buffer.add(packet);
			packetNumber++;
		}
	}

	private void fillBuffer() {
		try {
			MTSPacket packet;
			while (!streamingShouldStop && (packet = source.nextPacket()) != null) {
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
		private int bufferSize;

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

		public Streamer build() {
			Preconditions.checkNotNull(sink);
			Preconditions.checkNotNull(source);
			return new Streamer(source, sink, bufferSize);
		}
	}
}