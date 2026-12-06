package org.taktik.mpegts.sources;

import org.taktik.mpegts.ContinuityFixer;
import org.taktik.mpegts.MTSPacket;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

public class LoopingMTSSource extends AbstractMTSSource {
	private final ResettableMTSSource source;
	private final Integer maxLoops;
	private final ContinuityFixer continuityFixer;
	private long currentLoop;
	private boolean wasNextSource;

	protected LoopingMTSSource(ResettableMTSSource source, Integer maxLoops, ContinuityFixer continuityFixer) {
		this.source = source;
		this.maxLoops = maxLoops;
		this.continuityFixer = continuityFixer;
		currentLoop = 1;
	}

	@Override
	protected MTSPacket nextPacketInternal() throws Exception {
		for (;;) {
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
			if (continuityFixer != null && packet != null) {
				if (MTSPacket.isEndOfSource(packet)) {
					continuityFixer.nextSource();
					continue;
				}
				continuityFixer.fixContinuity(packet);
			}
			return packet;
		}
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
		private ContinuityFixer continuityFixer;

		private LoopingMTSSourceBuilder(){}

		public LoopingMTSSource build() {
			checkNotNull(source);
			checkArgument(maxLoops == null || maxLoops > 0);
			return new LoopingMTSSource(source, maxLoops, continuityFixer);
		}

		public LoopingMTSSourceBuilder setSource(ResettableMTSSource source) {
			this.source = source;
			return this;
		}

		public LoopingMTSSourceBuilder setMaxLoops(Integer maxLoops) {
			this.maxLoops = maxLoops;
			return this;
		}

		public LoopingMTSSourceBuilder continuityFixer(ContinuityFixer continuityFixer) {
			this.continuityFixer = continuityFixer;
			return this;
		}
	}
}
