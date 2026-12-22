package com.github.tvbox.osc.player;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 有界重组 PAT、PMT 和实际传输流 SDT。多节目流按 PAT 中首个非零节目匹配。 */
public final class ProgramInfo {
    private final Section pat = new Section(), sdt = new Section(), pmt = new Section();
    private final Map<Integer, String> names = new HashMap<>();
    private int service = -1, pmtPid = -1, transport = -1, namedTransport = -1;
    private String video = "", audio = "";

    public String name() {
        if (transport >= 0 && transport != namedTransport) return null;
        if (service < 0 && names.size() == 1) return names.values().iterator().next();
        return names.get(service);
    }

    public String description() {
        return (name() == null ? "" : name()) + (service < 0 ? "" : " 节目 " + service)
                + (video.isEmpty() ? "" : " " + video) + (audio.isEmpty() ? "" : " " + audio);
    }

    public void accept(byte[] data, int offset, int length) {
        if (offset < 0 || length < 188 || length > data.length - offset) return;
        for (int i = offset; i <= offset + length - 188; i += 188) {
            if (data[i] != 71 || (data[i+1] & 128) != 0 || (data[i+3] & 0xd0) != 0x10) continue;
            int pid = word(data, i + 1) & 8191;
            Section section = pid == 0 ? pat : pid == 17 ? sdt : pid == pmtPid ? pmt : null;
            if (section == null) continue;
            int start = i + 4;
            if ((data[i+3] & 32) != 0) start += 1 + (data[start] & 255);
            if (start < i + 188) section.packet(data, start, i + 188, (data[i+1] & 64) != 0, data[i+3] & 15);
        }
    }

    private final class Section {
        final byte[] bytes = new byte[1024];
        int size, next = -1;
        void packet(byte[] data, int pos, int end, boolean unit, int cc) {
            if (cc != next) size = 0;
            next = (cc + 1) & 15;
            if (unit) {
                int skip = data[pos++] & 255;
                if (pos + skip > end) { size = 0; return; }
                if (size > 0) copy(data, pos, pos + skip);
                pos += skip;
                size = 0;
            } else if (size == 0) return;
            while (pos < end) {
                if (size == 0 && data[pos] == -1) break;
                pos = copy(data, pos, end);
            }
        }

        int copy(byte[] data, int pos, int end) {
            while (pos < end) {
                bytes[size++] = data[pos++];
                if (size < 3) continue;
                int total = 3 + (word(bytes, 1) & 4095);
                if (total < 12 || total > bytes.length) { size = 0; return end; }
                if (size == total) {
                    if ((bytes[5] & 1) != 0 && crc(bytes, total) == 0) parse(this, bytes, total - 4);
                    size = 0;
                    return pos;
                }
            }
            return pos;
        }
    }

    private void parse(Section part, byte[] b, int end) {
        int id = word(b, 3);
        if (part == pat && b[0] == 0 && b[6] == 0) {
            transport = id;
            for (int i = 8; i + 4 <= end; i += 4) {
                if (word(b, i) == 0) continue;
                service = word(b, i);
                pmtPid = word(b, i + 2) & 8191;
                break;
            }
        } else if (part == sdt && b[0] == 0x42) {
            if (namedTransport != id) names.clear();
            namedTransport = id;
            for (int i = 11; i + 5 <= end;) {
                int limit = i + 5 + (word(b, i + 3) & 4095);
                if (limit > end) return;
                for (int d = i + 5; d + 2 <= limit;) {
                    int next = d + 2 + (b[d+1] & 255);
                    if (next > limit) return;
                    if (b[d] == 0x48 && d + 5 <= next) {
                        int n = d + 4 + (b[d+3] & 255);
                        if (n < next && n + 1 + (b[n] & 255) == next) {
                            String text = decode(b, n + 1, next - n - 1);
                            if (!text.isEmpty() && names.size() < 128) names.put(word(b, i), text);
                        }
                    }
                    d = next;
                }
                i = limit;
            }
        } else if (part == pmt && b[0] == 2 && id == service && end >= 12) {
            for (int i = 12 + (word(b, 10) & 4095); i + 5 <= end; i += 5 + (word(b, i+3) & 4095)) {
                switch (b[i] & 255) {
                    case 2: video = "MPEG-2"; break;
                    case 27: video = "H.264"; break;
                    case 36: video = "H.265"; break;
                    case 3: case 4: audio = "MPEG Audio"; break;
                    case 15: case 17: audio = "AAC"; break;
                    default: break;
                }
            }
        }
    }

    private static String decode(byte[] b, int pos, int length) {
        if (length <= 0) return "";
        int flag = b[pos] & 255;
        if (flag < 32) { pos++; length--; }
        Charset charset = flag == 17 ? StandardCharsets.UTF_16BE : StandardCharsets.UTF_8;
        String text = new String(b, pos, length, charset);
        if (flag == 19 || (flag >= 32 && text.contains("\ufffd")))
            text = new String(b, pos, length, Charset.forName("GBK"));
        return text.contains("\ufffd") || text.matches("(?s).*\\p{Cntrl}.*") ? "" : text.trim();
    }

    private static int word(byte[] b, int i) { return (b[i] & 255) * 256 + (b[i+1] & 255); }

    static int crc(byte[] data, int length) {
        int crc = -1;
        for (int i = 0; i < length; i++) {
            crc ^= (data[i] & 255) << 24;
            for (int j = 0; j < 8; j++) crc = (crc << 1) ^ (crc < 0 ? 0x04c11db7 : 0);
        }
        return crc;
    }
}
