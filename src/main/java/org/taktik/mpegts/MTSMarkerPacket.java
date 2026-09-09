package org.taktik.mpegts;

import java.nio.ByteBuffer;

public interface MTSMarkerPacket extends MTSPacket {

    @Override
    default ByteBuffer getBuffer() {
        throw new UnsupportedOperationException();
    }

    @Override
    default boolean isAdaptationFieldExist() {
        return false;
    }

    @Override
    default ByteBuffer getPayload() {
        throw new UnsupportedOperationException();
    }

    @Override
    default AdaptationField getAdaptationField() {
        throw new UnsupportedOperationException();
    }

    @Override
    default int getPid() {
        return 0;
    }

    @Override
    default boolean isPayloadUnitStartIndicator() {
        return false;
    }

    @Override
    default boolean isContainsPayload() {
        return false;
    }

    @Override
    default int getContinuityCounter() {
        return 0;
    }

    @Override
    default void setContinuityCounter(int i) {

    }

}
