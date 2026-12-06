package org.taktik.mpegts.sinks;

import java.time.Duration;

public class VTTCue {
    private final Duration startOffset;
    private final Duration endOffset;
    private final String text;

    public VTTCue(Duration startOffset, Duration endOffset, String text) {
        this.startOffset = startOffset;
        this.endOffset = endOffset;
        this.text = text;
    }

    @Override
    public String toString() {
        return String.format("%02d:%02d:%02d.%03d --> %02d:%02d:%02d.%03d%n%s%n",
                startOffset.toHours(), startOffset.toMinutesPart(), startOffset.toSecondsPart(), startOffset.toMillisPart(),
                endOffset.toHours(), endOffset.toMinutesPart(), endOffset.toSecondsPart(), endOffset.toMillisPart(),
                text);
    }
}
