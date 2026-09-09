package org.taktik.mpegts;

public class ContinuityFixerImpl2 implements ContinuityFixer {

    private long initialPCR = Long.MIN_VALUE;
    private long initialNanos = Long.MIN_VALUE;
    private long lastEffectivePCR = Long.MIN_VALUE;
    private long lastPacketNanos = Long.MIN_VALUE;

    private boolean nextSource = true;

    @Override
    public void nextSource() {
        if (nextSource) {
            return;
        }
        nextSource = true;
    }

    @Override
    public void fixContinuity(MTSPacket tsPacket) {
        final long now = System.nanoTime();
    }
}
