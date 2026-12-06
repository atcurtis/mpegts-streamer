package org.taktik.mpegts;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Puts PSI sections (PAT, PMT, …) back together from the TS packets that carry them, one section
 * in progress per PID.
 *
 * <p>A section may span several packets, and a packet may hold the end of one section and the start
 * of others: its {@code pointer_field} says where the first new one begins. A continuation packet
 * with no section in progress, or a section_length over 1021, is ignored. A section whose
 * {@code section_syntax_indicator} is set (PAT, PMT and every other long-form section) must pass its
 * CRC-32/MPEG-2 check, or it is dropped.
 *
 * <p>Not thread-safe.
 */
public final class SectionAssembler {
	private static final Logger log = LoggerFactory.getLogger(SectionAssembler.class);
	private static final int MAX_SECTION_LENGTH = 0x3fd;
	private static final int STUFFING = 0xff;

	/**
	 * A complete section.
	 *
	 * @param data    read-only, from {@code table_id} to the end of the CRC, nothing more
	 * @param packets the whole TS packets that carried it, from the one where it starts to the one
	 *                where it ends
	 */
	public record Section(int pid, ByteBuffer data, List<byte[]> packets) {
	}

	private static final class Partial {
		final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		final List<byte[]> packets = new ArrayList<>();
		int needed = -1;
		boolean bad;

		boolean complete() {
			return needed >= 0 && bytes.size() == needed;
		}

		/** Takes up to what the section still needs from {@code src}; returns how many bytes it took. */
		int take(byte[] src, int offset, int length) {
			int taken = 0;
			while (taken < length && !bad && !complete()) {
				if (needed < 0) {
					bytes.write(src[offset + taken++]);
					if (bytes.size() == 3) {
						byte[] head = bytes.toByteArray();
						int sectionLength = ((head[1] & 0x0f) << 8) | (head[2] & 0xff);
						if (sectionLength > MAX_SECTION_LENGTH) {
							bad = true;
						}
						needed = 3 + sectionLength;
					}
				} else {
					int n = Math.min(length - taken, needed - bytes.size());
					bytes.write(src, offset + taken, n);
					taken += n;
				}
			}
			return taken;
		}

		/** The complete section, or null if it fails its CRC check. */
		Section finish(int pid) {
			byte[] data = bytes.toByteArray();
			boolean syntaxIndicator = (data[1] & 0x80) != 0;
			if (syntaxIndicator && Crc32Mpeg2.compute(data, 0, data.length) != 0) {
				log.debug("Dropping table 0x{} section on PID {}: CRC mismatch", Integer.toHexString(data[0] & 0xff), pid);
				return null;
			}
			return new Section(pid, ByteBuffer.wrap(data).asReadOnlyBuffer(), List.copyOf(packets));
		}
	}

	private final Map<Integer, Partial> inProgress = new HashMap<>();

	/** Adds the next packet of its PID; returns the sections it completes, in order (usually none or one). */
	public List<Section> accept(MTSPacket packet) {
		if (!packet.isContainsPayload()) {
			return List.of();
		}
		int pid = packet.getPid();
		ByteBuffer payloadBuffer = packet.getPayload().duplicate();
		payloadBuffer.rewind();
		byte[] payload = new byte[payloadBuffer.remaining()];
		payloadBuffer.get(payload);
		ByteBuffer raw = packet.getBuffer().duplicate();
		raw.rewind();
		byte[] whole = new byte[Constants.MPEGTS_PACKET_SIZE];
		raw.get(whole);

		List<Section> done = new ArrayList<>(1);
		Partial current = inProgress.get(pid);
		if (!packet.isPayloadUnitStartIndicator()) {
			if (current != null) {
				current.packets.add(whole);
				current.take(payload, 0, payload.length);
				finishIfDone(pid, current, done);
			}
			return done;
		}
		if (payload.length == 0) {
			return done;
		}
		int pointer = payload[0] & 0xff;
		int pos = 1;
		if (current != null) {
			// The bytes before the pointed-to start end the section in progress.
			current.packets.add(whole);
			current.take(payload, pos, Math.min(pointer, payload.length - pos));
			finishIfDone(pid, current, done);
			inProgress.remove(pid);
		}
		pos += pointer;
		while (pos < payload.length && (payload[pos] & 0xff) != STUFFING) {
			Partial next = new Partial();
			next.packets.add(whole);
			pos += next.take(payload, pos, payload.length - pos);
			if (next.bad) {
				break;
			}
			if (!next.complete()) {
				inProgress.put(pid, next);
				break;
			}
			addIfValid(next.finish(pid), done);
		}
		return done;
	}

	/** Drops the section in progress on {@code pid}, if any. */
	public void forget(int pid) {
		inProgress.remove(pid);
	}

	/** Drops the sections in progress on every PID {@code keep} rejects, e.g. PIDs a new PAT no longer lists. */
	public void retain(IntPredicate keep) {
		inProgress.keySet().removeIf(pid -> !keep.test(pid));
	}

	private void finishIfDone(int pid, Partial current, List<Section> done) {
		if (current.bad) {
			inProgress.remove(pid);
		} else if (current.complete()) {
			inProgress.remove(pid);
			addIfValid(current.finish(pid), done);
		}
	}

	private static void addIfValid(Section section, List<Section> done) {
		if (section != null) {
			done.add(section);
		}
	}
}
