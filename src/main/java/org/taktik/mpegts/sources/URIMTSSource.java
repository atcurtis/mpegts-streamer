package org.taktik.mpegts.sources;

import com.google.common.collect.Lists;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.Constants;
import org.taktik.mpegts.MTSPacket;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLConnection;

public class URIMTSSource extends AbstractBlockingMTSSource implements ResettableMTSSource {

    private static final Logger log = LoggerFactory.getLogger(URIMTSSource.class);
    private URLConnection connection;
    private InputStream inputStream;
    private final long contentLength;
    private long bytesRead;
    private final int bufferSize;

    protected URIMTSSource(URI source, int bufferSize) throws IOException {
        this.bufferSize = bufferSize;
        connection = source.toURL().openConnection();
        if (connection instanceof HttpURLConnection httpURLConnection) {
            httpURLConnection.setRequestMethod("HEAD");
            if (httpURLConnection.getResponseCode() != 200) {
                throw new IOException("bad response code: " + httpURLConnection.getResponseCode());
            }
            String accepts = connection.getHeaderField("Accept-Ranges");
            if (accepts == null || !Lists.newArrayList(accepts.split(",")).contains("bytes")) {
                log.warn("Source doesn't support bytes range: {}", accepts);
            }
            connection = connection.getURL().openConnection();
        }
        contentLength = connection.getContentLengthLong();
    }

    private InputStream getInputStream() throws IOException {
        return bufferSize > 0
                ? new BufferedInputStream(connection.getInputStream(), bufferSize)
                : connection.getInputStream();
    }

    @Override
    protected MTSPacket nextPacketBlocking() throws Exception {
        if (contentLength >= 0 && bytesRead >= contentLength) {
            return null;
        }

        byte[] barray = new byte[Constants.MPEGTS_PACKET_SIZE];

        if (inputStream == null) {
            inputStream = getInputStream();
        }
        try {
            for (; ; ) {
                int read = inputStream.readNBytes(barray, 0, barray.length);

                if (read == Constants.MPEGTS_PACKET_SIZE) {
                    bytesRead += Constants.MPEGTS_PACKET_SIZE;

                    // Parse the packet
                    return MTSPacket.of(barray);
                }

                if (read <= 0 && contentLength == -1) {
                    return null;
                }

                if (connection instanceof HttpURLConnection httpURLConnection) {
                    httpURLConnection.disconnect();
                    connection = connection.getURL().openConnection();
                    connection.setRequestProperty("Range", "bytes=" + bytesRead + "-");
                    httpURLConnection = (HttpURLConnection) connection;
                    if (httpURLConnection.getResponseCode() == 206) {
                        inputStream = getInputStream();
                    } else if (httpURLConnection.getResponseCode() != 200) {
                        log.warn("response code = {}", httpURLConnection.getResponseCode());
                        return null;
                    } else {
                        inputStream = getInputStream();
                        inputStream.skipNBytes(bytesRead);
                    }
                } else {
                    return null;
                }
            }
        } catch (IOException ex) {
            log.info("Exception {}", ex.getMessage());
            return null;
        }
    }

    @Override
    protected void closeInternal() throws Exception {
        if (connection instanceof HttpURLConnection httpURLConnection) {
            httpURLConnection.disconnect();
        }
        if (inputStream != null) {
            inputStream.close();
            inputStream = null;
        }
    }

    @Override
    public void reset() throws Exception {
        super.reset();
        if (connection instanceof HttpURLConnection httpURLConnection) {
            httpURLConnection.disconnect();
        }
        connection = connection.getURL().openConnection();
        if (inputStream != null) {
            inputStream.close();
            inputStream = null;
        }
        bytesRead = 0;
    }

    public static URIMTSSourceBuilder builder() {
        return new URIMTSSourceBuilder();
    }

    public static class URIMTSSourceBuilder {
        private URI uri;
        private int bufferSize = 65536;

        private URIMTSSourceBuilder() {
        }

        public URIMTSSourceBuilder setURI(URI uri) {
            this.uri = uri;
            return this;
        }

        public URIMTSSourceBuilder setURI(String uri) {
            return setURI(URI.create(uri));
        }

        public URIMTSSourceBuilder setBufferSize(int bufferSize) {
            this.bufferSize = bufferSize;
            return this;
        }

        public URIMTSSource build() throws IOException {
            return new URIMTSSource(uri, bufferSize);
        }
    }
}
