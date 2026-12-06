package org.taktik.mpegts.sinks;

import java.time.Duration;

/**
 * One WebVTT cue. Its times are presentation times on the streamer's output clock: a cue at 12.5 s
 * shows with the video frame whose PTS is 12.5 s.
 */
public class VTTCue {
    private final Duration startOffset;
    private final Duration endOffset;
    private final String text;

    public VTTCue(Duration startOffset, Duration endOffset, String text) {
        this.startOffset = startOffset;
        this.endOffset = endOffset;
        this.text = text;
    }

    public Duration start() {
        return startOffset;
    }

    public Duration end() {
        return endOffset;
    }

    public String text() {
        return text;
    }

    @Override
    public String toString() {
        return String.format("%02d:%02d:%02d.%03d --> %02d:%02d:%02d.%03d%n%s%n",
                startOffset.toHours(), startOffset.toMinutesPart(), startOffset.toSecondsPart(), startOffset.toMillisPart(),
                endOffset.toHours(), endOffset.toMinutesPart(), endOffset.toSecondsPart(), endOffset.toMillisPart(),
                text);
    }
}
