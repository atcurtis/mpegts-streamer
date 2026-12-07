package org.taktik.mpegts.sinks.hls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.TestPackets;

public class VariantSegmenterTest {

	private static final int PMT = 4096;
	private static final int VIDEO = 256;
	private static final int AUDIO = 257;
	private static final long FRAME = 3600; // 25 fps
	private static final long TWO_S = 180_000;
	private static final Instant T0 = Instant.parse("2026-12-06T10:00:00Z");

	@TempDir
	Path dir;

	private final List<VariantSegmenter.Cut> cuts = new ArrayList<>();
	private HLSSinkStore store;
	private VariantSegmenter segmenter;
	private MediaPlaylist playlist;

	@BeforeEach
	void setUp() {
		store = new HLSSinkFileStore(dir);
		build(TWO_S, 6 * 90_000L, new MediaPlaylist(5, 5, 6));
	}

	private void build(long target, long max, MediaPlaylist playlist) {
		this.playlist = playlist;
		segmenter = new VariantSegmenter(0, store, 1, target, max, new RandomAccessKeyFrameDetector(), playlist, T0);
		segmenter.setProgram(1, PMT, VIDEO, TestPackets.bits(PMT, VIDEO, AUDIO));
		segmenter.setPmtPackets(List.of(TestPackets.bytes(TestPackets.pmt(PMT, 0))));
	}

	private void accept(MTSPacket packet) {
		VariantSegmenter.Cut cut = segmenter.accept(packet);
		if (cut != null) {
			cuts.add(cut);
		}
	}

	/** Video frames from {@code from} to {@code to} inclusive, a key frame where pts % keyEvery == 0, each followed by an audio packet. */
	private void frames(long from, long to, long keyEvery) {
		for (long pts = from; pts <= to; pts += FRAME) {
			accept(pts % keyEvery == 0 ? TestPackets.keyFrame(VIDEO, pts) : TestPackets.pes(VIDEO, pts, pts));
			accept(TestPackets.payload(VIDEO));
			accept(TestPackets.pes(AUDIO, pts, null));
		}
	}

	private String playlistText() throws IOException {
		return Files.readString(dir.resolve("out_0.m3u8"));
	}

	private List<byte[]> packets(String file) throws IOException {
		byte[] all = Files.readAllBytes(dir.resolve(file));
		assertEquals(0, all.length % 188);
		List<byte[]> packets = new ArrayList<>();
		for (int i = 0; i < all.length; i += 188) {
			packets.add(java.util.Arrays.copyOfRange(all, i, i + 188));
		}
		return packets;
	}

	private static boolean isKeyFrame(byte[] p) {
		return (p[1] & 0x40) != 0 && (p[3] & 0x20) != 0 && (p[4] & 0xff) > 0 && (p[5] & 0x40) != 0;
	}

	@Test
	public void firstSegmentStartsAtFirstKeyFrame() throws Exception {
		accept(TestPackets.pes(AUDIO, 0, null));
		accept(TestPackets.pes(VIDEO, 0, 0L));
		accept(TestPackets.payload(VIDEO));
		frames(FRAME * 3, FRAME * 30, FRAME * 3);
		segmenter.close();
		List<byte[]> packets = packets("out_0_0.ts");
		assertEquals(0, TestPackets.pid(packets.get(0)));
		assertEquals(PMT, TestPackets.pid(packets.get(1)));
		assertEquals(VIDEO, TestPackets.pid(packets.get(2)));
		assertTrue(isKeyFrame(packets.get(2)));
		assertEquals(FRAME * 3, TestPackets.readPts(packets.get(2)));
		assertEquals(3 + 28 * 3 - 1, packets.size(), "nothing before the key frame was written");
	}

	@Test
	public void pmtCopiesHaveConsecutiveContinuityCounters() throws Exception {
		frames(0, TWO_S, 90_000);
		accept(TestPackets.pmt(PMT, 9)); // the stream's own PMT, mid-segment
		frames(TWO_S + FRAME, 2 * TWO_S, 90_000);
		segmenter.close();
		List<Integer> counters = new ArrayList<>();
		List<Integer> patCounters = new ArrayList<>();
		for (String file : List.of("out_0_0.ts", "out_0_1.ts", "out_0_2.ts")) {
			for (byte[] p : packets(file)) {
				if (TestPackets.pid(p) == PMT) {
					counters.add(p[3] & 0x0f);
				} else if (TestPackets.pid(p) == 0) {
					patCounters.add(p[3] & 0x0f);
				}
			}
		}
		assertEquals(List.of(0, 1, 2, 3), counters);
		assertEquals(List.of(0, 1, 2), patCounters);
	}

	@Test
	public void cutsOnlyAtKeyFramesAfterTarget() throws Exception {
		frames(0, 270_000, 90_000);
		assertEquals(List.of(0L, TWO_S), cuts.stream().map(VariantSegmenter.Cut::startPts90k).toList());
		assertEquals(List.of(0L, 1L), cuts.stream().map(VariantSegmenter.Cut::sequence).toList());
		assertEquals(TWO_S, cuts.get(1).previousEndPts90k());
		assertTrue(playlistText().contains("#EXTINF:2.0,\nout_0_0.ts\n"), playlistText());
		segmenter.close();
		// The last segment is measured by its content: up to the last frame plus one frame.
		assertTrue(playlistText().contains("#EXTINF:1.04,\nout_0_1.ts\n"), playlistText());
	}

	@Test
	public void forcedCutHappensAtNextKeyFrameAndIsDiscontinuous() throws Exception {
		build(2 * TWO_S, 6 * 90_000L, new MediaPlaylist(5, 5, 6));
		frames(0, TWO_S - FRAME, 90_000);
		segmenter.forceCutAtNextKeyFrame();
		frames(1_000_000, 1_000_000 + 10 * FRAME, 1_000_000); // after a jump in the timeline; one key frame
		assertEquals(2, cuts.size());
		assertTrue(cuts.get(1).discontinuity());
		assertFalse(cuts.get(0).discontinuity(), "the first segment isn't tagged");
		assertEquals(TWO_S, cuts.get(1).previousEndPts90k(), "the gap isn't part of the previous segment");
		assertEquals(0, cuts.get(0).previousEndPts90k());
		String text = playlistText();
		assertTrue(text.contains("#EXTINF:2.0,\nout_0_0.ts\n"), "the gap isn't counted: " + text);
		segmenter.close();
		assertTrue(playlistText().matches("(?s).*#EXT-X-DISCONTINUITY\n#EXT-X-PROGRAM-DATE-TIME:[^\n]*\n#EXTINF:0.44,\nout_0_1.ts\n.*"), playlistText());
		String beforeFirst = playlistText().substring(0, playlistText().indexOf("out_0_0.ts"));
		assertFalse(beforeFirst.contains("#EXT-X-DISCONTINUITY\n"), "the first segment isn't tagged: " + beforeFirst);
	}

	@Test
	public void segmentListedOnlyWhenClosed() throws Exception {
		frames(0, TWO_S + FRAME, 90_000);
		assertTrue(Files.exists(dir.resolve("out_0_1.ts")));
		String text = playlistText();
		assertTrue(text.contains("out_0_0.ts") && !text.contains("out_0_1.ts"), text);
	}

	@Test
	public void oldSegmentsAreDeleted() throws Exception {
		build(90_000, 6 * 90_000L, new MediaPlaylist(3, 0, 6));
		frames(0, 450_000, 90_000);
		assertEquals(6, cuts.size());
		assertFalse(Files.exists(dir.resolve("out_0_0.ts")));
		assertFalse(Files.exists(dir.resolve("out_0_1.ts")));
		assertTrue(Files.exists(dir.resolve("out_0_2.ts")));
		assertTrue(playlistText().contains("#EXT-X-MEDIA-SEQUENCE:2\n"), playlistText());
	}

	@Test
	public void programDateTimeFollowsPts() throws Exception {
		frames(TWO_S, 2 * TWO_S, 90_000);
		assertTrue(playlistText().contains("#EXT-X-PROGRAM-DATE-TIME:2026-12-06T10:00:02Z\n#EXTINF:2.0,\nout_0_0.ts"), playlistText());
	}

	@Test
	public void overlongSegmentIsStillCutAtKeyFrame() throws Exception {
		frames(0, 720_000, 720_000);
		assertEquals(List.of(0L, 720_000L), cuts.stream().map(VariantSegmenter.Cut::startPts90k).toList());
		assertTrue(playlistText().contains("#EXTINF:8.0,\nout_0_0.ts"), playlistText());
	}

	@Test
	public void ioErrorAbandonsSegmentAndContinues() throws Exception {
		build(90_000, 6 * 90_000L, new MediaPlaylist(5, 5, 6));
		frames(0, 90_000, 90_000); // segment 0 done, segment 1 open
		assertTrue(dir.toFile().setWritable(false));
		Assumptions.assumeFalse(Files.isWritable(dir), "running as a user who can write anywhere");
		try {
			frames(90_000 + FRAME, 180_000, 90_000); // closes 1; opening 2 fails
		} finally {
			assertTrue(dir.toFile().setWritable(true));
		}
		frames(180_000 + FRAME, 360_000, 90_000); // 3 opens, then 3 closes and 4 opens
		String text = playlistText();
		assertTrue(text.contains("out_0_0.ts\n") && text.contains("out_0_1.ts\n"), text);
		assertFalse(text.contains("out_0_2.ts"), text);
		assertFalse(Files.exists(dir.resolve("out_0_2.ts")));
		assertTrue(text.matches("(?s).*#EXT-X-DISCONTINUITY\n#EXT-X-PROGRAM-DATE-TIME:[^\n]*\n#EXTINF:1.0,\nout_0_3.ts\n.*"), text);
		assertEquals(4, playlist.nextSequence(), "segment 4 is open; 2 was abandoned");
	}

	@Test
	public void ioErrorKeepsTheCutSchedule() throws Exception {
		// 2 s target, key frames every second: an error-free variant cuts at 0, 2, 4 and 6 s.
		frames(0, TWO_S - FRAME, 90_000);
		assertTrue(dir.toFile().setWritable(false));
		Assumptions.assumeFalse(Files.isWritable(dir), "running as a user who can write anywhere");
		try {
			frames(TWO_S, TWO_S, 90_000); // closes 0; opening 1 fails
		} finally {
			assertTrue(dir.toFile().setWritable(true));
		}
		frames(TWO_S + FRAME, 3 * TWO_S, 90_000);
		assertEquals(List.of(0L, TWO_S, 2 * TWO_S, 3 * TWO_S), cuts.stream().map(VariantSegmenter.Cut::startPts90k).toList(),
				"cuts stay on the 2 s schedule, not at the key frame after the failure");
		assertEquals(List.of(0L, 1L, 2L, 3L), cuts.stream().map(VariantSegmenter.Cut::sequence).toList(),
				"the failed segment's cut is still reported, so subtitles keep the same numbers");
		String text = playlistText();
		assertFalse(text.contains("out_0_1.ts"), text);
		assertTrue(text.matches("(?s).*#EXT-X-DISCONTINUITY\n#EXT-X-PROGRAM-DATE-TIME:[^\n]*\n#EXTINF:2.0,\nout_0_2.ts\n.*"), text);
		assertEquals(2 * TWO_S, TestPackets.readPts(packets("out_0_2.ts").get(2)));
	}

	@Test
	public void closeWritesEndlist() throws Exception {
		frames(0, TWO_S, 90_000);
		segmenter.close();
		assertTrue(playlistText().endsWith("out_0_1.ts\n#EXT-X-ENDLIST\n"), playlistText());
		assertTrue(segmenter.hasCompletedSegment());
	}

	@Test
	public void noSegmentUntilFirstClosed() {
		frames(0, TWO_S - FRAME, 90_000);
		assertFalse(segmenter.hasCompletedSegment());
		assertNotNull(cuts.get(0));
	}

	@Test
	public void failedSegmentWriteLeavesNoFile() throws Exception {
		FailingStore failing = new FailingStore(new HLSSinkFileStore(dir), "out_0_1.ts", 3);
		store = failing;
		build(TWO_S, 6 * 90_000L, new MediaPlaylist(5, 5, 6));
		frames(0, TWO_S, 90_000); // 0 done; 1 opens and its 3rd append, the key frame, fails
		assertFalse(store.list().contains("out_0_1.ts"), store.list().toString());
		assertEquals(List.of(false), failing.closes);
		frames(TWO_S + FRAME, 2 * TWO_S, 90_000); // 2 opens at the next cut
		segmenter.close();
		String text = playlistText();
		assertFalse(text.contains("out_0_1.ts"), text);
		assertTrue(text.matches("(?s).*#EXT-X-DISCONTINUITY\n#EXT-X-PROGRAM-DATE-TIME:[^\n]*\n#EXTINF:[^\n]*\nout_0_2.ts\n.*"), text);
	}

	/** Delegates to a real store, but one file's writer fails on its {@code failAt}th append. */
	private static final class FailingStore implements HLSSinkStore {
		private final HLSSinkStore delegate;
		private final String failing;
		private final int failAt;
		final List<Boolean> closes = new ArrayList<>();

		FailingStore(HLSSinkStore delegate, String failing, int failAt) {
			this.delegate = delegate;
			this.failing = failing;
			this.failAt = failAt;
		}

		@Override
		public HLSSinkWriter create(String name, boolean atomic) throws IOException {
			HLSSinkWriter writer = delegate.create(name, atomic);
			if (!name.equals(failing)) {
				return writer;
			}
			return new HLSSinkWriter() {
				private int appends;

				@Override
				public void append(ByteBuffer data) throws IOException {
					if (++appends == failAt) {
						throw new IOException("disk full");
					}
					writer.append(data);
				}

				@Override
				public void close(boolean success) throws IOException {
					closes.add(success);
					writer.close(success);
				}
			};
		}

		@Override
		public void rename(String from, String to) throws IOException {
			delegate.rename(from, to);
		}

		@Override
		public boolean deleteIfExists(String name) throws IOException {
			return delegate.deleteIfExists(name);
		}

		@Override
		public List<String> list() throws IOException {
			return delegate.list();
		}

		@Override
		public int read(String name, long position, byte[] buffer, int offset, int length) throws IOException {
			return delegate.read(name, position, buffer, offset, length);
		}

		@Override
		public java.util.Optional<FileInfo> stat(String name, StatOption... wanted) throws IOException {
			return delegate.stat(name, wanted);
		}
	}
}
