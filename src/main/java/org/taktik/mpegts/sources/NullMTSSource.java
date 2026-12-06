package org.taktik.mpegts.sources;

import org.taktik.mpegts.MTSPacket;

public final class NullMTSSource implements MTSSource {

    public static final MTSSource INSTANCE = new NullMTSSource();

    private NullMTSSource() {
    }

    @Override
    public MTSPacket nextPacket() throws Exception {
        return null;
    }

    @Override
    public void close() throws Exception {
    }
}
