package com.github.tvbox.osc.api;

import com.github.tvbox.osc.bean.ChannelGroup;
import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.util.ChannelNameMatcher;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;

import java.io.IOException;
import java.util.ArrayList;
import com.github.tvbox.osc.player.PlaybackRoute;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.json.JSONArray;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import timber.log.Timber;

/**
 * IPTV-API 集成服务
 * 
 * 负责与 iptv-api (https://github.com/Guovin/iptv-api) 服务通信，
 * 自动获取、解析和管理直播源数据。
 * 
 * 支持的 API 端点：
 * - /       默认接口（TXT格式）
 * - /m3u    M3U格式接口
 * - /txt    TXT格式接口
 * - /ipv4   IPv4专用接口
 * - /ipv6   IPv6专用接口
 * - /ipv4/m3u  IPv4 M3U格式
 * - /ipv6/m3u  IPv6 M3U格式
 */
public class IptvApiService {

    private static volatile IptvApiService instance;
    private final OkHttpClient httpClient;
    private final LiveSourceParser parser;
    private final AliasService aliasService = new AliasService();
    /** 拉源任务串行执行：避免多次刷新并发写 aliasService / 失败计数 */
    private final ExecutorService fetchExecutor = Executors.newSingleThreadExecutor();

    /** 外部源并发拉取数 */
    private static final int SOURCE_FETCH_CONCURRENCY = 6;
    /** TXT 频道行特征："名称,http(s)://" */
    private static final Pattern TXT_LINE_PATTERN = Pattern.compile("[^\\s,],https?://");

    /** 获取状态回调接口 */
    public interface FetchCallback {
        void onSuccess(List<ChannelGroup> groups, int totalChannels);
        void onError(String errorMsg);
        void onProgress(int current, int total, String message);
    }

    private IptvApiService() {
        httpClient = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                // 整体超时兜底：防止慢速服务器持续涓流导致拉源线程永久挂起
                .callTimeout(60, TimeUnit.SECONDS)
                .build();
        parser = new LiveSourceParser();
    }

    public static IptvApiService getInstance() {
        if (instance == null) {
            synchronized (IptvApiService.class) {
                if (instance == null) {
                    instance = new IptvApiService();
                }
            }
        }
        return instance;
    }

    /**
     * 构建完整的 API 请求 URL
     * 
     * @param baseUrl   IPTV-API 基础地址
     * @param format    格式偏好：m3u / txt
     * @param ipVersion IP版本偏好：all / ipv4 / ipv6
     * @return 完整的请求URL
     */
    public String buildApiUrl(String baseUrl, String format, String ipVersion) {
        if (baseUrl == null || baseUrl.isEmpty()) {
            baseUrl = HawkConfig.DEFAULT_IPTV_API_URL;
        }
        // 移除末尾斜杠
        baseUrl = baseUrl.replaceAll("/+$", "");

        StringBuilder urlBuilder = new StringBuilder(baseUrl);

        // 添加 IP 版本路径
        if ("ipv4".equals(ipVersion)) {
            urlBuilder.append("/ipv4");
        } else if ("ipv6".equals(ipVersion)) {
            urlBuilder.append("/ipv6");
        }

        // 添加格式路径
        if ("m3u".equals(format)) {
            urlBuilder.append("/m3u");
        } else if ("txt".equals(format)) {
            urlBuilder.append("/txt");
        }

        return urlBuilder.toString();
    }

    /**
     * 从 IPTV-API 获取直播源
     * 使用配置中保存的设置
     */
    public List<ChannelGroup> fetchLiveSources() throws IOException {
        String apiUrl = Hawk.get(HawkConfig.IPTV_API_URL, HawkConfig.DEFAULT_IPTV_API_URL);
        String format = Hawk.get(HawkConfig.IPTV_SOURCE_FORMAT, "txt");
        String ipVersion = Hawk.get(HawkConfig.IPTV_IP_VERSION, "all");

        String url = buildApiUrl(apiUrl, format, ipVersion);
        Timber.d("从 IPTV-API 获取直播源: %s", url);

        return fetchFromUrl(url, format);
    }

    /**
     * 从指定URL获取直播源
     * 
     * @param url    数据源URL
     * @param format 数据格式 m3u/txt
     * @return 频道分组列表
     */
    public List<ChannelGroup> fetchFromUrl(String url, String format) throws IOException {
        Request request = new Request.Builder()
                .url(url)
                .header("User-Agent", "TVBoxOS-Live/1.0")
                .header("Accept", "*/*")
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("请求失败: HTTP " + response.code() + " " + response.message());
            }

            String body = response.body() != null ? response.body().string() : "";
            if (body.isEmpty()) {
                throw new IOException("返回数据为空");
            }

            Timber.d("获取到直播源数据，大小: %d 字节", body.length());

            // 自动识别格式
            String detectedFormat = autoDetectFormat(body, format);
            return parseContent(body, detectedFormat);
        }
    }

    /**
     * 异步获取直播源
     */
    public void fetchLiveSourcesAsync(FetchCallback callback) {
        fetchExecutor.execute(() -> {
            try {
                if (callback != null) {
                    callback.onProgress(0, 100, "正在连接 IPTV-API 服务...");
                }

                List<ChannelGroup> groups = fetchLiveSources();

                // 统计总频道数
                int totalChannels = 0;
                for (ChannelGroup group : groups) {
                    totalChannels += group.getChannelCount();
                }

                if (callback != null) {
                    callback.onProgress(100, 100, "加载完成");
                    callback.onSuccess(groups, totalChannels);
                }

                Timber.i("成功获取直播源: %d 个分组, %d 个频道", groups.size(), totalChannels);
            } catch (Exception e) {
                Timber.e(e, "获取直播源失败");
                if (callback != null) {
                    callback.onError("获取直播源失败: " + e.getMessage());
                }
            }
        });
    }

    /**
     * 从多个来源聚合直播源
     * 支持同时从 IPTV-API 和自定义源获取数据并合并
     */
    public void fetchAndMergeSources(FetchCallback callback) {
        fetchExecutor.execute(() -> {
            ExecutorService pool = null;
            try {
                // 0) 加载频道改名（别名）规则，解析阶段即按规则改名
                loadAliasRules(callback);

                List<ChannelGroup> allGroups = new ArrayList<>();
                Map<String, GroupIndex> groupIndex = new HashMap<>();

                // 自定义源
                List<String> customUrls = parseCustomSourceUrls(Hawk.get(HawkConfig.IPTV_CUSTOM_SOURCES, ""));
                // 订阅列表展开的源
                List<String> subscribeUrls = loadSubscribeList(callback);

                // 所有"外部源"（自定义 + 订阅），刷新不修改用户配置
                List<String> externalUrls = new ArrayList<>(customUrls);
                Set<String> externalSet = new HashSet<>(customUrls);
                for (String u : subscribeUrls) {
                    if (externalSet.add(u)) externalUrls.add(u);
                }

                int totalSteps = 1 + externalUrls.size();
                int step = 0;
                boolean anyFetched = false;

                // 并发拉取 IPTV-API 与全部外部源；合并仍按原顺序进行，保证结果稳定
                if (callback != null) callback.onProgress(step, totalSteps, "正在获取直播源...");
                pool = Executors.newFixedThreadPool(Math.min(SOURCE_FETCH_CONCURRENCY, totalSteps));
                Future<List<ChannelGroup>> apiFuture = pool.submit(this::fetchLiveSources);
                List<Future<List<ChannelGroup>>> srcFutures = new ArrayList<>();
                for (String srcUrl : externalUrls) {
                    String format = srcUrl.endsWith(".m3u") || srcUrl.endsWith(".m3u8") ? "m3u" : "txt";
                    srcFutures.add(pool.submit(() -> fetchFromUrl(srcUrl, format)));
                }

                // 步骤1：IPTV-API（内置源）
                try {
                    mergeGroups(allGroups, groupIndex, apiFuture.get(), "iptv-api");
                    anyFetched = true;
                } catch (Exception e) {
                    Timber.w(e, "从 IPTV-API 获取失败，继续尝试其他源");
                }
                step++;

                // 步骤2+：外部源（自定义 + 订阅）
                for (int i = 0; i < externalUrls.size(); i++) {
                    String srcUrl = externalUrls.get(i);
                    if (callback != null) callback.onProgress(step, totalSteps, "正在获取源: " + srcUrl);
                    try {
                        List<ChannelGroup> srcGroups = srcFutures.get(i).get();
                        mergeGroups(allGroups, groupIndex, srcGroups, srcUrl);
                        anyFetched = true;
                    } catch (Exception e) {
                        Timber.w(e, "获取源失败: %s", srcUrl);
                    }
                    step++;
                }

                // 全部源都失败（通常是断网）：按错误处理，交给上层回退本地缓存，
                // 否则空结果会覆盖数据库缓存
                if (!anyFetched || allGroups.isEmpty()) {
                    throw new IOException("未获取到任何直播源，请检查网络或源地址");
                }

                // 应用频道列表模板（过滤+排序+合并多源），否则仅按最大线路数裁剪
                List<ChannelGroup> finalGroups = applyTemplateAndLimit(allGroups, callback, totalSteps);

                // 应用频道去重策略（按 名称 / URL / 名称+URL）
                int dedupMode = Hawk.get(HawkConfig.CHANNEL_DEDUP_MODE, HawkConfig.DEDUP_MODE_NAME);
                com.github.tvbox.osc.util.ChannelDeduper.dedup(finalGroups, dedupMode);

                int totalChannels = ChannelCatalog.prepare(finalGroups);
                if (totalChannels == 0) {
                    throw new IOException("模板和去重后没有有效频道，请检查配置");
                }

                if (callback != null) {
                    callback.onProgress(totalSteps, totalSteps, "全部加载完成");
                    callback.onSuccess(finalGroups, totalChannels);
                }
            } catch (Throwable e) {
                // 覆盖 OOM 等 Error，避免拉源失败连锁杀 App
                Timber.e(e, "聚合直播源失败");
                if (callback != null) {
                    try { callback.onError("获取直播源失败: " + e.getMessage()); } catch (Exception ignore) {}
                }
            } finally {
                if (pool != null) pool.shutdownNow();
            }
        });
    }

    /**
     * 判断是否需要更新直播源
     */
    public boolean needsUpdate() {
        boolean autoUpdate = Hawk.get(HawkConfig.IPTV_AUTO_UPDATE, true);
        if (!autoUpdate) return false;

        long lastUpdate = Hawk.get(HawkConfig.IPTV_LAST_UPDATE_TIME, 0L);
        int intervalHours = Hawk.get(HawkConfig.IPTV_UPDATE_INTERVAL, HawkConfig.DEFAULT_UPDATE_INTERVAL);
        long intervalMillis = intervalHours * 3600L * 1000L;

        return (System.currentTimeMillis() - lastUpdate) >= intervalMillis;
    }

    // ============ 私有方法 ============

    /**
     * 自动识别直播源格式
     */
    private String autoDetectFormat(String content, String defaultFormat) {
        if (content == null || content.isEmpty()) return defaultFormat;
        String trimmed = content.trim();

        // M3U 格式以 #EXTM3U 开头
        if (trimmed.startsWith("#EXTM3U")) {
            return "m3u";
        }

        // 包含 #EXTINF 标签也是 M3U
        if (trimmed.contains("#EXTINF")) {
            return "m3u";
        }

        // TXT 格式通常包含逗号分隔的频道名和URL
        // 用 find() 定位特征片段；原 matches("(?s).*\\w+,https?://.*") 在数 MB 文本上回溯极慢
        if (trimmed.contains(",#genre#") || TXT_LINE_PATTERN.matcher(trimmed).find()) {
            return "txt";
        }

        return defaultFormat;
    }

    /**
     * 解析直播源内容，并按别名规则对频道改名
     */
    private List<ChannelGroup> parseContent(String content, String format) {
        List<ChannelGroup> groups = "m3u".equals(format)
                ? parser.parseM3U(content) : parser.parseTxt(content);
        applyAliasRename(groups);
        return groups;
    }

    /** 对解析出的频道按别名规则改名（改名后同名频道在合并阶段会被聚合） */
    private void applyAliasRename(List<ChannelGroup> groups) {
        if (!aliasService.isLoaded() || groups == null) return;
        for (ChannelGroup group : groups) {
            for (LiveChannel ch : group.getChannels()) {
                String newName = aliasService.resolve(ch.getChannelName());
                if (newName != null && !newName.equals(ch.getChannelName())) {
                    ch.setChannelName(newName);
                }
            }
        }
    }

    /**
     * 合并频道分组
     * 相同名称的分组会合并频道，相同名称（含模糊匹配）的频道会合并播放源。
     *
     * @param index 分组名 -> 频道索引，跨多次调用复用，使查找为 O(1) 而非逐个模糊比较
     */
    private void mergeGroups(List<ChannelGroup> target, Map<String, GroupIndex> index,
                             List<ChannelGroup> source, String origin) {
        if (source == null) return;

        for (ChannelGroup srcGroup : source) {
            GroupIndex existing = index.get(srcGroup.getGroupName());

            if (existing == null) {
                // 新分组，标记来源
                for (LiveChannel ch : srcGroup.getChannels()) {
                    ch.setSourceOrigin(origin);
                }
                target.add(srcGroup);
                index.put(srcGroup.getGroupName(), new GroupIndex(srcGroup));
            } else {
                // 合并到已有分组（用模糊匹配关联同一频道）
                for (LiveChannel srcChannel : srcGroup.getChannels()) {
                    LiveChannel existingChannel = existing.find(srcChannel.getChannelName());
                    if (existingChannel == null) {
                        srcChannel.setSourceOrigin(origin);
                        // 索引已确认分组内无同名频道，直接追加，省去 addChannel 的线性去重
                        srcChannel.setGroupName(existing.group.getGroupName());
                        existing.group.getChannels().add(srcChannel);
                        existing.add(srcChannel);
                    } else {
                        // 合并播放源
                        for (String url : srcChannel.getSourceUrls()) {
                            existingChannel.addSourceUrl(url);
                        }
                    }
                }
            }
        }
    }

    /**
     * 单个分组的频道索引：精确名 + 归一化 key。
     * 查找语义与逐个 isSameChannel 比较一致（先精确，再取首个同 key 频道）。
     */
    private static class GroupIndex {
        final ChannelGroup group;
        private final Map<String, LiveChannel> byName = new HashMap<>();
        private final Map<String, LiveChannel> byKey = new HashMap<>();

        GroupIndex(ChannelGroup group) {
            this.group = group;
            for (LiveChannel ch : group.getChannels()) add(ch);
        }

        void add(LiveChannel ch) {
            String name = ch.getChannelName();
            if (name == null) return;
            if (!byName.containsKey(name)) byName.put(name, ch);
            String key = ChannelNameMatcher.normalizeKey(name);
            if (!key.isEmpty() && !byKey.containsKey(key)) byKey.put(key, ch);
        }

        LiveChannel find(String name) {
            if (name == null) return null;
            LiveChannel exact = byName.get(name);
            if (exact != null) return exact;
            String key = ChannelNameMatcher.normalizeKey(name);
            return key.isEmpty() ? null : byKey.get(key);
        }
    }

    /**
     * 应用频道列表模板与最大线路数限制。
     * - 若启用模板：从模板地址拉取并按模板过滤/排序/合并多源（内部已应用线路数限制）
     * - 否则：仅对每个频道按最大线路数裁剪
     */
    private List<ChannelGroup> applyTemplateAndLimit(List<ChannelGroup> groups, FetchCallback callback, int totalSteps) {
        int urlsLimit = Hawk.get(HawkConfig.IPTV_URLS_LIMIT, HawkConfig.DEFAULT_URLS_LIMIT);
        boolean templateEnabled = Hawk.get(HawkConfig.IPTV_TEMPLATE_ENABLED, false);
        String templateUrl = Hawk.get(HawkConfig.IPTV_TEMPLATE_URL, "");

        if (templateEnabled) {
            try {
                if (callback != null) callback.onProgress(totalSteps, totalSteps, "正在应用频道模板...");
                String content = loadTemplateContent(templateUrl);
                ChannelTemplate template = ChannelTemplate.parse(content);
                if (!template.isEmpty()) {
                    List<ChannelGroup> result = template.apply(groups, urlsLimit);
                    Timber.i("已应用频道模板: %d 个分组", result.size());
                    return result;
                }
                Timber.w("频道模板为空，忽略");
            } catch (Exception e) {
                Timber.w(e, "获取/应用频道模板失败，使用原始列表");
            }
        }

        // 未启用模板：仅按最大线路数裁剪
        if (urlsLimit > 0) {
            for (ChannelGroup group : groups) {
                for (LiveChannel ch : group.getChannels()) {
                    List<String> urls = ch.getSourceUrls();
                    if (urls != null && urls.size() > urlsLimit) {
                        List<String> trimmed = PlaybackRoute.limit(urls, urlsLimit);
                        ch.setSourceUrls(trimmed);
                        ch.setSpeeds(new ArrayList<>(java.util.Collections.nCopies(trimmed.size(), 0.0)));
                    }
                }
            }
        }
        return groups;
    }

    /**
     * 加载模板内容：
     * - 地址为空 / "demo" / "default" → 使用内置 assets 模板
     * - http(s) 链接 → 远程拉取
     * - 其它（本地内容）→ 直接当作模板文本
     */
    private String loadTemplateContent(String templateUrl) throws IOException {
        String url = templateUrl == null ? "" : templateUrl.trim();
        if (url.isEmpty() || "demo".equalsIgnoreCase(url) || "default".equalsIgnoreCase(url)) {
            return readAssetTemplate();
        }
        if (url.startsWith("http://") || url.startsWith("https://")) {
            return fetchPlainText(url);
        }
        // 兜底：当作内置模板
        return readAssetTemplate();
    }

    /** 读取内置 assets 模板 */
    private String readAssetTemplate() throws IOException {
        try (java.io.InputStream is = com.github.tvbox.osc.App.getInstance()
                .getAssets().open("demo_template.txt")) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        } catch (Exception e) {
            throw new IOException("读取内置模板失败: " + e.getMessage());
        }
    }

    /**
     * 加载频道改名（别名）规则
     */
    private void loadAliasRules(FetchCallback callback) {
        String aliasUrl = Hawk.get(HawkConfig.IPTV_ALIAS_URL, HawkConfig.DEFAULT_ALIAS_URL);
        if (aliasUrl == null || aliasUrl.trim().isEmpty()) return;
        try {
            if (callback != null) callback.onProgress(0, 1, "正在加载频道改名规则...");
            String content = fetchPlainText(aliasUrl.trim());
            aliasService.parse(content);
        } catch (Exception e) {
            Timber.w(e, "加载别名规则失败，跳过改名");
        }
    }

    /**
     * 加载订阅列表并展开为源 URL 列表（每行一个 URL）
     */
    private List<String> loadSubscribeList(FetchCallback callback) {
        List<String> urls = new ArrayList<>();
        String listUrl = Hawk.get(HawkConfig.IPTV_SUBSCRIBE_LIST_URL, HawkConfig.DEFAULT_SUBSCRIBE_LIST_URL);
        if (listUrl == null || listUrl.trim().isEmpty()) return urls;
        try {
            if (callback != null) callback.onProgress(0, 1, "正在加载订阅列表...");
            String content = fetchPlainText(listUrl.trim());
            for (String raw : content.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                // 修正可能存在的 Markdown 转义残留
                line = line.replace("\\_", "_");
                if (line.startsWith("http://") || line.startsWith("https://")) {
                    if (!urls.contains(line)) urls.add(line);
                }
            }
            Timber.i("订阅列表加载完成: %d 个源", urls.size());
        } catch (Exception e) {
            Timber.w(e, "加载订阅列表失败");
        }
        return urls;
    }

    /** 把自定义源列表序列化为 JSON 数组字符串（与 parseCustomSourceUrls 对应，设置页/扫码页共用） */
    public static String buildCustomSourcesJson(List<String> urls) {
        JSONArray arr = new JSONArray();
        if (urls != null) {
            for (String u : urls) arr.put(u);
        }
        return arr.toString();
    }

    /**
     * 拉取纯文本（用于频道模板）
     */
    private String fetchPlainText(String url) throws IOException {
        Request request = new Request.Builder()
                .url(url)
                .header("User-Agent", "TVBoxOS-Live/1.0")
                .build();
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new IOException("模板请求失败: HTTP " + response.code());
            }
            return response.body().string();
        }
    }

    /**
     * 解析自定义源URL列表
     * 优先按标准 JSON 数组解析，兜底再走简单字符串切分。
     */
    public static List<String> parseCustomSourceUrls(String json) {
        List<String> urls = new ArrayList<>();
        if (json == null || json.isEmpty()) return urls;

        // 优先按标准 JSON 数组解析（能正确处理带逗号/引号的 URL）
        try {
            JSONArray arr = new JSONArray(json.trim());
            for (int i = 0; i < arr.length(); i++) {
                String url = arr.optString(i, "").trim();
                if (!url.isEmpty() && (url.startsWith("http://") || url.startsWith("https://"))) {
                    if (!urls.contains(url)) urls.add(url);
                }
            }
            if (!urls.isEmpty()) return urls;
        } catch (Exception e) {
            // fall through to naive split
        }

        // 兜底：简单切分
        try {
            String s = json.trim();
            if (s.startsWith("[") && s.endsWith("]")) {
                s = s.substring(1, s.length() - 1);
            }
            for (String part : s.split(",")) {
                if (part == null) continue;
                String url = part.trim().replace("\"", "").replace("'", "");
                if (!url.isEmpty() && (url.startsWith("http://") || url.startsWith("https://"))) {
                    if (!urls.contains(url)) urls.add(url);
                }
            }
        } catch (Exception e) {
            Timber.w(e, "解析自定义源URL失败");
        }

        return urls;
    }
}
