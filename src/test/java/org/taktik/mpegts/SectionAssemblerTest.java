package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

public class SectionAssemblerTest {

	private static final int PMT = 4096;

	private final SectionAssembler assembler = new SectionAssembler();

	/** A packet on {@code pid} whose payload is {@code payload}, padded with 0xff. */
	private static MTSPacket packet(int pid, boolean unitStart, int cc, byte[] payload) {
		byte[] p = new byte[188];
		Arrays.fill(p, (byte) 0xff);
		p[0] = 0x47;
		p[1] = (byte) ((unitStart ? 0x40 : 0) | ((pid >> 8) & 0x1f));
		p[2] = (byte) pid;
		p[3] = (byte) (0x10 | (cc & 0x0f));
		System.arraycopy(payload, 0, p, 4, payload.length);
		return new MTSPacket(ByteBuffer.wrap(p));
	}

	private static byte[] concat(byte[]... parts) {
		int length = 0;
		for (byte[] part : parts) {
			length += part.length;
		}
		byte[] all = new byte[length];
		int o = 0;
		for (byte[] part : parts) {
			System.arraycopy(part, 0, all, o, part.length);
			o += part.length;
		}
		return all;
	}

	private static byte[] bytes(ByteBuffer data) {
		ByteBuffer copy = data.duplicate();
		byte[] b = new byte[copy.remaining()];
		copy.get(b);
		return b;
	}

	private List<SectionAssembler.Section> feed(List<MTSPacket> packets) {
		List<SectionAssembler.Section> all = new ArrayList<>();
		for (MTSPacket packet : packets) {
			all.addAll(assembler.accept(packet));
		}
		return all;
	}

	@Test
	public void singlePacketSection() {
		byte[] section = TestPackets.withCrc(TestPackets.pmtSection(1, 256, 257, 0));
		List<MTSPacket> packets = TestPackets.psiPackets(PMT, TestPackets.pmtSection(1, 256, 257, 0));
		List<SectionAssembler.Section> sections = feed(packets);
		assertEquals(1, sections.size());
		assertEquals(PMT, sections.get(0).pid());
		assertArrayEquals(section, bytes(sections.get(0).data()), "exactly the section, without stuffing");
		assertEquals(1, sections.get(0).packets().size());
		assertArrayEquals(TestPackets.bytes(packets.get(0)), sections.get(0).packets().get(0));
	}

	@Test
	public void twoPacketSection() {
		byte[] section = TestPackets.withCrc(TestPackets.pmtSection(1, 256, 257, 200));
		List<MTSPacket> packets = TestPackets.psiPackets(PMT, TestPackets.pmtSection(1, 256, 257, 200));
		assertEquals(2, packets.size());
		assertTrue(assembler.accept(packets.get(0)).isEmpty(), "not complete after the first packet");
		List<SectionAssembler.Section> sections = assembler.accept(packets.get(1));
		assertEquals(1, sections.size());
		assertArrayEquals(section, bytes(sections.get(0).data()));
		assertEquals(2, sections.get(0).packets().size());
		assertArrayEquals(TestPackets.bytes(packets.get(1)), sections.get(0).packets().get(1));
	}

	@Test
	public void continuationWithoutAStartIsIgnored() {
		List<MTSPacket> packets = TestPackets.psiPackets(PMT, TestPackets.pmtSection(1, 256, 257, 200));
		assertTrue(assembler.accept(packets.get(1)).isEmpty());
	}

	@Test
	public void newStartDropsAnIncompleteSection() {
		List<MTSPacket> longOne = TestPackets.psiPackets(PMT, TestPackets.pmtSection(1, 256, 257, 200));
		List<MTSPacket> shortOne = TestPackets.psiPackets(PMT, TestPackets.pmtSection(1, 300, 301, 0));
		assertTrue(assembler.accept(longOne.get(0)).isEmpty());
		List<SectionAssembler.Section> sections = assembler.accept(shortOne.get(0));
		assertEquals(1, sections.size());
		assertArrayEquals(TestPackets.withCrc(TestPackets.pmtSection(1, 300, 301, 0)), bytes(sections.get(0).data()));
		assertTrue(assembler.accept(longOne.get(1)).isEmpty(), "the dropped section's tail is ignored");
	}

	@Test
	public void pointerFieldCarriesTheTailOfThePreviousSection() {
		byte[] a = TestPackets.withCrc(TestPackets.pmtSection(1, 256, 257, 200)); // longer than one packet
		byte[] b = TestPackets.withCrc(TestPackets.pmtSection(1, 300, 301, 0));
		int firstPart = 183;
		byte[] tail = Arrays.copyOfRange(a, firstPart, a.length);
		MTSPacket first = packet(PMT, true, 0, concat(new byte[] {0}, Arrays.copyOf(a, firstPart)));
		MTSPacket second = packet(PMT, true, 1, concat(new byte[] {(byte) tail.length}, tail, b));
		List<SectionAssembler.Section> sections = feed(List.of(first, second));
		assertEquals(2, sections.size());
		assertArrayEquals(a, bytes(sections.get(0).data()));
		assertEquals(2, sections.get(0).packets().size());
		assertArrayEquals(b, bytes(sections.get(1).data()));
		assertEquals(1, sections.get(1).packets().size());
	}

	@Test
	public void twoSectionsInOnePacket() {
		byte[] a = TestPackets.withCrc(TestPackets.pmtSection(1, 256, 257, 0));
		byte[] b = TestPackets.withCrc(TestPackets.pmtSection(1, 300, 301, 0));
		List<SectionAssembler.Section> sections = feed(List.of(packet(PMT, true, 0, concat(new byte[] {0}, a, b))));
		assertEquals(2, sections.size());
		assertArrayEquals(a, bytes(sections.get(0).data()));
		assertArrayEquals(b, bytes(sections.get(1).data()));
	}

	@Test
	public void eachPidIsAssembledSeparately() {
		List<MTSPacket> one = TestPackets.psiPackets(PMT, TestPackets.pmtSection(1, 256, 257, 200));
		List<MTSPacket> two = TestPackets.psiPackets(PMT + 1, TestPackets.pmtSection(2, 512, 513, 200));
		assertTrue(assembler.accept(one.get(0)).isEmpty());
		assertTrue(assembler.accept(two.get(0)).isEmpty());
		assertEquals(PMT, assembler.accept(one.get(1)).get(0).pid());
		assertEquals(PMT + 1, assembler.accept(two.get(1)).get(0).pid());
	}

	@Test
	public void forgetDropsAnIncompleteSection() {
		List<MTSPacket> packets = TestPackets.psiPackets(PMT, TestPackets.pmtSection(1, 256, 257, 200));
		assertTrue(assembler.accept(packets.get(0)).isEmpty());
		assembler.forget(PMT);
		assertTrue(assembler.accept(packets.get(1)).isEmpty());
	}

	@Test
	public void sectionLengthBeyondTheLimitIsDropped() {
		byte[] bogus = {0, 0x02, (byte) 0xbf, (byte) 0xff}; // section_length 0xfff > 1021
		assertTrue(feed(List.of(packet(PMT, true, 0, bogus))).isEmpty());
		List<MTSPacket> ok = TestPackets.psiPackets(PMT, TestPackets.pmtSection(1, 256, 257, 0));
		assertEquals(1, feed(ok).size(), "the next section still assembles");
	}
	@Test
	public void sectionWithABadCrcIsDropped() {
		byte[] corrupt = TestPackets.withCrc(TestPackets.pmtSection(1, 256, 257, 0));
		corrupt[corrupt.length - 1] ^= 1;
		assertTrue(feed(List.of(packet(PMT, true, 0, concat(new byte[] {0}, corrupt)))).isEmpty());
		List<MTSPacket> ok = TestPackets.psiPackets(PMT, TestPackets.pmtSection(1, 256, 257, 0));
		assertEquals(1, feed(ok).size(), "the next section still assembles");
	}

	@Test
	public void badCrcDropsOnlyThatSectionOfAPacket() {
		byte[] a = TestPackets.withCrc(TestPackets.pmtSection(1, 256, 257, 0));
		byte[] b = TestPackets.withCrc(TestPackets.pmtSection(1, 300, 301, 0));
		a[8] ^= 0x10; // corrupt a payload byte
		List<SectionAssembler.Section> sections = feed(List.of(packet(PMT, true, 0, concat(new byte[] {0}, a, b))));
		assertEquals(1, sections.size());
		assertArrayEquals(b, bytes(sections.get(0).data()));
	}

	@Test
	public void multiPacketSectionWithABadCrcIsDropped() {
		List<MTSPacket> packets = TestPackets.psiPackets(PMT, TestPackets.pmtSection(1, 256, 257, 200));
		byte[] second = TestPackets.bytes(packets.get(1));
		second[20] ^= 0x01; // inside the section's second part
		assertTrue(assembler.accept(packets.get(0)).isEmpty());
		assertTrue(assembler.accept(new MTSPacket(ByteBuffer.wrap(second))).isEmpty());
	}

	@Test
	public void sectionWithoutSyntaxIndicatorIsNotCrcChecked() {
		// table_id 0x70 (TDT): section_syntax_indicator 0, section_length 5, a UTC time, no CRC.
		byte[] tdt = {0x70, 0x70, 0x05, (byte) 0xe8, 0x1a, 0x12, 0x34, 0x56};
		List<SectionAssembler.Section> sections = feed(List.of(packet(PMT, true, 0, concat(new byte[] {0}, tdt))));
		assertEquals(1, sections.size());
		assertArrayEquals(tdt, bytes(sections.get(0).data()));
	}
}
