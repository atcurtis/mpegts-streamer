package org.taktik.mpegts.sources;

import com.google.common.base.Preconditions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.MTSPacketImpl;

import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

public class MTSBuffer implements MTSSource {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Object NULLREF = new Object();

    private final Logger log;
    protected final MTSSource source;
    private final LinkedTransferQueue<Object> queue;
    private final Thread thread;
    private final Semaphore limit;
    private final CountDownLatch running;
    private volatile boolean started;
    private volatile boolean shutdown;

    private MTSBuffer(MTSSource source, int limit) {
        this.source = Objects.requireNonNull(source);
        queue = new LinkedTransferQueue<>();
        thread = Thread.ofVirtual().name(getClass().getSimpleName(), SEQ.incrementAndGet()).unstarted(this::run);
        this.limit = new Semaphore(limit);
        running = new CountDownLatch(1);
        log = LoggerFactory.getLogger(thread.getName());
    }

    protected void doStart() {
        thread.start();
        started = true;
    }

    public MTSBuffer start() throws InterruptedException {
        doStart();
        running.await();
        return this;
    }

    public MTSBuffer awaitFilled() {
        if (!started) {
            throw new IllegalStateException();
        }
        while (limit.availablePermits() > 1) {
            Thread.yield();
        }
        return this;
    }

    @Override
    public MTSPacketImpl nextPacket() throws Exception {
        try {
            Object obj = null;
            if (shutdown) {
                obj = queue.poll();
            } else {
                if (!started) {
                    doStart();
                }
            }

            if (obj == null) {
                obj = queue.take();
            }
            if (obj == NULLREF) {
                limit.release();
                return null;
            }
            if (obj instanceof MTSPacketImpl packet) {
                limit.release();
                return packet;
            }
            if (obj instanceof Exception ex) {
                throw ex;
            }
            return null;
        } catch (Exception ex) {
            log.atWarn().setCause(ex).log("Source exception");
            throw ex;
        }
    }

    @Override
    public void close() throws Exception {
        shutdown = true;

        if (!started) {
            doStart();
        }

        thread.join();
    }

    private void run() {
        try {
            while (!shutdown) {
                Object packet = null;
                try {
                    limit.acquire();
                    try {
                        packet = source.nextPacket();
                        if (packet == null) {
                            packet = NULLREF;
                        }
                        queue.put(packet);
                        running.countDown();
                    } finally {
                        if (packet == null) {
                            limit.release();
                        }
                    }
                } catch (Exception ex) {
                    log.atTrace().setCause(ex).log("Caught exception from source");
                    queue.put(ex);
                }
            }
        } finally {
            try {
                running.countDown();
                source.close();
            } catch (Exception e) {
                log.atWarn().setCause(e).log("Failed to close source");
            }
        }
    }

    public static MTSBufferBuilder builder() {
        return new MTSBufferBuilder();
    }

    public final static class MTSBufferBuilder {
        private int limit = 1000;

        private MTSSource source;

        public MTSBufferBuilder limit(int limit) {
            Preconditions.checkArgument(limit > 0, "Limit must be greater than 0");
            this.limit = limit;
            return this;
        }

        public MTSBufferBuilder source(MTSSource source) {
            Preconditions.checkArgument(this.source == null, "must not set source more than once");
            this.source = source;
            return this;
        }

        public MTSBuffer build() {
            if (source instanceof ResettableMTSSource r) {
                return new Resettable(r, limit);
            }
            return new MTSBuffer(source, limit);
        }
    }

    private static class Resettable extends MTSBuffer implements ResettableMTSSource {

        private Resettable(ResettableMTSSource source, int limit) {
            super(source, limit);
        }

        @Override
        public void reset() throws Exception {
            ((ResettableMTSSource) source).reset();
        }
    }

}
