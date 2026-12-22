package com.github.tvbox.osc.service;

import com.github.tvbox.osc.api.IptvApiService;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.discovery.Discovery;
import com.github.tvbox.osc.discovery.MulticastHistory;
import com.github.tvbox.osc.discovery.NetworkDefaults;
import com.github.tvbox.osc.discovery.RegionalLibrary;
import com.github.tvbox.osc.App;
import com.orhanobut.hawk.Hawk;

import java.util.ArrayList;
import java.util.HashMap;
import com.github.tvbox.osc.player.MulticastEndpoint;
import java.util.List;
import java.util.Map;

import fi.iki.elonen.NanoHTTPD;
import timber.log.Timber;

/**
 * 扫码配置内置 HTTP 服务器
 *
 * 在局域网内提供一个网页表单，手机扫码后即可在浏览器中编辑：
 * - IPTV-API 地址 / 源格式 / IP 版本 / 自定义源 / 自动更新与间隔
 * - 测速时机 / 测速周期 / 超时 / 并发 / 最低速度
 *
 * 提交后直接写回 Hawk 配置，并通过回调通知 TV 端刷新界面。
 */
public class ConfigHttpServer extends NanoHTTPD {

    /** 默认监听端口 */
    public static final int DEFAULT_PORT = 9978;

    public interface OnConfigSavedListener {
        void onConfigSaved();
    }

    private OnConfigSavedListener listener;

    public ConfigHttpServer(int port) {
        super(port);
    }

    public void setOnConfigSavedListener(OnConfigSavedListener listener) {
        this.listener = listener;
    }

    @Override
    public Response serve(IHTTPSession session) {
        try {
            if (Method.POST.equals(session.getMethod())) {
                Map<String, String> files = new HashMap<>();
                session.parseBody(files);
                Map<String, String> params = flatten(session.getParameters());
                String proxy = trim(params.get("udpxy_base"));
                if (!proxy.isEmpty() && MulticastEndpoint.proxyBase(proxy).isEmpty()) {
                    return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain; charset=utf-8",
                            "udpxy 地址无效，请填写 http://主机:端口 或留空。");
                }
                if (!RegionalLibrary.validIndex(trim(params.get("regional_index")))) {
                    return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain; charset=utf-8",
                            "补充索引应填写 HTTPS 地址或留空");
                }
                saveConfig(params);
                if (listener != null) listener.onConfigSaved();
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", successPage());
            }
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", formPage());
        } catch (Exception e) {
            Timber.e(e, "配置服务器处理请求失败");
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR,
                    "text/html; charset=utf-8", "<h3>服务器错误: " + esc(e.getMessage()) + "</h3>");
        }
    }

    private Map<String, String> flatten(Map<String, List<String>> parameters) {
        Map<String, String> result = new HashMap<>();
        if (parameters == null) return result;
        for (Map.Entry<String, List<String>> e : parameters.entrySet()) {
            if (e.getValue() != null && !e.getValue().isEmpty()) {
                result.put(e.getKey(), e.getValue().get(0));
            }
        }
        return result;
    }

    // ============ 配置读写 ============

    private void saveConfig(Map<String, String> p) {
        if (p.containsKey("udpxy_base")) {
            Hawk.put(HawkConfig.UDPXY_BASE, MulticastEndpoint.proxyBase(p.get("udpxy_base")));
            Hawk.put(HawkConfig.NATIVE_MULTICAST, p.containsKey("native_multicast"));
        }
        if (p.containsKey("iptv_api_url")) {
            Hawk.put(HawkConfig.IPTV_API_URL, trim(p.get("iptv_api_url")));
        }
        if (p.containsKey("source_format")) {
            String f = p.get("source_format");
            Hawk.put(HawkConfig.IPTV_SOURCE_FORMAT, "m3u".equals(f) ? "m3u" : "txt");
        }
        if (p.containsKey("ip_version")) {
            String v = p.get("ip_version");
            Hawk.put(HawkConfig.IPTV_IP_VERSION,
                    ("ipv4".equals(v) || "ipv6".equals(v)) ? v : "all");
        }
        // 复选框未勾选时不会提交，故用是否包含判断
        Hawk.put(HawkConfig.IPTV_AUTO_UPDATE, p.containsKey("auto_update"));

        if (p.containsKey("update_interval")) {
            Hawk.put(HawkConfig.IPTV_UPDATE_INTERVAL, parseInt(p.get("update_interval"), HawkConfig.DEFAULT_UPDATE_INTERVAL, 1, 168));
        }

        if (p.containsKey("custom_sources")) {
            Hawk.put(HawkConfig.IPTV_CUSTOM_SOURCES, toJsonArray(p.get("custom_sources")));
        }
        if (p.containsKey("subscribe_url")) {
            Hawk.put(HawkConfig.IPTV_SUBSCRIBE_LIST_URL, trim(p.get("subscribe_url")));
        }
        if (p.containsKey("alias_url")) {
            Hawk.put(HawkConfig.IPTV_ALIAS_URL, trim(p.get("alias_url")));
        }

        // 频道模板与线路数
        Hawk.put(HawkConfig.IPTV_TEMPLATE_ENABLED, p.containsKey("template_enabled"));
        if (p.containsKey("template_url")) {
            Hawk.put(HawkConfig.IPTV_TEMPLATE_URL, trim(p.get("template_url")));
        }
        if (p.containsKey("urls_limit")) {
            Hawk.put(HawkConfig.IPTV_URLS_LIMIT, parseInt(p.get("urls_limit"), HawkConfig.DEFAULT_URLS_LIMIT, 0, 20));
        }
        if (p.containsKey("epg_url")) {
            Hawk.put(HawkConfig.IPTV_EPG_URL, trim(p.get("epg_url")));
        }

        if (p.containsKey("speed_mode")) {
            String m = p.get("speed_mode");
            int mode = "periodic_prompt".equals(m)
                    ? HawkConfig.SPEED_MODE_PERIODIC_PROMPT : HawkConfig.SPEED_MODE_MANUAL;
            Hawk.put(HawkConfig.SPEED_TEST_MODE, mode);
        }
        if (p.containsKey("speed_interval")) {
            Hawk.put(HawkConfig.SPEED_TEST_INTERVAL, parseInt(p.get("speed_interval"), HawkConfig.DEFAULT_SPEED_TEST_INTERVAL, 1, 168));
        }
        if (p.containsKey("speed_timeout")) {
            Hawk.put(HawkConfig.SPEED_TEST_TIMEOUT, parseInt(p.get("speed_timeout"), HawkConfig.DEFAULT_SPEED_TEST_TIMEOUT, 2, 30));
        }
        if (p.containsKey("speed_concurrency")) {
            Hawk.put(HawkConfig.SPEED_TEST_CONCURRENCY, parseInt(p.get("speed_concurrency"), HawkConfig.DEFAULT_SPEED_TEST_CONCURRENCY, 1, 5));
        }
        if (p.containsKey("min_speed")) {
            Hawk.put(HawkConfig.SPEED_MIN_THRESHOLD, parseInt(p.get("min_speed"), HawkConfig.DEFAULT_SPEED_MIN_THRESHOLD, 0, 1000));
        }
        if (p.containsKey("region") && p.containsKey("isp"))
            NetworkDefaults.configure(p.containsKey("auto_network"), p.get("region"), p.get("isp"));
        if (p.containsKey("regional_index")) {
            RegionalLibrary.save(p.containsKey("regional_enabled"), p.containsKey("regional_auto"),
                    trim(p.get("regional_index")));
            if (p.containsKey("regional_run")) RegionalLibrary.request(true, true);
        }
        if (p.containsKey("discovery_feeds")) {
            Discovery.save(trim(p.get("discovery_feeds")), p.containsKey("discovery_sap"),
                    p.containsKey("discovery_retry"), p.containsKey("discovery_merge"), p.containsKey("discovery_auto"));
            if (p.containsKey("discovery_run")) Discovery.run(App.getInstance());
        }
        Timber.i("已通过扫码网页更新配置");
    }

    /** 将多行文本转为 JSON 数组字符串（与 IptvApiService 的解析格式一致） */
    private String toJsonArray(String multiline) {
        List<String> urls = new ArrayList<>();
        if (multiline != null) {
            for (String line : multiline.split("\\r?\\n")) {
                String u = line.trim();
                if ((u.startsWith("http://") || u.startsWith("https://")) && !urls.contains(u)) {
                    urls.add(u);
                }
            }
        }
        return IptvApiService.buildCustomSourcesJson(urls);
    }

    // ============ 网页生成 ============

    private String formPage() {
        String apiUrl = Hawk.get(HawkConfig.IPTV_API_URL, HawkConfig.DEFAULT_IPTV_API_URL);
        String format = Hawk.get(HawkConfig.IPTV_SOURCE_FORMAT, "txt");
        String ipVersion = Hawk.get(HawkConfig.IPTV_IP_VERSION, "all");
        boolean autoUpdate = Hawk.get(HawkConfig.IPTV_AUTO_UPDATE, true);
        int updateInterval = Hawk.get(HawkConfig.IPTV_UPDATE_INTERVAL, HawkConfig.DEFAULT_UPDATE_INTERVAL);
        String customSources = jsonToLines(Hawk.get(HawkConfig.IPTV_CUSTOM_SOURCES, ""));
        String subscribeUrl = Hawk.get(HawkConfig.IPTV_SUBSCRIBE_LIST_URL, HawkConfig.DEFAULT_SUBSCRIBE_LIST_URL);
        String aliasUrl = Hawk.get(HawkConfig.IPTV_ALIAS_URL, HawkConfig.DEFAULT_ALIAS_URL);
        boolean templateEnabled = Hawk.get(HawkConfig.IPTV_TEMPLATE_ENABLED, false);
        String templateUrl = Hawk.get(HawkConfig.IPTV_TEMPLATE_URL, "");
        int urlsLimit = Hawk.get(HawkConfig.IPTV_URLS_LIMIT, HawkConfig.DEFAULT_URLS_LIMIT);
        String epgUrl = Hawk.get(HawkConfig.IPTV_EPG_URL, HawkConfig.DEFAULT_IPTV_EPG_URL);
        int speedMode = Hawk.get(HawkConfig.SPEED_TEST_MODE, HawkConfig.SPEED_MODE_MANUAL);
        int speedInterval = Hawk.get(HawkConfig.SPEED_TEST_INTERVAL, HawkConfig.DEFAULT_SPEED_TEST_INTERVAL);
        int speedTimeout = Math.max(2, Math.min(30, Hawk.get(HawkConfig.SPEED_TEST_TIMEOUT, HawkConfig.DEFAULT_SPEED_TEST_TIMEOUT)));
        int speedConcurrency = Math.max(1, Math.min(5, Hawk.get(HawkConfig.SPEED_TEST_CONCURRENCY, HawkConfig.DEFAULT_SPEED_TEST_CONCURRENCY)));
        int minSpeed = Hawk.get(HawkConfig.SPEED_MIN_THRESHOLD, HawkConfig.DEFAULT_SPEED_MIN_THRESHOLD);

        return "<!DOCTYPE html><html lang=\"zh-CN\"><head>"
                + "<meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>TVBox 直播 · 配置</title>" + css()
                + "</head><body><div class=\"card\">"
                + "<h1>TVBox 直播 · 手机配置</h1>"
                + "<form method=\"post\" action=\"/\">"

                + section("直播源")
                + field("IPTV-API 地址", input("iptv_api_url", "text", esc(apiUrl), "https://live.fanmingming.com"))
                + field("源格式", select("source_format", new String[][]{
                        {"txt", "TXT 格式"}, {"m3u", "M3U 格式"}}, format))
                + field("IP 版本", select("ip_version", new String[][]{
                        {"all", "自动"}, {"ipv4", "仅 IPv4"}, {"ipv6", "仅 IPv6"}}, ipVersion))
                + field("自定义源（每行一个 URL）",
                        "<textarea name=\"custom_sources\" rows=\"4\" placeholder=\"http://...\">" + esc(customSources) + "</textarea>")
                + field("订阅列表地址（每行一个源 URL）",
                        input("subscribe_url", "text", esc(subscribeUrl), "https://.../subscibelist.txt"))
                + field("频道改名规则地址（alias）",
                        input("alias_url", "text", esc(aliasUrl), "https://.../alias.txt"))
                + checkbox("auto_update", "自动更新直播源", autoUpdate)
                + field("更新间隔（小时）", input("update_interval", "number", String.valueOf(updateInterval), "12"))

                + section("地区频道库")
                + checkbox("regional_enabled", "使用在线地区库（imDazui，按地区和运营商精确匹配）", RegionalLibrary.enabled())
                + checkbox("regional_auto", "非计费网络自动更新和验证（每 24 小时）", Hawk.get(RegionalLibrary.AUTO, true))
                + field("补充 JSON 索引（可选）", input("regional_index", "text", Hawk.get(RegionalLibrary.INDEX, ""), "https://…"))
                + field("匹配结果", esc(RegionalLibrary.status()))
                + checkbox("regional_run", "保存后更新并验证地区频道库", false)
                + section("直播源发现")
                + field("可信订阅目录或运营商 M3U / TXT 地址（每行一个，最多 16 个）",
                        "<textarea name=\"discovery_feeds\" rows=\"4\">" + esc(Hawk.get(Discovery.FEEDS, "")) + "</textarea>")
                + checkbox("discovery_auto", "联网时每 24 小时自动发现", Hawk.get(Discovery.AUTO, false))
                + checkbox("discovery_sap", "接收局域网 SAP 组播公告（12 秒）", Hawk.get(Discovery.SAP, true))
                + checkbox("discovery_retry", "复测历史失效线路", Hawk.get(Discovery.RETRY, true))
                + checkbox("discovery_merge", "合并验证通过的线路", Hawk.get(Discovery.MERGE, true))
                + checkbox("discovery_run", "保存后立即发现", false)
                + section("组播与转发")
                + checkbox("auto_network", "自动识别地区和运营商（通过 IP9 查询公网出口，蜂窝和 VPN 优先 HTTP）",
                        NetworkDefaults.automatic())
                + field("当前网络", esc(NetworkDefaults.current().summary()))
                + field("手动地区（关闭自动识别后使用）", input("region", "text", Hawk.get(MulticastHistory.REGION, ""), "省份或地区"))
                + field("手动运营商", input("isp", "text", Hawk.get(MulticastHistory.ISP, ""), "宽带运营商"))
                + checkbox("native_multicast", "启用原生 UDP / RTP 组播", Hawk.get(HawkConfig.NATIVE_MULTICAST, true))
                + field("udpxy 地址（可选，原生失败后尝试）", input("udpxy_base", "text",
                        esc(Hawk.get(HawkConfig.UDPXY_BASE, "")), "http://192.168.1.1:4022"))
                + section("频道模板与线路")
                + checkbox("template_enabled", "启用频道列表模板（按模板过滤排序）", templateEnabled)
                + field("模板地址（留空或填 demo 用内置模板，或填 TXT 链接）",
                        input("template_url", "text", esc(templateUrl), "demo"))
                + field("单频道最多线路（0=不限制）",
                        input("urls_limit", "number", String.valueOf(urlsLimit), "5"))

                + section("EPG 节目单")
                + field("EPG 地址（diyp JSON 或 XMLTV .xml/.xml.gz）",
                        input("epg_url", "text", esc(epgUrl), "https://live.fanmingming.com"))

                + section("测速")
                + field("测速时机", select("speed_mode", new String[][]{
                        {"manual", "仅手动测速"}, {"periodic_prompt", "周期性：打开时提示"}},
                        speedMode == HawkConfig.SPEED_MODE_PERIODIC_PROMPT ? "periodic_prompt" : "manual"))
                + field("测速周期（小时）", input("speed_interval", "number", String.valueOf(speedInterval), "24"))
                + field("HTTP 精测超时（2～30 秒）", input("speed_timeout", "number", String.valueOf(speedTimeout), "5"))
                + field("HTTP 并发上限（1～5）", input("speed_concurrency", "number", String.valueOf(speedConcurrency), "5"))
                + field("最低速度（KB/s）", input("min_speed", "number", String.valueOf(minSpeed), "50"))

                + "<button type=\"submit\">保存到电视</button>"
                + "</form></div></body></html>";
    }

    private String successPage() {
        return "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>已保存</title>" + css() + "</head><body><div class=\"card\">"
                + "<h1>✅ 配置已保存</h1>"
                + "<p class=\"ok\">设置已写入电视端，可返回电视查看。</p>"
                + "<a class=\"btn\" href=\"/\">继续编辑</a>"
                + "</div></body></html>";
    }

    private String css() {
        return "<style>"
                + "*{box-sizing:border-box}"
                + "body{margin:0;background:#121228;color:#eee;font-family:-apple-system,Segoe UI,Roboto,sans-serif;padding:16px}"
                + ".card{max-width:520px;margin:0 auto;background:#1c1c38;border-radius:14px;padding:20px;box-shadow:0 8px 24px rgba(0,0,0,.4)}"
                + "h1{font-size:20px;margin:0 0 16px;color:#fff}"
                + ".sec{margin:18px 0 8px;color:#a78bfa;font-weight:600;border-bottom:1px solid #2a2a45;padding-bottom:6px}"
                + "label{display:block;margin:12px 0 6px;font-size:14px;color:#bbb}"
                + "input,select,textarea{width:100%;padding:10px;border-radius:8px;border:1px solid #33335a;background:#15152c;color:#fff;font-size:15px}"
                + "textarea{resize:vertical}"
                + ".cb{display:flex;align-items:center;margin:14px 0}"
                + ".cb input{width:auto;margin-right:8px;transform:scale(1.3)}"
                + ".cb label{margin:0}"
                + "button{width:100%;margin-top:22px;padding:14px;border:0;border-radius:10px;background:#7c3aed;color:#fff;font-size:17px;font-weight:600}"
                + "button:active{background:#5b21b6}"
                + ".ok{color:#34d399}"
                + ".btn{display:inline-block;margin-top:16px;color:#a78bfa;text-decoration:none}"
                + "</style>";
    }

    private String section(String title) {
        return "<div class=\"sec\">" + esc(title) + "</div>";
    }

    private String field(String label, String control) {
        return "<label>" + esc(label) + "</label>" + control;
    }

    private String input(String name, String type, String value, String placeholder) {
        return "<input name=\"" + name + "\" type=\"" + type + "\" value=\"" + esc(value)
                + "\" placeholder=\"" + esc(placeholder) + "\">";
    }

    private String select(String name, String[][] options, String selected) {
        StringBuilder sb = new StringBuilder("<select name=\"").append(name).append("\">");
        for (String[] opt : options) {
            sb.append("<option value=\"").append(opt[0]).append("\"")
                    .append(opt[0].equals(selected) ? " selected" : "")
                    .append(">").append(esc(opt[1])).append("</option>");
        }
        sb.append("</select>");
        return sb.toString();
    }

    private String checkbox(String name, String label, boolean checked) {
        return "<div class=\"cb\"><input id=\"" + name + "\" name=\"" + name + "\" type=\"checkbox\""
                + (checked ? " checked" : "") + "><label for=\"" + name + "\">" + esc(label) + "</label></div>";
    }

    // ============ 工具 ============

    private String jsonToLines(String json) {
        // 复用 IptvApiService 的解析，正确处理 URL 中的逗号与转义（如 "\/"）
        StringBuilder sb = new StringBuilder();
        for (String u : IptvApiService.parseCustomSourceUrls(json)) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(u);
        }
        return sb.toString();
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static int parseInt(String s, int def, int min, int max) {
        try {
            int v = Integer.parseInt(s.trim());
            if (v < min) v = min;
            if (v > max) v = max;
            return v;
        } catch (Exception e) {
            return def;
        }
    }
}
