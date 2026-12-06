package org.taktik.mpegts;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.BitSet;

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
        if (psi == null || psi.getTableId() != 0x00) {
            throw new IllegalArgumentException("Not a valid PAT section");
        }
        ArrayList<Integer> networkPids = new ArrayList<>();
        ArrayList<PROGSection> programs = new ArrayList<>();

        while(data.remaining() > 4) {
            int programNum = data.getShort() & '\uffff';
            int w = data.getShort();
            int pid = w & Constants.PID_MASK;
            if (programNum == 0) {
                networkPids.add(pid);
            } else {
                programs.add(new PROGSection(programNum, pid));
            }
        }

        return new PATSection(psi, networkPids.stream().mapToInt(Integer::intValue).toArray(), programs.toArray(PROGSection[]::new));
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

    /** Returns the PIDs of the PMTs this PAT lists. */
    public BitSet getProgramPids() {
        BitSet pids = new BitSet();
        for (PROGSection prog: progSections) {
            pids.set(prog.pid);
        }
        return pids;
    }

    /** The programs this PAT lists, in order (network PID entries excluded). */
    public PROGSection[] getPrograms() {
        return progSections.clone();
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
