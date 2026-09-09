package org.taktik.mpegts.sources;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.EndOfSource;
import org.taktik.mpegts.MTSMarkerPacket;
import org.taktik.mpegts.MTSPacket;

import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TransferQueue;

public class StrainReliefMTSSource extends AbstractMTSSource {

    private static final Logger LOG = LoggerFactory.getLogger(StrainReliefMTSSource.class);
    private final MTSSource source;
    private final TransferQueue<MTSPacket> sourceQueue;
    private final MTSSource reliefSource;
    private boolean isStrainRelief;
    private final long pollMillis;
    private final Semaphore sem;
    private final Thread worker;

    private StrainReliefMTSSource(MTSSource source, ResettableMTSSource reliefSource, int queueSize, long pollMillis) {
        this.sem = new Semaphore(queueSize);
        this.reliefSource = MTSSources.loop(reliefSource);
        this.sourceQueue = new LinkedTransferQueue<>();
        this.source = source;
        this.pollMillis = pollMillis;
        this.worker = Thread.ofVirtual().unstarted(this::workerTask);
    }

    private void workerTask() {
        try {
            for (; ; ) {
                MTSPacket packet = null;
                sem.acquire();
                try {
                    packet = source.nextPacket();
                    if (packet == null) {
                        packet = End.INSTANCE;
                        sourceQueue.transfer(End.INSTANCE);
                        break;
                    }
                } finally {
                    if (packet == null) {
                        sem.release();
                    }
                }
                sourceQueue.add(packet);
            }
        } catch (Exception ex) {
            LOG.error("Exception in source", ex);
        } finally {
            sourceQueue.add(End.INSTANCE);
        }
    }


    @Override
    protected MTSPacket nextPacketInternal() throws Exception {
        MTSPacket packet;

        if (!isStrainRelief) {
            packet = sourceQueue.poll(pollMillis, TimeUnit.MILLISECONDS);
            if (packet == null) {
                isStrainRelief = true;
                return MTSPacket.endOfSource();
            }
            sem.release();
        } else {
            packet = reliefSource.nextPacket();
            if (packet instanceof EndOfSource && sem.availablePermits() == 0) {
                // give quiche a chance
                isStrainRelief = false;
            }
        }

        return packet;
    }

    @Override
    protected void closeInternal() throws Exception {
        source.close();
        reliefSource.close();
        worker.join();
    }

    private static final class End implements MTSMarkerPacket {

        public static final MTSPacket INSTANCE = new End();

        private End() {
        }
    }

    public static StrainReliefMTSSourceBuilder builder() {
        return new StrainReliefMTSSourceBuilder();
    }

    public static class StrainReliefMTSSourceBuilder {

        private MTSSource source;
        private ResettableMTSSource relief;
        private int queueSize;
        private long pollMillis;

        private StrainReliefMTSSourceBuilder() {
            this
                    .queueSize(20)
                    .pollMillis(1000 / 30);
        }

        public StrainReliefMTSSourceBuilder source(MTSSource source) {
            this.source = source;
            return this;
        }

        public StrainReliefMTSSourceBuilder relief(ResettableMTSSource relief) {
            this.relief = relief;
            return this;
        }

        public StrainReliefMTSSourceBuilder queueSize(int queueSize) {
            this.queueSize = queueSize;
            return this;
        }

        public StrainReliefMTSSourceBuilder pollMillis(long pollMillis) {
            this.pollMillis = pollMillis;
            return this;
        }

        public StrainReliefMTSSource build() {
            return new StrainReliefMTSSource(source, relief, queueSize, pollMillis);
        }
    }
}
