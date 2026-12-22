package com.github.tvbox.osc.api;

import android.content.Context;

import com.github.tvbox.osc.discovery.Candidate;
import com.github.tvbox.osc.discovery.Discovery;
import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.cache.LiveChannelDatabase.PlaybackStat;
import com.github.tvbox.osc.player.PlaybackWindow;

import com.github.tvbox.osc.bean.ChannelGroup;
import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.cache.LiveChannelDatabase;
import com.github.tvbox.osc.service.SpeedTestEngine;
import com.github.tvbox.osc.util.HawkConfig;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.orhanobut.hawk.Hawk;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.greenrobot.eventbus.EventBus;
import timber.log.Timber;

/**
 * 频道管理器
 * 
 * 核心管理类，负责：
 * 1. 直播源的获取、更新、缓存
 * 2. 频道分组和搜索
 * 3. 收藏频道管理
 * 4. 频道源与测速引擎的协作
 * 5. 频道数据的持久化和恢复
 */
public class ChannelManager {

    private static volatile ChannelManager instance;
    public static final class CatalogChanged {}

    private final Context context;
    private final IptvApiService iptvApiService;
    private final SpeedTestEngine speedTestEngine;
    private final LiveChannelDatabase database;
    private final Gson gson;
    private final ExecutorService ioExecutor;
    /** 记录上次播放频道的专用线程：不与耗时的数据库整表写入排队 */
    private final ExecutorService prefsExecutor;
    /** 待写入的"上次播放频道"；快速连续换台时只落盘最后一个 */
    private final AtomicReference<LiveChannel> pendingLastChannel = new AtomicReference<>();

    /** 后发刷新或回滚使之前等待确认的候选列表失效。 */
    private final AtomicLong catalogRequest = new AtomicLong();

    /** 原始频道分组列表（来自直播源，未过滤）；后台线程写、主线程读，需 volatile */
    private volatile List<ChannelGroup> rawGroups;
    private volatile List<Candidate> discovered = new ArrayList<>();

    public List<LiveChannel> catalogSnapshot() throws Exception {
        return ioExecutor.submit(() -> {
            List<LiveChannel> snapshot = new ArrayList<>();
            for (ChannelGroup g : loadFromDatabase()) snapshot.addAll(g.getChannels());
            return snapshot;
        }).get();
    }

    public void reloadDiscovery() {
        ioExecutor.execute(() -> {
            discovered = Discovery.visible();
            rebuildDisplayGroups();
            EventBus.getDefault().post(new CatalogChanged());
        });
    }

    /** 仅复测仍属于当前频道库的失败地址，冷启动的后台任务也可读取。 */
    public Map<String, SpeedTestResult> failedSources() throws Exception {
        return ioExecutor.submit(() -> {
            speedTestEngine.loadMetrics(database.channelDao());
            Map<String, SpeedTestResult> results = new LinkedHashMap<>();
            SpeedTestEngine.DisplaySettings settings = new SpeedTestEngine.DisplaySettings();
            for (ChannelGroup g : loadFromDatabase()) {
                for (LiveChannel c : g.getChannels()) {
                    for (String url : c.getSourceUrls()) {
                        if (isSourceBlacklisted(c, url)) continue;
                        for (String target : settings.targets(url)) {
                            SpeedTestResult old = speedTestEngine.getCachedResult(target);
                            if (old != null && !old.isAvailable()) results.put(target, old);
                        }
                    }
                }
            }
            return results;
        }).get();
    }

    /** 对外展示的频道分组列表 */
    private volatile List<ChannelGroup> channelGroups;

    /** 线路黑名单：channelKey -> 被拉黑的线路 URL 列表（仅该频道内生效） */
    private final Map<String, List<String>> sourceBlacklist;

    /** 线路自定义顺序：channelKey -> URL 顺序列表（置顶/排序后持久化） */
    private final Map<String, List<String>> sourceOrder;

    /** 当前选中的分组索引 */
    private int currentGroupIndex = 0;

    /** 当前选中的频道索引 */
    private int currentChannelIndex = 0;

    /** 频道管理回调 */
    public interface ChannelCallback {
        void onChannelsLoaded(List<ChannelGroup> groups);
        void onChannelsUpdated(List<ChannelGroup> groups, int newCount);
        void onError(String errorMsg);
        default void onLargeDrop(int previous, int next, Runnable accept) {
            onError("频道从 " + previous + " 减少到 " + next + "，已保留原列表，请到设置中手动刷新确认");
        }
        default void onRefreshWarning(String message) {}
    }

    private ChannelManager(Context context) {
        this.context = context.getApplicationContext();
        this.iptvApiService = IptvApiService.getInstance();
        this.speedTestEngine = SpeedTestEngine.getInstance();
        this.database = LiveChannelDatabase.getInstance(context);
        this.gson = new Gson();
        this.ioExecutor = Executors.newSingleThreadExecutor();
        this.prefsExecutor = Executors.newSingleThreadExecutor();
        this.rawGroups = new ArrayList<>();
        this.channelGroups = new ArrayList<>();
        this.sourceBlacklist = loadSourceMap(HawkConfig.LIVE_SOURCE_BLACKLIST);
        this.sourceOrder = loadSourceMap(HawkConfig.LIVE_SOURCE_ORDER);
    }

    /** 从 Hawk 加载 channelKey -> List<url> 映射（用于线路黑名单/顺序） */
    private Map<String, List<String>> loadSourceMap(String hawkKey) {
        try {
            String json = Hawk.get(hawkKey, null);
            if (json != null && !json.isEmpty()) {
                Map<String, List<String>> map = gson.fromJson(json,
                        new TypeToken<Map<String, List<String>>>() {}.getType());
                if (map != null) return new HashMap<>(map);
            }
        } catch (Exception e) {
            Timber.w(e, "加载线路映射失败: %s", hawkKey);
        }
        return new HashMap<>();
    }

    public static ChannelManager getInstance(Context context) {
        if (instance == null) {
            synchronized (ChannelManager.class) {
                if (instance == null) {
                    instance = new ChannelManager(context);
                }
            }
        }
        return instance;
    }

    // ============ 频道加载 ============

    /**
     * 初始化加载频道
     * 有本地缓存时立即展示缓存（秒开），缓存过期再在后台刷新并通过 onChannelsUpdated 通知；
     * 无缓存时才阻塞等待网络获取。
     */
    public void loadChannels(ChannelCallback callback) {
        ioExecutor.execute(() -> {
            try {
                speedTestEngine.loadMetrics(database.channelDao());
                // 先从本地数据库加载
                List<ChannelGroup> cachedGroups = loadFromDatabase();
                discovered = Discovery.visible();
                if (!cachedGroups.isEmpty() || !discovered.isEmpty()) {
                    rawGroups = cachedGroups;
                    rebuildDisplayGroups();
                    Timber.d("从缓存加载: %d 个分组", cachedGroups.size());
                    if (channelGroups.isEmpty()) {
                        requestCatalog(callback, true, false);
                        return;
                    }
                    if (callback != null) callback.onChannelsLoaded(channelGroups);
                    if (cachedGroups.isEmpty() || iptvApiService.needsUpdate()) {
                        Timber.d("缓存已过期，后台刷新直播源...");
                        refreshInBackground(callback);
                    }
                    return;
                }

                // 从网络获取
                Timber.d("无本地缓存，从网络获取...");
                requestCatalog(callback, true, false);

            } catch (Throwable e) {
                Timber.e(e, "加载频道失败");
                if (callback != null) {
                    try { callback.onError("加载频道失败: " + e.getMessage()); } catch (Exception ignore) {}
                }
            }
        });
    }

    public void refreshChannels(ChannelCallback callback) {
        requestCatalog(callback, false, false);
    }

    private void refreshInBackground(ChannelCallback callback) {
        requestCatalog(callback, false, true);
    }

    private void requestCatalog(ChannelCallback callback, boolean initial, boolean automatic) {
        long request = catalogRequest.incrementAndGet();
        iptvApiService.fetchAndMergeSources(new IptvApiService.FetchCallback() {
            @Override public void onSuccess(List<ChannelGroup> groups, int count) {
                ioExecutor.execute(() -> {
                    if (request != catalogRequest.get()) return;
                    try {
                        int previous = database.channelDao().getChannelCount();
                        Runnable commit = () -> commitCatalog(request, groups, count, initial, automatic, callback);
                        if (ChannelCatalog.needsConfirmation(previous, count)) {
                            if (callback == null) return;
                            if (automatic) {
                                callback.onRefreshWarning("频道从 " + previous + " 减少到 " + count
                                        + "，已保留原列表，可在设置中手动刷新");
                            } else {
                                callback.onLargeDrop(previous, count, () -> ioExecutor.execute(commit));
                            }
                            return;
                        }
                        commit.run();
                    } catch (Exception e) {
                        onError("无法读取本地频道：" + e.getMessage());
                    }
                });
            }

            @Override public void onError(String message) {
                if (request != catalogRequest.get() || callback == null) return;
                if (automatic) callback.onRefreshWarning(message);
                else callback.onError(message);
            }

            @Override public void onProgress(int current, int total, String message) {}
        });
    }

    /** 仅在 IO 队列执行。先提交快照和新列表，再发布新状态。 */
    private void commitCatalog(long request, List<ChannelGroup> groups, int count, boolean initial,
                               boolean automatic, ChannelCallback callback) {
        if (request != catalogRequest.get()) return;
        try {
            if (count <= 0) throw new IllegalStateException("无有效频道，保留旧缓存");
            replaceCatalog(groups);
            rawGroups = groups;
            rebuildDisplayGroups();
            Hawk.put(HawkConfig.IPTV_LAST_UPDATE_TIME, System.currentTimeMillis());
        } catch (Exception e) {
            Timber.e(e, "更新频道失败");
            if (callback != null) {
                if (automatic) callback.onRefreshWarning("频道更新失败，继续使用缓存");
                else callback.onError("频道更新失败：" + e.getMessage());
            }
            return;
        }
        if (!initial) EventBus.getDefault().post(new CatalogChanged());
        if (callback == null) return;
        if (initial) callback.onChannelsLoaded(channelGroups);
        else callback.onChannelsUpdated(channelGroups, count);
    }

    /** 回滚只交换频道列表，保留用户配置，仍可再次恢复。 */
    public void restorePreviousCatalog(ChannelCallback callback) {
        long request = catalogRequest.incrementAndGet();
        ioExecutor.execute(() -> {
            try {
                List<LiveChannel> channels = new ArrayList<>();
                for (LiveChannelDatabase.Backup row : database.channelDao().readBackup()) {
                    channels.add(gson.fromJson(row.payload, LiveChannel.class));
                }
                if (channels.isEmpty()) {
                    callback.onError("还没有上一版频道列表");
                    return;
                }
                List<ChannelGroup> groups = groupRows(channels);
                int count = ChannelCatalog.prepare(groups);
                if (count != channels.size()) throw new IllegalStateException("备份不完整");
                commitCatalog(request, groups, count, false, false, callback);
            } catch (Exception e) {
                callback.onError("读取备份失败：" + e.getMessage());
            }
        });
    }

    // ============ 频道导航 ============

    /** 获取当前频道分组列表 */
    public List<ChannelGroup> getChannelGroups() {
        return channelGroups;
    }

    /** 当前选中分组索引 */
    public int getCurrentGroupIndex() {
        return currentGroupIndex;
    }

    /** 当前选中频道索引 */
    public int getCurrentChannelIndex() {
        return currentChannelIndex;
    }

    /** 获取当前分组 */
    public ChannelGroup getCurrentGroup() {
        try {
            if (channelGroups == null || channelGroups.isEmpty()) return null;
            if (currentGroupIndex < 0 || currentGroupIndex >= channelGroups.size()) {
                currentGroupIndex = 0;
            }
            return channelGroups.get(currentGroupIndex);
        } catch (Exception e) {
            return null;
        }
    }

    /** 获取当前频道 */
    public LiveChannel getCurrentChannel() {
        try {
            ChannelGroup group = getCurrentGroup();
            if (group == null || group.getChannels() == null || group.getChannels().isEmpty()) return null;
            if (currentChannelIndex < 0 || currentChannelIndex >= group.getChannels().size()) {
                currentChannelIndex = 0;
            }
            return group.getChannels().get(currentChannelIndex);
        } catch (Exception e) {
            return null;
        }
    }

    /** 切换到下一个频道 */
    public synchronized LiveChannel nextChannel() {
        try {
            ChannelGroup group = getCurrentGroup();
            if (group == null || group.getChannels() == null) return null;

            currentChannelIndex++;
            if (currentChannelIndex >= group.getChannels().size()) {
                // 切换到下一个分组的第一个频道
                currentChannelIndex = 0;
                if (channelGroups.isEmpty()) return null;
                currentGroupIndex++;
                if (currentGroupIndex >= channelGroups.size()) {
                    currentGroupIndex = 0;
                }
                group = getCurrentGroup();
                if (group == null) return null;
            }

            LiveChannel channel = getCurrentChannel();
            if (channel != null) {
                saveLastChannel(channel);
            }
            return channel;
        } catch (Exception e) {
            Timber.w(e, "nextChannel 异常");
            return null;
        }
    }

    /** 切换到上一个频道 */
    public synchronized LiveChannel prevChannel() {
        try {
            ChannelGroup group = getCurrentGroup();
            if (group == null || group.getChannels() == null) return null;

            currentChannelIndex--;
            if (currentChannelIndex < 0) {
                // 切换到上一个分组的最后一个频道
                if (channelGroups.isEmpty()) return null;
                currentGroupIndex--;
                if (currentGroupIndex < 0) {
                    currentGroupIndex = channelGroups.size() - 1;
                }
                group = getCurrentGroup();
                if (group != null && group.getChannels() != null && !group.getChannels().isEmpty()) {
                    currentChannelIndex = group.getChannels().size() - 1;
                } else {
                    currentChannelIndex = 0;
                }
            }

            LiveChannel channel = getCurrentChannel();
            if (channel != null) {
                saveLastChannel(channel);
            }
            return channel;
        } catch (Exception e) {
            Timber.w(e, "prevChannel 异常");
            return null;
        }
    }

    /** 选择指定分组和频道 */
    public synchronized LiveChannel selectChannel(int groupIndex, int channelIndex) {
        try {
            if (channelGroups == null || channelGroups.isEmpty()) return null;
            if (groupIndex >= 0 && groupIndex < channelGroups.size()) {
                currentGroupIndex = groupIndex;
                ChannelGroup group = channelGroups.get(groupIndex);
                if (group != null && group.getChannels() != null
                        && channelIndex >= 0 && channelIndex < group.getChannels().size()) {
                    currentChannelIndex = channelIndex;
                }
            }
            LiveChannel channel = getCurrentChannel();
            if (channel != null) {
                saveLastChannel(channel);
            }
            return channel;
        } catch (Exception e) {
            Timber.w(e, "selectChannel 异常");
            return null;
        }
    }

    /** 线路菜单可能来自其他分组，刷新后拒绝操作已失效的频道对象。 */
    public synchronized boolean selectChannel(LiveChannel target) {
        if (target == null) return false;
        for (int g = 0; g < channelGroups.size(); g++) {
            List<LiveChannel> channels = channelGroups.get(g).getChannels();
            for (int c = 0; c < channels.size(); c++) {
                if (channels.get(c) == target) return selectChannel(g, c) != null;
            }
        }
        return false;
    }

    /** 恢复上次播放的频道 */
    public LiveChannel restoreLastChannel() {
        try {
            String lastChannelName = Hawk.get(HawkConfig.LIVE_LAST_CHANNEL, "");
            String lastGroupName = Hawk.get(HawkConfig.LIVE_LAST_GROUP, "");

            if (lastChannelName == null || lastChannelName.isEmpty()) return getCurrentChannel();

            List<ChannelGroup> groups = channelGroups;
            if (groups == null || groups.isEmpty()) return null;
            for (int g = 0; g < groups.size(); g++) {
                ChannelGroup group = groups.get(g);
                if (group == null || group.getChannels() == null) continue;
                if (lastGroupName == null || lastGroupName.isEmpty()
                        || lastGroupName.equals(group.getGroupName())) {
                    for (int c = 0; c < group.getChannels().size(); c++) {
                        LiveChannel ch = group.getChannels().get(c);
                        if (ch != null && lastChannelName.equals(ch.getChannelName())) {
                            currentGroupIndex = g;
                            currentChannelIndex = c;
                            return ch;
                        }
                    }
                }
            }
            return getCurrentChannel();
        } catch (Exception e) {
            Timber.w(e, "restoreLastChannel 异常");
            return getCurrentChannel();
        }
    }

    // ============ 频道搜索 ============

    /**
     * 搜索频道（多策略）：
     * 1. 频道名/编号 子串匹配（大小写不敏感）
     * 2. 归一化后子串匹配（CCTV-1 / CCTV1 / 央视一套 等视为同一频道）
     * 3. 拼音首字母匹配（如输入 "HN" 命中 "湖南卫视"）
     */
    public List<LiveChannel> searchChannels(String keyword) {
        List<LiveChannel> results = new ArrayList<>();
        if (keyword == null || keyword.isEmpty()) return results;

        String lowerKeyword = keyword.toLowerCase();
        String normKeyword = com.github.tvbox.osc.util.ChannelNameMatcher.normalizeKey(keyword);
        // 判断是否为纯字母首字母查询（如 "HN"、"WS"、"CCTV"），是则启用首字母匹配
        boolean initialsQuery = keyword.matches("[A-Za-z0-9]{2,}");

        for (ChannelGroup group : channelGroups) {
            for (LiveChannel channel : group.getChannels()) {
                String name = channel.getChannelName();
                if (name == null) continue;
                boolean hit = name.toLowerCase().contains(lowerKeyword)
                        || (channel.getChannelNum() != null && channel.getChannelNum().contains(keyword))
                        || (!normKeyword.isEmpty()
                            && com.github.tvbox.osc.util.ChannelNameMatcher.normalizeKey(name).contains(normKeyword))
                        || (initialsQuery
                            && com.github.tvbox.osc.util.PinyinIndex.matchesInitials(name, keyword));
                if (hit && !results.contains(channel)) {
                    results.add(channel);
                }
            }
        }
        return results;
    }

    /**
     * 在当前分组内按首字母跳转到下一个匹配频道。
     * 用于遥控器上"数字键 -> 拼音首字母跳转"或字母边栏。
     *
     * @param letter A-Z / 0-9 首字符
     * @return 命中频道，未命中返回 null
     */
    public LiveChannel jumpToFirstLetter(char letter) {
        char target = Character.toUpperCase(letter);
        ChannelGroup group = getCurrentGroup();
        if (group == null) return null;
        List<LiveChannel> list = group.getChannels();
        int n = list.size();
        if (n == 0) return null;
        int start = (currentChannelIndex + 1) % n;
        for (int i = 0; i < n; i++) {
            int idx = (start + i) % n;
            LiveChannel ch = list.get(idx);
            if (com.github.tvbox.osc.util.PinyinIndex.firstLetter(ch.getChannelName()) == target) {
                currentChannelIndex = idx;
                saveLastChannel(ch);
                return ch;
            }
        }
        return null;
    }

    // ============ 线路（源）级 置顶 / 黑名单（仅当前频道生效） ============

    /**
     * 将指定频道的某条线路置顶，并持久化该频道的线路顺序。
     *
     * @return 是否发生了变更
     */
    public synchronized boolean pinSource(LiveChannel channel, String url) {
        if (channel == null || url == null) return false;
        synchronized (channel) {
            if (channel.isPinned(url) || !channel.getSourceUrls().contains(url)) return false;
            channel.pinUrl(url);
            List<String> pin = new ArrayList<>();
            pin.add(url);
            sourceOrder.put(channel.getKey(), pin);
        }
        persistSourceMap(HawkConfig.LIVE_SOURCE_ORDER, sourceOrder);
        return true;
    }

    /**
     * 将指定频道的某条线路加入黑名单并从该频道移除（仅该频道内生效）。
     *
     * @return 是否成功移除
     */
    public synchronized boolean blacklistSource(LiveChannel channel, String url) {
        if (channel == null || url == null) return false;
        boolean removed = channel.removeSource(url);
        String key = channel.getKey();
        List<String> blocked = sourceBlacklist.get(key);
        if (blocked == null) {
            blocked = new ArrayList<>();
            sourceBlacklist.put(key, blocked);
        }
        if (!blocked.contains(url)) {
            blocked.add(url);
            persistSourceMap(HawkConfig.LIVE_SOURCE_BLACKLIST, sourceBlacklist);
        }
        // 同步更新自定义顺序（移除该 url）
        List<String> order = sourceOrder.get(key);
        if (order != null && !order.isEmpty() && url.equals(order.get(0))) {
            sourceOrder.remove(key);
            persistSourceMap(HawkConfig.LIVE_SOURCE_ORDER, sourceOrder);
        }
        return removed;
    }

    /** 判断某频道的某条线路是否被拉黑 */
    public synchronized boolean isSourceBlacklisted(LiveChannel channel, String url) {
        if (channel == null || url == null) return false;
        List<String> blocked = sourceBlacklist.get(channel.getKey());
        return blocked != null && blocked.contains(url);
    }

    /** 清空所有频道的线路黑名单与自定义置顶顺序 */
    public synchronized void clearSourcePrefs() {
        sourceBlacklist.clear();
        sourceOrder.clear();
        rebuildDisplayGroups();
        EventBus.getDefault().post(new CatalogChanged());
        persistSourceMap(HawkConfig.LIVE_SOURCE_BLACKLIST, sourceBlacklist);
        persistSourceMap(HawkConfig.LIVE_SOURCE_ORDER, sourceOrder);
    }

    /**
     * 对单个频道应用已保存的线路顺序与黑名单：
     * 先移除被拉黑的线路，再按自定义顺序重排。
     */
    private void applySourcePrefs(LiveChannel channel) {
        if (channel == null || channel.getSourceUrls() == null) return;
        String key = channel.getKey();
        List<String> blocked = sourceBlacklist.get(key);
        if (blocked != null && !blocked.isEmpty()) {
            for (String url : new ArrayList<>(blocked)) {
                channel.removeSource(url);
            }
        }
        List<String> order = sourceOrder.get(key);
        if (order != null && !order.isEmpty()) {
            channel.pinUrl(order.get(0));
        }
    }

    // ============ 频道统计 ============

    /** 获取总频道数 */
    public int getTotalChannelCount() {
        int count = 0;
        for (ChannelGroup group : channelGroups) {
            count += group.getChannelCount();
        }
        return count;
    }

    /** 获取总源数 */
    public int getTotalSourceCount() {
        int count = 0;
        for (ChannelGroup group : channelGroups) {
            for (LiveChannel channel : group.getChannels()) {
                count += channel.getSourceCount();
            }
        }
        return count;
    }

    /** 获取所有需测速的频道扁平列表（去重） */
    public ArrayList<LiveChannel> getAllChannelsFlat() {
        // 仅测试展示副本，保留冷却线路供复测，跳过黑名单。
        LinkedHashSet<LiveChannel> allChannels = new LinkedHashSet<>();
        for (ChannelGroup group : channelGroups) {
            for (LiveChannel channel : group.getChannels()) {
                if (channel.getSourceCount() > 0) allChannels.add(channel);
            }
        }
        return new ArrayList<>(allChannels);
    }

    // ============ 展示列表构建 ============

    /** 对展示副本应用偏好和质量排序。拉黑不修改原始列表，重置时无需联网。 */
    public synchronized void rebuildDisplayGroups() {
        LiveChannel playing = getCurrentChannel();
        List<ChannelGroup> display = new ArrayList<>();
        SpeedTestEngine.DisplaySettings settings = new SpeedTestEngine.DisplaySettings();
        for (ChannelGroup raw : rawGroups) {
            ChannelGroup group = new ChannelGroup(raw.getGroupName(), raw.getSortOrder());
            group.setGroupIndex(display.size());
            for (LiveChannel original : raw.getChannels()) {
                group.getChannels().add(original.displayCopy());
            }
            if (group.getChannelCount() > 0) display.add(group);
        }
        Candidate.merge(display, discovered, Hawk.get(HawkConfig.IPTV_URLS_LIMIT, HawkConfig.DEFAULT_URLS_LIMIT),
                sourceBlacklist, System.currentTimeMillis());
        for (ChannelGroup group : display) {
            for (LiveChannel copy : group.getChannels()) {
                applySourcePrefs(copy);
                speedTestEngine.applyMetrics(copy, settings);
            }
        }
        channelGroups = display;
        if (playing != null) relocateCurrent(display, playing.getKey());
    }

    /** 仅在没有测速任务时清除缓存，避免旧结果再次写回。 */
    public interface ClearCallback {
        void onResult(boolean success);
    }

    /** 内存立即生效，持久化与清除经过相同的串行队列。 */
    public void recordPlayback(String network, String url, PlaybackWindow.Sample sample) {
        PlaybackStat row = speedTestEngine.history().record(network, url, sample, System.currentTimeMillis());
        ioExecutor.execute(() -> {
            try { speedTestEngine.history().persist(database.channelDao(), row); }
            catch (RuntimeException e) { Timber.w(e, "保存播放质量失败"); }
        });
    }

    public void clearPlayback(String network, ClearCallback done) {
        ioExecutor.execute(() -> {
            try {
                speedTestEngine.history().clearNetwork(database.channelDao(), network);
                rebuildDisplayGroups();
                EventBus.getDefault().post(new CatalogChanged());
                done.onResult(true);
            } catch (RuntimeException e) {
                Timber.w(e, "清除播放质量失败");
                done.onResult(false);
            }
        });
    }

    public void clearMetrics(ClearCallback done) {
        ioExecutor.execute(() -> {
            try {
                if (!speedTestEngine.clearMetrics(database.channelDao())) {
                    done.onResult(false);
                    return;
                }
                rebuildDisplayGroups();
                Hawk.put(HawkConfig.SPEED_TEST_LAST_TIME, 0L);
                EventBus.getDefault().post(new CatalogChanged());
                done.onResult(true);
            } catch (Exception e) {
                Timber.w(e, "清除测速记录失败");
                done.onResult(false);
            }
        });
    }

    /** 在新列表中按频道 key 重新定位当前分组/频道索引；找不到则保持原索引（由 getter 兜底校正） */
    private void relocateCurrent(List<ChannelGroup> groups, String key) {
        for (int g = 0; g < groups.size(); g++) {
            List<LiveChannel> channels = groups.get(g).getChannels();
            for (int c = 0; c < channels.size(); c++) {
                if (key.equals(channels.get(c).getKey())) {
                    currentGroupIndex = g;
                    currentChannelIndex = c;
                    return;
                }
            }
        }
    }

    private void persistSourceMap(String hawkKey, Map<String, List<String>> map) {
        try {
            Hawk.put(hawkKey, gson.toJson(map));
        } catch (Exception e) {
            Timber.w(e, "保存线路映射失败: %s", hawkKey);
        }
    }

    // ============ 私有方法 ============

    private List<ChannelGroup> loadFromDatabase() {
        return groupRows(database.channelDao().getAllChannels());
    }

    private List<ChannelGroup> groupRows(List<LiveChannel> channels) {
        Map<String, ChannelGroup> groups = new LinkedHashMap<>();
        for (LiveChannel channel : channels) {
            deserializeChannel(channel);
            String name = channel.getGroupName() != null ? channel.getGroupName() : "未分类";
            ChannelGroup group = groups.get(name);
            if (group == null) {
                group = new ChannelGroup(name);
                groups.put(name, group);
            }
            channel.setGroupName(name);
            group.getChannels().add(channel);
        }
        return new ArrayList<>(groups.values());
    }

    private void replaceCatalog(List<ChannelGroup> groups) {
        List<LiveChannel> rows = new ArrayList<>();
        for (ChannelGroup group : groups) {
            for (LiveChannel channel : group.getChannels()) {
                channel.setSourceUrlsJson(gson.toJson(channel.getSourceUrls()));
                rows.add(channel);
            }
        }
        if (rows.isEmpty()) throw new IllegalStateException("拒绝写入空列表");
        LiveChannelDatabase.LiveChannelDao dao = database.channelDao();
        database.runInTransaction(() -> {
            List<LiveChannelDatabase.Backup> backup = new ArrayList<>();
            for (LiveChannel previous : dao.getAllChannels()) {
                LiveChannelDatabase.Backup row = new LiveChannelDatabase.Backup();
                row.position = backup.size();
                row.payload = gson.toJson(previous);
                backup.add(row);
            }
            if (!backup.isEmpty()) {
                List<LiveChannelDatabase.Backup> old = dao.readBackup();
                if (old.size() > backup.size()) dao.removeBackup(old.subList(backup.size(), old.size()));
                dao.saveBackup(backup);
            }
            dao.deleteAll();
            dao.insertChannels(rows);
        });
    }

    private void deserializeChannel(LiveChannel channel) {
        try {
            if (channel.getSourceUrlsJson() != null && !channel.getSourceUrlsJson().isEmpty()) {
                List<String> urls = gson.fromJson(channel.getSourceUrlsJson(),
                        new TypeToken<List<String>>(){}.getType());
                channel.setSourceUrls(urls != null ? urls : new ArrayList<>());
            }
            if (channel.getSpeedsJson() != null && !channel.getSpeedsJson().isEmpty()) {
                List<Double> speeds = gson.fromJson(channel.getSpeedsJson(),
                        new TypeToken<List<Double>>(){}.getType());
                channel.setSpeeds(speeds != null ? speeds : new ArrayList<>());
            }
        } catch (Exception e) {
            Timber.w(e, "反序列化频道数据失败: %s", channel.getChannelName());
        }
    }

    /**
     * 记录上次播放频道。换台在主线程触发，而 Hawk 写入含序列化与磁盘 IO，
     * 因此放到后台线程；连续快速换台时合并为一次，只写最终停留的频道。
     */
    private void saveLastChannel(LiveChannel channel) {
        if (channel == null) return;
        // 已有待执行任务时只替换目标频道，无需再提交
        if (pendingLastChannel.getAndSet(channel) != null) return;
        prefsExecutor.execute(() -> {
            LiveChannel latest = pendingLastChannel.getAndSet(null);
            if (latest == null) return;
            try {
                if (latest.getChannelName() != null) {
                    Hawk.put(HawkConfig.LIVE_LAST_CHANNEL, latest.getChannelName());
                }
                if (latest.getGroupName() != null) {
                    Hawk.put(HawkConfig.LIVE_LAST_GROUP, latest.getGroupName());
                }
            } catch (Exception e) {
                Timber.w(e, "保存上次频道失败");
            }
            try {
                database.channelDao().updateLastPlayTimeByName(
                        latest.getChannelName(), latest.getGroupName(), System.currentTimeMillis());
            } catch (Exception e) {
                Timber.w(e, "更新最后播放时间失败");
            }
        });
    }
}
