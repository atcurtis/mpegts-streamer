package org.taktik.mpegts.sources;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PATSection;
import org.taktik.mpegts.PMTSection;
import org.taktik.mpegts.SectionAssembler;

/**
 * Keeps the packets carrying a stream's latest PAT, and the latest PMT of each programme it lists, so
 * they can be sent again when the stream is picked up part way through.
 *
 * <p>Not thread-safe.
 */
final class ProgramTables {
	private static final Logger log = LoggerFactory.getLogger(ProgramTables.class);

	private final SectionAssembler sections = new SectionAssembler();
	private PATSection pat;
	private List<byte[]> patPackets = List.of();
	private final Map<Integer, List<byte[]>> pmtPackets = new LinkedHashMap<>();

	/** Takes the next packet of the stream, in order. */
	void accept(MTSPacket packet) {
		int pid = packet.getPid();
		if (pid != 0 && (pat == null || !pat.containsProgram(pid))) {
			return;
		}
		for (SectionAssembler.Section section : sections.accept(packet)) {
			int tableId = section.data().get(0) & 0xff;
			try {
				if (pid == 0 && tableId == 0x00) {
					PATSection parsed = PATSection.parsePAT(section.data().duplicate());
					pat = parsed;
					patPackets = section.packets();
					pmtPackets.keySet().removeIf(pmtPid -> !parsed.containsProgram(pmtPid));
					sections.retain(p -> p == 0 || parsed.containsProgram(p));
				} else if (pid != 0 && tableId == PMTSection.TABLE_ID) {
					pmtPackets.put(pid, section.packets());
				}
			} catch (RuntimeException e) {
				log.debug("Unreadable table on PID {}", pid, e);
			}
		}
	}

	/** New packets, so that nothing already sent is sent, and changed, twice. */
	List<MTSPacket> copies() {
		List<MTSPacket> out = new ArrayList<>();
		if (pat == null) {
			return out;
		}
		patPackets.forEach(bytes -> out.add(new MTSPacket(ByteBuffer.wrap(bytes.clone()))));
		pmtPackets.values().forEach(packets ->
				packets.forEach(bytes -> out.add(new MTSPacket(ByteBuffer.wrap(bytes.clone())))));
		return out;
	}
}
