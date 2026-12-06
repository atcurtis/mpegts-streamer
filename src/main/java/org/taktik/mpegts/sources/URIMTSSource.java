package org.taktik.mpegts.sources;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLConnection;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.Constants;
import org.taktik.mpegts.MTSPacket;

/**
 * Reads packets from a URI: a {@code file:} URI, or anything else {@link URLConnection} can open.
 *
 * <p>Over HTTP(S), when a response ends early or fails part way, it reconnects and carries on from
 * the next whole packet, with a {@code Range} request, or by skipping what it already has if the
 * server ignores ranges. It gives up, ending the source, after {@link #MAX_RETRIES} reconnections in
 * a row that bring no new packet. A response ending early is only noticed when the server gave the
 * length, from a {@code HEAD} request made when the source is built.
 *
 * <p>Bytes after the last whole packet are ignored.
 */
public class URIMTSSource extends AbstractBlockingMTSSource implements ResettableMTSSource {

	private static final Logger log = LoggerFactory.getLogger(URIMTSSource.class);

	/** Reconnections in a row, without a new packet, before giving up. */
	static final int MAX_RETRIES = 3;

	private final URI uri;
	private final int bufferSize;
	private final boolean http;
	/** The length from the HEAD request, or -1 if unknown. */
	private final long contentLength;

	private HttpURLConnection connection;
	private InputStream inputStream;
	private long bytesRead;

	protected URIMTSSource(URI uri, int bufferSize) throws IOException {
		this.uri = Objects.requireNonNull(uri, "uri");
		this.bufferSize = bufferSize;
		String scheme = uri.getScheme();
		http = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
		contentLength = http ? head() : -1;
	}

	/** Checks the resource is there and returns its length, or -1 if the server doesn't say. */
	private long head() throws IOException {
		HttpURLConnection head = (HttpURLConnection) uri.toURL().openConnection();
		try {
			head.setRequestMethod("HEAD");
			int status = head.getResponseCode();
			if (status != HttpURLConnection.HTTP_OK) {
				throw new IOException("HEAD " + uri + ": HTTP " + status);
			}
			String accepts = head.getHeaderField("Accept-Ranges");
			if (accepts == null || Arrays.stream(accepts.split(",")).map(String::trim).noneMatch("bytes"::equals)) {
				log.warn("{} doesn't accept byte ranges ({}): a broken connection will resume by skipping", uri, accepts);
			}
			return head.getContentLengthLong();
		} finally {
			head.disconnect();
		}
	}

	/** Opens the resource at {@link #bytesRead}. */
	private InputStream open() throws IOException {
		URLConnection opened = uri.toURL().openConnection();
		InputStream in;
		if (opened instanceof HttpURLConnection httpConnection) {
			connection = httpConnection;
			if (bytesRead > 0) {
				httpConnection.setRequestProperty("Range", "bytes=" + bytesRead + "-");
			}
			int status = httpConnection.getResponseCode();
			if (status == HttpURLConnection.HTTP_PARTIAL) {
				in = httpConnection.getInputStream();
			} else if (status == HttpURLConnection.HTTP_OK) {
				in = httpConnection.getInputStream();
				in.skipNBytes(bytesRead);
			} else {
				throw new IOException("GET " + uri + ": HTTP " + status);
			}
		} else {
			in = opened.getInputStream();
		}
		return bufferSize > 0 ? new BufferedInputStream(in, bufferSize) : in;
	}

	@Override
	protected MTSPacket nextPacketBlocking() throws IOException {
		byte[] packet = new byte[Constants.MPEGTS_PACKET_SIZE];
		for (int retries = 0; ; retries++) {
			if (contentLength >= 0 && bytesRead + packet.length > contentLength) {
				return null;
			}
			try {
				if (inputStream == null) {
					inputStream = open();
				}
				int read = inputStream.readNBytes(packet, 0, packet.length);
				if (read == packet.length) {
					bytesRead += read;
					return new MTSPacket(ByteBuffer.wrap(packet));
				}
				if (!http || contentLength < 0) {
					return null; // the end, as far as anyone can tell
				}
				log.warn("{} ended at byte {} of {}", uri, bytesRead + read, contentLength);
			} catch (IOException e) {
				if (!http) {
					throw e;
				}
				log.warn("Reading {} failed at byte {}: {}", uri, bytesRead, e.toString());
			}
			closeConnection();
			if (retries == MAX_RETRIES) {
				log.error("Giving up on {} at byte {} after {} reconnections", uri, bytesRead, MAX_RETRIES);
				return null;
			}
			log.info("Reconnecting to {} from byte {}", uri, bytesRead);
		}
	}

	private void closeConnection() {
		if (inputStream != null) {
			try {
				inputStream.close();
			} catch (IOException e) {
				log.debug("Closing {}", uri, e);
			}
			inputStream = null;
		}
		if (connection != null) {
			connection.disconnect();
			connection = null;
		}
	}

	@Override
	public void reset() {
		discardReadAhead();
		closeConnection();
		bytesRead = 0;
	}

	@Override
	protected void closeInternal() {
		discardReadAhead();
		closeConnection();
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

		/** The read buffer, in bytes; 0 for none. Default 64 KiB. */
		public URIMTSSourceBuilder setBufferSize(int bufferSize) {
			this.bufferSize = bufferSize;
			return this;
		}

		/** Over HTTP(S), this makes a HEAD request, and fails if the resource isn't there. */
		public URIMTSSource build() throws IOException {
			return new URIMTSSource(uri, bufferSize);
		}
	}
}
