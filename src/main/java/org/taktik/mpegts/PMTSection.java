package org.taktik.mpegts;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * A PMT (program map table) section: the PCR PID and elementary streams of one program.
 *
 * <p>Descriptor lengths are read as unsigned bytes, so descriptors of up to 255 bytes are kept whole.
 * {@link #parse} does not check the CRC: {@link SectionAssembler} does, before a section gets here.
 */
public class PMTSection extends PSISection {
	public static final int TABLE_ID = 0x02;

	/** A descriptor: its tag and its bytes, without the tag and length. */
	public record Descriptor(int tag, byte[] data) {
	}

	/** One elementary stream of the program. */
	public static final class PMTStream {
		private final int streamTypeTag;
		private final int pid;
		private final List<Descriptor> descriptors;

		public PMTStream(int streamTypeTag, int pid, List<Descriptor> descriptors) {
			this.streamTypeTag = streamTypeTag;
			this.pid = pid;
			this.descriptors = List.copyOf(descriptors);
		}

		/** The {@code stream_type} byte, e.g. {@code 0x1B} for H.264. */
		public int getStreamTypeTag() {
			return streamTypeTag;
		}

		public int getPid() {
			return pid;
		}

		public List<Descriptor> getDescriptors() {
			return descriptors;
		}
	}

	private final int pcrPid;
	private final List<Descriptor> programDescriptors;
	private final PMTStream[] streams;

	public PMTSection(PSISection psi, int pcrPid, List<Descriptor> programDescriptors, PMTStream[] streams) {
		super(psi);
		this.pcrPid = pcrPid;
		this.programDescriptors = List.copyOf(programDescriptors);
		this.streams = streams.clone();
	}

	public int getProgramNumber() {
		return getSpecificId();
	}

	/** The PCR PID; {@link Constants#NULL_PID} when the program has none. */
	public int getPcrPid() {
		return pcrPid;
	}

	public List<Descriptor> getProgramDescriptors() {
		return programDescriptors;
	}

	public PMTStream[] getStreams() {
		return streams.clone();
	}

	/**
	 * Parses a PMT section from {@code data}, positioned at its {@code table_id}. Bytes after the
	 * section, such as packet stuffing, are ignored.
	 *
	 * @throws IllegalArgumentException if the section is not a PMT, is cut short, or its lengths do not fit
	 */
	public static PMTSection parse(ByteBuffer data) {
		if (data.remaining() < 3) {
			throw new IllegalArgumentException("PMT section shorter than its header");
		}
		int start = data.position();
		int tableId = data.get(start) & 0xff;
		if (tableId != TABLE_ID) {
			throw new IllegalArgumentException("Not a PMT section: table_id " + tableId);
		}
		int sectionLength = ((data.get(start + 1) & 0x0f) << 8) | (data.get(start + 2) & 0xff);
		if (data.remaining() < 3 + sectionLength) {
			throw new IllegalArgumentException("PMT section cut short: needs " + (3 + sectionLength) + " bytes, has "
					+ data.remaining());
		}
		ByteBuffer section = data.slice(start, 3 + sectionLength);
		data.position(start + 3 + sectionLength);
		PSISection psi = PSISection.parse(section);
		if (psi == null || sectionLength < 13) {
			throw new IllegalArgumentException("Malformed PMT section header");
		}
		// PSISection.parse leaves the limit at the end of the section; the last 4 bytes are the CRC.
		section.limit(section.limit() - 4);
		int pcrPid = section.getShort() & Constants.PID_MASK;
		int programInfoLength = section.getShort() & 0x0fff;
		List<Descriptor> programDescriptors = descriptors(read(section, programInfoLength));
		List<PMTStream> streams = new ArrayList<>();
		while (section.hasRemaining()) {
			if (section.remaining() < 5) {
				throw new IllegalArgumentException("PMT stream entry cut short");
			}
			int streamType = section.get() & 0xff;
			int pid = section.getShort() & Constants.PID_MASK;
			int esInfoLength = section.getShort() & 0x0fff;
			streams.add(new PMTStream(streamType, pid, descriptors(read(section, esInfoLength))));
		}
		return new PMTSection(psi, pcrPid, programDescriptors, streams.toArray(PMTStream[]::new));
	}

	private static ByteBuffer read(ByteBuffer buffer, int length) {
		if (length > buffer.remaining()) {
			throw new IllegalArgumentException("PMT descriptor loop of " + length + " bytes overruns the section");
		}
		ByteBuffer part = buffer.slice(buffer.position(), length);
		buffer.position(buffer.position() + length);
		return part;
	}

	private static List<Descriptor> descriptors(ByteBuffer loop) {
		List<Descriptor> descriptors = new ArrayList<>();
		while (loop.hasRemaining()) {
			if (loop.remaining() < 2) {
				throw new IllegalArgumentException("PMT descriptor cut short");
			}
			int tag = loop.get() & 0xff;
			int length = loop.get() & 0xff;
			byte[] bytes = new byte[length];
			read(loop, length).get(bytes);
			descriptors.add(new Descriptor(tag, bytes));
		}
		return descriptors;
	}
}
