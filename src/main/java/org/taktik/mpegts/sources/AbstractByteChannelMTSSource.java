package org.taktik.mpegts.sources;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.Constants;
import org.taktik.mpegts.MTSPacket;

public abstract class AbstractByteChannelMTSSource<T extends ByteChannel> extends AbstractBlockingMTSSource {
	static final Logger log = LoggerFactory.getLogger("source");

	protected final int bufferSize;
	protected final ByteBuffer buffer;
	protected T byteChannel;
	private boolean endOfSource;
	private boolean endOfSourceSent;


	protected AbstractByteChannelMTSSource(int bufferSize, T byteChannel) throws IOException {
        this.bufferSize = Math.max(bufferSize, Constants.MPEGTS_PACKET_SIZE * 5);
        this.byteChannel = byteChannel;
		this.buffer = ByteBuffer.allocate(bufferSize).flip();
		fillBuffer();
	}

	public boolean isEndOfSource() {
		return endOfSource;
	}

	protected boolean fillBuffer() throws IOException {
		int rem = buffer.remaining();
		if (rem < Constants.MPEGTS_PACKET_SIZE || rem < buffer.capacity() / 2) {
			buffer.compact();
			return fillBuffer(buffer);
		}
		return true;
	}

	protected boolean fillBuffer(ByteBuffer buffer) throws IOException {
		endOfSource = byteChannel.read(buffer) < 0;
		buffer.flip();
		return buffer.remaining() >= Constants.MPEGTS_PACKET_SIZE;
	}

	protected boolean lastBuffer() {
		return buffer.capacity() > buffer.limit();
	}

	@Override
	protected MTSPacket nextPacketBlocking() throws IOException {
		MTSPacket packet = nextPacketBlocking0();
		if (packet == null && !endOfSourceSent) {
			endOfSourceSent = true;
			return MTSPacket.endOfSource();
		}
		endOfSourceSent &= packet == null;
		return packet;
	}

	protected MTSPacket nextPacketBlocking0() throws IOException {
		byte[] packetBuffer = null;
		while (true) {
			boolean foundFirstMarker = false;
			int skipped = 0;
			while (!foundFirstMarker) {
				if (!buffer.hasRemaining()) {
					if (lastBuffer()) {
						return null;
					}
					if (!fillBuffer()) {
						return null;
					}
				}
				if ((buffer.get() & 0xff) == Constants.TS_MARKER) {
					buffer.position(buffer.position() - 1);
					foundFirstMarker = true;
				} else {
					skipped++;
				}
			}
			if (skipped > 0) {
				log.info("Skipped {} bytes looking for TS marker", skipped);
			}
			if (buffer.remaining() >= Constants.MPEGTS_PACKET_SIZE) {
				if ((buffer.remaining() == Constants.MPEGTS_PACKET_SIZE) ||
						(buffer.get(buffer.position() + Constants.MPEGTS_PACKET_SIZE) & 0xff) == Constants.TS_MARKER) {
					if (packetBuffer == null) {
						packetBuffer = new byte[Constants.MPEGTS_PACKET_SIZE];
					}
					buffer.get(packetBuffer);
				} else {
					log.info("no second marker found");
					buffer.position(buffer.position() + 1);
				}
			} else if (!lastBuffer()) {
				log.info("NEW BUFFER");

				if (!fillBuffer(buffer)) {
					return null;
				}
				if (buffer.remaining() >= Constants.MPEGTS_PACKET_SIZE) {
					if ((buffer.remaining() == Constants.MPEGTS_PACKET_SIZE) ||
							(buffer.get(buffer.position() + Constants.MPEGTS_PACKET_SIZE) & 0xff) == Constants.TS_MARKER) {
						if (packetBuffer == null) {
							packetBuffer = new byte[Constants.MPEGTS_PACKET_SIZE];
						}
						buffer.get(packetBuffer);
					} else {
						log.info("no second marker found");
						buffer.position(buffer.position() + 1);
					}
				} else {
					return null;
				}
			} else {
				return null;
			}

			if (packetBuffer != null) {
				// Parse the packet
				try {
					return MTSPacket.of(packetBuffer);
				} catch (Exception e) {
					packetBuffer = null;
					log.warn("Error parsing packet", e);
				}
			}
		}
	}

	@Override
	protected void closeInternal() throws Exception {
		byteChannel.close();
	}
}
