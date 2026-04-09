package org.taktik.mpegts;

public class ESection {
    byte type;
    byte sid;
    byte cont;
    int pid;
    long pts;
    long dts;
    boolean ptsf;
    boolean rand;
    boolean video;
}
