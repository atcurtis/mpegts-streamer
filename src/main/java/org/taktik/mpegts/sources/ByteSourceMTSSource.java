package org.taktik.mpegts.sources;

import java.io.InputStream;

import com.google.common.base.Preconditions;
import com.google.common.io.ByteSource;
import org.taktik.mpegts.Constants;
import org.taktik.mpegts.MTSPacket;

public class ByteSourceMTSSource extends AbstractBlockingMTSSource implements ResettableMTSSource {

	private ByteSource byteSource;

	private InputStream stream;
	private boolean endOfStream;


	private ByteSourceMTSSource(ByteSource byteSource) {
		this.byteSource = byteSource;
	}

	@Override
	public void reset() throws Exception {
		super.reset();
		closeInternal();
		stream = byteSource.openBufferedStream();
		endOfStream = false;
	}

	@Override
	protected MTSPacket nextPacketBlocking() throws Exception {
		if (endOfStream) {
			return null;
		}
		if (stream == null) {
			stream = byteSource.openBufferedStream();
		}

		byte[] barray = new byte[Constants.MPEGTS_PACKET_SIZE];
		if (stream.read(barray) != Constants.MPEGTS_PACKET_SIZE) {
			endOfStream = true;
			closeInternal();
			return MTSPacket.endOfSource();
		}

		// Parse the packet
		return MTSPacket.of(barray);
	}

	@Override
	protected void closeInternal() throws Exception {
		if (stream != null) {
			try (InputStream ignored = stream){
				//close
			}
			stream = null;
		}
	}

	public static ByteSourceMTSSourceBuilder builder() {
		return new ByteSourceMTSSourceBuilder();
	}

	public static class ByteSourceMTSSourceBuilder
			implements MTSSourceBuilder<ByteSourceMTSSource, ByteSourceMTSSourceBuilder> {
		private ByteSource byteSource;

		private ByteSourceMTSSourceBuilder() {
		}

		public ByteSourceMTSSource build() {
			Preconditions.checkNotNull(byteSource);
			return new ByteSourceMTSSource(byteSource);
		}

		public ByteSourceMTSSourceBuilder setByteSource(ByteSource byteSource) {
			this.byteSource = byteSource;
			return this;
		}
	}
}
