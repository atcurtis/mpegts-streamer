package org.taktik.mpegts.sources;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.google.common.base.Preconditions;
import com.google.common.io.ByteSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.MTSPacket;

/**
 * One variant of an on-demand HLS stream, its {@code .ts} segments played back to back.
 *
 * <p>The playlists are read, and checked, when the source is built. Each segment is fetched whole
 * on a virtual thread, {@code readAhead} segments ahead of the one playing. An HTTP segment is
 * tried three times, each attempt bounded by {@code segmentTimeout}; no HEAD request is needed.
 *
 * <p>The first packet after {@code #EXT-X-DISCONTINUITY} is marked as a source start, so the
 * {@code Streamer} re-anchors there. A segment that can't be fetched is logged and skipped, and the
 * next packet is marked the same way. The source's very first packet is never marked.
 *
 * <p>One thread at a time may call {@code nextPacket()}, {@code reset()} and {@code close()}.
 */
public final class HLSMTSSource implements ResettableMTSSource {

	private static final Logger log = LoggerFactory.getLogger(HLSMTSSource.class);

	/** Fetches one segment whole. */
	interface SegmentFetcher {
		List<MTSPacket> fetch(URI uri) throws Exception;
	}

	/** How many times an HTTP segment is tried before it is skipped. */
	static final int ATTEMPTS = 3;
	static final Duration DEFAULT_SEGMENT_TIMEOUT = Duration.ofSeconds(30);
	private static final HttpClient HTTP = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(10))
			.followRedirects(HttpClient.Redirect.NORMAL)
			.build();

	/** The fetcher used unless a test sets one, with the default timeout. */
	static final SegmentFetcher DEFAULT_FETCHER = fetcher(DEFAULT_SEGMENT_TIMEOUT);

	/**
	 * Reads {@code file:} segments from disk, and fetches {@code http(s):} ones with a GET, trying
	 * {@link #ATTEMPTS} times on an I/O error, a 5xx or a 429. Each attempt must finish, body
	 * included, within {@code timeout}; a cancelled or timed-out fetch aborts its request.
	 */
	static SegmentFetcher fetcher(Duration timeout) {
		return uri -> packets(read(uri, timeout));
	}

	private static byte[] read(URI uri, Duration timeout) throws IOException, InterruptedException {
		String scheme = String.valueOf(uri.getScheme()).toLowerCase(java.util.Locale.ROOT);
		if (scheme.equals("file")) {
			return Files.readAllBytes(Path.of(uri));
		}
		if (!scheme.equals("http") && !scheme.equals("https")) {
			throw new IOException("unsupported URI scheme: " + uri);
		}
		HttpRequest request = HttpRequest.newBuilder(uri).timeout(timeout).GET().build();
		IOException last = null;
		for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
			CompletableFuture<HttpResponse<byte[]>> response =
					HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
			try {
				HttpResponse<byte[]> r = response.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
				int status = r.statusCode();
				if (status / 100 == 2) {
					return r.body();
				}
				last = new IOException("GET " + uri + ": HTTP " + status);
				if (status / 100 != 5 && status != 429) {
					throw last;
				}
			} catch (TimeoutException e) {
				response.cancel(true);
				last = new IOException("GET " + uri + ": no complete response in " + timeout.toMillis() + " ms");
			} catch (InterruptedException e) {
				response.cancel(true);
				throw e;
			} catch (ExecutionException e) {
				last = e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
			}
			log.debug("Segment {}: attempt {} of {} failed: {}", uri, attempt, ATTEMPTS, last.toString());
		}
		throw last;
	}

	/** The whole packets in {@code bytes}, found and parsed as a file of them would be. */
	private static List<MTSPacket> packets(byte[] bytes) throws Exception {
		MTSSource source = MTSSources.from(ByteSource.wrap(bytes));
		try {
			List<MTSPacket> packets = new ArrayList<>();
			for (MTSPacket p; (p = source.nextPacket()) != null; ) {
				packets.add(p);
			}
			return packets;
		} finally {
			source.close();
		}
	}

	private final URI uri;
	private final List<HLSPlaylists.Segment> segments;
	private final int readAhead;
	private final SegmentFetcher fetcher;
	private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
	private final Map<Integer, Future<List<MTSPacket>>> fetches = new HashMap<>();

	private List<MTSPacket> current = List.of();
	private int position;
	private int nextSegment;
	/** The next packet starts a new source: after a discontinuity, or a skipped segment. */
	private boolean markNext;
	private boolean anyPlayed;
	private boolean closed;

	private HLSMTSSource(URI uri, List<HLSPlaylists.Segment> segments, int readAhead, SegmentFetcher fetcher) {
		this.uri = uri;
		this.segments = List.copyOf(segments);
		this.readAhead = readAhead;
		this.fetcher = fetcher;
	}

	@Override
	public MTSPacket nextPacket() throws Exception {
		Preconditions.checkState(!closed, "source is closed");
		while (position >= current.size()) {
			if (nextSegment >= segments.size()) {
				return null;
			}
			int index = nextSegment++;
			HLSPlaylists.Segment segment = segments.get(index);
			Future<List<MTSPacket>> fetch = fetch(index);
			fetchAhead();
			if (segment.discontinuity() && anyPlayed) {
				markNext = true;
			}
			try {
				current = fetch.get();
			} catch (ExecutionException e) {
				log.warn("{}: skipping segment {} ({}), which can't be fetched: {}", uri, index, segment.uri(),
						e.getCause().toString());
				current = List.of();
				markNext = anyPlayed;
			}
			position = 0;
		}
		MTSPacket packet = current.get(position++);
		if (markNext) {
			packet.setSourceStart(true);
			markNext = false;
		}
		anyPlayed = true;
		return packet;
	}

	/** The fetch of segment {@code index}, started now if it hasn't been. */
	private Future<List<MTSPacket>> fetch(int index) {
		Future<List<MTSPacket>> fetch = fetches.remove(index);
		if (fetch == null) {
			URI segmentUri = segments.get(index).uri();
			fetch = executor.submit(() -> fetcher.fetch(segmentUri));
		}
		return fetch;
	}

	/** Starts fetching the {@code readAhead} segments after the one now playing. */
	private void fetchAhead() {
		for (int i = nextSegment; i < Math.min(segments.size(), nextSegment + readAhead); i++) {
			if (!fetches.containsKey(i)) {
				URI segmentUri = segments.get(i).uri();
				fetches.put(i, executor.submit(() -> fetcher.fetch(segmentUri)));
			}
		}
	}

	private void cancelFetches() {
		fetches.values().forEach(f -> f.cancel(true));
		fetches.clear();
	}

	/** Plays again from the first segment. */
	@Override
	public void reset() {
		Preconditions.checkState(!closed, "source is closed");
		cancelFetches();
		current = List.of();
		position = 0;
		nextSegment = 0;
		markNext = false;
		anyPlayed = false;
	}

	/** Stops any fetch in progress, without waiting for it. */
	@Override
	public void close() {
		if (closed) {
			return;
		}
		closed = true;
		cancelFetches();
		executor.shutdownNow();
	}

	public static Builder builder() {
		return new Builder();
	}

	public static final class Builder {
		private URI uri;
		private int variant;
		private int readAhead = 1;
		private Duration segmentTimeout = DEFAULT_SEGMENT_TIMEOUT;
		private SegmentFetcher fetcher;

		private Builder() {
		}

		/** A media playlist, or a master playlist with {@link #variant(int)}. */
		public Builder uri(URI uri) {
			this.uri = uri;
			return this;
		}

		/** Which variant of a master playlist to play, from 0 in playlist order; default the first. */
		public Builder variant(int index) {
			Preconditions.checkArgument(index >= 0, "variant must not be negative");
			this.variant = index;
			return this;
		}

		/** How many segments to fetch ahead of the one playing; default 1. */
		public Builder readAhead(int segments) {
			Preconditions.checkArgument(segments >= 0, "readAhead must not be negative");
			this.readAhead = segments;
			return this;
		}

		/** How long one attempt at fetching a segment, body included, may take; default 30 s. */
		public Builder segmentTimeout(Duration timeout) {
			Preconditions.checkArgument(timeout.toMillis() > 0, "segmentTimeout must be positive");
			this.segmentTimeout = timeout;
			return this;
		}

		Builder fetcher(SegmentFetcher fetcher) {
			this.fetcher = Objects.requireNonNull(fetcher, "fetcher");
			return this;
		}

		/** Reads and checks the playlists: a bad URI or an unsupported playlist fails here. */
		public HLSMTSSource build() throws IOException {
			Objects.requireNonNull(uri, "uri");
			return new HLSMTSSource(uri, HLSPlaylists.segments(uri, variant), readAhead,
					fetcher != null ? fetcher : HLSMTSSource.fetcher(segmentTimeout));
		}
	}
}
