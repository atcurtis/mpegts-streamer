package org.taktik.mpegts.sources;

import java.io.IOException;
import java.nio.channels.ByteChannel;

import com.google.common.base.Preconditions;

public class ByteChannelMTSSource extends AbstractByteChannelMTSSource<ByteChannel> {

	private ByteChannelMTSSource(int bufferSize, ByteChannel byteChannel) throws IOException {
		super(bufferSize, byteChannel);
	}

	public static ByteChannelMTSSourceBuilder builder() {
		return new ByteChannelMTSSourceBuilder();
	}

	public static class ByteChannelMTSSourceBuilder
			implements MTSSourceBuilder<ByteChannelMTSSource, ByteChannelMTSSourceBuilder> {
		private ByteChannel byteChannel;
		private int bufferSize;

		private ByteChannelMTSSourceBuilder() {
			this
					.setBufferSize(65536);
		}

		public ByteChannelMTSSourceBuilder setByteChannel(ByteChannel byteChannel) {
			this.byteChannel = byteChannel;
			return this;
		}

		public ByteChannelMTSSourceBuilder setBufferSize(int bufferSize) {
			this.bufferSize = bufferSize;
			return this;
		}

		public ByteChannelMTSSource build() throws IOException {
			Preconditions.checkNotNull(byteChannel, "byteChannel cannot be null");
			return new ByteChannelMTSSource(bufferSize, byteChannel);
		}
	}
}
