package com.github.tvbox.osc.api;

import android.text.TextUtils;

import com.github.tvbox.osc.bean.EpgProgram;
import com.github.tvbox.osc.util.ChannelNameMatcher;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import timber.log.Timber;

/**
 * EPG 节目单服务
 *
 * 使用 diyp / 百川 JSON 接口（应用最广），形如：
 *   https://host/?ch=频道名&date=2024-01-01
 * 返回示例：
 *   {"date":"2024-01-01","channel_name":"CCTV1",
 *    "epg_data":[{"start":"06:00","end":"07:00","title":"朝闻天下"}, ...]}
 *
 * 结果按频道名 + 日期缓存，避免频繁请求。
 */
public class EpgService {

    private static volatile EpgService instance;

    private final OkHttpClient client;
    private final ExecutorService executor;
    private final ConcurrentHashMap<String, List<EpgProgram>> cache = new ConcurrentHashMap<>();
    /** 每个请求入口（slot）最近一次提交的请求；新请求到来时取消同入口的旧请求 */
    private final ConcurrentHashMap<String, EpgRequest> latestBySlot = new ConcurrentHashMap<>();
    /** XMLTV 索引构建锁：并发请求只下载、解析一次，其余等待后直接查询 */
    private final Object xmltvLock = new Object();

    /** 并发请求数：换台时当前频道的请求不必排在已过时的请求之后 */
    private static final int EPG_CONCURRENCY = 3;
    /** 播放界面信息栏（当前频道今日节目） */
    private static final String SLOT_PLAYING = "playing";
    /** 指定日期查询（节目单弹窗翻日期） */
    private static final String SLOT_QUERY = "query";
    /** 上次使用的 EPG 地址；地址变更时清空缓存，避免继续展示旧源的节目单 */
    private volatile String lastEpgBase;

    /** XMLTV 解析索引缓存：整份 XMLTV 只下载、解析一次，换台时直接查询 */
    private volatile XmltvIndex xmltvIndex;
    /** XMLTV 索引有效期 */
    private static final long XMLTV_TTL_MS = 6 * 3600 * 1000L;

    public interface EpgCallback {
        void onEpgLoaded(List<EpgProgram> programs, EpgProgram current);
        void onEpgError(String msg);
    }

    private EpgService() {
        client = new OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build();
        executor = Executors.newFixedThreadPool(EPG_CONCURRENCY);
    }

    public static EpgService getInstance() {
        if (instance == null) {
            synchronized (EpgService.class) {
                if (instance == null) instance = new EpgService();
            }
        }
        return instance;
    }

    /**
     * 异步加载某频道今日节目单
     */
    public void loadEpg(String channelName, EpgCallback callback) {
        load(channelName, todayDate(), SLOT_PLAYING, callback);
    }

    /**
     * 异步加载某频道指定日期的节目单。
     *
     * @param date 日期，格式 yyyy-MM-dd
     */
    public void loadEpg(String channelName, String date, EpgCallback callback) {
        load(channelName, date, SLOT_QUERY, callback);
    }

    /**
     * 同一 slot 内"后发优先"：快速连续换台/翻日期时，排队中尚未开始的旧请求直接丢弃（不回调），
     * 已在执行的旧请求照常完成并写入缓存。
     */
    private void load(String channelName, String date, String slot, EpgCallback callback) {
        boolean enabled = Hawk.get(HawkConfig.IPTV_ENABLE_EPG, true);
        if (!enabled || TextUtils.isEmpty(channelName)) {
            if (callback != null) callback.onEpgError("EPG 未启用");
            return;
        }
        if (TextUtils.isEmpty(date)) date = todayDate();

        String base = Hawk.get(HawkConfig.IPTV_EPG_URL, HawkConfig.DEFAULT_IPTV_EPG_URL);
        if (base != null && !base.equals(lastEpgBase)) {
            if (lastEpgBase != null) clearCache();
            lastEpgBase = base;
        }

        final String queryDate = date;
        final String cacheKey = channelName + "@" + queryDate;

        List<EpgProgram> cached = cache.get(cacheKey);
        if (cached != null) {
            if (callback != null) callback.onEpgLoaded(cached, findCurrentForDate(cached, queryDate));
            return;
        }

        final EpgRequest req = new EpgRequest();
        req.future = executor.submit(() -> {
            if (req.cancelled) return;
            try {
                List<EpgProgram> programs = fetchEpg(channelName, queryDate, req);
                if (req.cancelled && programs.isEmpty()) return;
                if (programs.isEmpty()) {
                    if (callback != null) callback.onEpgError("暂无节目单");
                    return;
                }
                cache.put(cacheKey, programs);
                if (callback != null) callback.onEpgLoaded(programs, findCurrentForDate(programs, queryDate));
            } catch (Throwable e) {
                // 被新请求取消导致的 "Canceled" 异常属正常流程，不提示错误
                if (req.cancelled) return;
                Timber.w(e, "加载 EPG 失败: %s @ %s", channelName, queryDate);
                if (callback != null) {
                    try { callback.onEpgError("EPG 获取失败"); } catch (Exception ignore) {}
                }
            }
        });
        EpgRequest previous = latestBySlot.put(slot, req);
        if (previous != null) previous.cancel();
    }

    /**
     * 单次 EPG 请求的取消句柄：排队中的直接不执行；执行中的中止其 OkHttp Call
     * （同步 execute 不响应线程中断，必须调用 Call.cancel 才能立即返回）。
     */
    private static class EpgRequest {
        volatile Future<?> future;
        volatile Call call;
        volatile boolean cancelled;

        /** 先登记再检查，避免取消发生在登记前而漏掉 */
        void attach(Call c) {
            call = c;
            if (cancelled) c.cancel();
        }

        void cancel() {
            cancelled = true;
            Future<?> f = future;
            if (f != null) f.cancel(false);
            Call c = call;
            if (c != null) c.cancel();
        }
    }

    /** 今天日期字符串 yyyy-MM-dd */
    public static String todayDate() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(new Date());
    }

    /** 相对今天前后若干天的日期字符串（如 -1=昨天，+1=明天） */
    public static String offsetDate(int dayOffset) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.add(java.util.Calendar.DAY_OF_YEAR, dayOffset);
        return new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(c.getTime());
    }

    /** 只有当查询日期是今日时才认定"当前节目"，其它日期都不高亮 */
    private EpgProgram findCurrentForDate(List<EpgProgram> programs, String date) {
        if (!todayDate().equals(date)) return null;
        return findCurrent(programs);
    }

    /** 找出当前正在播出的节目 */
    public EpgProgram findCurrent(List<EpgProgram> programs) {
        if (programs == null || programs.isEmpty()) return null;
        String now = new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date());
        for (EpgProgram p : programs) {
            if (p.isPlayingAt(now)) return p;
        }
        return null;
    }

    public void clearCache() {
        cache.clear();
        xmltvIndex = null;
    }

    // ============ 私有 ============

    private List<EpgProgram> fetchEpg(String channelName, String date, EpgRequest req) throws Exception {
        String base = Hawk.get(HawkConfig.IPTV_EPG_URL, HawkConfig.DEFAULT_IPTV_EPG_URL);
        if (TextUtils.isEmpty(base)) base = HawkConfig.DEFAULT_IPTV_EPG_URL;
        base = base.trim();

        // XMLTV 源：地址通常以 .xml / .xml.gz 结尾，直接解析整份 XMLTV
        String lower = base.toLowerCase();
        if (lower.endsWith(".xml") || lower.endsWith(".xml.gz") || lower.endsWith(".gz")) {
            return fetchXmltv(base, channelName, date);
        }

        // 否则按 diyp JSON 接口请求
        String diypBase = base.replaceAll("/+$", "");
        String url = diypBase + "/?ch=" + encode(channelName) + "&date=" + date;
        String body = httpGet(url, req);
        List<EpgProgram> diyp = parseDiyp(body);
        if (!diyp.isEmpty()) return diyp;

        // diyp 无结果且返回内容像 XMLTV，则尝试按 XMLTV 解析
        if (body != null && body.contains("<tv")) {
            return XmltvIndex.build(diypBase, body).query(channelName, date);
        }
        return diyp;
    }

    /** 拉取并解析 XMLTV 源（解析结果按 URL 缓存 XMLTV_TTL_MS） */
    private List<EpgProgram> fetchXmltv(String url, String channelName, String date) throws Exception {
        XmltvIndex index;
        synchronized (xmltvLock) {
            index = xmltvIndex;
            if (index == null || !index.url.equals(url)
                    || System.currentTimeMillis() - index.loadTime > XMLTV_TTL_MS) {
                index = XmltvIndex.build(url, downloadXmltv(url));
                xmltvIndex = index;
            }
        }
        return index.query(channelName, date);
    }

    /** 下载 XMLTV 文本（支持 gzip） */
    private String downloadXmltv(String url) throws Exception {
        okhttp3.Request request = new okhttp3.Request.Builder()
                .url(url)
                .header("User-Agent", "okhttp/4.12.0")
                .header("Accept-Encoding", "gzip")
                .build();
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new Exception("HTTP " + response.code());
            }
            java.io.InputStream in = response.body().byteStream();
            String enc = response.header("Content-Encoding", "");
            if (url.toLowerCase().endsWith(".gz") || (enc != null && enc.contains("gzip"))) {
                in = new java.util.zip.GZIPInputStream(in);
            }
            // 限制最大读入 30MB，避免有些大型 XMLTV 直接把手机内存吃光
            final int MAX_BYTES = 30 * 1024 * 1024;
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (bos.size() + n > MAX_BYTES) {
                    Timber.w("XMLTV 文件过大 (>%d MB)，截断读取", MAX_BYTES / 1024 / 1024);
                    break;
                }
                bos.write(buf, 0, n);
            }
            return bos.toString("UTF-8");
        }
    }

    private String httpGet(String url, EpgRequest req) throws Exception {
        okhttp3.Request request = new okhttp3.Request.Builder()
                .url(url)
                .header("User-Agent", "okhttp/4.12.0")
                .build();
        Call call = client.newCall(request);
        req.attach(call);
        try (Response response = call.execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new Exception("HTTP " + response.code());
            }
            return response.body().string();
        }
    }

    private List<EpgProgram> parseDiyp(String json) {
        List<EpgProgram> list = new ArrayList<>();
        try {
            JSONObject obj = new JSONObject(json);
            JSONArray arr = obj.optJSONArray("epg_data");
            if (arr == null) return list;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                String start = item.optString("start", "");
                String end = item.optString("end", "");
                String title = item.optString("title", item.optString("desc", ""));
                if (!title.isEmpty()) {
                    list.add(new EpgProgram(start, end, title));
                }
            }
        } catch (Exception e) {
            Timber.w(e, "解析 EPG JSON 失败");
        }
        return list;
    }

    /**
     * XMLTV 索引：一次解析整份 XMLTV，按 channel id 存放 display-name 归一化 key 与各日节目。
     *
     * XMLTV 结构：
     *   <channel id="cctv1"><display-name>CCTV1</display-name></channel>
     *   <programme channel="cctv1" start="20240101060000 +0800" stop="20240101070000 +0800">
     *       <title>朝闻天下</title></programme>
     */
    private static class XmltvIndex {
        final String url;
        final long loadTime = System.currentTimeMillis();
        /** channel id -> display-name 归一化 key 集合 */
        final Map<String, Set<String>> channelKeys = new HashMap<>();
        /** channel id -> (yyyyMMdd -> 节目列表，文档顺序) */
        final Map<String, Map<String, List<EpgProgram>>> programmes = new HashMap<>();

        private XmltvIndex(String url) {
            this.url = url;
        }

        static XmltvIndex build(String url, String xml) {
            XmltvIndex index = new XmltvIndex(url);
            if (xml == null || xml.isEmpty()) return index;
            try {
                java.util.regex.Matcher cm = CHANNEL_PATTERN.matcher(xml);
                while (cm.find()) {
                    Set<String> keys = new HashSet<>();
                    java.util.regex.Matcher dm = DISPLAY_NAME_PATTERN.matcher(cm.group(2));
                    while (dm.find()) {
                        String key = ChannelNameMatcher.normalizeKey(unescapeXml(dm.group(1)).trim());
                        if (!key.isEmpty()) keys.add(key);
                    }
                    if (!keys.isEmpty()) index.channelKeys.put(cm.group(1), keys);
                }

                // HH:mm 取值有限，复用同一字符串实例，降低整份节目单常驻内存
                Map<String, String> timePool = new HashMap<>();
                java.util.regex.Matcher pm = PROGRAMME_PATTERN.matcher(xml);
                while (pm.find()) {
                    String start = pm.group(1);
                    String ch = pm.group(3);
                    if (start.length() < 12 || !index.channelKeys.containsKey(ch)) continue;
                    java.util.regex.Matcher tm = TITLE_PATTERN.matcher(pm.group(4));
                    String title = tm.find() ? unescapeXml(tm.group(1)).trim() : "";
                    if (title.isEmpty()) continue;

                    Map<String, List<EpgProgram>> byDay = index.programmes.get(ch);
                    if (byDay == null) {
                        byDay = new HashMap<>();
                        index.programmes.put(ch, byDay);
                    }
                    String day = start.substring(0, 8);
                    List<EpgProgram> list = byDay.get(day);
                    if (list == null) {
                        list = new ArrayList<>();
                        byDay.put(day, list);
                    }
                    list.add(new EpgProgram(intern(timePool, hhmm(start)),
                            intern(timePool, hhmm(pm.group(2))), title));
                }
                Timber.i("XMLTV 索引完成: %d 个频道", index.channelKeys.size());
            } catch (Exception e) {
                Timber.w(e, "解析 XMLTV 失败");
            }
            return index;
        }

        /** 查询与 channelName 模糊匹配的频道在指定日期（yyyy-MM-dd）的节目 */
        List<EpgProgram> query(String channelName, String date) {
            List<EpgProgram> result = new ArrayList<>();
            String key = ChannelNameMatcher.normalizeKey(channelName);
            if (key.isEmpty() || date == null) return result;
            String compactDate = date.replace("-", "");
            int matchedIds = 0;
            for (Map.Entry<String, Set<String>> e : channelKeys.entrySet()) {
                if (!e.getValue().contains(key)) continue;
                Map<String, List<EpgProgram>> byDay = programmes.get(e.getKey());
                List<EpgProgram> day = byDay != null ? byDay.get(compactDate) : null;
                if (day != null) {
                    result.addAll(day);
                    matchedIds++;
                }
            }
            // 多个 channel id 命中同一频道时按开始时间合并排序
            if (matchedIds > 1) {
                Collections.sort(result, (a, b) -> a.getStart().compareTo(b.getStart()));
            }
            return result;
        }

        private static String intern(Map<String, String> pool, String s) {
            String cached = pool.get(s);
            if (cached != null) return cached;
            pool.put(s, s);
            return s;
        }
    }

    /** 从 XMLTV 时间 "20240101060000 +0800" 取 HH:mm */
    private static String hhmm(String t) {
        if (t == null || t.length() < 12) return "";
        return t.substring(8, 10) + ":" + t.substring(10, 12);
    }

    private static String unescapeXml(String s) {
        if (s == null) return "";
        return s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'");
    }

    private static final java.util.regex.Pattern CHANNEL_PATTERN = java.util.regex.Pattern.compile(
            "<channel\\s+id=\"([^\"]+)\"[^>]*>(.*?)</channel>", java.util.regex.Pattern.DOTALL);
    private static final java.util.regex.Pattern DISPLAY_NAME_PATTERN = java.util.regex.Pattern.compile(
            "<display-name[^>]*>(.*?)</display-name>", java.util.regex.Pattern.DOTALL);
    private static final java.util.regex.Pattern PROGRAMME_PATTERN = java.util.regex.Pattern.compile(
            "<programme\\s+[^>]*?start=\"([^\"]*)\"[^>]*?stop=\"([^\"]*)\"[^>]*?channel=\"([^\"]+)\"[^>]*>(.*?)</programme>",
            java.util.regex.Pattern.DOTALL);
    private static final java.util.regex.Pattern TITLE_PATTERN = java.util.regex.Pattern.compile(
            "<title[^>]*>(.*?)</title>", java.util.regex.Pattern.DOTALL);

    private String encode(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }
}
