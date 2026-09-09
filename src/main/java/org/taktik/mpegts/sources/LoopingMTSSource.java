package org.taktik.mpegts.sources;

import org.taktik.mpegts.MTSPacket;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

public class LoopingMTSSource extends AbstractMTSSource {
	private final ResettableMTSSource source;
	private final Integer maxLoops;
	private long currentLoop;
	private boolean wasNextSource;

	public LoopingMTSSource(ResettableMTSSource source, Integer maxLoops) {
		this.source = source;
		this.maxLoops = maxLoops;
		currentLoop = 1;
	}

	@Override
	protected MTSPacket nextPacketInternal() throws Exception {
		MTSPacket packet = source.nextPacket();
		if (packet == null) {
			currentLoop++;
			if (maxLoops == null || (currentLoop <= maxLoops)) {
				source.reset();
				if (wasNextSource) {
					packet = source.nextPacket();
				} else {
					packet = MTSPacket.endOfSource();
				}
			}
		} else {
			wasNextSource = MTSPacket.isEndOfSource(packet);
		}
		return packet;
	}

	@Override
	protected void closeInternal() throws Exception {
		source.close();
	}

	public static LoopingMTSSourceBuilder builder() {
		return new LoopingMTSSourceBuilder();
	}

	public static class LoopingMTSSourceBuilder
			implements MTSSourceBuilder<LoopingMTSSource, LoopingMTSSourceBuilder> {
		private ResettableMTSSource source;
		private Integer maxLoops;

		private LoopingMTSSourceBuilder(){}

		public LoopingMTSSource build() {
			checkNotNull(source);
			checkArgument(maxLoops == null || maxLoops > 0);
			return new LoopingMTSSource(source, maxLoops);
		}

		public LoopingMTSSourceBuilder setSource(ResettableMTSSource source) {
			this.source = source;
			return this;
		}

		public LoopingMTSSourceBuilder setMaxLoops(Integer maxLoops) {
			this.maxLoops = maxLoops;
			return this;
		}
	}
}
