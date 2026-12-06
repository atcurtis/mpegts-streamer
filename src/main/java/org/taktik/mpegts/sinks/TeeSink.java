package org.taktik.mpegts.sinks;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

import com.google.common.base.Preconditions;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PATSection;
import org.taktik.mpegts.PMTSection;

/**
 * Sends everything to several sinks, in the order given: for example the same stream to UDP and to
 * an HLS sink.
 *
 * <p>Each sink gets the same packet object, with its buffer's position and limit as they were when
 * it reached the tee, so a sink that reads the buffer (such as {@link ByteChannelSink}) does not
 * starve the next one. Sinks must not change a packet's bytes.
 *
 * <p>A sink that throws does not stop the others: every sink is called, then the first exception is
 * thrown with any later ones attached as suppressed.
 */
public final class TeeSink implements MTSSink {
	private final List<MTSSink> sinks;

	private TeeSink(List<MTSSink> sinks) {
		this.sinks = sinks;
	}

	/** A tee to {@code sinks}, at least one, none null. */
	public static TeeSink of(MTSSink... sinks) {
		Preconditions.checkArgument(sinks.length > 0, "a tee needs at least one sink");
		for (MTSSink sink : sinks) {
			Objects.requireNonNull(sink, "sink");
		}
		return new TeeSink(List.of(sinks));
	}

	@FunctionalInterface
	private interface Call {
		void on(MTSSink sink) throws Exception;
	}

	/** Calls every sink, then throws the first failure, with the rest suppressed into it. */
	private void each(Call call) throws Exception {
		Exception first = null;
		for (MTSSink sink : sinks) {
			try {
				call.on(sink);
			} catch (Exception e) {
				if (first == null) {
					first = e;
				} else {
					first.addSuppressed(e);
				}
			}
		}
		if (first != null) {
			throw first;
		}
	}

	/** As {@link #each}, for calls that throw no checked exceptions. */
	private void eachUnchecked(Call call) {
		try {
			each(call);
		} catch (RuntimeException e) {
			throw e;
		} catch (Exception e) {
			throw new IllegalStateException(e); // not reached: the calls throw no checked exceptions
		}
	}

	@Override
	public void start(Instant outputTimeZero) {
		eachUnchecked(sink -> sink.start(outputTimeZero));
	}

	@Override
	public void discontinuity(Discontinuity discontinuity) {
		eachUnchecked(sink -> sink.discontinuity(discontinuity));
	}

	@Override
	public void send(MTSPacket packet) throws Exception {
		ByteBuffer buffer = packet.getBuffer();
		int position = buffer.position();
		int limit = buffer.limit();
		each(sink -> {
			buffer.limit(limit).position(position);
			sink.send(packet);
		});
		buffer.limit(limit).position(position);
	}

	@Override
	public void notifyPmtSection(MTSPacket packet, PMTSection pmtSection) {
		eachUnchecked(sink -> sink.notifyPmtSection(packet, pmtSection));
	}

	@Override
	public void notifyPatSection(MTSPacket packet, PATSection patSection) {
		eachUnchecked(sink -> sink.notifyPatSection(packet, patSection));
	}

	@Override
	public void close() throws Exception {
		each(MTSSink::close);
	}
}
