package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.player.MulticastEndpoint;
import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.cache.LiveChannelDatabase;
import com.github.tvbox.osc.cache.LiveChannelDatabase.Metric;
import com.github.tvbox.osc.discovery.NetworkDefaults;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.StreamQualityScorer;
import com.google.gson.Gson;
import com.orhanobut.hawk.Hawk;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import timber.log.Timber;

/** 按网络和传输地址缓存，所有探测经过 SpeedRound，播放失败由 SourceHealth 独立管理。 */
public final class SpeedTestEngine {
    private static final SpeedTestEngine INSTANCE = new SpeedTestEngine();
    public static final String FAILURE_UNSUPPORTED = "UNSUPPORTED", FAILURE_HIGH_LATENCY = "HIGH_LATENCY";
    private final Map<String, Long> lastTests = new ConcurrentHashMap<>();
    private final AtomicBoolean busy = new AtomicBoolean();
    private volatile SpeedRound active;
    private final Map<String, SpeedTestResult> cache = new ConcurrentHashMap<>();
    private final SourceHealth health = new SourceHealth();
    private final PlaybackHistory history = new PlaybackHistory();
    public PlaybackHistory history() { return history; }
    private final Gson gson = new Gson();
    private volatile LiveChannelDatabase.LiveChannelDao dao;
    private SpeedTestEngine() {}
    public static SpeedTestEngine getInstance() { return INSTANCE; }
    public SourceHealth health() { return health; }
    public boolean isRunning() { return busy.get(); }

    public interface SpeedTestCallback {
        void onItemComplete(SpeedTestResult result, int current, int total);
        void onAllComplete(List<SpeedTestResult> results, long totalTime);
        void onError(String errorMsg);
        void onProgress(int current, int total, String currentChannel);
        void onCancelled(int completed, int total);
    }

    static String key(String network, String url) { return network.length() + ":" + network + url; }

    public synchronized void loadMetrics(LiveChannelDatabase.LiveChannelDao database) {
        if (dao != null) return;
        long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30);
        List<Metric> expired = new ArrayList<>();
        try {
            int latency = Hawk.get(HawkConfig.SPEED_TEST_MAX_LATENCY, HawkConfig.DEFAULT_SPEED_TEST_MAX_LATENCY);
            for (Metric row : database.readMetrics()) {
                try {
                    SpeedTestResult r = gson.fromJson(row.payload, SpeedTestResult.class);
                    if (r == null || r.getTestTime() < cutoff || !row.url.equals(r.getUrl())) expired.add(row);
                    else if (!row.network.isEmpty()) {
                        StreamQualityScorer.score(r, latency);
                        cache.put(key(row.network, row.url), r);
                        Long last = lastTests.get(row.network);
                        if (last == null || last < r.getTestTime()) lastTests.put(row.network, r.getTestTime());
                    }
                } catch (RuntimeException invalid) { expired.add(row); }
            }
            if (!expired.isEmpty()) database.removeMetrics(expired);
            dao = database;
            try { history.load(database, System.currentTimeMillis()); }
            catch (RuntimeException e) { Timber.w(e, "加载播放质量记录失败"); }
        } catch (Exception e) { Timber.w(e, "加载测速记录失败"); }
    }

    public SpeedTestResult getCachedResult(String url) {
        return cached(NetworkDefaults.metricKey(), url);
    }

    /** 保留原始测速记录，原生 UDP/RTP 同组读取时间较新的结果。 */
    private SpeedTestResult cached(String network, String url) {
        if (url == null) return null;
        SpeedTestResult result = cache.get(key(network, url));
        if (url.startsWith("udp://") || url.startsWith("rtp://")) {
            String alias = (url.startsWith("udp") ? "rtp" : "udp") + url.substring(3);
            SpeedTestResult other = cache.get(key(network, alias));
            if (other != null && (result == null || other.getTestTime() > result.getTestTime())) return other;
        }
        return result;
    }

    public boolean isCooling(String url, boolean useTests) {
        return url != null && health.cooling(url, System.currentTimeMillis(), getCachedResult(url), useTests);
    }

    public void networkChanged() {
        cancel();
        health.clear();
    }

    public void cancel() {
        SpeedRound round = active;
        if (round != null) round.close();
    }

    public void testChannel(LiveChannel channel, SpeedTestCallback callback) {
        testChannels(channel == null ? Collections.emptyList() : Collections.singletonList(channel), callback);
    }

    public void testChannels(List<LiveChannel> channels, SpeedTestCallback callback) {
        start(channels, true, callback);
    }

    public void testChannelsIncremental(List<LiveChannel> channels, SpeedTestCallback callback) {
        start(channels, false, callback);
    }

    private void start(List<LiveChannel> channels, boolean force, SpeedTestCallback callback) {
        if (channels == null || channels.isEmpty() || !busy.compareAndSet(false, true)) {
            if (callback != null) callback.onError(channels == null || channels.isEmpty() ?
                    "没有需要测速的频道" : "测速或缓存更新正在进行");
            return;
        }
        try {
            SpeedRound round = new SpeedRound(callback);
            active = round;
            new Thread(() -> run(round, channels, force, callback), "iptv-speed").start();
        } catch (RuntimeException e) {
            cancel();
            active = null;
            busy.set(false);
            if (callback != null) callback.onError("启动测速失败");
        }
    }

    private void run(SpeedRound round, List<LiveChannel> channels, boolean force, SpeedTestCallback cb) {
        long start = System.nanoTime();
        String error = null;
        boolean cancelled;
        try {
            for (LiveChannel c : channels) round.plan.add(c);
            List<String> due = new ArrayList<>();
            long now = System.currentTimeMillis();
            for (String url : round.plan.names.keySet()) {
                SpeedTestResult old = cache.get(key(round.network, url));
                if (force || SpeedPlan.due(old, now, round.interval)) due.add(url);
            }
            if (round.plan.names.isEmpty()) error = "没有可测速的 HTTP 或组播线路";
            else if (!due.isEmpty()) {
                round.execute(due, force);
                if (round.current()) {
                    if (round.results.isEmpty()) error = "原生组播暂时熔断，可通过网络诊断复测";
                    else {
                        publish(round);
                        DisplaySettings settings = new DisplaySettings();
                        for (LiveChannel channel : channels) {
                            if (!round.current()) break;
                            applyMetrics(channel, settings);
                        }
                        if (round.current()) lastTests.put(round.network, System.currentTimeMillis());
                    }
                }
            }
        } catch (Exception e) {
            if (round.current()) {
                Timber.e(e, "测速异常");
                error = "测速异常，请重试";
            }
        } finally {
            cancelled = !round.current();
            active = null;
            round.close();
            busy.set(false);
        }
        if (cb == null) return;
        if (cancelled) cb.onCancelled(round.completed, round.total);
        else if (error != null) cb.onError(error);
        else cb.onAllComplete(new ArrayList<>(round.results.values()),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }

    /** 每个实际 URL 只提交一次最终结果，失败退避按轮次计算，取消和切网不更新当前网络。 */
    private void publish(SpeedRound round) {
        List<Metric> rows = new ArrayList<>();
        for (SpeedTestResult result : round.results.values()) {
            SpeedTestResult old = cache.get(key(round.network, result.getUrl()));
            if (!result.isAvailable()) result.setFailureStreak(old == null ? 1 : Math.min(8, old.getFailureStreak() + 1));
            Metric row = new Metric();
            row.network = round.network;
            row.url = result.getUrl();
            row.payload = gson.toJson(result);
            rows.add(row);
        }
        if (!round.current()) return;
        if (dao != null) dao.saveMetrics(rows);
        if (!round.current()) return;
        for (SpeedTestResult result : round.results.values())
            cache.put(key(round.network, result.getUrl()), result);
    }

    public void recoveredByDiscovery(SpeedTestResult old) {
        if (old == null || old.isAvailable() || dao == null || !busy.compareAndSet(false, true)) return;
        try {
            Metric row = new Metric();
            row.network = NetworkDefaults.metricKey();
            row.url = old.getUrl();
            String key = key(row.network, row.url);
            if (cache.get(key) != old) return;
            dao.removeMetrics(Collections.singletonList(row));
            cache.remove(key, old);
        } finally { busy.set(false); }
    }

    public boolean clearMetrics(LiveChannelDatabase.LiveChannelDao database) {
        if (!busy.compareAndSet(false, true)) return false;
        try {
            database.removeMetrics(database.readMetrics());
            cache.clear();
            Hawk.delete(HawkConfig.SPEED_TEST_RESULT_CACHE);
            lastTests.clear();
            return true;
        } finally { busy.set(false); }
    }

    public static final class DisplaySettings {
        private final boolean sort = Hawk.get(HawkConfig.SPEED_SORT_SOURCES, true);
        private final int mode = Hawk.get(HawkConfig.SPEED_SORT_MODE, HawkConfig.SORT_MODE_QUALITY_SCORE);
        private final String network = NetworkDefaults.metricKey();
        private final boolean feedback = Hawk.get(HawkConfig.PLAYBACK_FEEDBACK, true);
        private final long now = System.currentTimeMillis();
        public boolean qualitySort() { return sort && mode == HawkConfig.SORT_MODE_QUALITY_SCORE; }
        public List<String> targets(String source) { return routes.routes(source); }
        private final SpeedPlan routes = new SpeedPlan(Hawk.get(HawkConfig.NATIVE_MULTICAST, true),
                Hawk.get(HawkConfig.UDPXY_BASE, ""));
    }

    public PlaybackHistory.Rating rating(String url, DisplaySettings settings) {
        String key = key(settings.network, MulticastEndpoint.healthKey(url));
        return history.rating(key, cached(settings.network, url), settings.feedback, settings.now);
    }

    /** 自动换源按实际 URL 评分，避免把原生地址的成绩套在代理上。 */
    public String lastStable(String channel, DisplaySettings settings) {
        return settings.qualitySort() && settings.feedback ? history.lastStable(settings.network, channel) : null;
    }

    public int priority(String url, DisplaySettings settings) {
        return settings.qualitySort() ? rating(url, settings).priority() : 0;
    }

    public void applyMetrics(LiveChannel channel, DisplaySettings settings) {
        synchronized (channel) {
            List<String> urls = channel.getSourceUrls();
            if (urls == null || urls.isEmpty()) return;
            List<Double> speeds = new ArrayList<>();
            List<Integer> scores = new ArrayList<>();
            List<Boolean> verified = new ArrayList<>();
            double best = 0;
            long oldest = Long.MAX_VALUE;
            int score = 0;
            String resolution = null;
            for (String source : urls) {
                SpeedTestResult r = null;
                String target = null;
                for (String url : settings.targets(source)) {
                    SpeedTestResult next = cached(settings.network, url);
                    oldest = Math.min(oldest, next == null ? 0 : next.getTestTime());
                    SpeedTestResult better = SpeedPlan.better(r, next);
                    if (target == null || better != r) target = url;
                    r = better;
                }
                boolean good = r != null && r.isAvailable();
                double speed = good ? r.getSpeed() : 0;
                String actual = target == null ? source : target;
                PlaybackHistory.Rating rating = history.rating(key(settings.network, MulticastEndpoint.healthKey(actual)), r, settings.feedback, settings.now);
                verified.add(good && r.isDetailed());
                speeds.add(speed);
                scores.add(rating.priority());
                best = Math.max(best, speed);
                if (rating.score > score) {
                    score = rating.score;
                    resolution = good ? r.getResolution() : null;
                }
            }
            channel.setSpeeds(speeds);
            channel.setBestSpeed(best);
            channel.setBestQualityScore(score);
            channel.setBestResolution(resolution);
            channel.setLastSpeedTestTime(oldest == Long.MAX_VALUE ? 0 : oldest);
            if (settings.sort) {
                if (settings.qualitySort()) channel.sortSourcesByScores(scores);
                else channel.sortSourcesByMetrics(null, verified);
            }
        }
    }

    private long lastTime() {
        Long last = lastTests.get(NetworkDefaults.metricKey());
        return last == null ? 0 : last;
    }

    public boolean needsSpeedTest() {
        int hours = Hawk.get(HawkConfig.SPEED_TEST_INTERVAL, HawkConfig.DEFAULT_SPEED_TEST_INTERVAL);
        return Hawk.get(HawkConfig.SPEED_TEST_ENABLED, true)
                && Hawk.get(HawkConfig.SPEED_TEST_MODE, HawkConfig.SPEED_MODE_MANUAL) == HawkConfig.SPEED_MODE_PERIODIC_PROMPT
                && System.currentTimeMillis() - lastTime() >= TimeUnit.HOURS.toMillis(hours);
    }

    public boolean shouldPromptOnLaunch() { return needsSpeedTest(); }

    public String getLastTestTimeDescription() {
        long last = lastTime();
        if (last == 0) return "当前网络尚未测速";
        long minutes = (System.currentTimeMillis() - last) / 60000;
        if (minutes >= 1440) return minutes / 1440 + " 天前";
        if (minutes >= 60) return minutes / 60 + " 小时前";
        return minutes > 0 ? minutes + " 分钟前" : "刚刚";
    }
}
