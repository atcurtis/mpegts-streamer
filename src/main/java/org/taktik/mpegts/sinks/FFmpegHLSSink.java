package org.taktik.mpegts.sinks;

import com.google.common.base.Preconditions;
import org.bytedeco.ffmpeg.avformat.*;
import org.jcodec.common.io.IOUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.MTSPacket;

import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.Pointer;
import org.bytedeco.ffmpeg.global.avcodec;
import org.bytedeco.ffmpeg.global.avformat;
import org.bytedeco.ffmpeg.global.avutil;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.xiphis.ffmpeg.LogCallbackToSlf4j;
import org.xiphis.utils.RunOnce;

import javax.annotation.Nonnull;


public class FFmpegHLSSink implements MTSSink {

    private static final Logger LOG = LoggerFactory.getLogger(FFmpegHLSSink.class);

    private final Thread workerThread;
    private final PipedOutputStream pos;
    private final PipedOutputStream vtt;
    private final Runnable start;

    private FFmpegHLSSink(Thread workerThread,
                          PipedInputStream pis, PipedInputStream vtt,
                          Runnable start) throws IOException {
        this.workerThread = workerThread;
        this.pos = new PipedOutputStream(pis);
        this.vtt = new PipedOutputStream(vtt);
        this.start = RunOnce.of(start);
    }

    @Override
    public void send(MTSPacket packet) throws Exception {
        ByteBuffer buffer = packet.getBuffer();
        Preconditions.checkArgument(buffer.hasArray());
        start.run();
        pos.write(buffer.array(), buffer.arrayOffset(), buffer.limit());
    }

    @Override
    public void close() throws Exception {
        try {
            pos.close();
            vtt.close();
        } finally {
            workerThread.join();
        }
    }

    private static int getTargetBitrateBps(int height) {
        if (height >= 2160) {
            return 12000000;
        }
        if (height >= 1080) {
            return 4500000;
        }
        if (height >= 720) {
            return 2500000;
        }
        if (height >= 480) {
            return 1200000;
        }
        return 600000;
    }


    public static FFmpegHLSSinkBuilder builder() {
        return new FFmpegHLSSinkBuilder();
    }

    public static class FFmpegHLSSinkBuilder {
        private int pipeSize;
        private String outputDir;
        private String playlistFormat;
        private String masterPlaylistFormat;
        private String segmentFormat;
        private int hlsListSize;
        private int hlsSize;


        protected FFmpegHLSSinkBuilder() {
            this /* defaults */
                    .pipeSize(1880)
                    .outputDir(System.getProperty("os.name").toLowerCase().contains("linux")
                            ? "/dev/shm/hls_live/" : "/tmp/hls_live/")
                    .playlistFormat("out_%v.m3u8")
                    .masterPlaylistFormat("master.m3u8")
                    .segmentFormat("out_%v_%04d.ts")
                    .hlsListSize(5)
                    .hlsSize(2);
        }


        public FFmpegHLSSinkBuilder pipeSize(int pipeSize) {
            int packets = (pipeSize + 187) / 188;
            Preconditions.checkArgument(packets > 0);
            this.pipeSize = Math.multiplyExact(packets, 188);
            return this;
        }

        public FFmpegHLSSinkBuilder outputDir(String outputDir) {
            //noinspection ConstantValue
            Preconditions.checkArgument(outputDir.startsWith("/") && outputDir.endsWith("/") && Paths.get(outputDir) != null);
            this.outputDir = outputDir;
            return this;
        }

        public FFmpegHLSSinkBuilder playlistFormat(String playlistFormat) {
            Preconditions.checkArgument(!playlistFormat.isBlank() && !playlistFormat.startsWith("/"));
            this.playlistFormat = playlistFormat;
            return this;
        }

        public FFmpegHLSSinkBuilder masterPlaylistFormat(String masterPlaylistFormat) {
            Preconditions.checkArgument(!masterPlaylistFormat.isBlank() && !masterPlaylistFormat.startsWith("/"));
            this.masterPlaylistFormat = masterPlaylistFormat;
            return this;
        }

        public FFmpegHLSSinkBuilder segmentFormat(String segmentFormat) {
            Preconditions.checkArgument(!segmentFormat.isBlank() && !segmentFormat.startsWith("/"));
            this.segmentFormat = segmentFormat;
            return this;
        }

        public FFmpegHLSSinkBuilder hlsSize(int seconds) {
            Preconditions.checkArgument(seconds > 0);
            this.hlsSize = seconds;
            return this;
        }

        public FFmpegHLSSinkBuilder hlsListSize(int segments) {
            Preconditions.checkArgument(segments > 2);
            this.hlsListSize = segments;
            return this;
        }

        public FFmpegHLSSink build() throws IOException {
            PipedInputStream pis = new PipedInputStream(pipeSize);
            PipedInputStream vtt = new PipedInputStream(4096);

            Files.createDirectories(Paths.get(outputDir));

            CompletableFuture<Void> startupComplete = new CompletableFuture<>();

            Thread thd = Thread.ofPlatform().name("ffmpeg")
                    .uncaughtExceptionHandler((Thread _, Throwable e) -> {
                        if (!startupComplete.completeExceptionally(e)) {
                            LOG.error("uncaught exception", e);
                        } else {
                            LOG.warn("uncaught exception", e);
                        }
                    })
                    .priority(Thread.MAX_PRIORITY)
                    .unstarted(new Worker(this, pis, vtt, startupComplete));

            return new FFmpegHLSSink(thd, pis, vtt, () -> {
                thd.start();
                startupComplete.join();
            });
        }
    }

    private static class Worker implements Runnable {
        private final String outputDir;
        private final PipedInputStream pis;
        private final PipedInputStream vtt;
        private final CompletableFuture<Void> startupComplete;
        private final String playlistFormat;
        private final String masterPlaylistFormat;
        private final String segmentFormat;
        private final int hlsListSize;
        private final int hlsSize;
        private final Read_packet_Pointer_BytePointer_int readCallbackVideo;
        private final Read_packet_Pointer_BytePointer_int readCallbackSubs;
        private int rc;

        @SuppressWarnings("FieldCanBeLocal")
        private BytePointer nativeVideoIoBuffer;
        @SuppressWarnings("FieldCanBeLocal")
        private BytePointer nativeSubsIoBuffer;

        private Worker(FFmpegHLSSinkBuilder builder,
                       PipedInputStream pis, PipedInputStream vtt,
                       CompletableFuture<Void> startupComplete) {
            this.outputDir = builder.outputDir;
            this.playlistFormat = builder.playlistFormat;
            this.masterPlaylistFormat = builder.masterPlaylistFormat;
            this.segmentFormat = builder.segmentFormat;
            this.hlsListSize = builder.hlsListSize;
            this.hlsSize = builder.hlsSize;
            this.pis = pis;
            this.vtt = vtt;
            this.startupComplete = startupComplete;
            this.readCallbackVideo = newReaderVideo();
            this.readCallbackSubs = newReaderSubs();
        }

        private Read_packet_Pointer_BytePointer_int newReaderVideo() {
            return new Read_packet_Pointer_BytePointer_int() {
                @Override
                public int call(Pointer opaque, BytePointer buf, int bufSize) {
                    try {
                        byte[] transferBuffer = new byte[bufSize];
                        int bytesRead = pis.read(transferBuffer, 0, bufSize);

                        if (bytesRead < 0) {
                            return avutil.AVERROR_EOF; // Explicit end-of-file token definition
                        }

                        // Commit Java runtime byte arrays straight back onto the C memory block
                        buf.put(transferBuffer, 0, bytesRead);
                        return bytesRead;
                    } catch (Exception e) {
                        LOG.error("[IO-ERROR] newReaderVideo", e);
                        return -1;
                    }
                }
            };
        }

        private Read_packet_Pointer_BytePointer_int newReaderSubs() {
            return new Read_packet_Pointer_BytePointer_int() {
                @Override
                public int call(Pointer opaque, BytePointer buf, int bufSize) {
                    try {
                        byte[] transferBuffer = new byte[bufSize];
                        int readSize = Math.min(bufSize, pis.available());
                        int bytesRead = pis.read(transferBuffer, 0, readSize);

                        if (bytesRead < 0) {
                            return avutil.AVERROR_EOF; // Explicit end-of-file token definition
                        }

                        // Commit Java runtime byte arrays straight back onto the C memory block
                        buf.put(transferBuffer, 0, bytesRead);
                        return bytesRead;
                    } catch (Exception e) {
                        LOG.error("[IO-ERROR] newReaderSubs", e);
                        return -1;
                    }
                }
            };
        }

        public void run() {
            LOG.info("[PIPELINE] starting");
            avformat.avformat_network_init();

            // Set log level to show all messages
            avutil.av_log_set_level(avutil.AV_LOG_DEBUG);
            LogCallbackToSlf4j.set();

            // --- 1. ALLOCATE AND BIND CUSTOM NATIVE IO CONTEXT ---
            AVFormatContext ifmt_ctx = avformat.avformat_alloc_context();
            AVFormatContext sfmt_ctx = avformat.avformat_alloc_context();
            if (ifmt_ctx.isNull() /*|| sfmt_ctx.isNull()*/) {
                throw new RuntimeException("Could not allocate base context layout structure.");
            }

            //ifmt_ctx.flags(ifmt_ctx.flags() + avformat.AVFMT_)

            // Allocate a dedicated 32KB working window for native packet processing
            int ioBufferSize = 32768;
            nativeVideoIoBuffer = new BytePointer(avutil.av_malloc(ioBufferSize));
            nativeSubsIoBuffer = new BytePointer(avutil.av_malloc(ioBufferSize));
            try {
                if (!startupComplete.complete(null)) {
                    throw new RuntimeException("Failed to indicate start");
                }

                // Instantiate Custom IO descriptor (0 flag indicates read-only input mode context)
                AVIOContext avioVideoContext = avformat.avio_alloc_context(
                        nativeVideoIoBuffer, ioBufferSize, 0, null, readCallbackVideo, null, null);
                AVIOContext avioSubsContext = avformat.avio_alloc_context(
                        nativeSubsIoBuffer, ioBufferSize, 0, null, readCallbackSubs, null, null);
                if (avioVideoContext.isNull() /*|| avioSubsContext.isNull()*/) {
                    throw new RuntimeException("Failed allocating structural AVIO context overlay.");
                }

                // Pass ownership of the IO handler to the primary demuxer context instance
                ifmt_ctx.pb(avioVideoContext);
                sfmt_ctx.pb(avioSubsContext);

                // --- 2. OPEN THE UNIFIED CONTEXT ---
                AVDictionary inputOptions = new AVDictionary();
                //avutil.av_dict_set(inputOptions, "probesize", "15000000", 0);
                //avutil.av_dict_set(inputOptions, "probesize", "2000000", 0);
                //avutil.av_dict_set(inputOptions, "analyzeduration", "0", 0);
                avutil.av_dict_set(inputOptions, "fflags", "+genpts+igndts+nobuffer", 0);

                // By passing an empty filename string (""), FFmpeg falls back to checking context.pb handles
                if ((rc = avformat.avformat_open_input(ifmt_ctx, "", null, inputOptions)) < 0) {
                    throw new RuntimeException("Could not bind demuxer tracking links over InputStream.");
                }
                avutil.av_dict_free(inputOptions);

                AVInputFormat vttInputFormat = avformat.av_find_input_format("webvtt");

                if ((rc = avformat.avformat_open_input(sfmt_ctx, "", vttInputFormat, null)) < 0) {
                    throw new RuntimeException("Could not bind VTT tracking links over InputStream.");
                }

                if (avformat.avformat_find_stream_info(ifmt_ctx, (AVDictionary) null) < 0) {
                    throw new RuntimeException("Failed parsing channel configurations over custom pipeline stream.");
                }

                if (avformat.avformat_find_stream_info(sfmt_ctx, (AVDictionary) null) < 0) {
                    throw new RuntimeException("Failed parsing channel configurations over custom pipeline stream.");
                }


                // --- 3. DYNAMIC PROGRAM ID DETECTIONS ---
                final int numPrograms = ifmt_ctx.nb_programs();
                if (numPrograms < 1) {
                    throw new RuntimeException("MPEG-TS InputStream must contain at least 1 active programs. Found: " + numPrograms);
                }

                List<Integer> targetProgramIds = new ArrayList<>();
                for (int i = 0; i < numPrograms; i++) {
                    targetProgramIds.add(ifmt_ctx.programs(i).id());
                }

                LOG.info("[PIPELINE] MPEG-TS contains {} active programs: {}", numPrograms, new Object() {
                    @Override
                    public String toString() {
                        return String
                                .join(",", new Iterable<>() {
                                    @Override
                                    @Nonnull
                                    public Iterator<CharSequence> iterator() {
                                        return targetProgramIds.stream()
                                                .map(Integer::toUnsignedString)
                                                .map(CharSequence.class::cast)
                                                .iterator();
                                    }
                                });
                    }
                });

                // --- 4. OUTPUT PACKAGER INITIALIZATION ---
                AVFormatContext ofmt_ctx = new AVFormatContext(null);
                avformat.avformat_alloc_output_context2(ofmt_ctx, null, "hls", outputDir + playlistFormat);
                if (ofmt_ctx.isNull()) {
                    throw new RuntimeException("Failed to allocate master adaptive layout descriptor.");
                }

                AVDictionary mainOutputOptions = new AVDictionary();
                avutil.av_dict_set(mainOutputOptions, "flags", "+global_header", 0);
                avutil.av_dict_set(mainOutputOptions, "muxdelay", "0", 0);
                avutil.av_dict_set(mainOutputOptions, "af", "compact,asyncts=0", 0);
                avutil.av_dict_set(mainOutputOptions, "fflags", "+genpts+igndts+nobuffer", 0);
                avformat.avformat_init_output(ofmt_ctx, mainOutputOptions);

                final int numInputStreams = ifmt_ctx.nb_streams();
                final int[] streamMap = new int[numInputStreams];
                Arrays.fill(streamMap, -1);
                LOG.info("[PIPELINE] numInputStreams={}", numInputStreams);

                //int targetOutputIndex = 0;
                StringBuilder varStreamMapBuilder = new StringBuilder();

                int idx = 0;

                for (int pId : targetProgramIds) {
                    org.bytedeco.ffmpeg.avformat.AVProgram avProg = null;
                    for (int i = 0; i < numInputStreams; i++) {
                        avProg = avformat.av_find_program_from_stream(ifmt_ctx, null, i);
                        if (avProg == null || avProg.id() != pId) {
                            continue;
                        }
                        break;
                    }
                    if (avProg == null) {
                        throw new RuntimeException("Failed to find program for pid=" + pId);
                    }
                    int[] indicies = new int[avProg.nb_stream_indexes()];
                    avProg.stream_index().get(indicies);

                    int videoStreamIdx = -1;
                    int audioStreamIdx = -1;
                    for (int i : indicies) {
                        int codecType = ifmt_ctx.streams(i).codecpar().codec_type();
                        if (codecType == avutil.AVMEDIA_TYPE_VIDEO && videoStreamIdx == -1) {
                            videoStreamIdx = i;
                        } else if (codecType == avutil.AVMEDIA_TYPE_AUDIO && audioStreamIdx == -1) {
                            audioStreamIdx = i;
                        } else {
                            continue;
                        }
                        //avProg.discard(avcodec.AVDISCARD_DEFAULT);
                    }

                    if (videoStreamIdx == -1 || audioStreamIdx == -1) {
                        throw new RuntimeException("Dynamic extraction target lacks fully formed properties.");
                    }

                    AVStream inVidStream = ifmt_ctx.streams(videoStreamIdx);
                    AVStream inAudStream = ifmt_ctx.streams(audioStreamIdx);
                    AVStream inSubStream = sfmt_ctx.streams(0);

                    int height = inVidStream.codecpar().height();
                    int correctedBitrateBps = getTargetBitrateBps(height);

                    int outVidIdx = ofmt_ctx.nb_streams(); //targetOutputIndex;
                    //targetOutputIndex = targetOutputIndex + 1;
                    streamMap[videoStreamIdx] = outVidIdx;
                    AVStream outVidStream = avformat.avformat_new_stream(ofmt_ctx, null);
                    avcodec.avcodec_parameters_copy(outVidStream.codecpar(), inVidStream.codecpar());
                    //outVidStream.codecpar().codec_tag(avutil.AVMEDIA_TYPE_VIDEO); // Avoid codec tag mismatch
                    outVidStream.codecpar().bit_rate(correctedBitrateBps);
                    outVidStream.time_base(inVidStream.time_base());

                    int outAudIdx = ofmt_ctx.nb_streams(); //targetOutputIndex;
                    //targetOutputIndex = targetOutputIndex + 1;
                    streamMap[audioStreamIdx] = outAudIdx;
                    AVStream outAudStream = avformat.avformat_new_stream(ofmt_ctx, null);
                    avcodec.avcodec_parameters_copy(outAudStream.codecpar(), inAudStream.codecpar());
                    //outAudStream.codecpar().codec_tag(avutil.AVMEDIA_TYPE_AUDIO); // Avoid codec tag mismatch

                    int outSubIdx = ofmt_ctx.nb_streams();
                    AVStream outSubStream = avformat.avformat_new_stream(ofmt_ctx, null);
                    avcodec.avcodec_parameters_copy(outSubStream.codecpar(), inSubStream.codecpar());
                    //outSubStream.codecpar().codec_type(avutil.AV);

                    //varStreamMapBuilder.append("v:").append(idx).append(",a:").append(idx).append(",name:").append(height).append("p ");
                    int varStreamMapBuilderStart = varStreamMapBuilder.length();
                    varStreamMapBuilder.append("v:").append(idx).append(",a:").append(idx).append(",s:").append(idx).append(",name:").append(height).append("p ");
                    //varStreamMapBuilder.append("v:").append(outVidIdx).append(",a:").append(outAudIdx).append(",name:").append(height).append("p ");
                    LOG.info("[PIPELINE] programId={}, bitrateBps={}, var={}", pId, correctedBitrateBps,
                            varStreamMapBuilder.substring(varStreamMapBuilderStart));
                    idx++;
                }

                for (int i = 0; i < numInputStreams; i++) {
                    if (streamMap[i] < 0) {
                        ifmt_ctx.streams(i).discard(avcodec.AVDISCARD_ALL);
                    }
                }


                String finalVarStreamMap = varStreamMapBuilder.substring(0, varStreamMapBuilder.length() - 1);//.toString().trim();

                // --- 5. SETUP HLS WORK ENVELOPE OPTIONS ---
                AVDictionary outputOptions = new AVDictionary();
                avutil.av_dict_set(outputOptions, "master_pl_name", masterPlaylistFormat, 0);
                avutil.av_dict_set(outputOptions, "var_stream_map", finalVarStreamMap, 0);
                avutil.av_dict_set(outputOptions, "hls_time", Integer.toUnsignedString(hlsSize), 0);
                avutil.av_dict_set(outputOptions, "hls_list_size", Integer.toUnsignedString(hlsListSize), 0);
                avutil.av_dict_set(outputOptions, "hls_flags", "delete_segments+independent_segments+discont_start+program_date_time+append_list", 0);
                avutil.av_dict_set(outputOptions, "hls_segment_filename", outputDir + segmentFormat, 0);

                //AVOutputFormat oformat = ofmt_ctx.oformat();
                //if ((oformat.flags() & avformat.AVFMT_NOFILE) != 0) {
                    org.bytedeco.ffmpeg.avformat.AVIOContext pb = new org.bytedeco.ffmpeg.avformat.AVIOContext(null);
                    if ((rc = avformat.avio_open(pb, outputDir + masterPlaylistFormat, avformat.AVIO_FLAG_WRITE)) < 0) {
                        throw new RuntimeException("Failed to bind output file system node.");
                    }
                    LOG.info("[PIPELINE] avio_open rc={}", rc);
                    ofmt_ctx.pb(pb);
                //}

                LOG.info("ofmt streams={}, types={}", ofmt_ctx.nb_streams(),
                        String.join(",", IntStream.range(0, ofmt_ctx.nb_streams())
                                .map(i -> ofmt_ctx.streams(i).codecpar().codec_type())
                                .mapToObj(avutil::av_get_media_type_string)
                                .map(BytePointer::getString)
                                .toArray(String[]::new)));

                if ((rc = avformat.avformat_write_header(ofmt_ctx, outputOptions)) < 0) {
                    LOG.error("[PIPELINE] avformat_write_header rc={}", rc);

                    throw new RuntimeException("Failed to initialize HLS output master headers.");
                }
                avutil.av_dict_free(outputOptions);

                // --- 6. REAL-TIME PACKET CONSUMER MATRIX ---
                AVPacket packet = new AVPacket();
                LOG.info("[PIPELINE] Ready output to {}{}", outputDir, masterPlaylistFormat);

                long firstPacketPts = avutil.AV_NOPTS_VALUE;
                while (true) {
                    int readResult = avformat.av_read_frame(ifmt_ctx, packet);
                    if (readResult < 0) {
                        if (readResult == avutil.AVERROR_EOF) {
                            LOG.info("[PIPELINE] end of payload stream.");
                        } else {
                            LOG.info("[PIPELINE] Reading interrupted or connection timed out: {}", readResult);
                        }
                        break;
                        // Break execution out safely when input stream drops out
                    }
                    int outStreamIndex = streamMap[packet.stream_index()];
                    if (outStreamIndex >= 0) {
                        AVStream inStream = ifmt_ctx.streams(packet.stream_index());
                        AVStream outStream = ofmt_ctx.streams(outStreamIndex);
                        packet.stream_index(outStreamIndex);
                        if (firstPacketPts == avutil.AV_NOPTS_VALUE && packet.pts() != avutil.AV_NOPTS_VALUE) {
                            firstPacketPts = packet.pts();
                        }

                        // Scale packet metrics straight to target container specifications
                        packet.pts(avutil.av_rescale_q_rnd(packet.pts(), inStream.time_base(), outStream.time_base(), avutil.AV_ROUND_NEAR_INF | avutil.AV_ROUND_PASS_MINMAX));
                        packet.dts(avutil.av_rescale_q_rnd(packet.dts(), inStream.time_base(), outStream.time_base(), avutil.AV_ROUND_NEAR_INF | avutil.AV_ROUND_PASS_MINMAX));
                        packet.duration(avutil.av_rescale_q(packet.duration(), inStream.time_base(), outStream.time_base()));
                        packet.pos(-1);
                        avformat.av_interleaved_write_frame(ofmt_ctx, packet);
                    }
                    avcodec.av_packet_unref(packet);
                }
                // --- 7. CLEAN RECOVERY RECYCLING ---
                avformat.av_write_trailer(ofmt_ctx);
            } catch (RuntimeException ex) {
                LOG.error("[PIPELINE] exception", ex);
            } finally {
                //avformat.avformat_close_input(sfmt_ctx);
                avformat.avformat_close_input(ifmt_ctx);
                avutil.av_free(nativeVideoIoBuffer);
                avutil.av_free(nativeSubsIoBuffer);
                IOUtils.closeQuietly(vtt);
                IOUtils.closeQuietly(pis);
            }
            LOG.info("[PIPELINE] Execution finalized cleanly.");
        }
    }
}
