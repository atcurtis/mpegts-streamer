package org.taktik.mpegts;

public class PROGSection {
    int number;
    int pid;
    int pcr_pid;
    long pcr;
    boolean video;
    ESection[] es;

    public PROGSection(int number, int pid) {
        this.number = number;
        this.pid = pid;
    }
}
