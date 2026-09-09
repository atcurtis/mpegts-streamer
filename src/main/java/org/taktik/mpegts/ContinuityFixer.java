package org.taktik.mpegts;

public interface ContinuityFixer {
    void nextSource();

    void fixContinuity(MTSPacket tsPacket);
}
