package org.taktik.mpegts.sources;

import com.google.common.collect.Queues;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.MTSMarkerPacket;
import org.taktik.mpegts.MTSPacket;

import java.util.Queue;

public class InterruptableMTSSource extends AbstractMTSSource {

    private static final Logger LOGGER = LoggerFactory.getLogger(InterruptableMTSSource.class);
    private final MTSSource source;
    private MTSPacket nextPacket;
    private MTSPacket nextSourcePacket;
    private MTSSource intermission;
    private MTSPacket nextIntermissionPacket;
    private final Queue<MTSSource> queue = Queues.newLinkedBlockingQueue();
    private boolean wantCancel;
    private boolean isCancelled;

    protected InterruptableMTSSource(MTSSource source) {
        this.source = source;
    }

    public void enqueueInterrupt(MTSSource source) {
        queue.add(source);
    }

    public boolean isInterrupted() {
        return intermission != null || !queue.isEmpty();
    }

    public void cancel() {
        wantCancel = true;
    }

    public boolean isCancelled() {
        return isCancelled;
    }

    @Override
    protected MTSPacket nextPacketInternal() throws Exception {
        if (nextPacket != null) {
            MTSPacket packet = nextPacket;
            nextPacket = null;
            return packet;
        }

        if (isCancelled) {
            return null;
        }

        if (intermission != null && nextIntermissionPacket == null) {
            nextIntermissionPacket = intermission.nextPacket();
            if (nextIntermissionPacket == null) {
                intermission.close();
                intermission = null;
                nextIntermissionPacket = MTSPacket.endOfSource();
            }
        }

        MTSPacket packet;

        if (nextIntermissionPacket != null) {
            packet = nextIntermissionPacket;
            nextIntermissionPacket = null;
        } else {
            packet = peekNextSourcePacket();
            nextSourcePacket = null;
        }

        if (MTSPacket.isEndOfSource(packet) || MTSPacket.hasRandomAccessIndicator(packet)) {

            if (intermission == null) {
                intermission = queue.poll();
                if (intermission != null && !MTSPacket.isEndOfSource(packet)) {
                    nextIntermissionPacket = MTSPacket.endOfSource();
                }
            }

            if (wantCancel) {
                if (intermission != null) {
                    intermission.close();
                    intermission = null;
                    wantCancel = false;
                } else {
                    isCancelled = true;
                }
                if (!MTSPacket.isEndOfSource(packet)) {
                    nextPacket = MTSPacket.endOfSource();
                }
            }
        }
        return packet;
    }

    public MTSPacket peekNextSourcePacket() throws Exception {
        if (nextSourcePacket == null) {
            nextSourcePacket = source.nextPacket();
        }
        return nextSourcePacket;
    }

    @Override
    protected void closeInternal() throws Exception {
        source.close();
        if (intermission != null) {
            intermission.close();
        }
        while (!queue.isEmpty()) {
            queue.poll().close();
        }
    }

    public static InterruptableMTSSourceBuilder builder() {
        return new InterruptableMTSSourceBuilder();
    }

    public static class InterruptableMTSSourceBuilder
            implements MTSSourceBuilder<InterruptableMTSSource, InterruptableMTSSourceBuilder> {
        private MTSSource source;

        public InterruptableMTSSourceBuilder source(MTSSource source) {
            this.source = source;
            return self();
        }

        @Override
        public InterruptableMTSSource build() throws Exception {
            return new InterruptableMTSSource(source);
        }
    }
}
