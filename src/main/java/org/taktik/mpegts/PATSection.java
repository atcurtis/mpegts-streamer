package org.taktik.mpegts;

import org.jcodec.common.IntArrayList;

import java.nio.ByteBuffer;
import java.util.ArrayList;

public class PATSection extends PSISection {

    private int[] networkPids;
    private PROGSection[] progSections;

    /**
     * A copy constructor
     *
     * @param psi
     */
    public PATSection(PSISection psi, int[] pids, PROGSection[] progs) {
        super(psi.getTableId(), psi.getSpecificId(), psi.getVersionNumber(), psi.getCurrentNextIndicator(), psi.getSectionNumber(), psi.getLastSectionNumber());
        networkPids = pids;
        progSections = progs;
    }

    public static PATSection parsePAT(ByteBuffer data) {
        PSISection psi = PSISection.parse(data);
        IntArrayList networkPids = IntArrayList.createIntArrayList();
        ArrayList<PROGSection> programs = new ArrayList<>();

        while(data.remaining() > 4) {
            int programNum = data.getShort() & '\uffff';
            int w = data.getShort();
            int pid = w & 8191;
            if (programNum == 0) {
                networkPids.add(pid);
            } else {
                programs.add(new PROGSection(programNum, pid));
            }
        }

        return new PATSection(psi, networkPids.toArray(), programs.toArray(PROGSection[]::new));
    }

    public int[] getNetworkPids() {
        return this.networkPids;
    }

    public PROGSection getProgramByPID(int pid) {
        for (PROGSection prog: progSections) {
            if (prog.pid == pid) {
                return prog;
            }
        }
        return null;
    }

    public boolean containsProgram(int pid) {
        for (PROGSection prog: progSections) {
            if (prog.pid == pid) {
                return true;
            }
        }
        return false;
    }
}
