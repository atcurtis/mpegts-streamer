package org.xiphis.ffmpeg;

import org.bytedeco.ffmpeg.global.avutil;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacv.FFmpegLogCallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.regex.Pattern;

public class LogCallbackToSlf4j extends FFmpegLogCallback {
    private static final Logger LOG = LoggerFactory.getLogger(LogCallbackToSlf4j.class);

    static final LogCallbackToSlf4j instance = new LogCallbackToSlf4j().retainReference();

    public static LogCallbackToSlf4j getInstance() {
        return instance;
    }

    public static void set() {
        avutil.setLogCallback(getInstance());
    }

    private final ConcurrentMap<String, Logger> loggers = new ConcurrentHashMap<>();
    private final Set<EventListener> listeners = new CopyOnWriteArraySet<>();

    @Override
    public void call(int level, BytePointer msg) {
        Logger log = LOG;
        String text = msg.getString(StandardCharsets.UTF_8).trim();
        int i1, i2;
        if (text.startsWith("[") && (i1 = text.indexOf(" @ ")) > 0 && (i2 = text.indexOf("] ")) > i1) {
            log = loggers.computeIfAbsent(text.substring(0, i2), k ->
                            LoggerFactory.getLogger(getClass().getPackageName() + "." + k.substring(1, i1) + ".$" + k.substring(i1 + 3)));
            text = text.substring(i2 + 2);
        }

        Level loggerLevel;

        if (level < 24) {
            loggerLevel = Level.ERROR;
        } else if (level < 32) {
            loggerLevel = Level.WARN;
        } else if (level < 40) {
            loggerLevel = Level.INFO;
        } else {
            loggerLevel = Level.DEBUG;
        }

        logEvent(log, loggerLevel, text);
    }

    private Pattern suppress = Pattern.compile("^(Opening |Application provided)");

    protected void logEvent(Logger log, Level level, String text) {
        if (!suppress.matcher(text).find()) {
            log.atLevel(level).log(text);
        }
        listeners.forEach(eventListener -> eventListener.logEvent(log, level, text));
    }

    public void addListener(EventListener listener) {
        listeners.add(listener);
    }

    public void removeListener(EventListener listener) {
        listeners.remove(listener);
    }

    public interface EventListener {
        void logEvent(Logger log, Level level, String text);
    }
}
