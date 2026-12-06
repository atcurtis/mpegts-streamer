package org.taktik.mpegts.sinks;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.taktik.mpegts.MTSPacket;
import org.xiphis.ffmpeg.LogCallbackToSlf4j;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.function.Supplier;

public class PCRDebugTransportFilter implements MTSSink, LogCallbackToSlf4j.EventListener {
    private static final Logger log = LoggerFactory.getLogger(PCRDebugTransportFilter.class);

    private final MTSSink sink;
    private Duration lastDuration;
    private Duration firstDuration;
    private Duration firstLatency;
    private Duration secondLatency;
    private Duration thirdLatency;

    public static PCRDebugTransportFilter wrap(MTSSink sink) {
        return new PCRDebugTransportFilter(Objects.requireNonNull(sink));
    }

    protected PCRDebugTransportFilter(MTSSink sink) {
        this.sink = sink;
        LogCallbackToSlf4j.getInstance().addListener(this);
    }

    @Override
    public boolean hasRealTimePacing() {
        return sink.hasRealTimePacing();
    }

    @Override
    public boolean canHandleMTSMarkerPackets() {
        return sink.canHandleMTSMarkerPackets();
    }

    @Override
    public void send(MTSPacket packet) throws Exception {
        sink.send(packet);

        if (packet.isAdaptationFieldExist() && packet.getAdaptationField() != null /*&& packet.getAdaptationField().isRandomAccessIndicator()*/) {
            if (packet.getAdaptationField().isPcrFlag()) {
                MTSPacket.AdaptationField.PCR pcr = packet.getAdaptationField().getPcr();
                Duration duration = Duration.ofMillis(pcr.getValue() / 27000L).truncatedTo(ChronoUnit.SECONDS);
                if (duration.equals(lastDuration)) {
                    return;
                }
                if (firstDuration == null) {
                    firstDuration = duration;
                }
                lastDuration = duration;
                //System.out.printf("Position: %d:%02d:%02d.%03d\r",                                        duration.toHours(),
                //        duration.toMinutesPart(),
                //        duration.toSecondsPart(), duration.toMillisPart());
                //System.out.flush();
                log.atInfo().setMessage("point - {} - {}")
                        .addArgument(Integer.toHexString(packet.getPid()))
                        .addArgument(() -> String
                                .format("%d:%02d:%02d",
                                        duration.toHours(),
                                        duration.toMinutesPart(),
                                        duration.toSecondsPart()))
                        .log();
            }
        }
    }

    @Override
    public void close() throws Exception {
        sink.close();
        LogCallbackToSlf4j.getInstance().removeListener(this);
    }

    public Duration getEmitLatency() {
        return thirdLatency;
    }

    public Duration getLastDuration() {
        return lastDuration;
    }

    @Override
    public void logEvent(Logger log, Level level, String text) {
        if (Level.INFO == level && text.startsWith("Opening ") && text.endsWith("1080p.m3u8.tmp' for writing")) {
            if (secondLatency != null && thirdLatency == null) {
                thirdLatency = lastDuration.minus(firstDuration);
                log.atInfo().setMessage("third latency {}")
                        .addArgument(formatDuration(thirdLatency))
                        .log();
            }
            if (firstLatency != null && secondLatency == null) {
                secondLatency = lastDuration.minus(firstDuration);
                log.atInfo().setMessage("second latency {}")
                        .addArgument(formatDuration(secondLatency))
                        .log();
            }
            if (firstDuration != null && firstLatency == null) {
                firstLatency = lastDuration.minus(firstDuration);
                log.atInfo().setMessage("first latency {}")
                        .addArgument(formatDuration(firstLatency))
                        .log();
            }
        }
    }

    private static Supplier<String> formatDuration(Duration duration) {
        return () -> String
                .format("%d:%02d:%02d",
                        duration.toHours(),
                        duration.toMinutesPart(),
                        duration.toSecondsPart());
    }
}
