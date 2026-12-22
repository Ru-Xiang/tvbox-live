package com.github.tvbox.osc.discovery;

import com.google.gson.Gson;
import java.util.Locale;

/** 仅保留地区、运营商和默认传输类型，不保存公网 IP 或原始返回体。 */
public final class NetworkProfile {
    enum Link {
        WIFI("Wi-Fi"), ETHERNET("以太网"), CELLULAR("蜂窝网络"), VPN("VPN"),
        OTHER("其他网络"), OFFLINE("离线");
        final String label;
        Link(String label) { this.label = label; }
    }

    final Link link;
    final boolean automatic;
    public final String region, isp;
    private final String scope;
    final String metricKey;

    NetworkProfile(Link link, boolean automatic, String region, String isp) {
        this.link = link;
        this.automatic = automatic;
        this.region = clean(region);
        this.isp = clean(isp);
        // 兼容旧版家庭网络历史。蜂窝与 VPN 独立保存，缺少归属信息时只使用本次会话。
        scope = !complete() ? "session:" + java.util.UUID.randomUUID()
                : this.region + "\n" + this.isp + (preferHttp() ? "\n" + link.name() : "");
        metricKey = scope + "\n" + link.name();
    }

    static boolean autoByDefault(String region, String isp) {
        return (region.isEmpty() && isp.isEmpty()) || ("上海".equals(region) && "移动".equals(isp));
    }

    boolean preferHttp() {
        return automatic && (link == Link.CELLULAR || link == Link.VPN);
    }

    boolean complete() { return !region.isEmpty() && !isp.isEmpty(); }

    String key() { return scope; }

    public String summary() {
        return (automatic ? "自动" : "手动") + " · " + link.label + " · "
                + (region.isEmpty() ? "地区未知" : region) + " · " + (isp.isEmpty() ? "运营商未知" : isp)
                + (preferHttp() ? " · HTTP 优先" : "");
    }

    static String clean(String value) {
        if (value == null) return "";
        String s = value.replaceAll("\\p{Cntrl}", "").trim();
        return s.length() <= 32 ? s : s.substring(0, 32);
    }

    private static String field(String value) {
        String s = clean(value);
        return s.matches("(?i)未知.*|保留地址|局域网|内网|N/A|unknown|null|-|0") ? "" : s;
    }

    private static final class Reply {
        int ret;
        Data data;
    }

    private static final class Data {
        String prov, city, country, isp;
    }

    static String region(String value) {
        return field(value).replaceFirst("(壮族自治区|回族自治区|维吾尔自治区|自治区|特别行政区|省|市)$", "");
    }

    static String carrier(String value) {
        String isp = field(value);
        String carrier = isp.toLowerCase(Locale.ROOT);
        if (carrier.matches(".*(中国移动|移动通信|china mobile|cmcc).*")) isp = "移动";
        else if (carrier.matches(".*(中国联通|中国联合网络|china unicom).*")) isp = "联通";
        else if (carrier.matches(".*(中国电信|china telecom|chinanet).*")) isp = "电信";
        else if (carrier.contains("中国广电")) isp = "广电";
        return isp;
    }

    static NetworkProfile parse(String body, Link link) {
        try {
            Reply reply = new Gson().fromJson(body, Reply.class);
            if (reply == null || reply.ret != 200 || reply.data == null) return null;
            Data d = reply.data;
            String region = field(d.prov);
            if (region.isEmpty()) region = field(d.city);
            if (region.isEmpty() && !"中国".equals(field(d.country))) region = field(d.country);
            region = region(region);
            String isp = carrier(d.isp);
            if (region.isEmpty() && isp.isEmpty()) return null;
            return new NetworkProfile(link, true, region, isp);
        } catch (RuntimeException invalid) {
            return null;
        }
    }
}
