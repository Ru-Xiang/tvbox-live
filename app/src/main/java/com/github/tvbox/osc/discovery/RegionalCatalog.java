package com.github.tvbox.osc.discovery;

import com.github.tvbox.osc.api.LiveSourceParser;
import com.github.tvbox.osc.bean.ChannelGroup;
import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.player.MulticastEndpoint;
import com.google.gson.Gson;
import java.util.*;
import java.util.regex.*;
import okhttp3.HttpUrl;

/** 在本地匹配在线索引，地区和运营商均要求精确命中。 */
final class RegionalCatalog {
    static final String BASE = "https://raw.githubusercontent.com/imDazui/Tvlist-awesome-m3u-m3u8/master/";
    static final String INDEX = BASE + "README.md";
    static final String LIVE = "regional-http", MULTICAST = "regional-multicast";
    static final int MAX_PER_TYPE = 800;
    private static final Pattern LINK = Pattern.compile("\\[([^\\]]{1,100})\\]\\(([^\\s)]{1,1024})\\)");
    private static final Pattern LABEL = Pattern.compile("(.{2,10}?)(移动|电信|联通|广电|有线)\\d*(?:IPTV|udp|组播|直播源|m3u8|下载地址)+",
            Pattern.CASE_INSENSITIVE);

    private static final class Source { String region, isp, url; }
    private static final class Index { Source[] sources; }

    static boolean regional(String origin) { return LIVE.equals(origin) || MULTICAST.equals(origin); }

    private static boolean matches(NetworkProfile profile, String region, String isp) {
        return profile.complete() && NetworkProfile.region(profile.region).equals(NetworkProfile.region(region))
                && NetworkProfile.carrier(profile.isp).equals(NetworkProfile.carrier(isp));
    }

    /** 固定库只允许同仓库的播放列表，不执行 README 中的其他链接。 */
    static Set<String> find(NetworkProfile profile, String markdown) {
        Set<String> urls = new LinkedHashSet<>();
        Matcher links = LINK.matcher(markdown);
        while (links.find() && urls.size() < 6) {
            Matcher m = LABEL.matcher(links.group(1));
            if (!m.matches() || !matches(profile, m.group(1), m.group(2))) continue;
            String value = links.group(2);
            if (!value.startsWith(BASE + "m3u/")) continue;
            HttpUrl url = HttpUrl.parse(value);
            if (url != null && url.toString().startsWith(BASE + "m3u/")
                    && url.encodedPath().matches("(?i).+\\.(m3u8?|txt)")) urls.add(url.toString());
        }
        return urls;
    }

    /** 可选自定义 HTTPS 索引，补充社区库未覆盖的授权频道表。 */
    static Set<String> custom(NetworkProfile profile, String json) {
        Set<String> urls = new LinkedHashSet<>();
        Index index = new Gson().fromJson(json, Index.class);
        if (index == null || index.sources == null) throw new IllegalArgumentException("缺少 sources");
        for (Source s : index.sources) {
            if (s != null && matches(profile, s.region, s.isp) && Probe.http(s.url)
                    && s.url.startsWith("https://") && s.url.length() <= 2048) urls.add(s.url);
            if (urls.size() >= 6) break;
        }
        return urls;
    }

    /** 只取转发路径里的组地址，不访问目录提供的第三方 udpxy。 */
    static List<Candidate> parse(NetworkProfile profile, String body, long now) {
        List<Candidate> rows = new ArrayList<>();
        if (!profile.complete() || body.contains("#EXT-X-")) return rows;
        Set<String> seen = new HashSet<>();
        String group = profile.region + profile.isp;
        for (ChannelGroup g : new LiveSourceParser().autoParse(body)) {
            for (LiveChannel c : g.getChannels()) {
                String name = c.getChannelName();
                if (name == null || name.trim().isEmpty() || name.length() > 128 || name.matches(".*\\p{Cntrl}.*")) continue;
                for (String url : c.getSourceUrls()) {
                    if (url.length() > 2048) continue;
                    MulticastEndpoint ep = MulticastEndpoint.parse(url);
                    if (ep == null) ep = MulticastEndpoint.fromRelay(url);
                    if (ep != null) {
                        if (ep.group.startsWith("224.0.0.") || ep.group.startsWith("232.")) continue;
                        url = ep.nativeUrl();
                    } else if (!Probe.http(url) || HttpUrl.get(url).encodedPath().matches("(?i).*/(udp|rtp)/.*")) continue;
                    if (!seen.add(url)) continue;
                    Candidate row = new Candidate(ep == null ? LIVE : MULTICAST, group, name, url);
                    row.seen = now;
                    row.profile = profile.key();
                    rows.add(row);
                    if (rows.size() >= 2 * MAX_PER_TYPE) return rows;
                }
            }
        }
        return rows;
    }

    /** 先排未检测和最久未检测的线路，防止大表每轮只测开头。 */
    static List<Candidate> queue(Collection<Candidate> rows) {
        List<Candidate> queue = new ArrayList<>(rows);
        Collections.sort(queue, (a, b) -> Long.compare(a.tested, b.tested));
        return queue;
    }

    static void reconcile(Map<String, Candidate> pool, List<Candidate> old, List<Candidate> fresh,
                          boolean partial, String profile, long now) {
        Map<String, Candidate> previous = new LinkedHashMap<>();
        for (Candidate c : old) {
            if (profile.equals(c.profile) && c.seen >= now - Candidate.TTL) previous.put(c.key(), c);
        }
        int http = 0, group = 0;
        for (Candidate c : fresh) {
            if (!profile.equals(c.profile) || pool.containsKey(c.key())) continue;
            if (LIVE.equals(c.origin) ? ++http > MAX_PER_TYPE : ++group > MAX_PER_TYPE) continue;
            Candidate existing = previous.get(c.key());
            if (existing != null) {
                c.valid = existing.valid;
                c.tested = existing.tested;
                c.serviceName = existing.serviceName;
            }
            pool.put(c.key(), c);
        }
        if (partial || pool.isEmpty()) {
            for (Candidate c : previous.values()) {
                if (pool.containsKey(c.key())) continue;
                if (LIVE.equals(c.origin) ? ++http > MAX_PER_TYPE : ++group > MAX_PER_TYPE) continue;
                pool.put(c.key(), c);
            }
        }
    }
}
