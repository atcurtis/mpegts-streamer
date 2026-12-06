package org.taktik.mpegts.sources;

import com.google.common.base.Preconditions;
import com.google.common.collect.Lists;
import com.google.common.io.ByteSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.ContinuityFixer;
import org.taktik.mpegts.EndOfSource;
import org.taktik.mpegts.MTSMarkerPacket;
import org.taktik.mpegts.MTSPacket;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.IntPredicate;

public class ProgMTSSource extends AbstractMTSSource {
    static final Logger log = LoggerFactory.getLogger("progsource");
    private final List<Entry> program;
    private int programIndex;
    private MTSSource source;
    private MTSPacket prevPacket;
    private final ContinuityFixer continuityFixer;

    private ProgMTSSource(Collection<Entry> program, ContinuityFixer continuityFixer) {
        Preconditions.checkArgument(!program.isEmpty(), "Multisource must at least contain one source");
        this.program = Lists.newArrayList(program);
        this.continuityFixer = continuityFixer;
    }

    @Override
    protected MTSPacket nextPacketInternal() throws Exception {
        for (;;) {
            if (programIndex >= program.size()) {
                source = null;
                return null;
            }
            if (source == null) {
                Entry entry = program.get(programIndex);
                source = entry.source();
            }
            MTSPacket tsPacket = source.nextPacket();
            if (tsPacket != null) {
                if (continuityFixer != null) {
                    if (tsPacket instanceof EndOfSource) {
                        if (prevPacket instanceof EndOfSource) {
                            continue;
                        }
                        prevPacket = tsPacket;
                        continuityFixer.nextSource();
                        continue;
                    }
                    if (!(tsPacket instanceof MTSMarkerPacket)) {
                        continuityFixer.fixContinuity(tsPacket);
                    }
                }
                prevPacket = tsPacket;
                return tsPacket;
            } else {
                if (source instanceof ResettableMTSSource resettableMTSSource) {
                    resettableMTSSource.reset();
                } else {
                    source.close();
                }
                source = null;
                nextSource();
                if (prevPacket instanceof EndOfSource) {
                    continue;
                }
                prevPacket = MTSPacket.endOfSource();
                return prevPacket;
            }
        }
    }

    @Override
    protected synchronized void closeInternal() throws Exception {
        for (Entry source : program) {
            source.source.close();
        }
    }

    private int findMark(String mark) {
        if (mark == null) {
            return programIndex;
        }
        for (int i = 0; i < program.size(); i++) {
            if (mark.equals(program.get(i).mark)) {
                return i;
            }
        }
        throw new IllegalStateException();
    }

    private synchronized void nextSource() {
        int oldIndex = programIndex;
        Entry entry = program.get(programIndex);
        if (entry.testLoop()) {
            programIndex = findMark(entry.jump);
        } else {
            programIndex++;
        }
        if (oldIndex != programIndex && programIndex < program.size()) {
            log.info("Switched to source #{}", programIndex);
        }
    }

    public static ProgMTSSourceBuilder builder() {
        return new ProgMTSSourceBuilder();
    }

    public static class ProgMTSSourceBuilder {
        private final ArrayList<Entry> entries = new ArrayList<>();
        private String nextMark = null;
        private ContinuityFixer continuityFixer;

        private ProgMTSSourceBuilder() {
        }

        public ProgMTSSourceBuilder mark(String name) {
            if (name == null || entries.stream().anyMatch(m -> name.equals(m.mark))) {
                throw new IllegalArgumentException("Duplicate mark: " + name);
            }
            nextMark = name;
            return this;
        }

        public ProgMTSSourceBuilder addSource(File file) throws IOException {
            return addSource(file.getAbsolutePath(), MTSSources.from(file));
        }

        public ProgMTSSourceBuilder addSource(URI uri) throws IOException {
            return addSource(uri.toString(), MTSSources.from(uri));
        }

        public ProgMTSSourceBuilder addSource(String name, ByteSource source) throws IOException {
            return addSource(name, MTSSources.from(source));
        }

        public ProgMTSSourceBuilder addSource(String name, MTSSource source) {
            entries.add(new Entry(name, nextMark, source));
            nextMark = null;
            return this;
        }

        public ProgMTSSourceBuilder jumpIf(IntPredicate test) {
            return jumpIf(entries.getLast().jump, test);
        }

        public ProgMTSSourceBuilder jumpIf(String mark, IntPredicate test) {
            Entry last = entries.getLast();
            if (last.mark != null && !last.mark.equals(mark)) {
                throw new IllegalArgumentException(String.format("Cannot change mark from %s to %s", last.mark, mark));
            }
            if (test == null || last.test != null && !last.test.equals(test)) {
                throw new IllegalArgumentException();
            }
            entries.set(entries.size() - 1, new Entry(last, mark, test));
            return this;
        }

        public ProgMTSSourceBuilder loop() {
            return loop(null);
        }

        public ProgMTSSourceBuilder loop(String mark) {
            return loopIf(mark, _ -> true);
        }

        public ProgMTSSourceBuilder loops(int count) {
            return loops(null, count);
        }

        public ProgMTSSourceBuilder loops(String mark, int count) {
            return loopIf(mark, loop -> loop >= count);
        }

        public ProgMTSSourceBuilder loopIf(String mark, IntPredicate test) {
            if (mark != null && entries.stream().noneMatch(e -> mark.equals(e.mark))) {
                throw new IllegalArgumentException();
            }
            return jumpIf(mark, test);
        }

        public ProgMTSSourceBuilder thenRun(Runnable task) {
            return addSource("null", MTSSources.nullSource())
                    .loopIf(null, _ -> {
                task.run();
                return false;
            });
        }

        public ProgMTSSourceBuilder buffer(int bufferSize) {
            entries.getLast().buffer = bufferSize;
            return this;
        }

        public ProgMTSSourceBuilder continuityFixer(ContinuityFixer continuityFixer) {
            this.continuityFixer = continuityFixer;
            return this;
        }

        public ProgMTSSource build() {
            for (String mark : entries.stream().map(e -> e.jump).filter(Objects::nonNull).distinct().toList()) {
                if (entries.stream().noneMatch(e -> mark.equals(e.mark))) {
                    throw new IllegalArgumentException("Missing mark: " + mark);
                }
            }

            try {
                return new ProgMTSSource(entries, continuityFixer);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    private static class Entry {
        private final String name;
        private final String mark;
        private final MTSSource source;
        private final String jump;
        private final IntPredicate test;
        private int count;
        private int buffer;

        private Entry(String name, String mark, MTSSource source) {
            this.name = name;
            this.mark = mark;
            this.source = source;
            this.jump = null;
            this.test = null;
        }

        private Entry(Entry src, String jump, IntPredicate test) {
            this.name = src.name;
            this.mark = src.mark;
            this.source = src.source;
            this.jump = jump;
            this.test = test;
            this.count = 1;
        }

        MTSSource source() throws InterruptedException {
            if (buffer > 0) {
                return MTSBuffer.builder().source(source).limit(buffer).build().start();
            } else {
                return source;
            }
        }

        boolean testLoop() {
            if (test != null) {
                if (test.test(count++)) {
                    return true;
                }
                count = 1;
            }
            return false;
        }
    }
}

