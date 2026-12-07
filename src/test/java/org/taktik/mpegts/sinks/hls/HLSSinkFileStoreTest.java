package org.taktik.mpegts.sinks.hls;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.taktik.mpegts.sinks.hls.HLSSinkStore.StatOption.WANTS_CRC;
import static org.taktik.mpegts.sinks.hls.HLSSinkStore.StatOption.WANTS_FILESIZE;
import static org.taktik.mpegts.sinks.hls.HLSSinkStore.StatOption.WANTS_LAST_MODIFIED;

import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class HLSSinkFileStoreTest {

	@TempDir
	Path tmp;

	private static ByteBuffer bytes(String text) {
		return ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
	}

	private static long crc(byte[] data, int length) {
		CRC32 crc = new CRC32();
		crc.update(data, 0, length);
		return crc.getValue();
	}

	private static long crc(String text) {
		byte[] data = text.getBytes(StandardCharsets.UTF_8);
		return crc(data, data.length);
	}

	private static void write(HLSSinkStore store, String name, boolean atomic, String text) throws Exception {
		HLSSinkWriter writer = store.create(name, atomic);
		writer.append(bytes(text));
		writer.close(true);
	}

	private static String content(HLSSinkStore store, String name) throws Exception {
		return new String(HLSSinkStores.readAll(store, name), StandardCharsets.UTF_8);
	}

	@Test
	public void createsItsDirectory() {
		Path dir = tmp.resolve("a/b");
		new HLSSinkFileStore(dir);
		assertTrue(Files.isDirectory(dir));
	}

	@Test
	public void directoryThatCannotBeCreatedThrows() throws Exception {
		Path blocker = Files.writeString(tmp.resolve("file"), "x");
		assertThrows(UncheckedIOException.class, () -> new HLSSinkFileStore(blocker.resolve("dir")));
	}

	@Test
	public void nonAtomicWriteIsVisibleWhileOpen() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		HLSSinkWriter writer = store.create("seg.ts", false);
		writer.append(bytes("abc"));
		FileInfo info = store.stat("seg.ts", WANTS_FILESIZE, WANTS_CRC).orElseThrow();
		assertEquals(3, info.length().getAsLong());
		assertEquals(crc("abc"), info.crc32().getAsLong());
		assertTrue(store.list().contains("seg.ts"));
		writer.close(true);
		assertEquals("abc", content(store, "seg.ts"));
	}

	@Test
	public void nonAtomicFailedCloseDeletes() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		HLSSinkWriter writer = store.create("seg.ts", false);
		writer.append(bytes("abc"));
		writer.close(false);
		assertFalse(Files.exists(tmp.resolve("seg.ts")));
		assertFalse(store.list().contains("seg.ts"));
		assertTrue(store.stat("seg.ts").isEmpty());
	}

	@Test
	public void atomicWriteIsInvisibleUntilClosed() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		HLSSinkWriter writer = store.create("out.m3u8", true);
		writer.append(bytes("new"));
		assertTrue(store.stat("out.m3u8", WANTS_FILESIZE).isEmpty());
		assertThrows(NoSuchFileException.class, () -> store.read("out.m3u8", 0, new byte[8], 0, 8));
		assertEquals(List.of(), store.list());
		writer.close(true);
		assertEquals(List.of("out.m3u8"), store.list());
		assertEquals("new", content(store, "out.m3u8"));
		assertEquals(crc("new"), store.stat("out.m3u8", WANTS_CRC).orElseThrow().crc32().getAsLong());
	}

	@Test
	public void atomicWriteOverOldFileShowsOldUntilClosed() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		write(store, "out.m3u8", true, "old");
		HLSSinkWriter writer = store.create("out.m3u8", true);
		writer.append(bytes("newer"));
		FileInfo during = store.stat("out.m3u8", WANTS_FILESIZE, WANTS_CRC).orElseThrow();
		assertEquals(3, during.length().getAsLong());
		assertEquals(crc("old"), during.crc32().getAsLong());
		assertEquals("old", content(store, "out.m3u8"));
		writer.close(false);
		FileInfo after = store.stat("out.m3u8", WANTS_FILESIZE, WANTS_CRC).orElseThrow();
		assertEquals(3, after.length().getAsLong());
		assertEquals(crc("old"), after.crc32().getAsLong());
		assertEquals("old", content(store, "out.m3u8"));
		assertEquals(List.of("out.m3u8"), store.list());
	}

	@Test
	public void tryWithResourcesDiscards() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		try (HLSSinkWriter writer = store.create("seg.ts", false)) {
			writer.append(bytes("abc"));
		}
		assertTrue(store.stat("seg.ts").isEmpty());
		assertFalse(Files.exists(tmp.resolve("seg.ts")));
	}

	@Test
	public void secondCloseDoesNothing() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		HLSSinkWriter writer = store.create("seg.ts", false);
		writer.append(bytes("abc"));
		writer.close(true);
		writer.close(false);
		assertEquals("abc", content(store, "seg.ts"));
	}

	@Test
	public void renameReplacesAndCarriesTheCrc() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		write(store, "a", false, "first");
		write(store, "b", false, "second");
		store.rename("a", "b");
		assertTrue(store.stat("a").isEmpty());
		assertEquals("first", content(store, "b"));
		assertEquals(crc("first"), store.stat("b", WANTS_CRC).orElseThrow().crc32().getAsLong());
	}

	@Test
	public void secondWriterOnAnOpenNameIsRefused() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		write(store, "a", false, "old");
		for (boolean firstAtomic : new boolean[] {true, false}) {
			for (boolean secondAtomic : new boolean[] {true, false}) {
				HLSSinkWriter first = store.create("a", firstAtomic);
				first.append(bytes("AA"));
				assertThrows(IllegalStateException.class, () -> store.create("a", secondAtomic));
				first.append(bytes("AA"));
				first.close(true);
				assertEquals("AAAA", content(store, "a"));
				assertEquals(crc("AAAA"), store.stat("a", WANTS_CRC).orElseThrow().crc32().getAsLong());
			}
		}
		write(store, "a", true, "free again");
		assertEquals("free again", content(store, "a"));
	}

	@Test
	public void renameOfAFileBeingWrittenIsRefused() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		write(store, "other", false, "x");
		HLSSinkWriter writer = store.create("a", false);
		writer.append(bytes("partial"));
		assertThrows(IllegalStateException.class, () -> store.rename("a", "b"));
		assertThrows(IllegalStateException.class, () -> store.rename("other", "a"));
		writer.close(false);
		assertEquals(List.of("other"), store.list());
		store.rename("other", "a");
		assertEquals("x", content(store, "a"));
	}

	@Test
	public void deleteIfExistsReports() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		write(store, "a", false, "x");
		assertTrue(store.deleteIfExists("a"));
		assertFalse(store.deleteIfExists("a"));
	}

	@Test
	public void staleCrcIsNotReturned() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		write(store, "a", false, "x");
		assertEquals(crc("x"), store.stat("a", WANTS_CRC).orElseThrow().crc32().getAsLong());
		store.deleteIfExists("a");
		write(store, "a", false, "y");
		assertEquals(crc("y"), store.stat("a", WANTS_CRC).orElseThrow().crc32().getAsLong());
		write(store, "a", false, "zz");
		assertEquals(crc("zz"), store.stat("a", WANTS_CRC).orElseThrow().crc32().getAsLong());
		write(store, "a", true, "atomic");
		assertEquals(crc("atomic"), store.stat("a", WANTS_CRC).orElseThrow().crc32().getAsLong());
	}

	@Test
	public void crcOfAFileFromAnEarlierRun() throws Exception {
		Files.writeString(tmp.resolve("old.ts"), "earlier run");
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		assertEquals(crc("earlier run"), store.stat("old.ts", WANTS_CRC).orElseThrow().crc32().getAsLong());
	}

	@Test
	public void statFillsOnlyWhatWasAsked() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		write(store, "a", false, "abc");
		FileInfo bare = store.stat("a").orElseThrow();
		assertEquals("a", bare.name());
		assertTrue(bare.length().isEmpty());
		assertTrue(bare.lastModified().isEmpty());
		assertTrue(bare.crc32().isEmpty());
		FileInfo size = store.stat("a", WANTS_FILESIZE).orElseThrow();
		assertEquals(3, size.length().getAsLong());
		assertTrue(size.lastModified().isEmpty());
		assertTrue(size.crc32().isEmpty());
		assertTrue(store.stat("a", WANTS_LAST_MODIFIED).orElseThrow().lastModified().isPresent());
	}

	@Test
	public void readFromAPosition() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		write(store, "a", false, "hello world");
		byte[] buffer = new byte[10];
		assertEquals(5, store.read("a", 6, buffer, 2, 5));
		assertEquals("world", new String(buffer, 2, 5, StandardCharsets.UTF_8));
		assertEquals(-1, store.read("a", 11, buffer, 0, 5));
	}

	@Test
	public void unsafeNamesAreRefused() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		for (String name : List.of("../x", "a/b", "a\\b", "..", "")) {
			assertThrows(IllegalArgumentException.class, () -> store.create(name, false), name);
			assertThrows(IllegalArgumentException.class, () -> store.read(name, 0, new byte[1], 0, 1), name);
			assertThrows(IllegalArgumentException.class, () -> store.stat(name), name);
		}
	}

	@Test
	public void tmpSuffixIsReserved() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		write(store, "a", false, "x");
		String name = "a.tmp";
		assertThrows(IllegalArgumentException.class, () -> store.create(name, false));
		assertThrows(IllegalArgumentException.class, () -> store.create(name, true));
		assertThrows(IllegalArgumentException.class, () -> store.read(name, 0, new byte[1], 0, 1));
		assertThrows(IllegalArgumentException.class, () -> store.stat(name));
		assertThrows(IllegalArgumentException.class, () -> store.deleteIfExists(name));
		assertThrows(IllegalArgumentException.class, () -> store.rename("a", name));
		assertThrows(IllegalArgumentException.class, () -> store.rename(name, "a"));
	}

	@Test
	public void temporariesAreNeverListed() throws Exception {
		Files.writeString(tmp.resolve("left.m3u8.tmp"), "left by a run that died");
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		write(store, "kept", false, "x");
		assertEquals(List.of("kept"), store.list());
	}

	@Test
	public void statWhileAppendingFromAnotherThread() throws Exception {
		HLSSinkStore store = new HLSSinkFileStore(tmp);
		int chunks = 2_000;
		byte[] all = new byte[chunks * 188];
		for (int i = 0; i < all.length; i++) {
			all[i] = (byte) (i * 31 + 7);
		}
		long[] prefixCrc = new long[chunks + 1];
		CRC32 running = new CRC32();
		prefixCrc[0] = running.getValue();
		for (int i = 0; i < chunks; i++) {
			running.update(all, i * 188, 188);
			prefixCrc[i + 1] = running.getValue();
		}
		HLSSinkWriter writer = store.create("seg.ts", false);
		AtomicBoolean done = new AtomicBoolean();
		AtomicReference<String> problem = new AtomicReference<>();
		List<Long> seen = new ArrayList<>();
		Thread reader = new Thread(() -> {
			try {
				while (!done.get()) {
					FileInfo info = store.stat("seg.ts", WANTS_FILESIZE, WANTS_CRC).orElseThrow();
					long length = info.length().getAsLong();
					if (length % 188 != 0) {
						problem.set("length " + length);
						return;
					}
					if (info.crc32().getAsLong() != prefixCrc[(int) (length / 188)]) {
						problem.set("crc at length " + length);
						return;
					}
					seen.add(length);
				}
			} catch (Exception e) {
				problem.set(e.toString());
			}
		});
		reader.start();
		for (int i = 0; i < chunks; i++) {
			writer.append(ByteBuffer.wrap(all, i * 188, 188));
		}
		done.set(true);
		reader.join();
		writer.close(true);
		assertEquals(null, problem.get());
		assertFalse(seen.isEmpty());
		assertArrayEquals(all, HLSSinkStores.readAll(store, "seg.ts"));
		assertEquals(crc(all, all.length), store.stat("seg.ts", WANTS_CRC).orElseThrow().crc32().getAsLong());
	}
}
