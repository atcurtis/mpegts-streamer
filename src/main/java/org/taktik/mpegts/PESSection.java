package org.taktik.mpegts;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;

public class PESSection {
    private static final Logger LOGGER = LoggerFactory.getLogger(PESSection.class);

    private byte sid;

    private boolean ptsf;
    private boolean dtsf;
    private boolean escrf;

    private long pts;
    private long dts;
    private long escr;

    private int extended_stream_id;

    public PESSection(byte sid, boolean ptsf, long pts, boolean dtsf, long dts, int extended_stream_id) {
        this.sid = sid;
        this.ptsf = ptsf;
        this.pts = pts;
        this.dtsf = dtsf;
        this.dts = dts;
        this.extended_stream_id = extended_stream_id;
    }


    public static PESSection parse(ByteBuffer data) {
        byte[] pfx = new byte[3];
        data.get(pfx);
        if (pfx[0] != 0 || pfx[1] != 0 || pfx[2] != 1) {
            LOGGER.atError().log("missing PES start prefix");
            return null;
        }
        int pes_header = data.position();
        byte sid = data.get();
        // PES packet length
        int len = 0xffff & data.getShort();
        if (data.remaining() < len) {
            return null;
        }

        boolean ptsf = false;
        long pts = 0L;
        boolean dtsf = false;
        long dts = 0L;

        int extended_stream_id = -1;

        switch (sid) {
            case (byte) 0xbe:  // padding stream
                return null;
            case (byte) 0xbc:  // program stream map
            case (byte) 0xbf:  // private stream 2
            case (byte) 0xf0:  // ECM stream
            case (byte) 0xf1:  // EMM stream
            case (byte) 0xff:  // program stream directory
            case (byte) 0xf2:  // DSMMC stream
            case (byte) 0xf8:  // ITU-T Rec. H.222.1 type E stream
                break;
            default:
                int flags = 0xffff & data.getInt();
                if ((flags & 0xc000) != 0x8000) {
                    break;
                }
                int hlen = 0xff & data.get();
                if (len > 0) {
                    if (len < 3 + hlen) {
                        LOGGER.atError().log("malformed PES");
                        return null;
                    }
                    len -= 3 + hlen;
                }
                if (data.remaining() < hlen) {
                    return null;
                }
                if ((flags & 0x00c0) == 0x0080) {   // PTS_DTS flag == '10'
                    dtsf = true;
                    dts = parse_pes_pts(data);
                    LOGGER.atDebug().setMessage("ts pes dts:{}").addArgument(pts).log();
                } else if ((flags & 0x00c0) == 0x00c0) {   // PTS_DTS flag == '11'
                    dtsf = true;
                    ptsf = true;
                    pts = parse_pes_pts(data);
                    dts = parse_pes_pts(data);
                    LOGGER.atDebug().setMessage("ts pes dts:{} pts:{}").addArgument(dts).addArgument(pts).log();
                }
                if ((flags & 0x0001) == 0x0001) { // PES estension
                    byte pes_ext = data.get();
                    // skip PES private data, program packet sequence and P-STD buffer
                    int skip = (pes_ext >> 4) & 0x0b;
                    skip += skip & 0x9;
                    data.position(data.position() + skip);
                    if ((pes_ext & 0x41) == 0x01 && data.position() + 2 <= pes_header + hlen) {
                        // PES extension 2;
                        if ((data.get(data.position()) & 0x7f) > 0 && (data.get(data.position() + 1) & 0x80) == 0) {
                            extended_stream_id = 0xff & data.get(data.position() + 1);
                        }
                    }
                }
        }

        return new PESSection(sid, ptsf, pts, dtsf, dts, extended_stream_id);
    }

    private static long parse_pes_pts(ByteBuffer data) {
        int v8 = 0xff & data.get();
        long ts = (v8 & 0x0eL) << 29;
        int v16 = 0xffff & data.getShort();
        ts |= (v16 & 0xfffeL) << 14;
        v16 = 0xffff & data.getShort();
        ts |= v16 >> 1;
        return ts;
    }
}
