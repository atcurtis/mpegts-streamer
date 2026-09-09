package org.taktik.mpegts.sources;

import java.io.IOException;
import java.io.InputStream;

import com.google.common.base.Preconditions;
import org.taktik.mpegts.Constants;
import org.taktik.mpegts.MTSPacket;

public class InputStreamMTSSource extends AbstractBlockingMTSSource {

	protected InputStream inputStream;

	protected InputStreamMTSSource(InputStream inputStream) throws IOException {
		this.inputStream = inputStream;
	}

	@Override
	protected MTSPacket nextPacketBlocking() throws IOException {
		if (inputStream == null) {
			return null;
		}
		byte[] barray = new byte[Constants.MPEGTS_PACKET_SIZE];
		if (inputStream.read(barray) != Constants.MPEGTS_PACKET_SIZE) {
			closeInternal();
			return MTSPacket.endOfSource();
		}

		// Parse the packet
		return MTSPacket.of(barray);
	}

	@Override
	protected void closeInternal() throws IOException {
		try (InputStream toClose = inputStream) {
			inputStream = null;
		}
	}

	public static InputStreamMTSSourceBuilder builder() {
		return new InputStreamMTSSourceBuilder();
	}

	public static class InputStreamMTSSourceBuilder {
		protected InputStream inputStream;

		protected InputStreamMTSSourceBuilder() {
		}

		public InputStreamMTSSourceBuilder setInputStream(InputStream inputStream) {
			this.inputStream = inputStream;
			return this;
		}

		public InputStreamMTSSource build() throws IOException {
			Preconditions.checkNotNull(inputStream, "InputStream cannot be null");
			return new InputStreamMTSSource(inputStream);
		}
	}
}
