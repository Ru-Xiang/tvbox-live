package com.github.tvbox.osc.discovery;

import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.util.StreamQualityScorer;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;
import okhttp3.HttpUrl;

/** HTTP 采样统一判定。所有速率以有效媒体字节和单调时钟计算。 */
final class StreamProbeEngine {
    interface Reader { Sample read(String url, int cap) throws IOException; }

    static final class Sample {
        final HttpUrl url;
        final byte[] data;
        final long headers, elapsed;
        Sample(HttpUrl url, byte[] data, long headers, long elapsed) {
            this.url = url;
            this.data = data;
            this.headers = headers;
            this.elapsed = elapsed;
        }
    }

    static boolean payload(byte[] b) {
        if (b.length >= 564 && b[0] == 71 && b[188] == 71 && b[376] == 71) return true;
        if (b.length >= 28 && b[0] == 'F' && b[1] == 'L' && b[2] == 'V' && b[3] == 1) {
            int offset = 0;
            for (int i = 5; i <= 8; i++) offset = (offset << 8) | (b[i] & 255);
            if (offset < 9 || offset > b.length - 15) return false;
            for (int i = offset + 4; i <= b.length - 11;) {
                int size = ((b[i+1] & 255) << 16) | ((b[i+2] & 255) << 8) | (b[i+3] & 255);
                if (size > 0 && i + 11 < b.length && (b[i] == 8 || b[i] == 9)) return true;
                i += size + 15;
            }
        }
        // 仅有 ftyp/styp 或初始化段不能证明存在媒体数据。允许 mdat 在采样边界被截断。
        for (int i = 0; i <= b.length - 8;) {
            long size = 0;
            for (int j = 0; j < 4; j++) size = (size << 8) | (b[i + j] & 255);
            String type = new String(b, i + 4, 4, StandardCharsets.US_ASCII);
            if (i == 0 && !type.equals("ftyp") && !type.equals("moof") && !type.equals("styp")
                    && !type.equals("sidx") && !type.equals("emsg")) return false;
            if (type.equals("mdat")) return (size == 0 || size > 8) && i + 8 < b.length;
            if (size < 8 || size > b.length - i) return false;
            i += (int) size;
        }
        return false;
    }

    static boolean playlist(byte[] b) {
        if (b.length < 8 || (b[0] != '#' && b[0] != (byte) 0xef)) return false;
        String s = text(b);
        return s.startsWith("#EXTM3U") && (s.contains("#EXT-X-STREAM-INF:")
                || (s.contains("#EXTINF:") && s.contains("#EXT-X-TARGETDURATION:")))
                && Pattern.compile("(?m)^[^#\\s]").matcher(s).find();
    }

    private static String text(byte[] b) {
        return new String(b, StandardCharsets.UTF_8).replace("\ufeff", "").trim();
    }

    private static String attr(String line, String key) {
        Matcher m = Pattern.compile("(?:[:,])\\s*" + key + "=(\"[^\"]*\"|[^,]+)").matcher(line);
        return m.find() ? m.group(1).replace("\"", "").trim() : null;
    }

    private static List<String> links(Sample sample, boolean master, SpeedTestResult r) throws IOException {
        List<String> urls = new ArrayList<>();
        String tag = null;
        for (String raw : text(sample.data).split("\\r?\\n")) {
            String line = raw.trim();
            if (line.startsWith(master ? "#EXT-X-STREAM-INF:" : "#EXTINF:")) tag = line;
            if (tag == null || line.isEmpty() || line.startsWith("#")) continue;
            HttpUrl next = sample.url.resolve(line);
            if (next == null || next.equals(sample.url) || !Probe.http(next.toString())) throw new IOException("URL");
            if (master) {
                long bw = 0;
                try { bw = Long.parseLong(attr(tag, "BANDWIDTH")); } catch (NumberFormatException ignored) { }
                if (urls.isEmpty() || bw > r.getBandwidth()) {
                    urls.clear();
                    urls.add(next.toString());
                    r.setBandwidth(bw);
                    r.setResolution(attr(tag, "RESOLUTION"));
                    r.setCodecs(attr(tag, "CODECS"));
                }
            } else urls.add(next.toString());
            tag = null;
        }
        if (urls.isEmpty()) throw new IOException("无可用分片");
        return urls;
    }

    static void measure(String url, SpeedTestResult result, boolean detailed, Reader reader) throws IOException {
        int cap = detailed ? 512 * 1024 : 65536;
        Sample first = reader.read(url, cap);
        result.setLatency(Math.max(1, first.headers / 1000000));
        result.setConnectTimeout(result.getLatency());
        long bytes = 0, elapsed = 0;
        if (payload(first.data)) {
            bytes = first.data.length;
            elapsed = first.elapsed;
        } else {
            if (!playlist(first.data)) throw new IOException("无效媒体");
            if (text(first.data).contains("#EXT-X-STREAM-INF:")) {
                first = reader.read(links(first, true, result).get(0), cap);
                if (!playlist(first.data)) throw new IOException("无效子列表");
            }
            List<String> parts = links(first, false, result);
            int count = Math.min(parts.size(), detailed ? 3 : 1);
            int passed = 0;
            StreamQualityScorer.Rates rates = new StreamQualityScorer.Rates();
            IOException last = null;
            long start = System.nanoTime();
            for (int i = parts.size() - count; i < parts.size(); i++) {
                try {
                    Sample part = reader.read(parts.get(i), cap);
                    if (!payload(part.data)) throw new IOException("分片无效");
                    bytes += part.data.length;
                    rates.add(part.data.length * 1e9 / Math.max(1, part.elapsed));
                    passed++;
                } catch (InterruptedIOException timeout) {
                    result.setSegments(count, passed);
                    throw timeout;
                } catch (IOException e) {
                    last = e;
                    if ((passed + parts.size() - i - 1) * 5 < count * 3) break;
                }
            }
            result.setSegments(count, passed);
            if (passed * 5 < count * 3) throw last == null ? new IOException("分片不足") : last;
            rates.finish(result);
            elapsed = System.nanoTime() - start;
        }
        result.setSpeed((bytes / 1024.0) / Math.max(0.001, elapsed / 1e9));
    }
}
