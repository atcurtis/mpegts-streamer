package org.taktik.mpegts;

public class Constants {
	public static final int MPEGTS_PACKET_SIZE = 188;
	public static final byte TS_MARKER = 0x47;

	/** The number of PIDs: a PID is 13 bits, so PID-indexed tables have this many entries. */
	public static final int PID_COUNT = 0x2000;
	/** Selects the 13 PID bits from the 16 bits they are carried in. */
	public static final int PID_MASK = 0x1FFF;
	/** The null packet PID; as a PCR_PID it means the program has no PCR. */
	public static final int NULL_PID = 0x1FFF;
}
