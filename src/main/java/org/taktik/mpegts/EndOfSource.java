package org.taktik.mpegts;

public final class EndOfSource implements MTSMarkerPacket {

    public static final MTSPacket INSTANCE = new EndOfSource();

    private EndOfSource() {
    }
}
