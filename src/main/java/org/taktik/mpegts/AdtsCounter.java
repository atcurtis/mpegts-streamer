package org.taktik.mpegts;

import java.nio.ByteBuffer;

/** Counts the AAC samples in the ADTS frames of one audio PES, a packet at a time. */
public final class AdtsCounter {
	private static final int[] RATES = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000,
			11025, 8000, 7350};
	private final byte[] header = new byte[7];
	private int headerBytes;
	private int skip;
	/** Ticks of frames at an earlier sampling rate, should it change. */
	private long earlierTicks;
	private long samples;
	private int rate;

	private AdtsCounter() {
	}

	/** A counter for the PES this packet starts, or null if its payload isn't ADTS. */
	public static AdtsCounter forPesStart(MTSPacket pesStart) {
		if (!pesStart.isContainsPayload() || pesStart.getPayload() == null || !PesTimestamps.isPesStart(pesStart)) {
			return null;
		}
		ByteBuffer payload = pesStart.getPayload();
		if (!PesTimestamps.hasPts(payload)) {
			return null;
		}
		int from = 9 + (payload.get(8) & 0xff);
		if (from + 2 > payload.limit() || !isSync(payload.get(from), payload.get(from + 1))) {
			return null;
		}
		AdtsCounter counter = new AdtsCounter();
		return counter.accept(payload, from) ? counter : null;
	}

	/** Takes the next packet of the same PES; false if a frame header is malformed. */
	public boolean accept(MTSPacket continuation) {
		if (!continuation.isContainsPayload() || continuation.getPayload() == null) {
			return true;
		}
		return accept(continuation.getPayload(), 0);
	}

	/** Duration of the frames counted so far, 27 MHz ticks (samples x 27e6 / rate). */
	public long ticks() {
		return earlierTicks + (rate == 0 ? 0 : samples * 27_000_000L / rate);
	}

	private static boolean isSync(byte b0, byte b1) {
		return (b0 & 0xff) == 0xff && (b1 & 0xf6) == 0xf0;
	}

	/** Reads {@code payload} from {@code from}; false if what should be a frame header isn't one. */
	private boolean accept(ByteBuffer payload, int from) {
		int i = from;
		int end = payload.limit();
		while (i < end) {
			if (skip > 0) {
				int n = Math.min(skip, end - i);
				skip -= n;
				i += n;
				continue;
			}
			header[headerBytes++] = payload.get(i++);
			if (headerBytes < header.length) {
				continue;
			}
			headerBytes = 0;
			int rateIndex = (header[2] >> 2) & 0xf;
			int length = ((header[3] & 3) << 11) | ((header[4] & 0xff) << 3) | ((header[5] & 0xff) >> 5);
			if (!isSync(header[0], header[1]) || rateIndex >= RATES.length || length < header.length) {
				return false;
			}
			if (RATES[rateIndex] != rate) {
				earlierTicks = ticks();
				samples = 0;
				rate = RATES[rateIndex];
			}
			samples += ((header[6] & 3) + 1) * 1024L;
			skip = length - header.length;
		}
		return true;
	}
}
