package org.taktik.mpegts;

import java.nio.ByteBuffer;
import java.util.Objects;

public interface MTSPacket {

    static MTSPacket endOfSource() {
        return EndOfSource.INSTANCE;
    }

    static MTSPacket of(byte[] array) {
        return of(ByteBuffer.wrap(array));
    }

    static MTSPacket of(ByteBuffer packetBuffer) {
        return new MTSPacketImpl(Objects.requireNonNull(packetBuffer));
    }

    static boolean isEndOfSource(MTSPacket packet) {
        return packet instanceof EndOfSource;
    }

    static boolean hasRandomAccessIndicator(MTSPacket packet) {
        MTSPacket.AdaptationField adapt;
        return packet != null && packet.isAdaptationFieldExist()
                && (adapt = packet.getAdaptationField()) != null && adapt.isRandomAccessIndicator();
    }

    ByteBuffer getBuffer();

    boolean isAdaptationFieldExist();

    ByteBuffer getPayload();

    AdaptationField getAdaptationField();

    int getPid();

    boolean isPayloadUnitStartIndicator();

    boolean isContainsPayload();

    int getContinuityCounter();

    void setContinuityCounter(int i);


    interface AdaptationField {

        boolean isPcrFlag();

        PCR getPcr();

        boolean isDiscontinuityIndicator();

        boolean isRandomAccessIndicator();

        interface PCR {
            long getValue();

            void setValue(long newPcr);
        }
    }
}
