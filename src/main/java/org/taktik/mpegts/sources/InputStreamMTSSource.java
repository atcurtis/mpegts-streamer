package org.taktik.mpegts.sources;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import com.google.common.base.Preconditions;
import org.taktik.mpegts.Constants;
import org.taktik.mpegts.MTSPacket;

public class InputStreamMTSSource extends AbstractBlockingMTSSource {

	protected Supplier<CompletableFuture<InputStream>> inputStream;

	protected InputStreamMTSSource(Supplier<CompletableFuture<InputStream>> inputStream) {
		this.inputStream = Objects.requireNonNull(inputStream);
	}

	@Override
	protected MTSPacket nextPacketBlocking() throws IOException {
		if (inputStream == null) {
			return null;
		}
		byte[] barray = new byte[Constants.MPEGTS_PACKET_SIZE];
		if (inputStream.get().join().read(barray) != Constants.MPEGTS_PACKET_SIZE) {
			closeInternal();
			return MTSPacket.endOfSource();
		}

		// Parse the packet
		return MTSPacket.of(barray);
	}

	@Override
	protected void closeInternal() throws IOException {
		if (!inputStream.get().cancel(false)) {
			try (InputStream _ = inputStream.get().join()) {
				inputStream = null;
			}
		}
	}

	public static InputStreamMTSSourceBuilder builder() {
		return new InputStreamMTSSourceBuilder();
	}

	public static class InputStreamMTSSourceBuilder {
		protected Supplier<CompletableFuture<InputStream>> inputStream;

		protected InputStreamMTSSourceBuilder() {
		}

		public InputStreamMTSSourceBuilder setInputStream(InputStream inputStream) {
			this.inputStream = () -> CompletableFuture.completedFuture(inputStream);
			return this;
		}

		public InputStreamMTSSourceBuilder setInputStream(Supplier<InputStream> inputStream) {
			this.inputStream = () -> CompletableFuture.completedFuture(inputStream.get());
			return this;
		}

		public InputStreamMTSSourceBuilder setInputStreamSupplier(Supplier<CompletableFuture<InputStream>> inputStream) {
			this.inputStream = inputStream;
			return this;
		}

		public InputStreamMTSSource build() throws IOException {
			Preconditions.checkNotNull(inputStream, "InputStream cannot be null");
			return new InputStreamMTSSource(inputStream);
		}
	}
}
