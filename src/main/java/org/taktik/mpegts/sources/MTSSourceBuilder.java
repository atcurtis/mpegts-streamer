package org.taktik.mpegts.sources;

public interface MTSSourceBuilder<A extends MTSSource, B extends MTSSourceBuilder<A, B>> {

    A build() throws Exception;

    default B self() {
        //noinspection unchecked
        return (B) this;
    }
}
