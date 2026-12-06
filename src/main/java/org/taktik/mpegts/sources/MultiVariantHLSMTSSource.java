package org.taktik.mpegts.sources;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.google.common.base.Preconditions;
import org.taktik.mpegts.MTSPacket;

/**
 * Every variant of an on-demand HLS master playlist as one MPEG-TS stream, one programme per
 * variant: an {@link HLSMTSSource} per variant under a {@link ProgramMuxMTSSource}. The
 * <i>k</i>-th variant chosen (from 0) is programme <i>first</i>+<i>k</i>, {@code first} being 1
 * unless {@link Builder#firstProgramNumber(int)} says otherwise.
 */
public final class MultiVariantHLSMTSSource implements ResettableMTSSource {

	private final ResettableMTSSource mux;

	private MultiVariantHLSMTSSource(ResettableMTSSource mux) {
		this.mux = mux;
	}

	@Override
	public MTSPacket nextPacket() throws Exception {
		return mux.nextPacket();
	}

	@Override
	public void reset() throws Exception {
		mux.reset();
	}

	@Override
	public void close() throws Exception {
		mux.close();
	}

	public static Builder builder() {
		return new Builder();
	}

	public static final class Builder {
		private URI uri;
		private int[] variants;
		private int readAhead = 1;
		private int firstProgramNumber = 1;

		private Builder() {
		}

		/** A master playlist. */
		public Builder uri(URI uri) {
			this.uri = uri;
			return this;
		}

		/** The variants to carry, from 0 in playlist order, in the order given; default all of them. */
		public Builder variants(int... indexes) {
			Preconditions.checkArgument(indexes.length > 0, "no variants");
			this.variants = indexes.clone();
			return this;
		}

		/** Passed to each variant's {@link HLSMTSSource}; default 1. */
		public Builder readAhead(int segments) {
			Preconditions.checkArgument(segments >= 0, "readAhead must not be negative");
			this.readAhead = segments;
			return this;
		}

		/**
		 * The first variant's programme number, the next one's one more, and so on; default 1. Use it
		 * to match the programme numbers of another source the stream is spliced with.
		 */
		public Builder firstProgramNumber(int number) {
			ProgramMuxMTSSource.builder().firstProgramNumber(number);
			this.firstProgramNumber = number;
			return this;
		}

		/** Reads and checks every chosen variant's playlist; a media playlist is refused. */
		public MultiVariantHLSMTSSource build() throws IOException {
			Objects.requireNonNull(uri, "uri");
			int count = HLSPlaylists.variants(uri).size();
			int[] chosen = variants;
			if (chosen == null) {
				chosen = new int[count];
				for (int i = 0; i < count; i++) {
					chosen[i] = i;
				}
			}
			List<HLSMTSSource> sources = new ArrayList<>();
			try {
				ProgramMuxMTSSource.Builder mux = ProgramMuxMTSSource.builder().firstProgramNumber(firstProgramNumber);
				for (int index : chosen) {
					Preconditions.checkArgument(index >= 0 && index < count, "variant %s of %s", index, count);
					HLSMTSSource source = HLSMTSSource.builder().uri(uri).variant(index).readAhead(readAhead).build();
					sources.add(source);
					mux.addSource(source);
				}
				return new MultiVariantHLSMTSSource((ResettableMTSSource) mux.build());
			} catch (IOException | RuntimeException e) {
				sources.forEach(HLSMTSSource::close);
				throw e;
			}
		}
	}
}
