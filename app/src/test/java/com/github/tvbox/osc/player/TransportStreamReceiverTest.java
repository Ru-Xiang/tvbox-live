package com.github.tvbox.osc.player;

import org.junit.Test;
import static org.junit.Assert.*;

public class TransportStreamReceiverTest {
    @Test public void rawPacketsAndRtpWithMarker() {
        byte[] raw = new byte[188 * 7];
        for (int i = 0; i < raw.length; i += 188) raw[i] = 0x47;
        assertEquals(0, TransportStreamReceiver.payloadOffset(raw, raw.length));
        byte[] rtp = new byte[raw.length + 12];
        rtp[0] = (byte) 0x80;
        rtp[1] = (byte) 0xa1;
        System.arraycopy(raw, 0, rtp, 12, raw.length);
        assertEquals(12, TransportStreamReceiver.payloadOffset(rtp, rtp.length));
        rtp[200] = 0;
        assertEquals(-1, TransportStreamReceiver.payloadOffset(rtp, rtp.length));
    }

    @Test public void skipsCsrcExtensionAndPadding() {
        byte[] packet = new byte[12 + 4 + 8 + 188 + 4];
        packet[0] = (byte) 0xb1;
        packet[19] = 1;
        packet[24] = 0x47;
        packet[packet.length - 1] = 4;
        assertEquals(24, TransportStreamReceiver.payloadOffset(packet, packet.length));
        assertEquals(212, TransportStreamReceiver.payloadEnd(packet, packet.length));
        packet[19] = (byte) 0xff;
        assertEquals(-1, TransportStreamReceiver.payloadOffset(packet, packet.length));
        packet[19] = 1;
        packet[packet.length - 1] = 0;
        assertEquals(-1, TransportStreamReceiver.payloadOffset(packet, packet.length));
    }

    @Test public void ignoresInvalidAndTruncatedPackets() {
        byte[] raw = new byte[188];
        raw[0] = 0x47;
        assertEquals(-1, TransportStreamReceiver.payloadOffset(raw, 187));
        assertEquals(-1, TransportStreamReceiver.payloadOffset(raw, 189));
        assertEquals(-1, TransportStreamReceiver.payloadOffset(new byte[200], 200));
    }
}
