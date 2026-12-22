package com.github.tvbox.osc.player;

import org.junit.Test;
import static org.junit.Assert.*;

public class ProgramInfoTest {
    private final ProgramInfo info = new ProgramInfo();

    private byte[] section(int... data) {
        byte[] b = new byte[data.length + 4];
        for (int i = 0; i < data.length; i++) b[i] = (byte) data[i];
        b[1] = (byte) (0xb0 | ((b.length - 3) >> 8));
        b[2] = (byte) (b.length - 3);
        int crc = ProgramInfo.crc(b, data.length);
        for (int i = 0; i < 4; i++) b[data.length+i] = (byte) (crc >>> (24 - i * 8));
        return b;
    }

    private void packet(int pid, byte[] section, int start, int length, int cc) {
        byte[] ts = new byte[188];
        ts[0] = 71;
        ts[1] = (byte) ((start == 0 ? 64 : 0) | pid >> 8);
        ts[2] = (byte) pid;
        ts[3] = (byte) (48 | cc);
        ts[4] = (byte) (183 - length - (start == 0 ? 1 : 0));
        System.arraycopy(section, start, ts, 188 - length, length);
        info.accept(ts, 0, ts.length);
    }

    private byte[] sdt() {
        return section(66,0,0,0,1,193,0,0,0,1,255,0,7,255,128,10,
                72,8,1,0,5,21,'C','C','T','V');
    }

    @Test public void joinTablesAndReassembleAcrossPackets() {
        byte[] pat = section(0,0,0,0,1,193,0,0,0,7,225,0);
        byte[] pmt = section(2,0,0,0,7,193,0,0,225,1,240,0,27,225,1,240,0,15,225,2,240,0);
        packet(0, pat, 0, pat.length, 0);
        packet(256, pmt, 0, pmt.length, 0);
        byte[] sdt = sdt();
        packet(17, sdt, 0, 13, 15);
        packet(17, sdt, 13, sdt.length - 13, 0);
        assertEquals("CCTV 节目 7 H.264 AAC", info.description());
    }

    @Test public void rejectBadCrcLostPacketsAndInvalidDescriptors() {
        byte[] bad = sdt();
        bad[20]++;
        packet(17, bad, 0, bad.length, 0);
        assertNull(info.name());
        byte[] good = sdt();
        packet(17, good, 0, 10, 1);
        packet(17, good, 10, good.length - 10, 3);
        assertNull(info.name());
        byte[] invalid = section(66,0,0,0,1,193,0,0,0,1,255,0,7,255,128,5,72,3,1,255,3);
        packet(17, invalid, 0, invalid.length, 4);
        assertNull(info.name());
    }

    @Test public void decodeChineseServiceName() {
        byte[] s = section(66,0,0,0,1,193,0,0,0,1,255,0,7,255,128,10,
                72,8,1,0,5,19,0xc9,0xcf,0xba,0xa3);
        packet(17, s, 0, s.length, 0);
        assertEquals("上海", info.name());
    }
}
