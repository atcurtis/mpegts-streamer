package org.taktik.mpegts;

public final class EndOfSource implements MTSMarkerPacket, MTSEndPacket {

    public static final MTSPacket INSTANCE = new EndOfSource();

    private EndOfSource() {
    }
}
