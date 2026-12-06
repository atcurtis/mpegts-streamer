package org.taktik.mpegts.sources;

import com.google.common.base.Preconditions;
import com.google.common.collect.Lists;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.MTSPacket;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.IntPredicate;

public class ProgMTSSource extends AbstractMTSSource {
    static final Logger log = LoggerFactory.getLogger("progsource");
    private List<Prog> sources;
    private Prog currentSource;
    private int idx;
    private boolean fixContinuity;

    private ContinuityFixer continuityFixer;
    private boolean closeCurrentSource;
    // The next packet returned is the first of a source.
    private boolean atSourceStart = true;
    // The current source has just been switched to, and its task, if any, has yet to run.
    private boolean entering = true;

    protected ProgMTSSource(boolean fixContinuity, Collection<Prog> sources) {
        Preconditions.checkArgument(sources.size() > 0, "Multisource must at least contain one source");
        this.sources = Lists.newArrayList(sources);
        this.fixContinuity = fixContinuity;
        idx = 0;
        currentSource = this.sources.get(0);
        if (fixContinuity) {
            continuityFixer = new ContinuityFixer();
        }
        this.closeCurrentSource = false;
    }

    private static void checkLoopingPossible(MTSSource source) {
        if (!(source instanceof ResettableMTSSource)) {
            throw new IllegalStateException("Sources must be resettable for looping");
        }
    }

    @Override
    protected MTSPacket nextPacketInternal() throws Exception {
        if (currentSource == null) {
            return null;
        }
        if (entering) {
            entering = false;
            currentSource.enter(idx);
        }
        MTSPacket tsPacket = currentSource.source().nextPacket();
        if (tsPacket != null) {
            if (atSourceStart) {
                tsPacket.setSourceStart(true);
                atSourceStart = false;
            } else if (tsPacket.isSourceStart() && fixContinuity) {
                // A splice inside the source, such as an interrupt: counters start afresh there too.
                continuityFixer.nextSource();
            }
            if (fixContinuity) {
                continuityFixer.fixContinuity(tsPacket);
            }
            return tsPacket;
        } else {
            nextSource();
            return nextPacket();
        }
    }

    @Override
    protected synchronized void closeInternal() throws Exception {
        for (Prog source : sources) {
            source.source().close();
        }
        if (closeCurrentSource && currentSource != null && !sources.contains(currentSource)) {
            currentSource.source().close();
        }
    }


    private synchronized void nextSource() {
        atSourceStart = true;
        entering = true;
        if (closeCurrentSource) {
            try {
                currentSource.source().close();
            } catch (Exception e) {
                log.error("Error closing source", e);
            } finally {
                closeCurrentSource = false;
            }
        }
        if (fixContinuity) {
            continuityFixer.nextSource();
        }
        if (currentSource.testLoop()) {
            final int oldIdx = idx;
            idx = currentSource.loopTo();
            for (int i = idx; i <= oldIdx; i++) {
                try {
                    ((ResettableMTSSource) sources.get(i).source()).reset();
                } catch (Exception e) {
                    log.warn("Error resetting source #{}", i, e);
                }
            }
            currentSource = sources.get(idx);
        } else {
            idx++;
            if (idx < sources.size()) {
                currentSource = sources.get(idx);
            } else {
                currentSource = null;
            }
        }
        if (idx < sources.size()) {
            String name = sources.get(idx).name();
            log.info("Switched to source #{}{}", idx, name != null ? " (" + name + ")" : "");
        }
    }

    public static ProgMTSSourceBuilder builder() {
        return new ProgMTSSourceBuilder();
    }

    public static class ProgMTSSourceBuilder {
        private final List<MTSSource> sources = Lists.newArrayList();
        private final List<String> names = Lists.newArrayList();
        private final List<Runnable> tasks = Lists.newArrayList();
        private final List<MTSBuffer> buffers = Lists.newArrayList();
        private final List<String> marks = Lists.newArrayList();
        private final List<String> dests = Lists.newArrayList();
        private final List<IntPredicate> tests = Lists.newArrayList();
        boolean fixContinuity = false;
        private String nextMark = "start";
        private final List<String> lastMark = Lists.newArrayList();

        private ProgMTSSourceBuilder() {
        }

        public ProgMTSSourceBuilder mark(String name) {
            if (name != null && marks.contains(name)) {
                throw new IllegalArgumentException("Duplicate mark: " + name);
            }
            nextMark = name;
            return this;
        }

        public ProgMTSSourceBuilder addSource(MTSSource source) {
            return addSource(null, source);
        }

        /** Adds {@code source}, named {@code name} in the log. */
        public ProgMTSSourceBuilder addSource(String name, MTSSource source) {
            sources.add(Objects.requireNonNull(source, "source"));
            names.add(name);
            tasks.add(null);
            marks.add(nextMark);
            dests.add(null);
            tests.add(null);
            if (nextMark != null) {
                lastMark.add(nextMark);
            }
            nextMark = null;
            return this;
        }

        public ProgMTSSourceBuilder addSource(File file) throws IOException {
            return addSource(file.getPath(), MTSSources.from(file));
        }

        /** Adds a {@code file:} or HTTP(S) URI: see {@link URIMTSSource}. */
        public ProgMTSSourceBuilder addSource(URI uri) throws IOException {
            return addSource(uri.toString(), MTSSources.from(uri));
        }

        /**
         * Runs {@code task} each time playback gets to this point. It runs on the thread reading this
         * source, which is ahead of the output by the {@code Streamer}'s buffer. A task that throws is
         * logged and playback carries on.
         */
        public ProgMTSSourceBuilder thenRun(Runnable task) {
            Objects.requireNonNull(task, "task");
            addSource("task", MTSSources.nullSource());
            tasks.set(tasks.size() - 1, task);
            return this;
        }

        /**
         * Reads the last source added ahead, up to {@code limit} packets, in an {@link MTSBuffer}.
         * Reading ahead starts when the programme is built.
         */
        public ProgMTSSourceBuilder buffer(int limit) {
            Preconditions.checkState(!sources.isEmpty(), "no source to buffer");
            int last = sources.size() - 1;
            MTSBuffer buffer = MTSBuffer.builder().source(sources.get(last)).limit(limit).build();
            sources.set(last, buffer);
            buffers.add(buffer);
            return this;
        }

        public ProgMTSSourceBuilder addSources(Collection<MTSSource> sources) {
            sources.forEach(this::addSource);
            return this;
        }

        public ProgMTSSourceBuilder setFixContinuity(boolean fixContinuity) {
            this.fixContinuity = fixContinuity;
            return this;
        }

        public ProgMTSSourceBuilder loopIf(IntPredicate test) {
            return loopIf(popLastMark(), test);
        }

        public ProgMTSSourceBuilder loopIf(String mark, IntPredicate test) {
            if (mark == null || !marks.contains(mark)) {
                throw new IllegalArgumentException("Mark not found: " + mark);
            }
            if (test == null) {
                throw new IllegalArgumentException("null loop test");
            }
            dests.set(dests.size()-1, mark);
            tests.set(tests.size()-1, test);
            return this;
        }

        public ProgMTSSourceBuilder loop() {
            return loopIf(popLastMark(), loop -> true);
        }

        public ProgMTSSourceBuilder loop(String mark) {
            return loopIf(mark, loop -> true);
        }

        public ProgMTSSourceBuilder loops(int count) {
            return loops(popLastMark(), count);
        }

        /** Plays the sources from {@code mark} to the last one added {@code count} times in all. */
        public ProgMTSSourceBuilder loops(String mark, int count) {
            return loopIf(mark, loop -> loop < count);
        }

        private String popLastMark() {
            return lastMark.remove(lastMark.size() - 1);
        }

        public ProgMTSSourceBuilder noLoop() {
            dests.set(dests.size(), null);
            tests.set(tests.size(), null);
            return this;
        }

        public ProgMTSSource build() {
            List<Prog> progList = Lists.newArrayList();

            for (int index = 0; index < sources.size(); index++) {
                int mark = -1;
                if (tests.get(index) != null) {
                    String name;
                    mark = (name = dests.get(index)) != null ? marks.indexOf(name) : -1;
                    if (mark < 0) {
                        throw new IllegalStateException();
                    }
                    for (int i = mark; i <= index; i++) {
                        checkLoopingPossible(sources.get(i));
                    }
                }

                progList.add(new Prog(sources.get(index), names.get(index), tasks.get(index), tests.get(index), mark));
            }
            buffers.forEach(MTSBuffer::start);

            return new ProgMTSSource(fixContinuity, progList);
        }
    }

    private static class Prog {
        private final MTSSource source;
        private final String name;
        private final Runnable task;
        private final IntPredicate loopTest;
        private final int loopTo;
        private int loopCount = 1;

        private Prog(MTSSource source, String name, Runnable task, IntPredicate loopTest, int loopTo) {
            this.source = source;
            this.name = name;
            this.task = task;
            this.loopTest = loopTest;
            this.loopTo = loopTo;
        }

        MTSSource source() {
            return source;
        }

        String name() {
            return name;
        }

        /** Playback has got to this source: runs its task, if it has one. */
        void enter(int index) {
            if (task != null) {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    log.error("Task at source #{} failed", index, e);
                }
            }
        }

        /**
         * Called at the end of each pass, numbered from 1: true to go round again. The count
         * restarts once the loop ends, so a loop inside another counts afresh on each outer pass.
         */
        boolean testLoop() {
            if (loopTest != null && loopTest.test(loopCount++)) {
                return true;
            }
            loopCount = 1;
            return false;
        }

        int loopTo() {
            return loopTo;
        }
    }
}

