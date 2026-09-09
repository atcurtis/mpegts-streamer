package org.taktik.mpegts;

public final class EndOfStream implements MTSMarkerPacket {

    public static final MTSPacket INSTANCE = new EndOfStream();

    private EndOfStream() {
    }
}
