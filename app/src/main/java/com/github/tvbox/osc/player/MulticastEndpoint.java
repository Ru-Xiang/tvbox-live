package com.github.tvbox.osc.player;

import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** IPv4 ASM 地址。保留原订阅键，网络层只使用解析后的组地址和端口。 */
public final class MulticastEndpoint {
    private static final Pattern ADDRESS = Pattern.compile(
            "^(udp|rtp|igmp)://@?([0-9]{1,3}(?:\\.[0-9]{1,3}){3}):([0-9]{1,5})/?(?:[?$#].*)?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RELAY_PATH = Pattern.compile(
            "/(udp|rtp)/([0-9.]+:[0-9]{1,5})/?$", Pattern.CASE_INSENSITIVE);

    /** 只提取标准 ASM 转发路径。带 source@ 的 SSM 不可无损转换为 ASM。 */
    public static MulticastEndpoint fromRelay(String value) {
        if (value == null) return null;
        try {
            URI uri = URI.create(value.trim());
            if (uri.getHost() == null || uri.getUserInfo() != null ||
                    !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) return null;
            Matcher m = RELAY_PATH.matcher(uri.getRawPath());
            return m.find() ? parse(m.group(1) + "://" + m.group(2)) : null;
        } catch (IllegalArgumentException e) { return null; }
    }

    public final String group;
    public final int port;
    public final boolean rtp;

    private MulticastEndpoint(String group, int port, boolean rtp) {
        this.group = group;
        this.port = port;
        this.rtp = rtp;
    }

    public static MulticastEndpoint parse(String url) {
        if (url == null) return null;
        Matcher match = ADDRESS.matcher(url.trim());
        if (!match.matches()) return null;
        String host = match.group(2);
        String[] parts = host.split("\\.");
        int first = Integer.parseInt(parts[0]);
        if (first < 224 || first > 239) return null;
        for (String part : parts) {
            if (Integer.parseInt(part) > 255 || (part.length() > 1 && part.startsWith("0"))) return null;
        }
        int port = Integer.parseInt(match.group(3));
        if (port < 1 || port > 65535) return null;
        return new MulticastEndpoint(host, port, "rtp".equalsIgnoreCase(match.group(1)));
    }

    /** 允许反向代理路径，拒绝嵌入凭据、查询和片段。 */
    public static String proxyBase(String value) {
        if (value == null || value.trim().isEmpty()) return "";
        try {
            URI uri = URI.create(value.trim());
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                    || uri.getFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535) return "";
            return uri.toASCIIString().replaceAll("/+$", "");
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }

    public String relay(String base) {
        return base + (rtp ? "/rtp/" : "/udp/") + group + ":" + port;
    }

    /** 原生接收器自动识别封装，同一组和端口共用健康状态。转发路径仍保留协议。 */
    public static String healthKey(String url) {
        if (url == null || url.startsWith("http")) return url;
        MulticastEndpoint ep = parse(url);
        return ep == null ? url : "udp://" + ep.group + ":" + ep.port;
    }

    public String nativeUrl() {
        return (rtp ? "rtp://" : "udp://") + group + ":" + port;
    }
}
