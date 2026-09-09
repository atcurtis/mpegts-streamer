package org.taktik.mpegts;

import java.nio.ByteBuffer;
import java.util.Map;

import com.google.common.collect.Maps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * This class will attempt to fix timestamp discontinuities
 * when switching from one source to another.
 * This should allow for smoother transitions between videos.<br>
 * This class does 3 things:
 * <ol>
 * <li> Rewrite the PCR to be continuous with the previous source</li>
 * <li> Rewrite the PTS of the PES to be continuous with the previous source</li>
 * <li> Rewrite the continuity counter to be continuous with the previous source</li>
 * </ol>
 *
 * Code using this class should call {@link #fixContinuity(MTSPacket)} for each source packet,
 * then {@link #nextSource()} after the last packet of the current source and before the first packet of the next source.
 */
public class ContinuityFixerImpl implements ContinuityFixer {

	private static final Logger LOG = LoggerFactory.getLogger(ContinuityFixerImpl.class);

	private final Map<Integer, ProgInfo> progInfoMap;

	static class ProgInfo {
		final int pid;
		long pts;
		long dts;
		long lastPTSofPreviousSource;
		long lastDTSofPreviousSource;
		long lastPCRofPreviousSource;
		long firstPCRofCurrentSource;
		long firstPTSofCurrentSource;
		long firstDTSofCurrentSource;
		long defaultGap;
		MTSPacket pcrPacket;
		MTSPacket allPacket;
		MTSPacket lastPacketofPreviousSource;
		MTSPacket firstPacketofCurrentSource;
		int continuityFixes;

		public ProgInfo(int pid) {
			this.pid = pid;
		}
	}

	private boolean firstSource;

	public ContinuityFixerImpl() {
		progInfoMap = Maps.newHashMap();
		firstSource = true;
	}

	/**
	 * Signals the {@link ContinuityFixer} that the following
	 * packet will be from another source.
	 * <p/>
	 * Call this method after the last packet of the current source and before the first packet of the next source.
	 */
	public void nextSource() {
		LOG.info("nextSource");

		progInfoMap.forEach((pId, info) -> {
			long gap = 0;
			info.firstPacketofCurrentSource = null;

			if (info.pcrPacket != null) {
				info.lastPCRofPreviousSource = info.pcrPacket.getAdaptationField().getPcr().getValue();
				gap = info.lastPCRofPreviousSource - info.firstPCRofCurrentSource;
			} else {
				info.lastPCRofPreviousSource = Long.MIN_VALUE;
			}

			gap = Math.max(gap, (info.pts - info.firstPTSofCurrentSource) * 300);
			gap = Math.max(gap, (info.dts - info.firstDTSofCurrentSource) * 300);
			info.defaultGap += gap;

			info.lastPTSofPreviousSource = info.pts;
			info.lastDTSofPreviousSource = info.dts;
			info.lastPacketofPreviousSource = info.allPacket;

			info.firstPCRofCurrentSource = Long.MIN_VALUE;
			info.firstPTSofCurrentSource = Long.MIN_VALUE;
			info.firstDTSofCurrentSource = Long.MIN_VALUE;
			info.pts = Long.MIN_VALUE;
			info.dts = Long.MIN_VALUE;
			info.pcrPacket = null;
			info.allPacket = null;




		});
		firstSource = false;
	}

	/**
	 * Fix the continuity of the packet.
	 * <p/>
	 * Call this method for each source packet, in order.
	 *
	 * @param tsPacket The packet to fix.
	 */
	public void fixContinuity(MTSPacket tsPacket) {
		int pid = tsPacket.getPid();
		ProgInfo info = progInfoMap.computeIfAbsent(pid, ProgInfo::new);
		info.allPacket = tsPacket;
		if (info.firstPacketofCurrentSource == null) {
			info.firstPacketofCurrentSource = tsPacket;
			if (!firstSource) {
				MTSPacket lastPacketOfPreviousSource = info.lastPacketofPreviousSource;
				int continuityFix = lastPacketOfPreviousSource == null ? 0 : lastPacketOfPreviousSource.getContinuityCounter() - tsPacket.getContinuityCounter();
				if (tsPacket.isContainsPayload()) {
					continuityFix++;
				}
				info.continuityFixes = continuityFix;
			}
		}
		if (!firstSource) {
			tsPacket.setContinuityCounter((tsPacket.getContinuityCounter() + info.continuityFixes) % 16);
		}
		fixPTS(tsPacket, info);
		fixPCR(tsPacket, info);
	}

	private void fixPCR(MTSPacket tsPacket, ProgInfo info) {
		if (tsPacket.isAdaptationFieldExist() && tsPacket.getAdaptationField() != null) {
			if (tsPacket.getAdaptationField().isPcrFlag()) {
				if (info.firstPCRofCurrentSource == Long.MIN_VALUE) {
					info.firstPCRofCurrentSource = tsPacket.getAdaptationField().getPcr().getValue();
				}
				rewritePCR(tsPacket, info);
				info.pcrPacket = tsPacket;
			}
		}
	}

	private void fixPTS(MTSPacket tsPacket, ProgInfo info) {
		if (tsPacket.isContainsPayload()) {
			ByteBuffer payload = tsPacket.getPayload();
			if (((payload.get(0) & 0xff) == 0) && ((payload.get(1) & 0xff) == 0) && ((payload.get(2) & 0xff) == 1)) {
				int extension = payload.getShort(6) & 0xffff;
				if ((extension & 0x80) != 0) {
					boolean hasDTS = (extension & 0x40) != 0;
					boolean changed = false;

					// PTS is present
					// TODO add payload size check to avoid indexoutofboundexception
					long pts = (((payload.get(9) & 0xEL)) << 29) | (((payload.getShort(10) & 0xFFFEL)) << 14) | ((payload.getShort(12) & 0xFFFEL) >> 1);
					long dts = hasDTS ? (((payload.get(14) & 0xEL)) << 29) | (((payload.getShort(15) & 0xFFFEL)) << 14) | ((payload.getShort(17) & 0xFFFEL) >> 1) : -1;
					if (info.firstPTSofCurrentSource == Long.MIN_VALUE) {
						info.firstPTSofCurrentSource = pts;
					}
					if (hasDTS && info.firstDTSofCurrentSource == Long.MIN_VALUE) {
						info.firstDTSofCurrentSource = dts;
					}

					if (!firstSource) {
						long newPts = Math.round(pts + (getTimeGapPTS(info) / 300.0) + 100 * ((27_000_000L / 300.0) / 1_000.0));
						if (newPts != pts) {
							pts = newPts;
							changed = true;

							if (hasDTS) {
								dts = Math.round(dts + (getTimeGapDTS(info) / 300.0) + 100 * ((27_000_000L / 300.0) / 1_000.0));
								if (dts >= pts) {
									dts = pts - 1800;
									//pts = dts + 1800;
								}
								if (dts <= info.dts) {
									dts = info.dts + 900;
								}
							}
						}
					}
					//if (dts != pts) {
					//	dts = pts - 1800;
					//	changed = true;
					//}

					/*if (hasDTS) {

						if (dts != pts) {
							dts = pts;
							changed = true;
						}
					}*/

					if (changed) {
						payload.put(9, (byte) (0x20 | ((pts & 0x1C0000000L) >> 29) | 0x1));
						payload.putShort(10, (short) (0x1 | ((pts & 0x3FFF8000) >> 14)));
						payload.putShort(12, (short) (0x1 | ((pts & 0x7FFF) << 1)));

						if (hasDTS) {
							payload.put(14, (byte) (0x20 | ((dts & 0x1C0000000L) >> 29) | 0x1));
							payload.putShort(15, (short) (0x1 | ((dts & 0x3FFF8000) >> 14)));
							payload.putShort(17, (short) (0x1 | ((dts & 0x7FFF) << 1)));
						}

						payload.rewind();

					}

					info.pts = pts;
					if (hasDTS) {
						info.dts = dts;
					}
				}
			}
		}
	}

	private long getTimeGapPTS(ProgInfo info) {
		// Try with PCR of the same PID
		long lastPCROfPreviousSource = info.lastPCRofPreviousSource;
		if (lastPCROfPreviousSource == Long.MIN_VALUE) {
			lastPCROfPreviousSource = 0L;
		}
		long firstPCROfCurrentSource = info.firstPCRofCurrentSource;
		if (firstPCROfCurrentSource != Long.MIN_VALUE) {
			return lastPCROfPreviousSource - firstPCROfCurrentSource;
		}

		// Try with PTS of the same PID
		long lastPTSOfPreviousSource = info.lastPTSofPreviousSource;
		if (lastPTSOfPreviousSource == Long.MIN_VALUE) {
			lastPTSOfPreviousSource = 0L;
		}

		long firstPTSofCurrentSource = info.firstPTSofCurrentSource;
		if (firstPTSofCurrentSource != Long.MIN_VALUE) {
			return (lastPTSOfPreviousSource - firstPTSofCurrentSource) * 300;
		}

		return info.defaultGap;
	}

	private long getTimeGapDTS(ProgInfo info) {
		// Try with PCR of the same PID
		long lastPCROfPreviousSource = info.lastPCRofPreviousSource;
		if (lastPCROfPreviousSource == Long.MIN_VALUE) {
			lastPCROfPreviousSource = 0L;
		}
		long firstPCROfCurrentSource = info.firstPCRofCurrentSource;
		if (firstPCROfCurrentSource != Long.MIN_VALUE) {
			return lastPCROfPreviousSource - firstPCROfCurrentSource;
		}

		// Try with DTS of the same PID
		long lastDTSOfPreviousSource = info.lastDTSofPreviousSource;
		if (lastDTSOfPreviousSource == Long.MIN_VALUE) {
			lastDTSOfPreviousSource = 0L;
		}

		long firstDTSofCurrentSource = info.firstDTSofCurrentSource;
		if (firstDTSofCurrentSource != Long.MIN_VALUE) {
			return (lastDTSOfPreviousSource - firstDTSofCurrentSource) * 300;
		}

		return info.defaultGap;
	}

	private void rewritePCR(MTSPacket tsPacket, ProgInfo info) {
		if (firstSource) {
			return;
		}
		long timeGap = getTimeGapPTS(info);
		long pcr = tsPacket.getAdaptationField().getPcr().getValue();
		long newPcr = pcr + timeGap + 100 * ((27_000_000L) / 1_000);
		tsPacket.getAdaptationField().getPcr().setValue(newPcr);
	}
}
