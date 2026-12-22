package com.github.tvbox.osc.discovery;

import com.github.tvbox.osc.player.MulticastEndpoint;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** 只接受明文 IPv4 SAP v1 中的单路 MPEG-TS。忽略删除、加密和压缩公告。 */
final class Sap {
    static final String ORIGIN = "SAP";
    static Candidate parse(byte[] data, int size) {
        if (size < 9 || size > data.length || (data[0] & 0xf7) != 0x20) return null;
        int start = 8 + 4 * (data[1] & 255);
        if (start >= size) return null;
        String sdp = new String(data, start, size - start, StandardCharsets.UTF_8);
        if (sdp.regionMatches(true, 0, "application/sdp\0", 0, 16)) sdp = sdp.substring(16);
        if (!sdp.startsWith("v=0\n") && !sdp.startsWith("v=0\r\n")) return null;
        String name = "", host = "", port = "", format = "";
        boolean media = false, rtp = false, mapped = false, selected = false;
        for (String line : sdp.split("\\r?\\n")) {
            if (line.startsWith("s=") && !media) name = line.substring(2).trim();
            if (line.startsWith("m=")) {
                if (selected) break;
                media = true;
                String[] fields = line.substring(2).trim().split("\\s+");
                if (fields.length != 4 || !"video".equals(fields[0])) continue;
                port = fields[1];
                rtp = "RTP/AVP".equalsIgnoreCase(fields[2]);
                if (!rtp && !"udp".equalsIgnoreCase(fields[2])) continue;
                format = fields[3];
                mapped = rtp ? "33".equals(format) : format.matches("(?i)33|mp2t|mpegts");
                selected = true;
            } else if (!media || selected) {
                if (line.startsWith("c=")) {
                    String[] fields = line.trim().split("\\s+");
                    host = fields.length == 3 && "c=IN".equals(fields[0]) && "IP4".equals(fields[1])
                            && fields[2].matches("[0-9.]+(/[0-9]{1,3})?") ? fields[2].split("/")[0] : "";
                }
                if (selected && rtp && line.startsWith("a=rtpmap:" + format + " ")) {
                    mapped = line.toUpperCase(Locale.ROOT).endsWith(" MP2T/90000");
                }
                if (line.startsWith("a=source-filter:") || line.equals("a=inactive")) return null;
            }
        }
        if (!selected || !mapped || !port.matches("[0-9]{1,5}") || name.isEmpty()
                || name.length() > 128 || name.matches(".*\\p{Cntrl}.*")) return null;
        MulticastEndpoint ep = MulticastEndpoint.parse((rtp ? "rtp://" : "udp://") + host + ":" + port);
        if (ep == null || host.startsWith("224.0.0.") || host.startsWith("232.")) return null;
        return new Candidate(ORIGIN, "组播", name, ep.nativeUrl());
    }
}
