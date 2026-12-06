package org.taktik.mpegts.sources;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.taktik.mpegts.MTSPacket;
import org.taktik.mpegts.PMTSection;
import org.taktik.mpegts.PsiPackets;
import org.taktik.mpegts.TestPackets;

/**
 * Synthetic inputs for {@link ReDubSource}, generated a frame at a time.
 *
 * <p>Programme <i>i</i> (from 0) is programme number <i>i</i>+1, with its PMT on {@code 0x1000+i},
 * H.264 video (and its PCR) on {@code 0x100+2i} and AAC audio on {@code 0x101+2i}. A frame is 40 ms;
 * every PTS leads its PCR by 0.7 s. Continuity counters run on per PID.
 */
final class ReDubStreams {
	/** 40 ms, in 27 MHz ticks. */
	static final long FRAME = 1_080_000L;
	/** 0.7 s, in 90 kHz ticks: how far every PTS leads its PCR. */
	static final long LEAD = 63_000L;
	/** Samples-worth of ADTS frames per audio PES. */
	static final int ADTS_FRAMES = 8;
	static final int ADTS_FRAME_BYTES = 167;
	/** A PID that is neither PSI nor audio nor video: it carries an opaque packet every 25 frames. */
	static final int OTHER_PID = 0x11;

	private ReDubStreams() {
	}

	static int videoPid(int programme) {
		return 0x100 + 2 * programme;
	}

	static int audioPid(int programme) {
		return 0x101 + 2 * programme;
	}

	static int pmtPid(int programme) {
		return 0x1000 + programme;
	}

	/** The 27 MHz time of audio PES {@code k} after its programme's first, AAC at 44.1 kHz. */
	static long audioTime(int k) {
		return TestPackets.aacTicks(ADTS_FRAMES * k);
	}

	/** The PAT and PMTs of {@code programmes} programmes, CCs from 0. */
	static List<MTSPacket> psi(int programmes) {
		int[] pat = new int[2 * programmes];
		for (int i = 0; i < programmes; i++) {
			pat[2 * i] = i + 1;
			pat[2 * i + 1] = pmtPid(i);
		}
		List<MTSPacket> packets = new ArrayList<>(TestPackets.psiPackets(0, TestPackets.patSection(pat)));
		for (int i = 0; i < programmes; i++) {
			packets.addAll(TestPackets.psiPackets(pmtPid(i), TestPackets.pmtSection(i + 1, videoPid(i), audioPid(i), 0)));
		}
		return packets;
	}

	/**
	 * PAT, PMTs, an opaque packet on {@link #OTHER_PID}; then per frame <i>f</i>, per programme: a PCR
	 * of <i>f</i>·40 ms with a video PES, PTS = PCR/300 + 0.7 s, and an audio PES with the same PTS.
	 */
	static ResettableMTSSource video(int programmes, int frames) {
		return video(programmes, frames, new int[programmes], 0);
	}

	/**
	 * As {@link #video(int, int)}, but programme <i>i</i>'s video starts at frame
	 * {@code firstFrame[i]} (before it, its PCRs come without a PES), and every video PES has a DTS
	 * {@code dtsLead90k} before its PTS (none if 0).
	 */
	static ResettableMTSSource video(int programmes, int frames, int[] firstFrame, long dtsLead90k) {
		return new Generated(psi(programmes), programmes, frames, (g, f) -> {
			List<MTSPacket> out = new ArrayList<>();
			if (f % 25 == 0) {
				out.add(g.cc(TestPackets.payload(OTHER_PID)));
			}
			long pcr = f * FRAME;
			long pts = pcr / 300 + LEAD;
			Long dts = dtsLead90k == 0 ? null : pts - dtsLead90k;
			for (int i = 0; i < programmes; i++) {
				out.add(g.cc(f < firstFrame[i] ? TestPackets.pcr(videoPid(i), pcr)
						: TestPackets.pcrWithPes(videoPid(i), pcr, pts, dts)));
				out.add(g.cc(TestPackets.pes(audioPid(i), pts, null)));
			}
			return out;
		});
	}

	/**
	 * As {@link #video(int, int)} (no {@link #OTHER_PID}), with {@code first.length} programmes, but
	 * programme <i>i</i> only sends frames {@code first[i]} to {@code last[i]}: before and after them
	 * it sends nothing, so its first and last PCRs are its own.
	 */
	static ResettableMTSSource videoSpans(int frames, int[] first, int[] last) {
		int programmes = first.length;
		return new Generated(psi(programmes), programmes, frames, (g, f) -> {
			List<MTSPacket> out = new ArrayList<>();
			long pcr = f * FRAME;
			long pts = pcr / 300 + LEAD;
			for (int i = 0; i < programmes; i++) {
				if (f >= first[i] && f <= last[i]) {
					out.add(g.cc(TestPackets.pcrWithPes(videoPid(i), pcr, pts, null)));
					out.add(g.cc(TestPackets.pes(audioPid(i), pts, null)));
				}
			}
			return out;
		});
	}

	/**
	 * PAT and PMTs; then per frame <i>f</i>, per programme: a PCR of {@code firstPcr27} + <i>f</i>·40 ms
	 * with a video PES (PTS = PCR/300 + 0.7 s), then each audio PES now due. Audio PES <i>k</i> is
	 * {@link #ADTS_FRAMES} ADTS frames, PTS ({@code firstPcr27} + {@link #audioTime}(k))/300 + 0.7 s,
	 * sent after the first PCR at or past its time. Programme <i>i</i>'s PES have stream_id 0xC0+<i>i</i>.
	 */
	static ResettableMTSSource audio(int programmes, int frames, long firstPcr27) {
		return audio(programmes, frames, firstPcr27, LEAD, 0);
	}

	/**
	 * As {@link #audio(int, int, long)}, but the audio PTS lead their PCR by {@code lead90k}, and the
	 * audio starts {@code startFrame} frames after the first PCR: audio PES <i>k</i> has PTS
	 * ({@code firstPcr27} + startFrame·40 ms + {@link #audioTime}(k))/300 + lead.
	 */
	static ResettableMTSSource audio(int programmes, int frames, long firstPcr27, long lead90k, int startFrame) {
		long start = startFrame * FRAME;
		return new Generated(psi(programmes), programmes, frames, (g, f) -> {
			List<MTSPacket> out = new ArrayList<>();
			long pcr = firstPcr27 + f * FRAME;
			for (int i = 0; i < programmes; i++) {
				out.add(g.cc(TestPackets.pcrWithPes(videoPid(i), pcr, pcr / 300 + LEAD, null)));
				for (int k = g.nextAudio[i]; start + audioTime(k) <= f * FRAME; k = ++g.nextAudio[i]) {
					long pts = (firstPcr27 + start + audioTime(k)) / 300 + lead90k;
					List<MTSPacket> pes = TestPackets.adtsPes(audioPid(i), pts, ADTS_FRAMES, ADTS_FRAME_BYTES);
					for (int n = 0; n < pes.size(); n++) {
						MTSPacket p = pes.get(n);
						out.add(g.cc(n == 0 ? withStreamId(p, 0xc0 + i) : p));
					}
				}
			}
			return out;
		});
	}

	/** The second audio stream of {@link #audioTwoStreams}. */
	static final int SECOND_AUDIO_PID = 0x105;
	/** ADTS frames per PES of {@link #audioTwoStreams}' second stream. */
	static final int SECOND_ADTS_FRAMES = 5;

	/**
	 * One programme, as {@link #audio(int, int, long)}, but with two AAC streams: {@link #audioPid}(0)
	 * with {@link #ADTS_FRAMES}-frame PES, and {@link #SECOND_AUDIO_PID} with
	 * {@link #SECOND_ADTS_FRAMES}-frame PES. Both start at the first PCR, with the same PTS.
	 */
	static ResettableMTSSource audioTwoStreams(int frames, long firstPcr27) {
		return audioStreams(frames, firstPcr27, videoPid(0), new int[] {audioPid(0), SECOND_AUDIO_PID},
				new int[] {ADTS_FRAMES, SECOND_ADTS_FRAMES});
	}

	/**
	 * One programme, as {@link #audio(int, int, long)}, but with its PCR (and a video PES) on
	 * {@code pcrPid} and its AAC audio on {@code audioPid}, {@link #ADTS_FRAMES}-frame PES.
	 */
	static ResettableMTSSource audioOn(int frames, long firstPcr27, int pcrPid, int audioPid) {
		return audioStreams(frames, firstPcr27, pcrPid, new int[] {audioPid}, new int[] {ADTS_FRAMES});
	}

	/**
	 * As {@link #audioOn}, but the programme is number {@code number} with its PMT on {@code pmtPid}.
	 */
	static ResettableMTSSource audioAs(int number, int pmtPid, int frames, long firstPcr27, int pcrPid, int audioPid) {
		return audioStreams(number, pmtPid, frames, firstPcr27, pcrPid, new int[] {audioPid}, new int[] {ADTS_FRAMES});
	}

	/**
	 * One programme: PCR and video on {@code pcrPid}, and an AAC stream on each of {@code pids}, of
	 * {@code pesFrames} ADTS frames per PES. Every stream starts at the first PCR, with the same PTS.
	 */
	private static ResettableMTSSource audioStreams(int frames, long firstPcr27, int pcrPid, int[] pids, int[] pesFrames) {
		return audioStreams(1, pmtPid(0), frames, firstPcr27, pcrPid, pids, pesFrames);
	}

	private static ResettableMTSSource audioStreams(int number, int pmtPid, int frames, long firstPcr27, int pcrPid,
			int[] pids, int[] pesFrames) {
		int[][] streams = new int[pids.length + 1][];
		streams[0] = new int[] {0x1b, pcrPid};
		for (int s = 0; s < pids.length; s++) {
			streams[s + 1] = new int[] {0x0f, pids[s]};
		}
		return new Generated(psi(number, pmtPid, pcrPid, streams), pids.length, frames, (g, f) -> {
			List<MTSPacket> out = new ArrayList<>();
			long pcr = firstPcr27 + f * FRAME;
			out.add(g.cc(TestPackets.pcrWithPes(pcrPid, pcr, pcr / 300 + LEAD, null)));
			for (int s = 0; s < pids.length; s++) {
				for (int k = g.nextAudio[s]; TestPackets.aacTicks(pesFrames[s] * k) <= f * FRAME; k = ++g.nextAudio[s]) {
					long pts = (firstPcr27 + TestPackets.aacTicks(pesFrames[s] * k)) / 300 + LEAD;
					for (MTSPacket p : TestPackets.adtsPes(pids[s], pts, pesFrames[s], ADTS_FRAME_BYTES)) {
						out.add(g.cc(p));
					}
				}
			}
			return out;
		});
	}

	/**
	 * One programme, as {@link #video(int, int)}, but its PCR is on its audio PID {@link #audioPid}(0):
	 * per frame, an audio PES start carrying the PCR, a video PES (no PCR), then an audio packet
	 * continuing the PES (no PCR).
	 */
	static ResettableMTSSource videoPcrOnAudio(int frames) {
		List<MTSPacket> psi = new ArrayList<>(TestPackets.psiPackets(0, TestPackets.patSection(1, pmtPid(0))));
		byte[] pmt = PsiPackets.pmtSection(1, 0, audioPid(0), List.of(), List.of(
				new PMTSection.PMTStream(0x1b, videoPid(0), List.of()),
				new PMTSection.PMTStream(0x0f, audioPid(0), List.of())));
		for (byte[] b : PsiPackets.packets(pmtPid(0), pmt, 0)) {
			psi.add(new MTSPacket(ByteBuffer.wrap(b)));
		}
		return new Generated(psi, 1, frames, (g, f) -> {
			long pcr = f * FRAME;
			long pts = pcr / 300 + LEAD;
			return List.of(g.cc(TestPackets.pcrWithPes(audioPid(0), pcr, pts, null)),
					g.cc(TestPackets.pes(videoPid(0), pts, null)),
					g.cc(TestPackets.payload(audioPid(0))));
		});
	}

	/**
	 * One programme, as {@link #video(int, int)}, with a third stream in its PMT: private data (type
	 * 0x06) on {@code privatePid}, which carries an opaque packet every frame.
	 */
	static ResettableMTSSource videoWithPrivate(int frames, int privatePid) {
		List<MTSPacket> psi = psi(videoPid(0), new int[] {0x1b, videoPid(0)}, new int[] {0x0f, audioPid(0)},
				new int[] {0x06, privatePid});
		return new Generated(psi, 1, frames, (g, f) -> {
			long pcr = f * FRAME;
			long pts = pcr / 300 + LEAD;
			return List.of(g.cc(TestPackets.pcrWithPes(videoPid(0), pcr, pts, null)),
					g.cc(TestPackets.pes(audioPid(0), pts, null)),
					g.cc(TestPackets.payload(privatePid)));
		});
	}

	/**
	 * One programme, as {@link #video(int, int)}, whose PMT changes before frame {@code changeAt}: its
	 * audio moves to {@code 0x1A1}, and {@link #audioPid}(0) becomes private data (type 0x06) carrying an
	 * opaque packet every frame. The new PMT has version 1.
	 */
	static ResettableMTSSource videoPmtChange(int frames, int changeAt) {
		byte[] changed = pmtSection(1, videoPid(0), new int[] {0x1b, videoPid(0)}, new int[] {0x06, audioPid(0)},
				new int[] {0x0f, 0x1a1});
		changed[5] = (byte) (0xc1 | (1 << 1));
		List<MTSPacket> newPmt = TestPackets.psiPackets(pmtPid(0), changed);
		return new Generated(psi(1), 1, frames, (g, f) -> {
			List<MTSPacket> out = new ArrayList<>();
			if (f == changeAt) {
				newPmt.forEach(p -> out.add(g.cc(p)));
			}
			long pcr = f * FRAME;
			long pts = pcr / 300 + LEAD;
			out.add(g.cc(TestPackets.pcrWithPes(videoPid(0), pcr, pts, null)));
			if (f < changeAt) {
				out.add(g.cc(TestPackets.pes(audioPid(0), pts, null)));
			} else {
				out.add(g.cc(TestPackets.payload(audioPid(0))));
				out.add(g.cc(TestPackets.pes(0x1a1, pts, null)));
			}
			return out;
		});
	}

	/**
	 * Two programmes, as {@link #video(int, int)} (no {@link #OTHER_PID}), but before frame
	 * {@code changeAt} programme 2's PMT changes (version 1) to add private data (type 0x06) on
	 * {@code privatePid}, which then carries an opaque packet every frame.
	 */
	static ResettableMTSSource videoSecondPmtChange(int frames, int changeAt, int privatePid) {
		byte[] changed = pmtSection(2, videoPid(1), new int[] {0x1b, videoPid(1)}, new int[] {0x0f, audioPid(1)},
				new int[] {0x06, privatePid});
		changed[5] = (byte) (0xc1 | (1 << 1));
		List<MTSPacket> newPmt = TestPackets.psiPackets(pmtPid(1), changed);
		return new Generated(psi(2), 2, frames, (g, f) -> {
			List<MTSPacket> out = new ArrayList<>();
			if (f == changeAt) {
				newPmt.forEach(p -> out.add(g.cc(p)));
			}
			long pcr = f * FRAME;
			long pts = pcr / 300 + LEAD;
			for (int i = 0; i < 2; i++) {
				out.add(g.cc(TestPackets.pcrWithPes(videoPid(i), pcr, pts, null)));
				out.add(g.cc(TestPackets.pes(audioPid(i), pts, null)));
			}
			if (f >= changeAt) {
				out.add(g.cc(TestPackets.payload(privatePid)));
			}
			return out;
		});
	}

	/**
	 * One programme, as {@link #video(int, int)}, whose PMT at first also lists private data (type 0x06)
	 * on {@code privatePid}, carrying an opaque packet every frame; before frame {@code endAt} the PMT
	 * changes (version 1) to drop it, and it carries nothing more.
	 */
	static ResettableMTSSource videoPrivateUntil(int frames, int privatePid, int endAt) {
		List<MTSPacket> psi = psi(videoPid(0), new int[] {0x1b, videoPid(0)}, new int[] {0x0f, audioPid(0)},
				new int[] {0x06, privatePid});
		byte[] changed = pmtSection(1, videoPid(0), new int[] {0x1b, videoPid(0)}, new int[] {0x0f, audioPid(0)});
		changed[5] = (byte) (0xc1 | (1 << 1));
		List<MTSPacket> newPmt = TestPackets.psiPackets(pmtPid(0), changed);
		return new Generated(psi, 1, frames, (g, f) -> {
			List<MTSPacket> out = new ArrayList<>();
			if (f == endAt) {
				newPmt.forEach(p -> out.add(g.cc(p)));
			}
			long pcr = f * FRAME;
			long pts = pcr / 300 + LEAD;
			out.add(g.cc(TestPackets.pcrWithPes(videoPid(0), pcr, pts, null)));
			out.add(g.cc(TestPackets.pes(audioPid(0), pts, null)));
			if (f < endAt) {
				out.add(g.cc(TestPackets.payload(privatePid)));
			}
			return out;
		});
	}

	/** The PAT and PMT of one programme (number 1, PMT on {@link #pmtPid}(0)), CCs from 0. */
	private static List<MTSPacket> psi(int pcrPid, int[]... streams) {
		return psi(1, pmtPid(0), pcrPid, streams);
	}

	/** The PAT and PMT of one programme, number {@code number} with its PMT on {@code pmtPid}, CCs from 0. */
	private static List<MTSPacket> psi(int number, int pmtPid, int pcrPid, int[]... streams) {
		List<MTSPacket> psi = new ArrayList<>(TestPackets.psiPackets(0, TestPackets.patSection(number, pmtPid)));
		psi.addAll(TestPackets.psiPackets(pmtPid, pmtSection(number, pcrPid, streams)));
		return psi;
	}

	/** A PMT section (no CRC) of programme {@code number}: PCR on {@code pcrPid}, streams of (type, PID). */
	private static byte[] pmtSection(int number, int pcrPid, int[]... streams) {
		int sectionLength = 9 + 5 * streams.length + 4;
		byte[] s = new byte[3 + sectionLength - 4];
		s[0] = 0x02;
		s[1] = (byte) (0xb0 | (sectionLength >> 8));
		s[2] = (byte) sectionLength;
		s[3] = (byte) (number >> 8);
		s[4] = (byte) number;
		s[5] = (byte) 0xc1;
		s[8] = (byte) (0xe0 | (pcrPid >> 8));
		s[9] = (byte) pcrPid;
		s[10] = (byte) 0xf0;
		int o = 12;
		for (int[] stream : streams) {
			s[o] = (byte) stream[0];
			s[o + 1] = (byte) (0xe0 | (stream[1] >> 8));
			s[o + 2] = (byte) stream[1];
			s[o + 3] = (byte) 0xf0;
			o += 5;
		}
		return s;
	}

	/** The packets in order; reset starts them again. */
	static ResettableMTSSource of(List<MTSPacket> packets) {
		return new ResettableMTSSource() {
			int i;

			@Override
			public MTSPacket nextPacket() {
				return i < packets.size() ? packets.get(i++) : null;
			}

			@Override
			public void reset() {
				i = 0;
			}

			@Override
			public void close() {
			}
		};
	}

	/** A copy of a PES-start packet with no adaptation field, its stream_id set. */
	private static MTSPacket withStreamId(MTSPacket packet, int streamId) {
		byte[] b = TestPackets.bytes(packet);
		b[4 + 3] = (byte) streamId;
		return new MTSPacket(ByteBuffer.wrap(b));
	}

	private interface Frame {
		List<MTSPacket> packets(Generated g, int frame);
	}

	private static final class Generated implements ResettableMTSSource {
		private final List<MTSPacket> psi;
		/** How many audio counters {@link #nextAudio} keeps. */
		private final int programmes;
		private final int frames;
		private final Frame frame;
		private final ArrayDeque<MTSPacket> pending = new ArrayDeque<>();
		private final Map<Integer, Integer> counters = new HashMap<>();
		int[] nextAudio;
		private int next;

		Generated(List<MTSPacket> psi, int programmes, int frames, Frame frame) {
			this.psi = psi;
			this.programmes = programmes;
			this.frames = frames;
			this.frame = frame;
			reset();
		}

		/** A copy of the packet with its PID's next continuity counter (if it has a payload). */
		MTSPacket cc(MTSPacket packet) {
			if (!packet.isContainsPayload()) {
				return packet;
			}
			int cc = counters.merge(packet.getPid(), 1, Integer::sum) - 1;
			byte[] b = TestPackets.bytes(packet);
			b[3] = (byte) ((b[3] & 0xf0) | (cc & 0x0f));
			return new MTSPacket(ByteBuffer.wrap(b));
		}

		@Override
		public MTSPacket nextPacket() {
			while (pending.isEmpty() && next < frames) {
				pending.addAll(frame.packets(this, next++));
			}
			return pending.poll();
		}

		@Override
		public void reset() {
			pending.clear();
			counters.clear();
			nextAudio = new int[programmes];
			next = 0;
			for (MTSPacket p : psi) {
				pending.add(cc(p));
			}
		}

		@Override
		public void close() {
		}
	}
}
