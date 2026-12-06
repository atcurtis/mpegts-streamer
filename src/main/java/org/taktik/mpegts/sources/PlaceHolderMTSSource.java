package org.taktik.mpegts.sources;

import org.taktik.mpegts.MTSPacket;

public class PlaceHolderMTSSource extends AbstractMTSSource {

    protected MTSSource source;

    public void setSource(MTSSource source) {
        this.source = source;
    }

    @Override
    protected MTSPacket nextPacketInternal() throws Exception {
        MTSSource source = this.source;
        return source != null ? source.nextPacket() : null;
    }

    @Override
    protected void closeInternal() throws Exception {
        if (source != null) {
            source.close();
            source = null;
        }
    }
}
