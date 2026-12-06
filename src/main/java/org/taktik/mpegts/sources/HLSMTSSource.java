package org.taktik.mpegts.sources;

import org.bytedeco.javacpp.Loader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.MTSPacket;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLConnection;
import java.util.Objects;

public class HLSMTSSource extends AbstractMTSSource {

    private static final Logger LOG = LoggerFactory.getLogger(HLSMTSSource.class);
    private final MTSSource source;

    protected HLSMTSSource(URI uri) throws IOException {
        String ffmpeg = Loader.load(org.bytedeco.ffmpeg.ffmpeg.class);
        source = ProcessMTSSource.builder()
                .command(ffmpeg, "-hide_banner", "-nostdin", "-stats_period", "5", "-re", "-i", uri.toASCIIString(),
                        "-map", "0", "-c", "copy",
                        "-program", "program_num=101:title=\"1080p\":st=0:st=1",
                        "-program", "program_num=102:title=\"720p\":st=2:st=3",
                        "-program", "program_num=103:title=\"576p\":st=4:st=5",
                        "-program", "program_num=104:title=\"424p\":st=6:st=7",
                        "-thread_queue_size", "655360",
                        "-f", "mpegts", "pipe:1")
                .build();
    }

    @Override
    protected MTSPacket nextPacketInternal() throws Exception {
        return source.nextPacket();
    }

    @Override
    protected void closeInternal() throws Exception {
        source.close();
    }

    public static HLSMTSSourceBuilder builder() {
        return new HLSMTSSourceBuilder();
    }

    public static class HLSMTSSourceBuilder implements MTSSourceBuilder<HLSMTSSource, HLSMTSSourceBuilder> {

        private URI url;

        public HLSMTSSourceBuilder uri(URI url) {
            this.url = url;
            return this;
        }

        @Override
        public HLSMTSSource build() throws Exception {
            URLConnection connection = Objects.requireNonNull(url).toURL().openConnection();
            if (connection instanceof HttpURLConnection http) {
                http.setRequestMethod("HEAD");
                http.setInstanceFollowRedirects(true);
                http.connect();
                int rc = http.getResponseCode();
                LOG.info("ResponseCode: {}", rc);
                /*if (rc == 404) {
                    throw new FileNotFoundException();
                }
                if (rc < 200 || rc >= 300) {
                    throw new UnsupportedOperationException();
                }*/
                String contentType = http.getContentType();
                LOG.info("Content-Type: {}, Content-Length: {}", contentType, http.getContentLengthLong());
                //if (!"application/vnd.apple.mpegurl".equals(contentType) && !"application/x-mpegURL".equals(contentType)) {
                //    throw new UnsupportedOperationException();
                //}
            }
            return new HLSMTSSource(Objects.requireNonNull(url));
        }
    }
}
