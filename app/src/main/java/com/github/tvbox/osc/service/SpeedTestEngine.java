package com.github.tvbox.osc.service;

import com.github.tvbox.osc.App;
import com.github.tvbox.osc.api.ChannelManager;
import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.discovery.NetworkDefaults;
import com.github.tvbox.osc.player.MulticastCircuit;
import com.github.tvbox.osc.player.MulticastEndpoint;
import com.github.tvbox.osc.util.MulticastUrl;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LineQuality;
import com.github.tvbox.osc.util.MediaClock;
import com.github.tvbox.osc.util.MediaProbe;
import com.github.tvbox.osc.util.PlaybackGate;
import com.github.tvbox.osc.util.ProtocolFilter;
import com.github.tvbox.osc.util.StreamQualityScorer;
import com.github.tvbox.osc.util.StreamUrl;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import timber.log.Timber;

/**
 * 直播源测速引擎
 * 
 * 功能：
 * 1. 并发测速 - 多线程同时测试多个源
 * 2. 增量测速 - 仅测试未测试或过期的源
 * 3. 速度评估 - 通过下载数据计算实际带宽
 * 4. 延迟检测 - 测量连接延迟
 * 5. 可用性检测 - 验证源是否可用
 * 6. 支持取消 - 可随时取消正在进行的测速
 */
public class SpeedTestEngine {

    private static volatile SpeedTestEngine instance;

    /**
     * 是否有测速轮次在进行（含"已登记、等待上一轮收尾后才真正开始"的轮次）。
     * 只允许当前轮次（currentRound）清除，旧轮次收尾时不得改动它。
     */
    private final AtomicBoolean isRunning = new AtomicBoolean(false);

    /** 保护 currentRound / isRunning 的切换，保证"登记新一轮"与"旧一轮收尾清标记"互斥 */
    private final Object roundLock = new Object();

    /** 当前（最新登记的）测速轮次；null 表示没有测速 */
    private volatile Round currentRound;

    /**
     * 控制线程：串行执行"等待上一轮收尾 → 收集线路 → 启动新一轮"。
     * testChannels 可能在主线程（Service.onStartCommand / 拉源回调）被调用，
     * 等待旧一轮的 join 不能放在调用线程上，否则遥控器按键无响应甚至 ANR。
     * 单线程保证连续多次"重新测速"按调用顺序处理。
     */
    private final ExecutorService controlExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SpeedTestControl");
        t.setDaemon(true);
        return t;
    });

    /** 重新测速时最多等待上一轮收尾的时间；超时后新一轮照常开始（各轮状态已隔离，不会互相干扰） */
    private static final long PREV_ROUND_WAIT_MS = 5000;

    /**
     * 单轮测速的全部可变状态。
     * 以前线程池 / 取消标志 / 计数器都是引擎共享字段，"重新测速"时新一轮会把旧一轮
     * 的取消标志重置为 false（旧一轮随后误报"测速完成"），旧一轮的 finally 又会关掉
     * 新一轮的线程池并清除 isRunning。现在每轮各持一份，旧一轮只能碰自己的状态。
     */
    private static final class Round {
        final SpeedTestCallback callback;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicInteger completed = new AtomicInteger(0);
        /**
         * 被新一轮顶替。顶替后仍会派发一次 onCancelled（而不是静默结束）：
         * 新一轮可能由另一个入口发起（如 Service 的一轮被 Worker 顶替），旧入口若收不到终态回调，
         * 前台通知、UI 进度条、Worker 的 latch 都会一直挂着。
         * 同一入口"重新测速"引起的闪跳由回调方自行判断（如 Service 用 activeCallback 区分）。
         */
        volatile boolean superseded;
        volatile ExecutorService pool;
        /** 本轮的实测池（单线程，见 runRound） */
        volatile ExecutorService measurePool;
        volatile Thread runner;
        volatile int total;
        /** 本轮开始时间：testTime 早于它的缓存结果不是本轮测的（本轮未测），不能据此删除/排序 */
        volatile long startTime;
        /**
         * 本轮已进入收尾（排序/过滤/生成本地列表）。之后才结束的迟到任务不再写缓存和频道：
         * 它们赶不上排序与本地列表，写进去只会让"已完成"的一轮数据前后不一致。
         * 读写都在 synchronized(round) 内，与任务写结果互斥。
         */
        boolean finished;
        /**
         * 局部轮次（只测个别频道，如"测速本频道"）。完整跑完也不更新全局轮次标记
         * （lastRoundStartedAt / SPEED_TEST_LAST_ROUND_START / SPEED_TEST_LAST_TIME）：
         * 否则其它频道上一轮完整测速的结果全部早于"最近一轮开始时间"而变成"未测"，
         * "周期性打开时提示测速"也会被一次单频道测速压下去。
         */
        final boolean partial;
        final ProbeCache.Undo undo = new ProbeCache.Undo();
        final SpeedRound probes = new SpeedRound(MulticastUrl.directEnabled(),
                MulticastUrl.udpxy(), MulticastCircuit.NETWORK.generation(),
                Hawk.get(HawkConfig.SPEED_TEST_INTERVAL, HawkConfig.DEFAULT_SPEED_TEST_INTERVAL));
        final boolean force;
        volatile String network = NetworkDefaults.metricKey();
        boolean stale() { return probes.generation != MulticastCircuit.NETWORK.generation(); }

        Round(SpeedTestCallback callback, boolean partial, boolean force) {
            this.force = force;
            this.callback = callback;
            this.partial = partial;
        }
    }

    /** 测速结果缓存最大条数（LRU，防止长时间运行后内存无界增长） */
    private static final int MAX_RESULT_CACHE = 4000;

    /** 单轮测速最多测试的线路总数（按频道数均摊到每个频道） */
    private static final int MAX_TEST_LINES = 2000;

    /**
     * 失败分类：无法用 HTTP 测速（RTSP/RTMP 等流式协议）。
     * 这类线路仍可播放，测速后不应作为"不可用线路"被移除。
     */
    public static final String UNTESTABLE = "UNTESTABLE";

    /**
     * 测速结果缓存（LRU，按访问顺序淘汰最久未用项）。
     * 相比无界 Map，可避免超大订阅源多轮测速后内存持续攀升。
     */
    private final ProbeCache resultCache = new ProbeCache(MAX_RESULT_CACHE, NetworkDefaults::metricKey);

    /** 上次持久化时间戳（节流控制） */
    private volatile long lastPersistTime = 0;
    /** 上次持久化后新增/更新的结果数（用于按条数增量触发） */
    private final AtomicInteger dirtyCount = new AtomicInteger(0);
    /**
     * 增量持久化触发阈值：每 N 条结果保存一次。
     *
     * 每次保存都要全量重建最多 SPEED_TEST_RESULT_CACHE_MAX（3000）条 JSON 并写 Hawk，
     * 阈值过小会在一轮测速（可达 2000 条线路）中触发数百次全量序列化，
     * 在低内存盒子上造成明显的 GC 压力与卡顿。
     */
    private static final int PERSIST_ITEM_INTERVAL = 200;
    /** 增量持久化触发阈值：每 N 毫秒最多保存一次（避免 Hawk 写入抖动） */
    private static final long PERSIST_TIME_INTERVAL_MS = 30000;

    /** 最近一轮完整跑完的测速开始时间（见 getLastRoundStartedAt），持久化在 Hawk */
    private volatile long lastRoundStartedAt;
    private volatile long abortedFullRoundAt;

    public boolean abortedFullRound(long start) {
        return start > 0 && start == abortedFullRoundAt;
    }

    /**
     * 最近一次完整跑完的<b>局部轮次</b>（见 Round#partial）的快照；在该轮 onAllComplete 之前发布。
     * 整轮测速从不读它（调用方按自己的 channelKey 区分轮次类型），
     * 避免整轮收尾期间局部轮次插队完成导致整轮被误按局部轮次持久化。
     */
    private volatile PartialRoundSnapshot lastPartialRound;

    /**
     * 局部轮次（只测个别频道，如"测速本频道"）完成时的快照。
     * ChannelManager 在该轮回调里读取，据此只对<b>本轮实际传入的频道</b>重排/裁剪并持久化——
     * 不能按"缓存里有本轮结果的线路"倒推频道：同一线路常被多个频道共享，会把没测过的频道卷进来。
     */
    public static final class PartialRoundSnapshot {
        /** 本轮开始时间（epoch ms） */
        public final long startedAt;
        /** 本轮实际传入的频道 key 集合（{@link LiveChannel#getKey()}） */
        public final java.util.Set<String> channelKeys;
        /**
         * true＝疑似网络异常：测前有可用线路、本轮却全部因网络类错误失败。
         * 本轮写入的缓存已回滚为测前状态，调用方不应应用本轮结果（不隐藏频道、不写库、不动本地列表）。
         */
        public final boolean networkAborted;

        PartialRoundSnapshot(long startedAt, java.util.Set<String> channelKeys, boolean networkAborted) {
            this.startedAt = startedAt;
            this.channelKeys = channelKeys == null
                    ? java.util.Collections.<String>emptySet()
                    : java.util.Collections.unmodifiableSet(channelKeys);
            this.networkAborted = networkAborted;
        }
    }

    /** 测速回调接口 */
    public interface SpeedTestCallback {
        /** 单个源测速完成 */
        void onItemComplete(SpeedTestResult result, int current, int total);
        /** 所有测速完成 */
        void onAllComplete(List<SpeedTestResult> results, long totalTime);
        /** 测速出错 */
        void onError(String errorMsg);
        /** 测速进度更新 */
        void onProgress(int current, int total, String currentChannel);
        /** 测速被取消 */
        void onCancelled(int completed, int total);
        /**
         * 一个频道的线路全部测完：该频道的测速值、最佳指标与线路排序已按本轮结果更新，可立即刷新界面。
         * 本轮不可用线路的剔除仍在整轮结束后统一进行（需要整轮结果判断是否断网）。
         * 在测速线程上回调；本轮已取消/已收尾后不再回调。
         */
        default void onChannelComplete(LiveChannel channel, int completedChannels, int totalChannels) {}
    }

    private SpeedTestEngine() {
        loadCacheFromHawk();
        try {
            Long v = Hawk.get(HawkConfig.SPEED_TEST_LAST_ROUND_START, 0L);
            lastRoundStartedAt = v != null ? v : 0L;
        } catch (Throwable ignore) {
            lastRoundStartedAt = 0L;
        }
    }

    /**
     * 最近一轮<b>完整跑完</b>（未取消、未被顶替）的测速开始时间（epoch ms），从未完成过则为 0。
     * 在该轮 onAllComplete 回调之前更新并持久化，冷启动后仍可用。
     *
     * <p>testTime 早于它的缓存结果不是这一轮测出来的（超出每频道配额、上一轮残留、从 Hawk 恢复），
     * 调用方在过滤/排序/选最佳线路时应把它们当作"未测"，绝不能当作失败。
     * 只在完整跑完时更新：进行中或被取消的一轮不会让已完成那一轮的结果突然"过期"。
     */
    public long getLastRoundStartedAt() {
        return lastRoundStartedAt;
    }

    /**
     * 最近一次完整跑完的局部轮次的快照（null 表示还没有），仅内存记录。
     * 只应在局部轮次自己的 onAllComplete 回调链里读取（快照在回调前由同一线程发布，可见性有保证）；
     * 整轮测速的收尾不要读它。
     */
    public PartialRoundSnapshot getLastPartialRound() {
        return lastPartialRound;
    }

    /** 测速缓存单独存放的文件名（位于应用私有 files 目录） */
    private static final String CACHE_FILE_NAME = "speed_test_cache.json";

    /**
     * 测速缓存文件。3000 条结果约 300KB：放在 Hawk 共用的 SharedPreferences 里，
     * 冷启动要在主线程连同解密一起解析，且之后任何一次设置写入（Hawk 用 commit 同步写）都要整份重写这个大 XML。
     * 单独成文件后只在测速持久化时写、冷启动读一次。拿不到 Context（如单元测试）时返回 null，退回 Hawk。
     */
    private static File cacheFile() {
        try {
            App app = App.getInstance();
            if (app == null) return null;
            File dir = app.getFilesDir();
            return dir != null ? new File(dir, CACHE_FILE_NAME) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String readFileUtf8(File f) throws java.io.IOException {
        InputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.max(1024, Math.min(f.length(), 4L << 20)));
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        } finally {
            try { in.close(); } catch (Exception ignore) {}
        }
    }

    /** 先写临时文件再改名：写到一半被杀/断电时旧文件仍完整，不会留下半截 JSON */
    private static void writeFileAtomic(File f, String content) throws java.io.IOException {
        File tmp = new File(f.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(content.getBytes("UTF-8"));
            out.flush();
            try { out.getFD().sync(); } catch (Exception ignore) {}
        } finally {
            try { out.close(); } catch (Exception ignore) {}
        }
        if (!tmp.renameTo(f)) {
            // 个别文件系统不允许覆盖式改名：先删旧文件再改名
            f.delete();
            if (!tmp.renameTo(f)) {
                tmp.delete();
                throw new java.io.IOException("rename failed: " + f);
            }
        }
    }

    /** 旧版本（≤1.2.4）存在 Hawk 里的缓存是否还未迁走；迁移成功写入文件后删除 Hawk 中的旧键 */
    private volatile boolean legacyHawkCachePresent = false;

    /** 加载持久化的测速结果缓存（冷启动即可使用历史评分/最佳源判断）：优先读独立文件，没有则读 1.2.4 存在 Hawk 中的旧数据 */
    private void loadCacheFromHawk() {
        try {
            String json = null;
            File f = cacheFile();
            if (f != null && f.isFile()) {
                try {
                    json = readFileUtf8(f);
                } catch (Throwable t) {
                    Timber.w(t, "读取测速缓存文件失败");
                }
            }
            if (json == null || json.isEmpty()) {
                json = Hawk.get(HawkConfig.SPEED_TEST_RESULT_CACHE, "");
                legacyHawkCachePresent = f != null && json != null && !json.isEmpty();
            }
            if (json == null || json.isEmpty()) return;
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                // 1.2.5 起用短键名存储（3000 条时体积小一半）；兼容 1.2.4 及以前的长键名
                boolean compact = o.has("u");
                String url = compact ? optStr(o, "u") : optStr(o, "url");
                if (url == null || url.isEmpty()) continue;
                String name = compact ? optStr(o, "n") : optStr(o, "channelName");
                SpeedTestResult r = new SpeedTestResult(url, name != null ? name : "");
                String network = o.optString("net", "");
                // 旧缓存无法确定网络及代理归属，首次升级后重新测量。
                if (network.isEmpty() || network.startsWith("session:")) continue;
                r.setMetricNetwork(network);
                r.setFailureStreak(o.optInt("fs", 0));
                r.setSegments(o.optInt("samples", 0), o.optInt("passed", 0));
                if (o.has("cv")) r.setVariation(o.optDouble("cv", 0));
                r.setDetailed(o.optBoolean("detail", true));
                r.setSpeed(o.optDouble(compact ? "s" : "speed", 0));
                // 缺字段按"未知延迟"(-1) 处理，而不是 0（0 现在表示同毫秒内响应，评分满分）
                r.setLatency(o.optLong(compact ? "l" : "latency", -1));
                r.setAvailable(o.optBoolean(compact ? "a" : "available", false));
                r.setResolution(optStr(o, compact ? "r" : "resolution"));
                r.setTestTime(o.optLong(compact ? "t" : "testTime", 0));
                r.setStatus(o.optInt(compact ? "st" : "status", r.isAvailable() ? 2 : 3));
                r.setBandwidth(o.optLong(compact ? "b" : "bandwidth", 0));
                r.setCodecs(optStr(o, compact ? "c" : "codecs"));
                r.setQualityScore(o.optInt(compact ? "q" : "qualityScore", 0));
                r.setFailureType(optStr(o, compact ? "f" : "failureType"));
                r.setHls(o.optBoolean("h", false));
                r.setVideoState(o.optInt("v", SpeedTestResult.VIDEO_UNKNOWN));
                r.setRealtime(clampRealtime(o.optDouble("x", 0)));
                r.setMeasuredTime(o.optLong("m", 0));
                resultCache.put(url, r);
            }
            Timber.d("从持久化恢复测速缓存: %d 条", resultCache.size());
        } catch (Exception e) {
            Timber.w(e, "加载测速缓存失败");
        }
    }

    /** 读可选字符串：缺失/JSON null 返回 null（AOSP 的 optString(key, null) 遇到 JSON null 会返回 "null"） */
    private static String optStr(JSONObject o, String key) {
        if (o == null || !o.has(key) || o.isNull(key)) return null;
        String v = o.optString(key, null);
        return v == null || v.isEmpty() ? null : v;
    }

    /**
     * 增量持久化：满足 条数阈值 或 时间阈值 时才实际写入 Hawk，
     * 用于测速进行中断点保存，避免中途取消/崩溃丢失结果。
     */
    private void persistCacheIncremental() {
        int dirty = dirtyCount.incrementAndGet();
        long now = System.currentTimeMillis();
        if (lastPersistTime == 0L) {
            // 首次调用时把基准时间设为当前，否则 now-0 必然超过时间阈值，
            // 导致每条结果都触发一次全量落盘
            lastPersistTime = now;
        }
        if (dirty >= PERSIST_ITEM_INTERVAL
                || (now - lastPersistTime) >= PERSIST_TIME_INTERVAL_MS) {
            persistCacheToHawk();
        }
    }

    /** 把当前 resultCache 持久化到 Hawk（LRU 上限 SPEED_TEST_RESULT_CACHE_MAX） */
    private synchronized void persistCacheToHawk() {
        try {
            dirtyCount.set(0);
            lastPersistTime = System.currentTimeMillis();
            // synchronizedMap 的迭代需显式加锁，避免并发写入时 ConcurrentModificationException
            List<SpeedTestResult> list;
            synchronized (resultCache) {
                list = resultCache.values();
            }
            // 排序只用于超限时保留最新，未超限时可跳过，省掉一次全量排序。
            // 上限（3000）大于单轮线路上限（2000），按 testTime 保留最新即可保证最近一整轮完整落盘
            int max = HawkConfig.SPEED_TEST_RESULT_CACHE_MAX;
            if (list.size() > max) {
                // 按测试时间降序，超过上限时保留最新
                // 用 Collections.sort 而非 List#sort（后者为 API 24，Android 5/6 会崩）
                java.util.Collections.sort(list, (a, b) -> Long.compare(b.getTestTime(), a.getTestTime()));
            }
            int limit = Math.min(list.size(), max);
            JSONArray arr = new JSONArray();
            for (int i = 0; i < limit; i++) {
                SpeedTestResult r = list.get(i);
                if (r == null || r.getUrl() == null) continue;
                // 短键名 + 省略默认值：3000 条结果要整体写进 SharedPreferences，体积直接影响冷启动内存
                JSONObject o = new JSONObject();
                if (r.getMetricNetwork() == null || r.getMetricNetwork().startsWith("session:")) continue;
                o.put("net", r.getMetricNetwork());
                if (r.getFailureStreak() > 0) o.put("fs", r.getFailureStreak());
                if (!r.isDetailed()) o.put("detail", false);
                if (r.getSamples() > 0) {
                    o.put("samples", r.getSamples());
                    o.put("passed", r.getPassed());
                }
                if (r.getVariation() != null) o.put("cv", r.getVariation());
                o.put("u", r.getUrl());
                if (r.getChannelName() != null) o.put("n", r.getChannelName());
                if (r.getSpeed() != 0) o.put("s", Math.round(r.getSpeed() * 10) / 10.0);
                o.put("l", r.getLatency());
                if (r.isAvailable()) o.put("a", true);
                if (r.getResolution() != null) o.put("r", r.getResolution());
                o.put("t", r.getTestTime());
                o.put("st", r.getStatus());
                if (r.getBandwidth() > 0) o.put("b", r.getBandwidth());
                if (r.getCodecs() != null) o.put("c", r.getCodecs());
                if (r.getQualityScore() != 0) o.put("q", r.getQualityScore());
                if (r.getFailureType() != null) o.put("f", r.getFailureType());
                if (r.isHls()) o.put("h", true);
                if (r.getVideoState() != SpeedTestResult.VIDEO_UNKNOWN) o.put("v", r.getVideoState());
                if (r.getRealtime() > 0) o.put("x", Math.round(r.getRealtime() * 100) / 100.0);
                if (r.getMeasuredTime() != r.getTestTime()) o.put("m", r.getMeasuredTime());
                arr.put(o);
            }
            String out = arr.toString();
            File f = cacheFile();
            if (f != null) {
                writeFileAtomic(f, out);
                if (legacyHawkCachePresent) {
                    // 迁移完成：删掉 SharedPreferences 里的旧大键，之后的设置写入不再拖着它
                    legacyHawkCachePresent = false;
                    try { Hawk.delete(HawkConfig.SPEED_TEST_RESULT_CACHE); } catch (Throwable ignore) {}
                }
            } else {
                Hawk.put(HawkConfig.SPEED_TEST_RESULT_CACHE, out);
            }
        } catch (Throwable e) {
            // 全量 JSON 序列化在低内存盒子上可能 OOM（Error 而非 Exception），也必须兜住，
            // 否则会打断测速线程的收尾（终态回调 / 清除运行标记）
            Timber.w(e, "持久化测速缓存失败");
        }
    }

    public static SpeedTestEngine getInstance() {
        if (instance == null) {
            synchronized (SpeedTestEngine.class) {
                if (instance == null) {
                    instance = new SpeedTestEngine();
                }
            }
        }
        return instance;
    }

    /**
     * 对单个频道的所有源进行测速（局部轮次，不更新全局轮次标记，见 Round#partial）
     */
    public void testChannel(LiveChannel channel, SpeedTestCallback callback) {
        if (channel == null || channel.getSourceCount() == 0) {
            if (callback != null) callback.onError("频道无可用源");
            return;
        }

        List<LiveChannel> channels = new ArrayList<>();
        channels.add(channel);
        testChannels(channels, callback, true);
    }

    /** 完整一轮测速（等同 testChannels(channels, callback, false)） */
    public void testChannels(List<LiveChannel> channels, SpeedTestCallback callback) {
        testChannels(channels, callback, false);
    }

    /**
     * 对多个频道的所有源进行测速。
     *
     * <p>本方法不阻塞调用线程：已有测速在进行时，旧一轮被标记为"被顶替"并取消，
     * 等待旧一轮收尾与启动新一轮都在控制线程上完成（调用方可能是主线程）。
     * 被顶替的旧一轮在收尾后会收到一次 onCancelled（新一轮的回调已登记之后）。
     * 回调可能在控制线程或测速线程上触发。
     *
     * @param partial true 表示只测个别频道的局部轮次（如"测速本频道"）：逐频道更新、剔除、排序、
     *                缓存持久化照常，但不更新"最近一轮开始时间 / 上次测速时间"等全局轮次标记，
     *                也不做断网判定（见 Round#partial）
     */
    public void testChannels(List<LiveChannel> channels, SpeedTestCallback callback, boolean partial) {
        testChannels(channels, callback, partial, partial || !Hawk.get(HawkConfig.SPEED_INCREMENTAL, true));
    }

    public void testChannels(List<LiveChannel> channels, SpeedTestCallback callback, boolean partial, boolean force) {
        final Round round = new Round(callback, partial, force);
        final Round prev;
        // 同步登记新一轮：调用返回后 isRunning() 立即为 true（Service / EPG 延迟加载依赖这一点），
        // 且旧一轮收尾时发现自己已不是 currentRound，不会清除运行标记
        synchronized (roundLock) {
            prev = currentRound;
            currentRound = round;
            isRunning.set(true);
        }
        if (prev != null) {
            // 已有测速在进行：顶替并取消它，然后从头开始新一轮
            // （用户再次点击"立即测速"时应重新开始，而不是被拒绝）
            Timber.i("已有测速任务在运行，取消后重新开始");
            prev.superseded = true;
            prev.cancelled.set(true);
        }

        if (channels == null || channels.isEmpty()) {
            finishRound(round);
            if (callback != null) {
                try {
                    callback.onError("没有需要测速的频道");
                } catch (Throwable ignore) {
                    Timber.w(ignore, "onError 回调异常");
                }
            }
            return;
        }

        try {
            controlExecutor.execute(() -> runRound(prev, round, channels));
        } catch (Throwable t) {
            // 控制线程不可用（线程创建失败等）：按启动失败处理，释放运行标记
            failStart(round, t);
        }
    }

    /** 控制线程：等待上一轮收尾后启动本轮 */
    private void runRound(Round prev, Round round, List<LiveChannel> channels) {
        try {
            if (prev != null) {
                waitRoundFinished(prev, PREV_ROUND_WAIT_MS);
            }
            // 等待期间本轮已被取消/顶替：不再启动
            if (round.cancelled.get()) {
                finishRound(round);
                // 被顶替同样派发 onCancelled：发起方可能不是新一轮的发起方，需要据此收尾
                if (round.callback != null) {
                    try {
                        round.callback.onCancelled(0, 0);
                    } catch (Throwable cbErr) {
                        Timber.w(cbErr, "onCancelled 回调异常");
                    }
                }
                return;
            }
            startTestRound(channels, round);
        } catch (Throwable t) {
            failStart(round, t);
        }
    }

    /**
     * 等待上一轮的测速线程结束（仅在控制线程上调用）。
     * 被顶替的轮次会在 500ms 级别内停止等待在途任务并跳过排序，通常很快结束；
     * 超时后不再等待——各轮状态已隔离，旧一轮无法再影响新一轮。
     */
    private void waitRoundFinished(Round prev, long maxWaitMs) {
        Thread t = prev.runner;
        if (t == null || t == Thread.currentThread()) return;
        try {
            t.join(maxWaitMs);
        } catch (InterruptedException ignore) {
            Thread.currentThread().interrupt();
        }
        if (t.isAlive()) {
            Timber.w("上一轮测速 %d ms 内未结束，直接开始新一轮", maxWaitMs);
        }
    }

    /** 启动阶段失败：释放本轮的运行标记与线程池并回调 onError */
    private void failStart(Round round, Throwable t) {
        // 启动阶段异常（如线程池/线程创建失败、收集线路时异常）也必须释放运行标记，
        // 否则 isRunning 永远为 true，之后再也无法测速
        Timber.e(t, "启动测速失败");
        shutdownPool(round.pool);
        shutdownPool(round.measurePool);
        finishRound(round);
        if (round.callback == null) return;
        if (round.superseded) {
            // 已被新一轮顶替：按"已取消"收尾，不报错误
            notifyCancelledQuietly(round.callback, round.completed.get(), round.total);
            return;
        }
        try {
            round.callback.onError("启动测速失败: " + String.valueOf(t.getMessage()));
        } catch (Throwable ignore) {
            Timber.w(ignore, "onError 回调异常");
        }
    }

    /** 派发 onCancelled，回调异常不外泄 */
    private static void notifyCancelledQuietly(SpeedTestCallback callback, int completed, int total) {
        if (callback == null) return;
        try {
            callback.onCancelled(completed, total);
        } catch (Throwable cbErr) {
            Timber.w(cbErr, "onCancelled 回调异常");
        }
    }

    /** 本轮结束：只有仍是当前轮次时才清除运行标记（旧一轮不能清掉新一轮的标记） */
    private void finishRound(Round round) {
        synchronized (roundLock) {
            if (currentRound == round) {
                currentRound = null;
                isRunning.set(false);
            }
        }
    }

    /** 播放卡顿缓冲时，单个测速任务最多暂缓的时长（有上限，避免被 awaitTask 判成任务超时） */
    private static final long PLAYBACK_BUFFERING_WAIT_MS = 8_000L;
    /** 暂缓/排队时的轮询间隔：便于及时响应取消 */
    private static final long PLAYBACK_POLL_MS = 300L;
    /** 排队等名额期间，连续这么久都没在播放才视为真的停播、不再限并发 */
    private static final long PLAYBACK_STOPPED_GRACE_MS = 3_000L;
    /** 有直播在播放时同时进行的线路验证数上限（实测本就只有 1 条） */
    private static final int PLAYBACK_MAX_CONCURRENT = 2;
    /** 播放期间的测速并发名额（跨轮次共用；公平模式，先排队的任务先拿到，单任务排队时长可预期） */
    private static final Semaphore PLAYBACK_PERMITS = new Semaphore(PLAYBACK_MAX_CONCURRENT, true);

    /**
     * 正在播放的直播卡在缓冲时暂缓测速，最多等 {@link #PLAYBACK_BUFFERING_WAIT_MS}，期间每 300ms 检查一次。
     * 等满仍在缓冲就照常测速（卡顿未必是测速造成的，不能无限期拖住整轮）。
     *
     * @return false 表示本轮已取消或线程被中断，任务应直接结束
     */
    private static boolean waitWhilePlaybackBuffering(AtomicBoolean cancelled) {
        long deadline = System.currentTimeMillis() + PLAYBACK_BUFFERING_WAIT_MS;
        while (PlaybackGate.isBuffering() && System.currentTimeMillis() < deadline) {
            if (cancelled.get()) return false;
            try {
                Thread.sleep(PLAYBACK_POLL_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !cancelled.get();
    }

    /**
     * 有直播在播放时申请测速并发名额（最多 {@link #PLAYBACK_MAX_CONCURRENT} 条同时测），没在播放时不限。
     * 排队最多 maxWaitMs（一个任务的测量预算），超时或期间停止播放就不再排队、直接测，
     * 保证单任务总耗时不超过 awaitMs；名额只在测量期间持有，测量计时本身不含排队时间。
     *
     * @return true 表示拿到了名额，调用方必须在 finally 中 release；
     *         false 表示未占名额（不在播放 / 排队超时 / 已取消或被中断，后两种调用方需自行检查）
     */
    private static boolean acquirePlaybackPermit(AtomicBoolean cancelled, long maxWaitMs) {
        // 进来时就没在播放：不限并发，直接测
        if (!PlaybackGate.isPlaying()) return false;
        long deadline = System.currentTimeMillis() + maxWaitMs;
        long notPlayingSince = 0L;
        while (true) {
            if (cancelled.get()) return false;
            long now = System.currentTimeMillis();
            if (now >= deadline) {
                Timber.d("播放期间测速排队超时，不再等待名额");
                return false;
            }
            // 排队中途看到"未在播放"不立即放行：换线出错到重新起播之间会短暂为 false，
            // 一放行就不再受限，连续换台时排队任务会被反复放出去满并发跑。连续一段时间都没在播放才放行
            if (PlaybackGate.isPlaying()) {
                notPlayingSince = 0L;
            } else if (notPlayingSince == 0L) {
                notPlayingSince = now;
            } else if (now - notPlayingSince >= PLAYBACK_STOPPED_GRACE_MS) {
                return false;
            }
            try {
                if (PLAYBACK_PERMITS.tryAcquire(PLAYBACK_POLL_MS, TimeUnit.MILLISECONDS)) return true;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /**
     * 等待单个任务结束。按短间隔轮询，以便本轮被取消后能尽快停止等待，
     * 而不是对每个在途任务都等满 awaitMs。
     *
     * @return false 表示因本轮被取消而放弃等待
     */
    private static boolean awaitTask(Future<?> future, long awaitMs, AtomicBoolean cancelled) {
        long deadline = System.currentTimeMillis() + awaitMs;
        while (true) {
            if (cancelled.get()) return false;
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) {
                Timber.w("测速任务超时");
                return true;
            }
            try {
                future.get(Math.min(left, 500L), TimeUnit.MILLISECONDS);
                return true;
            } catch (TimeoutException te) {
                // 继续轮询
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception e) {
                Timber.w("测速任务失败");
                return true;
            }
        }
    }

    private static boolean isFinished(Round round) {
        synchronized (round) {
            return round.finished;
        }
    }

    /** 收集线路、创建本轮线程池并启动本轮测速线程（调用方已登记本轮并置位 isRunning） */
    private void startTestRound(List<LiveChannel> channels, final Round round) {
        final SpeedTestCallback callback = round.callback;
        // 收集所有需要测试的URL。
        // 为控制单轮测速时长，总线路数以 MAX_TEST_LINES 为上限，按频道数均摊每个频道的线路配额，
        // 保证每个频道至少测1 条，不会整段跳过后面的频道。
        int channelCount = channels.size();
        int perChannel = Math.max(1, MAX_TEST_LINES / Math.max(1, channelCount));
        // 任务按频道顺序排列，线程池先进先出：总是先测排在前面的频道，
        // 每个频道的线路全部测完即单独更新该频道（见 onChannelTaskDone），不必等整轮结束
        List<SpeedTestTask> tasks = new ArrayList<>();
        // 同一频道对象在列表里重复出现时共用一个计数，避免提前判定"已测完"
        java.util.IdentityHashMap<LiveChannel, ChannelTracker> trackers = new java.util.IdentityHashMap<>();
        for (LiveChannel channel : channels) {
            if (channel == null) continue;
            // 取一次线路列表快照，避免 size 与 get 之间列表被替换/修改
            List<String> sourceUrls = channel.getSourceUrls();
            if (sourceUrls == null) continue;
            // 配额只算能 HTTP 测速的线路：RTSP/RTMP/组播直连等不可测速线路不发网络请求、瞬间出结果
            // （UNTESTABLE），仍然入队以便记下状态，但不能占掉配额，否则排在它们后面的 HTTP 线路永远测不到
            int size = sourceUrls.size();
            int testable = 0;
            ChannelTracker tracker = trackers.get(channel);
            for (int i = 0; i < size; i++) {
                String logical = sourceUrls.get(i);
                if (logical == null || logical.isEmpty()) continue;
                if (testable >= perChannel) break;
                boolean admitted = false;
                for (String url : round.probes.targets(logical)) {
                    if (!round.probes.schedule(url)) continue;
                    if (tracker == null) {
                        tracker = new ChannelTracker();
                        trackers.put(channel, tracker);
                    }
                    tracker.remaining.incrementAndGet();
                    tracker.verifyPending++;
                    tasks.add(new SpeedTestTask(channel, logical, url, i, tracker));
                    admitted = true;
                }
                // 同一逻辑源的原生与代理必须一起纳入配额。
                if (admitted) testable++;
            }
        }
        final int channelTotal = trackers.size();
        final AtomicInteger channelsDone = new AtomicInteger(0);

        // 局部轮次：记下本轮频道 key 与各线路测前的缓存结果。
        // 频道 key 供持久化时按频道圈定重排/裁剪范围；测前缓存供疑似断网时整轮回滚
        final java.util.Set<String> roundChannelKeys;
        final List<LiveChannel> roundChannels;
        boolean hadAvail = false;
        if (round.partial) {
            roundChannelKeys = new java.util.HashSet<>();
            roundChannels = new ArrayList<>();
            for (LiveChannel ch : trackers.keySet()) {
                if (ch == null) continue;
                roundChannelKeys.add(ch.getKey());
                roundChannels.add(ch);
            }
            for (SpeedTestTask task : tasks) {
                SpeedTestResult prior = resultCache.get(task.url);
                if (prior != null && prior.isAvailable()) {
                    hadAvail = true;
                    break;
                }
            }
        } else {
            roundChannelKeys = null;
            roundChannels = null;
        }
        final boolean hadAvailableBefore = hadAvail;

        final int totalCount = tasks.size();
        round.total = totalCount;
        Timber.i("开始测速: %d 个频道, %d 个源(每频道上限 %d)", channelCount, totalCount, perChannel);

        if (totalCount == 0) {
            finishRound(round);
            if (round.superseded) {
                notifyCancelledQuietly(callback, 0, 0);
            } else if (callback != null) {
                callback.onError("没有可测速的线路");
            }
            return;
        }

        // 获取配置（对并发数做下限/上限兜底，防止 Hawk 脏数据导致
        // Executors.newFixedThreadPool 抛 IllegalArgumentException）
        int concurrencyRaw = Hawk.get(HawkConfig.SPEED_TEST_CONCURRENCY, HawkConfig.DEFAULT_SPEED_TEST_CONCURRENCY);
        // 并发数兜底 + 低内存设备自动降级：每个测速线程都有独立堆栈和下载缓冲区，
        // 低内存机型（小米盒子等）并发过高会叠加内存峰值导致 OOM/闪退。
        final int concurrency = Math.max(1, Math.min(concurrencyRaw, adaptiveConcurrencyCap()));
        int timeoutRaw = Hawk.get(HawkConfig.SPEED_TEST_TIMEOUT, HawkConfig.DEFAULT_SPEED_TEST_TIMEOUT);
        final int timeout = timeoutRaw > 0 ? timeoutRaw : HawkConfig.DEFAULT_SPEED_TEST_TIMEOUT;

        // 本轮私有线程池：runner 只向它提交、finally 只关闭它，绝不碰其它轮次的线程池。
        // 两阶段：验证池（按并发设置）先过滤掉连不上/返回错误页/HLS 拿不到分片的线路，
        // 通过的线路再进实测池做完整下载测量。实测池只有 1 个线程：同一时间只有一条线路在测速度，
        // 测出的速度不会因为多条线路同时下载、互相抢带宽而失真
        final ExecutorService pool = newBackgroundPool(concurrency, "SpeedTestVerify");
        // 1.3.4：实测池 3 个线程。推流类线路（直链 / RTMP / 组播，按码率推送、只占码率大小的带宽）
        // 可以同时测；HLS 按带宽下载，测量时独占（measureLock 写锁），不与任何测量重叠，测出的带宽不失真
        final ExecutorService measurePool = newBackgroundPool(
                Math.max(1, Math.min(PACED_MEASURE_THREADS, concurrency)), "SpeedTestMeasure");
        final java.util.concurrent.locks.ReentrantReadWriteLock measureLock =
                new java.util.concurrent.locks.ReentrantReadWriteLock(true);
        round.pool = pool;
        round.measurePool = measurePool;
        final AtomicBoolean cancelled = round.cancelled;
        final AtomicInteger completedCount = round.completed;

        // 等待上限：每次尝试最多 预算 + 看门狗宽限，再加重试次数，留出余量
        int retryCfg = Math.max(0, Hawk.get(HawkConfig.SPEED_TEST_RETRY, HawkConfig.DEFAULT_SPEED_TEST_RETRY));
        long perAttemptMs = Math.max(2, timeout) * 1000L + WATCHDOG_GRACE_MS + 2000L;
        final long measureBudgetMs = Math.max(((long) timeout * (MAX_SEGMENT_SAMPLE + 1) + 10) * 1000L,
                (retryCfg + 1) * perAttemptMs + 5000L);
        // 给播放让路的等待也算在单任务等待上限内：卡顿缓冲最多等 PLAYBACK_BUFFERING_WAIT_MS，
        // 排队等并发名额最多等一个任务的测量预算（见 acquirePlaybackPermit），再加自身的测量预算
        final long awaitMs = PLAYBACK_BUFFERING_WAIT_MS + measureBudgetMs * 2;

        // 排序配置整轮只读一次：逐频道更新与整轮收尾使用同一口径
        final boolean sortSources = Hawk.get(HawkConfig.SPEED_SORT_SOURCES, true);
        final int sortMode = Hawk.get(HawkConfig.SPEED_SORT_MODE, HawkConfig.SORT_MODE_QUALITY_SCORE);

        Thread runner = new Thread(() -> {
            long startTime = System.currentTimeMillis();
            // 先于任何任务提交记录：本轮任务写入的 testTime 一定 >= startTime
            round.startTime = startTime;
            List<SpeedTestResult> allResults = Collections.synchronizedList(new ArrayList<>());
            // 仅真实连接可证明当前网络正常。与 allResults 同在 round 锁内写，收尾封口后读。
            List<SpeedTestResult> liveResults = new ArrayList<>();
            List<Future<?>> futures = new ArrayList<>();
            final List<Future<?>> measureFutures = Collections.synchronizedList(new ArrayList<>());

            /** 一条线路测完（验证未通过，或实测结束）后的统一收尾：评分、写缓存与频道、进度与逐频道回调 */
            final class Finisher {
                void finish(SpeedTestTask task, SpeedTestResult result) {
                    finish(task, result, false);
                }

                void finish(SpeedTestTask task, SpeedTestResult result, boolean cached) {
                    // 本轮已取消/被顶替：结果不再写入缓存与频道。
                    // 收尾时线程池会被 shutdownNow 中断，被中断的请求会被误判为失败，
                    // 若写入缓存会让新一轮/线路过滤把好线路当成不可用
                    if (cancelled.get()) return;

                    // 新实测的结果：实测时间就是测速时间（沿用的结果已带上原实测时间）
                    if (result.getMeasuredTime() <= 0 || result.getMeasuredTime() == result.getTestTime()) {
                        result.setMeasuredTime(result.getTestTime());
                    }
                    // 沿用的结果不再与上次平滑（就是上次的值）
                    if (!cached && result.getMeasuredTime() == result.getTestTime()) {
                        smoothWithPrevious(result, resultCache.get(task.url));
                    }
                    if (!cached) try { StreamQualityScorer.score(result); } catch (Exception ignore) {}
                    // RTSP 只确认在线、没有速度：评分压到最低的正数——排在所有实测可用线路之后，
                    // 仍在未测 / 不可测速 / 失败线路之前
                    if (isOnlineUnknownSpeed(result)) result.setQualityScore(1);

                    synchronized (round) {
                        // 本轮已进入收尾：迟到的结果赶不上排序与本地列表，不再写入
                        if (cancelled.get() || round.stale() || round.finished) return;

                        allResults.add(result);
                        if (!cached) liveResults.add(result);
                        // udpxy 代理忙、没测成：已有旧结果时保留旧结果与速度，不用"不可测速"覆盖
                        final boolean keepPrev = UDPXY_BUSY_MSG.equals(result.getErrorMsg())
                                && resultCache.get(task.url) != null;

                        if (!keepPrev) {
                            synchronized (resultCache) {
                                if (round.stale()) return;
                                if (cached) result.setMetricNetwork(round.network);
                                else SpeedRound.record(result, resultCache.lookup(round.network, task.url), round.network);
                                if (round.partial || (!cached && !result.isAvailable()
                                        && ChannelManager.isNetworkFailure(result.getFailureType()))) {
                                    resultCache.putTracked(task.url, result, round.undo);
                                } else resultCache.put(task.url, result);
                            }
                        }
                        // 更新频道速度信息
                        if (!keepPrev) try {
                            // 与 LiveChannel 的写时复制重排/删除方法同锁（均 synchronized 在频道对象上）。
                            // 测速期间用户可能置顶/删除线路导致下标漂移，下标不匹配时按 URL 重新定位
                            synchronized (task.channel) {
                                List<String> urls = task.channel.getSourceUrls();
                                List<Double> sp = task.channel.getSpeeds();
                                if (urls != null && sp != null) {
                                    int idx = task.sourceIndex;
                                    if (idx < 0 || idx >= urls.size() || !task.logical.equals(urls.get(idx))) {
                                        idx = urls.indexOf(task.logical);
                                    }
                                    if (idx >= 0 && idx < sp.size()) {
                                        SpeedTestResult best = getCachedResult(task.logical);
                                        sp.set(idx, best == null ? 0d : best.getSpeed());
                                    }
                                }
                            }
                        } catch (Exception ignore) {}

                        // 缓存结果并触发增量持久化（中途取消/崩溃也能保留已完成的部分结果）

                    }
                    try { persistCacheIncremental(); } catch (Exception ignore) {}

                    int completed = completedCount.incrementAndGet();
                    // 取消后 runner 不再等待在途任务、可能已派发 onCancelled；
                    // 写缓存/持久化期间被取消的任务不能再回调进度，否则进度事件晚于终态事件，
                    // UI 会重新出现一条不会消失的进度条
                    if (callback != null && !cancelled.get() && !isFinished(round)) {
                        try {
                            callback.onItemComplete(result, completed, totalCount);
                            callback.onProgress(completed, totalCount, task.channel.getChannelName());
                        } catch (Exception ex) {
                            Timber.w(ex, "测速回调异常");
                        }
                    }
                    onChannelTaskDone(task, round, startTime, sortSources, sortMode,
                            channelsDone, channelTotal);
                }

                /**
                 * 验证通过、但本频道已凑够 MEASURE_TOP_K 条实测可用线路而不再实测：不写缓存与频道测速值，
                 * 按"本轮未测"保留（不算失败，排序居中，最终由单频道线路上限裁剪），只推进进度与频道完成计数
                 */
                void finishUnmeasured(SpeedTestTask task, SpeedTestResult verified) {
                    if (cancelled.get()) return;
                    // 频道上该线路的测速值清零（未知）：按速度排序时不能拿上一轮的旧速度和本轮实测值比
                    try {
                        synchronized (task.channel) {
                            List<String> urls = task.channel.getSourceUrls();
                            List<Double> sp = task.channel.getSpeeds();
                            if (urls != null && sp != null) {
                                int idx = task.sourceIndex;
                                if (idx < 0 || idx >= urls.size() || !task.logical.equals(urls.get(idx))) {
                                    idx = urls.indexOf(task.logical);
                                }
                                if (idx >= 0 && idx < sp.size()) sp.set(idx, 0d);
                            }
                        }
                    } catch (Exception ignore) {}
                    int completed = completedCount.incrementAndGet();
                    if (callback != null && !cancelled.get() && !isFinished(round)) {
                        try {
                            callback.onItemComplete(verified, completed, totalCount);
                            callback.onProgress(completed, totalCount, task.channel.getChannelName());
                        } catch (Exception ex) {
                            Timber.w(ex, "测速回调异常");
                        }
                    }
                    onChannelTaskDone(task, round, startTime, sortSources, sortMode,
                            channelsDone, channelTotal);
                }

                void fail(SpeedTestTask task, Throwable t) {
                    // 兜底：包含 OOM / VirtualMachineError 也不让线程池挂掉
                    Timber.e(t, "测速任务未捕获异常: %s", task.url);
                    int completed = completedCount.incrementAndGet();
                    // 异常任务也要上报进度，否则这些线路的进度永久缺失，
                    // UI 进度条会停在不足 100% 的位置直到测速结束
                    // 与正常路径同一判断：本轮已收尾（onAllComplete 已发出）后不能再报进度
                    if (callback != null && !cancelled.get() && !isFinished(round)) {
                        try {
                            callback.onProgress(completed, totalCount,
                                    task.channel != null ? task.channel.getChannelName() : "");
                        } catch (Exception ignore) {}
                    }
                    // 异常的线路也算测完：否则该频道永远等不到"全部测完"，要到整轮结束才更新
                    try {
                        onChannelTaskDone(task, round, startTime, sortSources, sortMode,
                                channelsDone, channelTotal);
                    } catch (Throwable ignore) {}
                }
            }
            final Finisher fin = new Finisher();
            final HostBook hosts = new HostBook();
            final List<Deferred> deferred = Collections.synchronizedList(new ArrayList<Deferred>());
            final List<Future<?>> recheckFollowups = Collections.synchronizedList(new ArrayList<Future<?>>());
            ChannelManager cmTmp = null;
            try {
                cmTmp = ChannelManager.getInstance(App.getInstance());
            } catch (Throwable ignore) {
            }
            final ChannelManager cm = cmTmp;

            /**
             * 验证 → 挑候选 → 串行实测 的调度。
             * 每个频道的线路全部验证完（延后复核的除外）后，验证通过的按 CANDIDATE_ORDER 排序，
             * 只把前 MEASURE_TOP_K 条交给实测；实测不合格的按序补测，凑够 K 条可用后其余记为本轮未测
             */
            final class Scheduler {
                /** @param countsPending 是否计入频道的 verifyPending（末尾复核的线路已在延后时扣除） */
                void onVerified(SpeedTestTask task, SpeedTestResult checked, boolean countsPending) {
                    if (cancelled.get()) return;
                    ChannelTracker tr = task.tracker;
                    if (checked.isAvailable()) {
                        boolean forced = round.force || MulticastUrl.isMulticast(task.logical) || isPinnedQuietly(cm, task.channel, task.logical)
                                || LiveChannel.isPlayingUrl(task.channel, task.logical);
                        SpeedTestResult prev = resultCache.get(task.url);
                        // 整轮测速：近期实测过且结果良好的线路，验证能连上后直接沿用上次的速度与倍率，不再实测
                        // （单频道测速是用户主动要求，总是完整实测）
                        SpeedTestResult reused = round.probes.reusable(prev, System.currentTimeMillis(), round.force)
                                ? reuseRecent(prev, checked) : null;
                        if (reused != null) {
                            fin.finish(task, reused);
                            synchronized (tr) {
                                tr.measuredOk++;
                            }
                            if (countsPending) {
                                verifyDone(tr);
                            } else {
                                pump(tr);
                            }
                            return;
                        }
                        int prevScore = prev != null && prev.isAvailable() ? prev.getQualityScore() : -1;
                        synchronized (tr) {
                            tr.pending.add(new Candidate(task, checked, forced, prevScore));
                        }
                    } else {
                        // 验证未通过（含不可测速的流式协议）：直接记为结果，不进实测
                        fin.finish(task, checked);
                    }
                    if (countsPending) {
                        verifyDone(tr);
                    } else {
                        pump(tr);
                    }
                }

                /** 延后到末尾按主机复核（死主机上的线路、建连超时的线路） */
                void defer(SpeedTestTask task, String host) {
                    deferred.add(new Deferred(task, host));
                    verifyDone(task.tracker);
                }

                void verifyDone(ChannelTracker tr) {
                    synchronized (tr) {
                        tr.verifyPending--;
                        if (tr.verifyPending <= 0) tr.ranked = true;
                    }
                    pump(tr);
                }

                /** 按名额把候选交给实测；已凑够 K 条可用时其余候选记为本轮未测 */
                void pump(ChannelTracker tr) {
                    if (cancelled.get()) return;
                    List<Candidate> submit = new ArrayList<>();
                    List<Candidate> skip = new ArrayList<>();
                    synchronized (tr) {
                        if (!tr.ranked || tr.pending.isEmpty()) return;
                        Collections.sort(tr.pending, CANDIDATE_ORDER);
                        java.util.Iterator<Candidate> it = tr.pending.iterator();
                        while (it.hasNext()) {
                            Candidate c = it.next();
                            if (c.forced || tr.measuredOk + tr.inflight < MEASURE_TOP_K) {
                                it.remove();
                                tr.inflight++;
                                submit.add(c);
                            } else if (tr.measuredOk >= MEASURE_TOP_K) {
                                it.remove();
                                skip.add(c);
                            }
                            // 其余：名额被在测的占着、还没凑够 K 条可用，等实测结果出来再决定
                        }
                    }
                    for (Candidate c : skip) fin.finishUnmeasured(c.task, c.verified);
                    for (Candidate c : submit) submitMeasure(c);
                }

                void submitMeasure(Candidate c) {
                    final SpeedTestTask task = c.task;
                    final String name = task.channel.getChannelName();
                    try {
                        measureFutures.add(measurePool.submit(() -> {
                            boolean ok = false;
                            try {
                                if (cancelled.get()) return;
                                if (!waitWhilePlaybackBuffering(cancelled)) return;
                                // RTSP / RTMP / 组播直连：验证阶段已完整探测过（拉流、码率、画面），直接用验证结论，
                                // 不再连第二次（第二次结果还可能覆盖验证结论）
                                SpeedTestResult result;
                                if (StreamProbe.canProbe(task.url)) {
                                    result = c.verified;
                                } else {
                                    // HLS 独占（写锁），推流类共享（读锁）；公平锁保证 HLS 不会被饿死。
                                    // 经 udpxy 的组播也独占：它在实测里还要排队等代理名额（同一时间只测一条），
                                    // 拿着共享锁排队会让 HLS 跟着干等
                                    boolean exclusive = c.verified.isHls() || viaUdpxy(task.url);
                                    java.util.concurrent.locks.Lock lock = exclusive
                                            ? measureLock.writeLock() : measureLock.readLock();
                                    lock.lockInterruptibly();
                                    try {
                                        if (cancelled.get()) return;
                                        result = withTimeoutRetry(
                                                () -> performSpeedTest(task.url, name, timeout),
                                                cancelled, task.url);
                                    } finally {
                                        lock.unlock();
                                    }
                                }
                                // RTSP "仅在线"（不知道速度）不占实测名额：凑够 K 条可用要靠真正测到速度的线路
                                ok = result.isAvailable() && !isOnlineUnknownSpeed(result);
                                fin.finish(task, result);
                            } catch (Throwable t) {
                                fin.fail(task, t);
                            } finally {
                                measureDone(task.tracker, ok);
                            }
                        }));
                    } catch (java.util.concurrent.RejectedExecutionException rejected) {
                        // 本轮已收尾/取消，实测池已关闭
                        if (!cancelled.get()) fin.fail(task, rejected);
                        measureDone(task.tracker, false);
                    }
                }

                void measureDone(ChannelTracker tr, boolean ok) {
                    synchronized (tr) {
                        tr.inflight--;
                        if (ok) tr.measuredOk++;
                    }
                    pump(tr);
                }

                /**
                 * 末尾复核一个主机：先用较宽的建连超时验证一条代表线路。
                 * 代表线路仍在<b>这个主机</b>上建连失败（主机确实连不上）：同主机线路全部记为同类失败，不再逐条等超时；
                 * 否则（连上了，或失败在别的主机上，如重定向后的边缘节点）：其余线路重新交回验证池并发正常验证，
                 * 同样用较宽的建连超时（慢连接主机正是在验证阶段被 3 秒上限截掉的）
                 */
                void recheckHost(String hostKey, List<SpeedTestTask> lines) {
                    if (cancelled.get() || lines.isEmpty()) return;
                    if (!waitWhilePlaybackBuffering(cancelled)) return;
                    boolean permit = acquirePlaybackPermit(cancelled, measureBudgetMs);
                    SpeedTestTask rep = lines.get(0);
                    SpeedTestResult r;
                    ConnectInfo ci = new ConnectInfo();
                    try {
                        if (cancelled.get() || Thread.currentThread().isInterrupted()) return;
                        r = verifyLine(rep.url, rep.channel.getChannelName(), timeout, RECHECK_CONNECT_CAP_MS, ci);
                    } catch (Throwable t) {
                        for (SpeedTestTask x : lines) fin.fail(x, t);
                        return;
                    } finally {
                        if (permit) PLAYBACK_PERMITS.release();
                    }
                    if (cancelled.get()) return;
                    boolean hostDown = !r.isAvailable() && ci.failKind != null
                            && hostKey != null && hostKey.equals(ci.failHost);
                    decided(rep, r);
                    for (int i = 1; i < lines.size(); i++) {
                        if (cancelled.get()) return;
                        final SpeedTestTask t = lines.get(i);
                        if (hostDown) {
                            decided(t, hostDownResult(t, r));
                            continue;
                        }
                        try {
                            recheckFollowups.add(pool.submit(() -> {
                                boolean done = false;
                                try {
                                    if (cancelled.get()) return;
                                    if (!waitWhilePlaybackBuffering(cancelled)) return;
                                    boolean p2 = acquirePlaybackPermit(cancelled, measureBudgetMs);
                                    SpeedTestResult x;
                                    try {
                                        if (cancelled.get() || Thread.currentThread().isInterrupted()) return;
                                        x = withTimeoutRetry(() -> verifyLine(t.url, t.channel.getChannelName(), timeout,
                                                RECHECK_CONNECT_CAP_MS, null), cancelled, t.url);
                                    } finally {
                                        if (p2) PLAYBACK_PERMITS.release();
                                    }
                                    if (cancelled.get()) return;
                                    done = true;
                                    onVerified(t, x, false);
                                } catch (Throwable e) {
                                    if (!done) fin.fail(t, e);
                                    else Timber.w(e, "复核线路收尾异常: %s", t.url);
                                }
                            }));
                        } catch (java.util.concurrent.RejectedExecutionException rejected) {
                            if (!cancelled.get()) fin.fail(t, rejected);
                        }
                    }
                }

                /** 复核得出结论：交给 onVerified；收尾中途异常不再重复收尾 */
                private void decided(SpeedTestTask t, SpeedTestResult x) {
                    try {
                        onVerified(t, x, false);
                    } catch (Throwable e) {
                        Timber.w(e, "复核线路收尾异常: %s", t.url);
                    }
                }
            }
            final Scheduler sched = new Scheduler();

            try {
                for (SpeedTestTask task : tasks) {
                    if (cancelled.get()) break;

                    Future<?> future = pool.submit(() -> {
                        boolean decided = false;
                        // 单个任务完全隔离：任何异常都不允许扩散到线程池，避免"一个源坏了拖垮整轮测速"
                        try {
                            if (cancelled.get()) return;
                            if (round.stale()) {
                                cancelled.set(true);
                                return;
                            }
                            SpeedTestResult prior = resultCache.get(task.url);
                            if (round.probes.reusable(prior, startTime, round.force)
                                    && !isPinnedQuietly(cm, task.channel, task.logical)
                                    && !LiveChannel.isPlayingUrl(task.channel, task.logical)) {
                                decided = true;
                                fin.finish(task, prior.forRound(startTime), true);
                                sched.verifyDone(task.tracker);
                                return;
                            }
                            // 已判死的主机：不再逐条等建连超时，延后到末尾按主机复核
                            final String host = hostKeyOf(task.url);
                            if (hosts.isDead(host)) {
                                decided = true;
                                sched.defer(task, host);
                                return;
                            }

                            // 给正在观看的直播让带宽：卡顿缓冲时先暂缓，播放中限制同时验证的线路数
                            if (!waitWhilePlaybackBuffering(cancelled)) return;
                            boolean permit = acquirePlaybackPermit(cancelled, measureBudgetMs);
                            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                                if (permit) PLAYBACK_PERMITS.release();
                                return;
                            }
                            final String name = task.channel.getChannelName();
                            SpeedTestResult checked = null;
                            String deferHost = null;
                            try {
                                // 第一阶段：验证线路可用性。建连超时不立即重试（实测立即重试几乎从不恢复），
                                // 延后到末尾按主机复核；连上之后的超时（读取慢）仍按配置立即重试
                                int maxRetry = Hawk.get(HawkConfig.SPEED_TEST_RETRY, HawkConfig.DEFAULT_SPEED_TEST_RETRY);
                                for (int attempt = 0; ; attempt++) {
                                    ConnectInfo ci = new ConnectInfo();
                                    checked = verifyLine(task.url, name, timeout, VERIFY_CONNECT_CAP_MS, ci);
                                    hosts.record(ci);
                                    if (attempt > 0) checked.setRetried(true);
                                    if (!checked.isAvailable() && "TIMEOUT".equals(ci.failKind)) {
                                        // 按实际连不上的主机分组复核（可能是重定向后的边缘节点，而非线路本身的主机）
                                        deferHost = ci.failHost;
                                        break;
                                    }
                                    if (attempt >= maxRetry || cancelled.get() || !checked.isTimeoutFailure()) break;
                                    Timber.d("超时重试 %d/%d: %s", attempt + 1, maxRetry, task.url);
                                }
                            } finally {
                                if (permit) PLAYBACK_PERMITS.release();
                            }
                            if (cancelled.get()) return;
                            // 此后已交出结论：收尾中途的异常不能再把这条线路收尾一次、或重复扣减待验证计数
                            decided = true;
                            if (deferHost != null) {
                                sched.defer(task, deferHost);
                                return;
                            }
                            sched.onVerified(task, checked, true);
                        } catch (Throwable t) {
                            if (!decided) {
                                fin.fail(task, t);
                                sched.verifyDone(task.tracker);
                            } else {
                                Timber.w(t, "验证收尾异常: %s", task.url);
                            }
                        }
                    });
                    futures.add(future);
                }

                // 等待所有任务完成
                // 本轮被取消后立即停止等待：排队中的任务会在开头检查取消标志直接返回，
                // 在途任务的结果也不再写入（见任务内检查），无需逐个等满超时
                boolean keepWaiting = true;
                for (Future<?> future : futures) {
                    if (!awaitTask(future, awaitMs, cancelled)) {
                        keepWaiting = false;
                        break;
                    }
                }
                // 末尾复核延后的线路：按主机分组，每个主机一个任务（主机之间并发）
                if (keepWaiting && !cancelled.get()) {
                    java.util.LinkedHashMap<String, List<SpeedTestTask>> groups = new java.util.LinkedHashMap<>();
                    synchronized (deferred) {
                        for (Deferred d : deferred) {
                            String k = d.host != null ? d.host : d.task.url;
                            List<SpeedTestTask> g = groups.get(k);
                            if (g == null) {
                                g = new ArrayList<>();
                                groups.put(k, g);
                            }
                            g.add(d.task);
                        }
                    }
                    if (!groups.isEmpty()) {
                        Timber.i("末尾复核 %d 个主机上的 %d 条延后线路", groups.size(), deferred.size());
                    }
                    List<Future<?>> rechecks = new ArrayList<>();
                    for (final Map.Entry<String, List<SpeedTestTask>> g : groups.entrySet()) {
                        if (cancelled.get()) break;
                        try {
                            rechecks.add(pool.submit(() -> sched.recheckHost(g.getKey(), g.getValue())));
                        } catch (java.util.concurrent.RejectedExecutionException ignore) {
                            break;
                        }
                    }
                    for (Future<?> f : rechecks) {
                        if (!awaitTask(f, awaitMs, cancelled)) {
                            keepWaiting = false;
                            break;
                        }
                    }
                    // 代表线路连上的主机：其余线路已交回验证池并发验证，等它们出结论
                    if (keepWaiting) {
                        List<Future<?>> follow;
                        synchronized (recheckFollowups) {
                            follow = new ArrayList<>(recheckFollowups);
                        }
                        for (Future<?> f : follow) {
                            if (!awaitTask(f, awaitMs, cancelled)) {
                                keepWaiting = false;
                                break;
                            }
                        }
                    }
                }
                // 实测串行执行，按提交顺序逐个等待；实测不合格会补交候选，列表可能在等待中继续增长
                if (keepWaiting) {
                    int idx = 0;
                    while (!cancelled.get()) {
                        Future<?> f;
                        synchronized (measureFutures) {
                            if (idx >= measureFutures.size()) break;
                            f = measureFutures.get(idx++);
                        }
                        if (!awaitTask(f, awaitMs, cancelled)) break;
                    }
                }
                // 进入收尾：此后结束的任务不再写入（见任务内检查）
                synchronized (round) {
                    round.finished = true;
                }

                long totalTime = System.currentTimeMillis() - startTime;

                // 断网/网络异常的一轮：几乎所有线路都因 DNS/连接/超时失败。此时的"不可用"是网络问题
                // 而非线路问题，照常剔除会把各频道里恰好测通的那一两条之外的好线路全删掉
                // （ChannelManager 会跳过写库，但内存里的剔除要到下次冷启动重载数据库才能恢复）。
                // 判定口径与 ChannelManager#isNetworkDownRound 共用，两边结论一致
                // 局部轮次不做整轮口径的断网判定：只测一个频道时"全部失败"很常见
                // （本来就是因为线路连不上才测），只凭这个频道自己的结果分不清"线路坏了"和"网断了"。
                // 只有在测前有可用线路、本轮全部网络类失败、且独立探测确认外网不通时才视为网络异常：
                // 回滚本轮缓存与频道测速值，不应用结果，避免把好频道隐藏并从本地列表剔除
                boolean downRound = false;
                boolean partialAborted = false;
                if (!round.partial && !round.stale() && !cancelled.get() && !round.superseded) {
                    try {
                        downRound = fullNetworkAbort(allResults, liveResults, SpeedTestEngine::isInternetReachable);
                    } catch (Throwable ignore) {
                    }
                } else if (round.partial && !round.stale() && hadAvailableBefore && !cancelled.get() && !round.superseded) {
                    try {
                        partialAborted = isPartialNetworkAbort(allResults) && !isInternetReachable();
                    } catch (Throwable ignore) {
                    }
                    if (partialAborted) {
                        resultCache.rollback(round.undo);
                        if (!round.stale() && !round.superseded) restoreChannelMetrics(roundChannels, tasks);
                        Timber.w("单频道测速全部因网络类错误失败且外网探测不通，判为网络异常，本轮结果已回滚");
                    }
                }
                if (downRound) {
                    if (!round.stale() && !round.superseded && !cancelled.get())
                        resultCache.rollback(round.undo);
                    Timber.w("本轮测速疑似网络不可用，跳过剔除不可用线路，且不记为一次成功测速");
                }
                // 用户置顶的线路即使测速失败也不剔除（用户确认能播，测速可能因缺 UA/Referer 或阈值误判）
                ChannelManager channelManager = null;
                try {
                    channelManager = ChannelManager.getInstance(App.getInstance());
                } catch (Throwable ignore) {
                }

                // 被新一轮顶替：新一轮会重新测速并重排，这里跳过全量排序/过滤，
                // 既让本线程尽快结束，也避免与新一轮同时改动频道线路。
                // 局部轮次疑似网络异常时同样跳过：缓存已回滚，不能再按本轮失败剔除/重排
                if (!round.stale() && !cancelled.get() && !round.superseded && !partialAborted) {
                    // 更新频道的最佳速度/评分/分辨率，并按配置模式排序
                    // （各频道测完时已各自更新过一次；剔除不可用线路后需按剩余线路重算）
                    boolean filterUnavailable = Hawk.get(HawkConfig.SPEED_FILTER_UNAVAILABLE, true);
                    // 黑屏 / 低分辨率线路过滤与"移除不可用线路"开关相互独立，规则见 LineQuality
                    boolean filterQuality = LineQuality.filterBlackEnabled() || LineQuality.minHeight() > 0;
                    for (LiveChannel channel : channels) {
                        if ((filterUnavailable || filterQuality) && !downRound) {
                            try {
                                removeUnavailableSources(channel, startTime, channelManager, filterUnavailable, filterQuality);
                            } catch (Exception ignore) {}
                        }
                        applyChannelResults(channel, startTime, sortSources, sortMode);
                        channel.setLastSpeedTestTime(System.currentTimeMillis());
                    }
                }

                // 只有完整跑完的一轮才记录测速时间：中途取消若也记录，
                // "周期性打开时提示"会在整个周期内不再提醒，设置页也显示"上次测速: 刚刚"
                boolean roundCancelled = cancelled.get() || round.superseded || round.stale();
                if (!roundCancelled && round.partial) {
                    // 局部轮次：不动全局轮次标记，发布本轮快照（起点 + 频道 key + 是否网络异常回滚），
                    // 供 ChannelManager 在本轮回调里按本轮频道持久化
                    lastPartialRound = new PartialRoundSnapshot(startTime, roundChannelKeys, partialAborted);
                } else if (!roundCancelled) {
                    // 断网轮次不记"上次测速时间"：否则"周期性打开时提示"整个周期不再提醒，
                    // 设置页也显示"刚刚测过"，而这一轮的结果实际并未被采用。
                    // lastRoundStartedAt 照常更新（契约是"最近一轮完整跑完的开始时间"），
                    // ChannelManager 据此识别断网轮次并自行回退到上一正常轮
                    if (!downRound) {
                        Hawk.put(HawkConfig.SPEED_TEST_LAST_TIME, System.currentTimeMillis());
                    }
                    // 先于 onAllComplete 更新：回调里生成本地列表时据此区分本轮结果与旧结果
                    abortedFullRoundAt = downRound ? startTime : 0L;
                    lastRoundStartedAt = startTime;
                    try {
                        Hawk.put(HawkConfig.SPEED_TEST_LAST_ROUND_START, startTime);
                    } catch (Throwable ignore) {}
                }
                // 持久化缓存（取消时也保存已完成的部分结果；finally 中还会兜底再存一次）
                persistCacheToHawk();

                // 回调前对结果做快照拷贝，避免调用方遍历时后台仍有 in-flight 任务写入导致
                // ConcurrentModificationException；回调本身用 try/catch 包裹，防止调用方异常
                // 影响引擎收尾（persist/shutdown）。
                List<SpeedTestResult> snapshot;
                synchronized (allResults) {
                    snapshot = new ArrayList<>(allResults);
                }
                try {
                    if (roundCancelled) {
                        // 被顶替也派发 onCancelled：新一轮可能来自其它入口，旧入口需要收尾
                        // （停服务 / 撤通知 / 释放 latch）；同入口重测的闪跳由回调方判断规避
                        if (callback != null) {
                            callback.onCancelled(completedCount.get(), totalCount);
                        }
                    } else {
                        if (callback != null) {
                            callback.onAllComplete(snapshot, totalTime);
                        }
                    }
                } catch (Throwable cbErr) {
                    Timber.e(cbErr, "测速完成回调执行异常");
                }

                Timber.i("测速%s: %d/%d, 耗时 %d ms", roundCancelled ? "结束(已取消)" : "完成",
                        completedCount.get(), totalCount, totalTime);

            } catch (Throwable e) {
                // 捕获 Throwable：收尾阶段（全量排序 / JSON 序列化）在低内存盒子上可能 OOM，
                // 若只捕获 Exception，终态回调永远不触发，前台通知与 UI 进度条会一直卡住
                Timber.e(e, "测速引擎异常");
                try {
                    if (round.superseded) {
                        // 已被顶替：按"已取消"收尾即可
                        notifyCancelledQuietly(callback, completedCount.get(), totalCount);
                    } else if (callback != null) {
                        callback.onError("测速异常: " + String.valueOf(e.getMessage()));
                    }
                } catch (Throwable ignore) {
                    Timber.w(ignore, "onError 回调异常");
                }
            } finally {
                // 无论正常完成 / 取消 / 异常，都强制把已完成的结果落盘，避免丢失
                try {
                    persistCacheToHawk();
                } catch (Throwable ex) {
                    Timber.w(ex, "最终持久化测速缓存失败");
                } finally {
                    // 放在内层 finally：即便持久化再次 OOM，也一定释放运行标记与本轮线程池
                    finishRound(round);
                    shutdownPool(pool);
                    shutdownPool(measurePool);
                }
            }
        }, "SpeedTestRunner");
        round.runner = runner;
        runner.start();
    }

    /**
     * 取消正在进行的测速
     */
    public void cancel() {
        Round r = currentRound;
        if (r != null) {
            r.cancelled.set(true);
            Timber.i("用户取消测速");
        }
    }

    /**
     * 仅当当前轮次由 callback 发起时才取消。
     * 供后台 Worker 等入口在超时时使用，避免误取消其它入口（如用户手动）后来发起的测速。
     *
     * @return 是否取消了某一轮
     */
    public boolean cancel(SpeedTestCallback callback) {
        Round r = currentRound;
        if (r != null && callback != null && r.callback == callback) {
            r.cancelled.set(true);
            Timber.i("取消指定测速轮次");
            return true;
        }
        return false;
    }

    /**
     * 判断是否正在测速
     */
    public boolean isRunning() {
        return isRunning.get();
    }

    /**
     * 判断当前是否已超过测速周期（需要测速）
     */
    public boolean needsSpeedTest() {
        boolean enabled = Hawk.get(HawkConfig.SPEED_TEST_ENABLED, true);
        if (!enabled) return false;

        int mode = Hawk.get(HawkConfig.SPEED_TEST_MODE, HawkConfig.SPEED_MODE_MANUAL);
        // 仅手动模式不主动判断周期
        if (mode == HawkConfig.SPEED_MODE_MANUAL) return false;

        long lastTime = Hawk.get(HawkConfig.SPEED_TEST_LAST_TIME, 0L);
        int intervalHours = Hawk.get(HawkConfig.SPEED_TEST_INTERVAL, HawkConfig.DEFAULT_SPEED_TEST_INTERVAL);
        long intervalMillis = intervalHours * 3600L * 1000L;

        return (System.currentTimeMillis() - lastTime) >= intervalMillis;
    }

    /**
     * 判断打开应用时是否应该弹窗提示用户测速
     * 条件：处于"周期性打开时提示"模式 且 已超过测速周期
     */
    public boolean shouldPromptOnLaunch() {
        boolean enabled = Hawk.get(HawkConfig.SPEED_TEST_ENABLED, true);
        if (!enabled) return false;
        int mode = Hawk.get(HawkConfig.SPEED_TEST_MODE, HawkConfig.SPEED_MODE_MANUAL);
        if (mode != HawkConfig.SPEED_MODE_PERIODIC_PROMPT) return false;
        return needsSpeedTest();
    }

    /**
     * 获取上次测速距今的时间描述
     */
    public String getLastTestTimeDescription() {
        long lastTime = Hawk.get(HawkConfig.SPEED_TEST_LAST_TIME, 0L);
        if (lastTime == 0) return "从未测速";

        long diff = System.currentTimeMillis() - lastTime;
        long minutes = diff / (60 * 1000);
        long hours = minutes / 60;
        long days = hours / 24;

        if (days > 0) return days + " 天前";
        if (hours > 0) return hours + " 小时前";
        if (minutes > 0) return minutes + " 分钟前";
        return "刚刚";
    }

    /**
     * 获取缓存的测速结果
     */
    public SpeedTestResult transportResult(String url) {
        return url == null ? null : resultCache.get(url);
    }

    public List<String> probeTargets(String source) {
        return SpeedRound.targets(source, MulticastUrl.directEnabled(), MulticastUrl.udpxy());
    }

    /** 展示层聚合一个订阅的实测线路。播放器只读取当前传输的独立记录。 */
    public SpeedTestResult getCachedResult(String url) {
        if (!MulticastUrl.isMulticast(url)) return transportResult(url);
        SpeedTestResult best = null;
        for (String target : probeTargets(url)) {
            SpeedTestResult r = transportResult(target);
            if (r != null && (best == null || (r.isAvailable() && !best.isAvailable())
                    || (r.isAvailable() == best.isAvailable() && r.getTestTime() > best.getTestTime()))) best = r;
        }
        return best;
    }

    /** 同一连接上的临时画像补全，迁移临时结果，正在执行的测速继续使用新分区。 */
    public void profileResolved(String old, String next) {
        synchronized (resultCache) {
            Round round = currentRound;
            if (round != null && !round.stale() && old.equals(round.network)) round.network = next;
            resultCache.promote(old, next, round == null ? null : round.undo);
        }
    }

    /**
     * 清除测速缓存（内存 + 持久化）。
     *
     * 必须同时清除 Hawk 中的持久化结果：否则下次启动时
     * {@link #loadCacheFromHawk()} 会把旧结果重新读回内存，
     * "清除测速缓存"等于没生效——被判定为不可用而隐藏的频道也无法恢复显示。
     */
    public void clearCache() {
        resultCache.clear();
        health.clear();
        // 重置增量持久化状态，避免残留的脏计数在下轮测速立即触发落盘
        dirtyCount.set(0);
        lastPersistTime = 0L;
        try {
            File f = cacheFile();
            if (f != null && f.exists() && !f.delete()) {
                // 删不掉就写空数组，保证下次冷启动不会读回旧结果
                writeFileAtomic(f, "[]");
            }
        } catch (Exception e) {
            Timber.w(e, "清除测速缓存文件失败");
        }
        legacyHawkCachePresent = false;
        try {
            Hawk.delete(HawkConfig.SPEED_TEST_RESULT_CACHE);
        } catch (Exception e) {
            Timber.w(e, "清除持久化测速缓存失败");
        }
    }

    // ============ 私有方法 ============

    // ============ 测速核心（参照 Guovin/iptv-api 实现）============

    /** 最少测量时长（毫秒） */
    private static final long MIN_MEASURE_MS = 1000;
    /** 稳定性判断窗口（最近 N 个瞬时速度采样） */
    private static final int STABILITY_WINDOW = 4;
    /** 稳定性波动阈值（窗口极差/均值低于此值即认为稳定） */
    private static final double STABILITY_THRESHOLD = 0.15;
    /** 读满这么久（从第一个时间戳起）倍率仍低于 EARLY_ABORT_REALTIME 的线路提前结束测量 */
    static final long EARLY_ABORT_AFTER_MS = 1000;
    static final double EARLY_ABORT_REALTIME = 0.5;
    /** 最后一块数据之后空等超过这么久算"卡住" */
    private static final long STALL_MS = 500;
    /** 能解析时间戳的直链读满这么久再停（见 measureStream） */
    private static final long DIRECT_WINDOW_MS = 3000; // 1.3.3：2 秒 → 3 秒，降低一时网络波动对结果的影响
    /** 直链最多读这么多（高带宽的有限文件很快就能读满） */
    private static final long DIRECT_MAX_BYTES = 3L * 1024 * 1024; // 1.3.3：读满 3MB 或 3 秒，先到先停
    /** 算实时倍率至少要这么多秒的内容、这么久的墙钟时间，否则结果不可信 */
    private static final double MIN_MEDIA_SPAN_S = 0.3;
    private static final long MIN_REALTIME_WALL_MS = 500;
    /** 至少下载字节数；直链在此之前就读到流结束，说明是错误页/短文件而不是直播流 */
    private static final long MIN_BYTES = 64 * 1024;
    /** 单个 HLS 媒体列表最多采样的分片数 */
    private static final int MAX_SEGMENT_SAMPLE = 3;
    /** 手动跟随重定向的最大跳数 */
    private static final int MAX_REDIRECTS = 8;
    /** 预算用完后看门狗强制断开连接前的宽限（毫秒） */
    private static final long WATCHDOG_GRACE_MS = 500;
    /**
     * 直播直链（测量窗口结束时仍在持续出数据）的速度下限（KB/s）。
     * 直播流按码率实时推送，测得的速度就是码率本身而不是带宽：128kbps 的广播只有 16 KB/s，
     * 低码率标清台也常低于 50 KB/s。对这类线路只要求"跟得上实时推送"，阈值取 min(用户阈值, 下限)。
     */
    private static final double LIVE_VIDEO_FLOOR_KBPS = 24;
    private static final double LIVE_AUDIO_FLOOR_KBPS = 8;
    /** HLS 分片正文总耗时短于此值时（几个包就读完）不足以算吞吐，改用含首包等待的总耗时 */
    private static final long MIN_SEGMENT_BODY_MS = 50;
    /**
     * HLS 实测读够这么多正文即停止（与正文时长上限 HLS_MEASURE_BODY_MS 先到先停）。
     * 1.3.3 起与直链统一为"3MB 或 3 秒"：读得更多，单次网络波动对结果的影响更小；
     * 实测是单线程串行的，再往上加会明显拉长整轮测速
     */
    private static final long HLS_MEASURE_BYTES = 3L * 1024 * 1024; // 1.3.3：1MB → 3MB
    /** 不再对极快线路额外放宽：统一"3MB 或 3 秒，先到先停" */
    private static final long HLS_MEASURE_BYTES_FAST = HLS_MEASURE_BYTES;
    private static final long HLS_FAST_BODY_MS = 0;
    /** HLS 实测正文最多读这么久（慢线路读不满字节上限时）；1.3.3：1.5 秒 → 3 秒 */
    private static final long HLS_MEASURE_BODY_MS = 3000;
    /** 一个分片读完还没凑够 3MB / 3 秒时接着读下一个分片（多个分片累计） */
    private static final long HLS_MIN_USEFUL_BYTES = HLS_MEASURE_BYTES;

    /** 实时倍率上限：再大没有区分意义，还能挡住时间戳异常造成的离谱值 */
    static final double MAX_REALTIME = 20.0;

    static double clampRealtime(double rt) {
        if (Double.isNaN(rt) || rt <= 0) return 0;
        return Math.min(MAX_REALTIME, rt);
    }

    /** 推流类线路可以同时实测的条数 */
    private static final int PACED_MEASURE_THREADS = 3;
    /** 整轮测速沿用近期实测结果的有效期 */
    private static final long REUSE_MAX_AGE_MS = 6L * 3600_000L;

    /**
     * 近期实测过且结果良好的线路：用本轮验证结果（新的延迟、能连上）加上次实测的速度 / 倍率 / 画面信息，
     * 生成本轮结果；不满足条件返回 null（照常实测）。
     * 条件：上次可用、有速度或倍率、不是 RTSP"仅在线"、类型（HLS / 直链）没变、实测时间在 6 小时内。
     * 沿用的结果保留原实测时间，6 小时后一定会重新实测。
     */
    private static SpeedTestResult reuseRecent(SpeedTestResult prev, SpeedTestResult checked) {
        if (prev == null || checked == null || !prev.isAvailable() || isOnlineUnknownSpeed(prev)) return null;
        if (prev.getRealtime() <= 0 && prev.getSpeed() <= 0) return null;
        if (prev.isHls() != checked.isHls()) return null;
        long age = System.currentTimeMillis() - prev.getMeasuredTime();
        if (age < 0 || age > Math.min(REUSE_MAX_AGE_MS, SpeedPlan.ttl(prev, 24))) return null;
        if (StreamProbe.canProbe(checked.getUrl())) return null; // 验证阶段已完整探测过，用验证结果即可
        SpeedTestResult r = new SpeedTestResult(checked.getUrl(), checked.getChannelName());
        r.setDetailed(true);
        r.setAvailable(true);
        r.setStatus(2);
        r.setSegments(prev.getSamples(), prev.getPassed());
        if (prev.getVariation() != null) r.setVariation(prev.getVariation());
        r.setSpeed(prev.getSpeed());
        r.setRealtime(prev.getRealtime());
        r.setLatency(checked.getLatency() >= 0 ? checked.getLatency() : prev.getLatency());
        r.setResolution(prev.getResolution());
        r.setVideoState(prev.getVideoState());
        r.setHls(prev.isHls());
        r.setBandwidth(prev.getBandwidth());
        r.setCodecs(prev.getCodecs());
        r.setTestTime(System.currentTimeMillis());
        r.setMeasuredTime(prev.getMeasuredTime());
        r.setErrorMsg("沿用 " + Math.max(1, age / 60_000L) + " 分钟前的实测结果");
        return r;
    }

    /** 平滑只用这么新的上次结果 */
    private static final long SMOOTH_MAX_AGE_MS = 3L * 24 * 3600_000L;
    /** 平滑时本次结果的权重 */
    private static final double SMOOTH_NEW_WEIGHT = 0.7;

    /**
     * 同一条线路的速度与实时倍率和上次结果加权平滑（本次 70%、上次 30%）：单次测速受一时的网络抖动、
     * 播放让路、CDN 调度影响很大，直接用单次值排序，线路顺序会在两次测速之间来回跳。
     * 两次都可用才平滑；状态（可用 / 不可用）仍以本次为准，变差时 70% 的权重足够让它马上掉下去。
     */
    private static void smoothWithPrevious(SpeedTestResult result, SpeedTestResult prev) {
        if (result == null || prev == null || prev == result) return;
        if (!result.isAvailable() || !prev.isAvailable()) return;
        if (System.currentTimeMillis() - prev.getTestTime() > SMOOTH_MAX_AGE_MS) return;
        // 两次的度量口径不同就不平滑：HLS 与直链的 KB/s 含义不同；上次没有实时倍率（1.3.1 及以前，
        // 直链常停在开头突发里、速度虚高）时，速度不混入旧值
        if (prev.isHls() != result.isHls()) return;
        boolean prevComparable = prev.getRealtime() > 0 || result.getRealtime() <= 0;
        if (prevComparable && result.getSpeed() > 0 && prev.getSpeed() > 0) {
            result.setSpeed(result.getSpeed() * SMOOTH_NEW_WEIGHT + prev.getSpeed() * (1 - SMOOTH_NEW_WEIGHT));
        }
        double cur = result.getRealtime(), old = prev.getRealtime();
        // 只在两次都跟得上（≥1×）时平滑：本次卡顿必须马上体现；上次卡过也不能把本次正常的拖到 1× 以下。
        // 平滑后最多比本次高 25%：上次 10× 不能把本次 1.2× 抬成"余量充足"
        if (cur >= 1.0 && old >= 1.0) {
            double blended = cur * SMOOTH_NEW_WEIGHT + old * (1 - SMOOTH_NEW_WEIGHT);
            result.setRealtime(Math.min(blended, cur * 1.25));
        }
    }

    /** 测速失败分类：无异常但没测到数据 / 低于速度阈值（都不触发超时重试） */
    private static final String ZERO_SPEED = "ZERO_SPEED";
    private static final String BELOW_MIN = "BELOW_MIN";

    /**
     * 看门狗：单条线路预算用完后强制断开它当前的连接。
     * 连接/读取超时只约束单次阻塞调用，一条 HLS 线路要串行发 4~5 个请求，
     * 每个都等满超时的话，5 秒的预算会拖成 30 秒以上。
     */
    private static final ScheduledThreadPoolExecutor WATCHDOG = createWatchdog();

    private static ScheduledThreadPoolExecutor createWatchdog() {
        ScheduledThreadPoolExecutor ex = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "SpeedTestWatchdog");
            t.setDaemon(true);
            return t;
        });
        // 绝大多数线路按时结束、看门狗被取消：取消即移出队列，避免 2000 条线路的任务堆在队列里
        ex.setRemoveOnCancelPolicy(true);
        return ex;
    }

    /** 实测阶段单次建连的超时上限 */
    private static final int MEASURE_CONNECT_CAP_MS = 8000;
    /**
     * 验证阶段单次建连的超时上限。实测抽样：能连上的线路建连 p99 约 1.2 秒、没有超过 2 秒的；
     * 连不上的基本是死主机，等满 5 秒纯属浪费。被误判的慢连接在末尾复核时还有一次 5 秒的机会
     */
    private static final int VERIFY_CONNECT_CAP_MS = 3000;
    /** 末尾复核死主机时的建连超时上限 */
    private static final int RECHECK_CONNECT_CAP_MS = 5000;

    /** 一次验证中各请求的建连结果：哪些 host:port 连上了、哪个在建连阶段失败及失败类型 */
    private static final class ConnectInfo {
        final List<String> okHosts = Collections.synchronizedList(new ArrayList<String>());
        volatile String failHost;
        /** TIMEOUT / DNS / REFUSED */
        volatile String failKind;
    }

    /** 单次测速尝试的请求上下文：线路自带请求头、预算截止时间、当前连接（供看门狗断开） */
    private static final class Probe {
        final Map<String, String> headers;
        final long deadline;
        final int connectCapMs;
        /** 可为 null：需要按主机统计建连结果时才传入 */
        final ConnectInfo connectInfo;
        volatile HttpURLConnection active;
        volatile boolean expired;

        Probe(Map<String, String> headers, long deadline) {
            this(headers, deadline, MEASURE_CONNECT_CAP_MS, null);
        }

        /** 创建时刻：判断某次建连超时是否被本条线路之前的请求耗掉的预算截短 */
        final long createdAt = System.currentTimeMillis();

        Probe(Map<String, String> headers, long deadline, int connectCapMs, ConnectInfo connectInfo) {
            this.headers = headers != null ? headers : Collections.<String, String>emptyMap();
            this.deadline = deadline;
            this.connectCapMs = connectCapMs;
            this.connectInfo = connectInfo;
        }

        void expire() {
            expired = true;
            HttpURLConnection c = active;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /** 跟随重定向后的最终响应 */
    private static final class Response {
        final HttpURLConnection conn;
        final int code;
        /** 重定向后的最终地址（手动跟随时 conn.getURL() 就是它；HLS 相对地址以它为基准） */
        final String finalUrl;

        Response(HttpURLConnection conn, int code, String finalUrl) {
            this.conn = conn;
            this.code = code;
            this.finalUrl = finalUrl;
        }
    }

    /** 抓取到的文本与其最终地址 */
    private static final class TextResult {
        final String text;
        final String finalUrl;

        TextResult(String text, String finalUrl) {
            this.text = text;
            this.finalUrl = finalUrl;
        }
    }

    /** 直链测量结果 */
    private static final class StreamStat {
        double speed;
        /** 实时倍率，0＝未知 */
        double realtime;
        /** 响应头到达后多久才收到第一个带时间戳的数据（计入延迟） */
        long firstMediaDelayMs;
        /** 解析到过时间戳（TS / FLV 流） */
        boolean clockSeen;
        /** 以卡住结束（超时 / 断开且之前已空等一阵） */
        boolean stalled;
        long bytes;
        /** 读到了流结束（-1）；直播流不会在测量窗口内结束 */
        boolean eof;
        long elapsedMs;
    }

    /** 单个分片的下载结果 */
    private static final class SegmentStat {
        long bytes;
        /** 读到的这部分对应多少秒内容（时间戳解析，0＝未知） */
        double mediaSecs;
        /** 分片总长度（Content-Length，-1＝未知） */
        long contentLength = -1;
        /** 整个分片读完了（读到 -1） */
        boolean eof;
        /** 明显跟不上而提前结束 */
        boolean earlyAbort;
        /** 响应头到达后读正文的耗时（不含连接/首包等待） */
        long bodyMs;
        long totalMs;
        int httpCode;
        boolean timeout;
        Exception error;
    }

    /** measure 的附带结论：直链是否为直播流（决定速度阈值怎么用） */
    private static final class MeasureInfo {
        boolean liveDirect;
        boolean audio;
        long icyBrKbps;
    }

    /** 媒体样本最多保留的字节数：TS 一般在头 1~2 个 GOP 内就有 PAT/PMT 与 SPS */
    private static final int SAMPLE_CAPTURE_MAX = 512 * 1024;

    /**
     * 测速时顺带保留的媒体样本（HLS 首个分片 / 直链开头），测完交给 MediaProbe 探测画面后即释放。
     * 每个测速任务至多一份，按需扩容，不改变读取与计速流程。
     */
    private static final class Capture {
        byte[] buf;
        int len;

        void append(byte[] src, int off, int n) {
            if (n <= 0 || len >= SAMPLE_CAPTURE_MAX) return;
            n = Math.min(n, SAMPLE_CAPTURE_MAX - len);
            if (buf == null) {
                buf = new byte[Math.min(SAMPLE_CAPTURE_MAX, Math.max(64 * 1024, n))];
            } else if (len + n > buf.length) {
                buf = Arrays.copyOf(buf, Math.min(SAMPLE_CAPTURE_MAX, Math.max(buf.length * 2, len + n)));
            }
            System.arraycopy(src, off, buf, len, n);
            len += n;
        }
    }

    /** 探测样本里的视频轨与分辨率写入结果（清单已声明分辨率时不覆盖），然后释放样本 */
    private static void applyMediaProbe(SpeedTestResult result, Capture cap) {
        if (cap == null) return;
        try {
            if (cap.buf == null || cap.len <= 0) return;
            MediaProbe.Result p = MediaProbe.probe(cap.buf, cap.len);
            if (p.hasSize() && result.getResolution() == null) {
                result.setResolution(p.width + "x" + p.height);
            }
            result.setVideoState(p.videoState);
        } catch (Throwable t) {
            Timber.w(t, "媒体样本探测失败");
        } finally {
            cap.buf = null;
            cap.len = 0;
        }
    }

    /** 验证阶段从直链/分片开头读取的字节数上限：够判断是不是错误页，又不至于变成一次测速 */
    private static final int VERIFY_READ_BYTES = 16 * 1024;

    /**
     * 第一阶段：轻量验证线路可用性，不测速度（可多条并发）。
     *
     * <p>直链：最终响应为 2xx、读得到数据、且不是 HTML/JSON 错误页。
     * HLS：播放列表合法；主列表取最高带宽变体的媒体列表；能解析出分片，并能读到最新分片的开头数据
     * （播放列表正常但分片 403/超时是 HLS 线路最常见的"假可用"）。
     *
     * <p>通过时返回 available=true 的中间结果（只用于决定是否进入实测，不写缓存）；
     * 未通过时返回与 {@link #performSpeedTest} 同一口径的失败结果（失败分类一致，断网判定与剔除逻辑照常工作）。
     * 非 HTTP(S) 的流式协议直接记为"不可测速"，也不进实测。
     */
    private SpeedTestResult verifyLine(String urlStr, String channelName, int timeoutSeconds) {
        return verifyLine(urlStr, channelName, timeoutSeconds, VERIFY_CONNECT_CAP_MS, null);
    }

    /**
     * @param connectCapMs 单次建连超时上限
     * @param connectInfo  可为 null；不为 null 时记录各请求的建连结果（按主机熔断用）
     */
    private SpeedTestResult verifyLine(String urlStr, String channelName, int timeoutSeconds,
                                       int connectCapMs, ConnectInfo connectInfo) {
        if (!viaUdpxy(urlStr)) return verifyLineInner(urlStr, channelName, timeoutSeconds, connectCapMs, connectInfo);
        if (!acquireUdpxy(timeoutSeconds)) return udpxyBusy(urlStr, channelName);
        try {
            return verifyLineInner(urlStr, channelName, timeoutSeconds, connectCapMs, connectInfo);
        } finally {
            UDPXY_PERMIT.release();
        }
    }

    // ============ 非 HTTP 线路探测（1.3.1） ============

    /**
     * RTSP / RTMP / 组播直连线路的测速结果：由 StreamProbe 实际连一次得出。
     * <ul>
     *   <li>拉流探测（RTMP、组播）：有码率，按直播直链的下限判断可用（与 HTTP 直链一致）；</li>
     *   <li>RTSP：只确认服务器在线、流存在，速度未知，记为"可用、速度 0"（排在实测可用线路之后）；</li>
     *   <li>无法判断的（应答看不懂、需要认证但地址里没账号等）：记为不可测速，不删除。</li>
     * </ul>
     *
     * @param allowCached 实测阶段传 true：直接用验证阶段 90 秒内的成功结论，不重复连接
     */
    private SpeedTestResult probeStreamLine(String urlStr, String channelName, int timeoutSeconds,
                                            boolean allowCached, ConnectInfo connectInfo) {
        SpeedTestResult result = new SpeedTestResult(urlStr, channelName);
        result.setDetailed(true);
        long deadline = System.currentTimeMillis() + Math.max(2, timeoutSeconds) * 1000L;
        StreamProbe.Outcome o = StreamProbe.probe(urlStr, deadline, allowCached);
        // 建连结果交给按主机熔断：RTMP/RTSP 服务器整台挂掉时，同主机的其余线路延后复核，不再逐条等超时
        // （组播没有"主机"，不参与）
        if (connectInfo != null && !StreamProbe.isMulticastDirect(urlStr)) {
            String hk = hostKeyOf(urlStr);
            if (hk != null) {
                if (o.connectFailKind != null) {
                    connectInfo.failHost = hk;
                    connectInfo.failKind = o.connectFailKind;
                } else if (o.connected) {
                    connectInfo.okHosts.add(hk);
                }
            }
        }
        result.setTestTime(System.currentTimeMillis());
        result.setLatency(o.latencyMs > 0 ? o.latencyMs : -1);
        if (!o.ok) {
            result.setAvailable(false);
            result.setStatus(3);
            result.setFailureType(o.inconclusive ? UNTESTABLE : o.failureType);
            result.setErrorMsg(o.errorMsg);
            return result;
        }
        if (o.resolution != null) result.setResolution(o.resolution);
        result.setVideoState(o.videoState);
        result.setRealtime(o.realtime);
        boolean available;
        if (o.speedKBps >= 0) {
            result.setSpeed(o.speedKBps);
            MeasureInfo info = new MeasureInfo();
            info.liveDirect = true; // 实时推送的流：测得的是码率，按直链下限判断
            info.audio = result.isVideoMissing();
            int minSpeed = Hawk.get(HawkConfig.SPEED_MIN_THRESHOLD, HawkConfig.DEFAULT_SPEED_MIN_THRESHOLD);
            double effMin = effectiveMinSpeed(minSpeed, info);
            available = o.speedKBps > 0 && (effMin <= 0 || o.speedKBps >= effMin);
            if (!available) {
                result.setFailureType(BELOW_MIN);
                result.setErrorMsg("码率低于阈值 " + Math.round(effMin) + " KB/s");
            }
        } else {
            available = true;
            // 用 failureType 做标记：它会随测速缓存落盘（errorMsg 不会），重启后界面仍能显示"在线"
            result.setFailureType(ONLINE_ONLY);
            result.setErrorMsg("在线（RTSP 不测速度）");
        }
        result.setAvailable(available);
        result.setStatus(available ? 2 : 3);
        Timber.d("流探测完成: %s - %s, %s%s", channelName,
                o.speedKBps >= 0 ? String.format(Locale.ROOT, "%.1f KB/s", o.speedKBps) : "在线",
                result.getResolution() != null ? result.getResolution() : "?",
                result.isVideoMissing() ? " 无视频轨" : "");
        return result;
    }

    /** 可用结果上的标记：探测确认在线、但不知道速度（RTSP）。界面据此显示"在线"而不是"不可用" */
    public static final String ONLINE_ONLY = "ONLINE_ONLY";

    /** 测速结果是"可用但速度未知"（RTSP 在线） */
    public static boolean isOnlineUnknownSpeed(SpeedTestResult r) {
        return r != null && r.isAvailable() && ONLINE_ONLY.equals(r.getFailureType());
    }

    // ============ udpxy 代理并发控制（1.3.0） ============

    /**
     * 经 udpxy 代理的组播线路同一时间只测一条：udpxy 默认只服务 3 个客户端（-c 3），
     * 正在播放的那路已占一个，5 路并发测速会让多出来的请求被拒、超时，被误判为线路失败；
     * 并发加入组播组也会冲击上行。
     */
    private static final java.util.concurrent.Semaphore UDPXY_PERMIT = new java.util.concurrent.Semaphore(1, true);

    private static boolean viaUdpxy(String raw) {
        return MulticastEndpoint.fromRelay(StreamUrl.transportUrl(raw)) != null;
    }

    /**
     * 排队等代理空出来；等不到就放弃（见 udpxyBusy）。上限按"测速并发数条线路各自验证 + 实测 + 一次重试"估算，
     * 线程被中断（测速取消）时立即放弃
     */
    private static boolean acquireUdpxy(int timeoutSeconds) {
        try {
            long waitSec = Math.max(20L, (long) (HawkConfig.DEFAULT_SPEED_TEST_CONCURRENCY + 1)
                    * (Math.max(2, timeoutSeconds) + 1) * 2L);
            return UDPXY_PERMIT.tryAcquire(waitSec, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** "代理忙"标记结果的说明文字（按它识别，见 isUdpxyBusy） */
    private static final String UDPXY_BUSY_MSG = "udpxy 代理忙，跳过测速";

    /**
     * 排不到代理：返回一个全新的"不可测速"标记结果（不复用缓存里的对象，调用方会改它的字段）。
     * 不可测速不会触发超时重试；收尾时如果这条线路已有旧结果，不拿标记覆盖它（见 Finisher）
     */
    private static SpeedTestResult udpxyBusy(String urlStr, String channelName) {
        SpeedTestResult r = new SpeedTestResult(urlStr, channelName);
        r.setDetailed(true);
        r.setAvailable(false);
        r.setStatus(3);
        r.setFailureType(UNTESTABLE);
        r.setErrorMsg(UDPXY_BUSY_MSG);
        r.setTestTime(System.currentTimeMillis());
        return r;
    }

    private SpeedTestResult verifyLineInner(String urlStr, String channelName, int timeoutSeconds,
                                            int connectCapMs, ConnectInfo connectInfo) {
        SpeedTestResult result = new SpeedTestResult(urlStr, channelName);
        result.setDetailed(true);
        result.setStatus(1);
        String url = cleanUrl(urlStr);
        if (MulticastUrl.isMulticast(url) || !ProtocolFilter.isSpeedTestable(url)) {
            // RTSP / RTMP / 组播直连：用与播放相同的通道真正探测一次（见 StreamProbe）
            if (StreamProbe.canProbe(urlStr)) {
                return probeStreamLine(urlStr, channelName, timeoutSeconds, false, connectInfo);
            }
            result.setAvailable(false);
            result.setStatus(3);
            result.setFailureType(UNTESTABLE);
            result.setErrorMsg("流式协议，跳过测速");
            result.setTestTime(System.currentTimeMillis());
            return result;
        }
        int budget = Math.max(2, timeoutSeconds);
        Probe probe = new Probe(StreamUrl.headers(urlStr), System.currentTimeMillis() + budget * 1000L,
                connectCapMs, connectInfo);
        ScheduledFuture<?> watchdog = scheduleWatchdog(probe);
        Response resp = null;
        InputStream in = null;
        try {
            long t0 = System.currentTimeMillis();
            resp = open(url, probe);
            long delay = System.currentTimeMillis() - t0;
            result.setLatency(delay);
            result.setConnectTimeout(delay);
            if (!isOk(resp.code)) {
                result.setLatency(-1);
                throw new Exception("HTTP " + resp.code);
            }
            String contentType = resp.conn.getContentType();
            String finalUrl = resp.finalUrl;
            in = resp.conn.getInputStream();
            byte[] head = new byte[8192];
            int headLen = Math.max(0, in.read(head));
            boolean isM3u8 = looksLikeM3u8(contentType, finalUrl)
                    || (headLen > 0 && startsWithExtm3u(head, headLen));
            if (isM3u8) {
                result.setHls(true);
                String playlist = stripBom(readRemainingAsText(head, headLen, in, probe.deadline));
                closeQuietly(in);
                in = null;
                disconnectQuietly(resp.conn);
                resp = null;
                verifyHls(finalUrl, playlist, probe, result);
            } else {
                if (headLen <= 0) throw new Exception("未读到数据");
                if (looksLikeErrorPage(contentType, head, headLen)) {
                    throw new Exception("返回的不是音视频流（错误页/文本）");
                }
            }
            result.setAvailable(true);
            result.setStatus(2);
        } catch (Exception e) {
            result.setAvailable(false);
            result.setStatus(3);
            if (result.getLatency() <= 0) result.setLatency(-1);
            result.setErrorMsg(e.getMessage());
            result.setFailureType(probe.expired ? "TIMEOUT" : classifyFailure(e));
            Timber.d("验证未通过: %s - %s (%s)", channelName, e.getMessage(), result.getFailureType());
        } finally {
            closeQuietly(in);
            if (resp != null) disconnectQuietly(resp.conn);
            if (watchdog != null) watchdog.cancel(false);
            result.setTestTime(System.currentTimeMillis());
        }
        return result;
    }

    /** HLS 验证：取到媒体列表与分片，并能读到最新分片开头的非错误页数据 */
    private void verifyHls(String playlistUrl, String content, Probe probe, SpeedTestResult result) throws Exception {
        if (content == null || !content.contains("#EXTM3U")) {
            throw new Exception("无效的 m3u8 播放列表");
        }
        if (content.contains("#EXT-X-STREAM-INF")) {
            VariantInfo best = pickBestVariantInfo(playlistUrl, content);
            if (best != null && best.url != null) {
                if (best.resolution != null) result.setResolution(best.resolution);
                if (remainingMs(probe.deadline) <= 0) {
                    throw new SocketTimeoutException("验证预算耗尽（未取到媒体列表）");
                }
                TextResult media = fetchText(best.url, probe);
                playlistUrl = media.finalUrl != null ? media.finalUrl : best.url;
                content = stripBom(media.text);
            }
        }
        List<String> segments = parseSegments(playlistUrl, content);
        if (segments.isEmpty()) {
            throw new Exception("m3u8 无可用分片");
        }
        if (remainingMs(probe.deadline) <= 0) {
            throw new SocketTimeoutException("验证预算耗尽（未取到分片）");
        }
        // 与实测同一套分片候选：最新分片优先（直播列表里最不容易过期），其余按实测采样顺序兜底，
        // 任一分片读到数据即通过。CDN 边缘节点常还没同步最新分片，只试一个会误杀能用的线路
        List<String> candidates = new ArrayList<>();
        candidates.add(segments.get(segments.size() - 1));
        for (String sg : sampleSegments(segments, MAX_SEGMENT_SAMPLE)) {
            if (!candidates.contains(sg)) candidates.add(sg);
        }
        Exception last = null;
        boolean sawTimeout = false;
        for (String seg : candidates) {
            if (remainingMs(probe.deadline) <= 0) {
                // 还有候选没试预算就用完了：按超时处理
                sawTimeout = true;
                break;
            }
            try {
                verifySegment(seg, probe);
                return;
            } catch (Exception e) {
                last = e;
                if (isTimeout(e) || probe.expired) sawTimeout = true;
            }
        }
        // 与 measureHls 同一优先级：任一分片超时就按超时处理（保留超时重试），之后才看 HTTP 码等
        if (last == null || sawTimeout || probe.expired) {
            // 预算耗尽按超时处理，保留超时重试
            throw new SocketTimeoutException(last != null ? "验证超时: " + last.getMessage() : "验证预算耗尽（未取到分片）");
        }
        throw last;
    }

    /**
     * 读取单个分片开头（最多 {@link #VERIFY_READ_BYTES}）：2xx、有数据、且不是文本错误页。
     * 错误页只按 Content-Type 判断：加密（AES-128）分片内容是随机字节，按首字节猜文本会误判
     */
    private void verifySegment(String seg, Probe probe) throws Exception {
        Response resp = null;
        InputStream in = null;
        try {
            resp = open(seg, probe);
            if (!isOk(resp.code)) throw new Exception("分片 HTTP " + resp.code);
            String ct = resp.conn.getContentType();
            String lct = ct == null ? "" : ct.toLowerCase(Locale.ROOT);
            if (lct.startsWith("text/html") || lct.contains("json")) {
                throw new Exception("分片返回的不是音视频数据（" + ct + "）");
            }
            in = resp.conn.getInputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            while (total < VERIFY_READ_BYTES && System.currentTimeMillis() < probe.deadline) {
                int n;
                try {
                    n = in.read(buf);
                } catch (java.io.IOException e) {
                    // 已读到数据后读超时或被看门狗断开：数据是真实到达的，按通过处理（与 measureStream 一致），
                    // 慢线路交给实测按已收字节计速
                    if (total > 0) break;
                    throw e;
                }
                if (n < 0) break;
                total += n;
            }
            if (total <= 0) {
                if (remainingMs(probe.deadline) <= 0) throw new SocketTimeoutException("验证预算耗尽（分片未出数据）");
                throw new Exception("分片无数据");
            }
        } finally {
            closeQuietly(in);
            if (resp != null) disconnectQuietly(resp.conn);
        }
    }

    /**
     * 执行单个 URL 的测速。
     *
     * 关键点（对齐 iptv-api）：
     * 1. 大多数直播源是 HLS(.m3u8) 播放列表，本身只是几 KB 文本，
     *    直接下载它无法反映真实视频码流速度。需解析 m3u8 → 选最高码率变体
     *    → 采样下载其中的 TS 分片，用分片的总字节/总耗时计算真实吞吐。
     * 2. 普通直链则用"稳定性窗口提前退出"测量下载速度。
     * 3. 延迟取首响应（首字节）时间；测速失败/无效记为不可用。
     *
     * @param urlStr         线路原始串（可带 '$标签' 与 '|请求头'），结果仍以它为键
     * @param timeoutSeconds 单源测速总预算（秒）
     */
    private SpeedTestResult performSpeedTest(String urlStr, String channelName, int timeoutSeconds) {
        if (!viaUdpxy(urlStr)) return performSpeedTestInner(urlStr, channelName, timeoutSeconds);
        if (!acquireUdpxy(timeoutSeconds)) return udpxyBusy(urlStr, channelName);
        try {
            return performSpeedTestInner(urlStr, channelName, timeoutSeconds);
        } finally {
            UDPXY_PERMIT.release();
        }
    }

    private SpeedTestResult performSpeedTestInner(String urlStr, String channelName, int timeoutSeconds) {
        SpeedTestResult result = new SpeedTestResult(urlStr, channelName);
        result.setDetailed(true);
        result.setStatus(1);

        int budget = Math.max(2, timeoutSeconds);
        long deadline = System.currentTimeMillis() + budget * 1000L;
        // 请求只用真实地址，并带上线路自己的请求头（UA/Referer 等），与播放器发出的请求一致；
        // 否则按 UA/Referer 放行的源会"测速失败但能播"或反过来
        String url = cleanUrl(urlStr);

        // 仅 HTTP(S) 可下载测速。RTSP / RTMP / 组播直连改由 StreamProbe 探测（实测阶段复用验证阶段的成功结论）；
        // 其余探测不了的协议标记为"不可测速"而非"不可用"，这类线路仍可播放，不应在测速后被移除。
        if (MulticastUrl.isMulticast(url) || !ProtocolFilter.isSpeedTestable(url)) {
            if (StreamProbe.canProbe(urlStr)) return probeStreamLine(urlStr, channelName, timeoutSeconds, true, null);
            result.setAvailable(false);
            result.setStatus(3);
            result.setFailureType(UNTESTABLE);
            result.setErrorMsg("流式协议，跳过测速");
            result.setTestTime(System.currentTimeMillis());
            return result;
        }

        Probe probe = new Probe(StreamUrl.headers(urlStr), deadline);
        ScheduledFuture<?> watchdog = scheduleWatchdog(probe);
        try {
            MeasureInfo info = measure(url, probe, result);
            // 可用性判定：速度须 > 0，且不低于配置的最低速度阈值（KB/s）。
            // 阈值为 0 时不做下限过滤，仅要求能测得速度。
            // 直播直链测得的是码率而非带宽，阈值按 effectiveMinSpeed 放宽（见 LIVE_*_FLOOR_KBPS）。
            int minSpeed = Hawk.get(HawkConfig.SPEED_MIN_THRESHOLD, HawkConfig.DEFAULT_SPEED_MIN_THRESHOLD);
            double effMin = effectiveMinSpeed(minSpeed, info);
            boolean available = result.getSpeed() > 0
                    && (effMin <= 0 || result.getSpeed() >= effMin);
            result.setAvailable(available);
            result.setStatus(available ? 2 : 3);
            if (!available) {
                // 无异常的不可用也记下原因，便于排查；两者都不是 TIMEOUT，不会触发重试
                if (result.getSpeed() > 0) {
                    result.setFailureType(BELOW_MIN);
                    result.setErrorMsg("速度低于阈值 " + Math.round(effMin) + " KB/s");
                } else {
                    result.setFailureType(ZERO_SPEED);
                    result.setErrorMsg("未测到有效数据");
                }
            }
            Timber.d("测速完成: %s - %.1f KB/s (阈值 %.0f), 延迟 %d ms, %s%s%s",
                    channelName, result.getSpeed(), effMin, result.getLatency(),
                    result.getResolution() != null ? result.getResolution() : "?",
                    result.isHls() ? " HLS" : "",
                    result.isVideoMissing() ? " 无视频轨" : "");
        } catch (Exception e) {
            result.setAvailable(false);
            result.setStatus(3);
            if (result.getLatency() <= 0) result.setLatency(-1);
            result.setErrorMsg(e.getMessage());
            // 被看门狗断开的连接抛的是 "Socket closed" 之类，本质是预算超时
            result.setFailureType(probe.expired ? "TIMEOUT" : classifyFailure(e));
            Timber.d("测速失败: %s - %s (%s)", channelName, e.getMessage(), result.getFailureType());
        } finally {
            if (watchdog != null) watchdog.cancel(false);
            result.setTestTime(System.currentTimeMillis());
        }
        return result;
    }

    private static ScheduledFuture<?> scheduleWatchdog(final Probe probe) {
        try {
            long delay = Math.max(0, probe.deadline - System.currentTimeMillis()) + WATCHDOG_GRACE_MS;
            return WATCHDOG.schedule(probe::expire, delay, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            // 看门狗不可用时退化为只靠连接/读取超时，不影响测速本身
            return null;
        }
    }

    /**
     * 实际使用的速度下限。
     * HLS 分片与有限长度的文件按带宽下载，用用户阈值；
     * 直播直链（窗口结束时仍在出数据）测得的是码率，只要求跟得上实时推送：
     * 有 icy-br 声明时取其 90%，音频流 8 KB/s，视频流 24 KB/s，且不超过用户阈值。
     */
    private static double effectiveMinSpeed(int minSpeed, MeasureInfo info) {
        if (minSpeed <= 0 || info == null || !info.liveDirect) return minSpeed;
        double floor;
        if (info.icyBrKbps > 0) {
            floor = Math.max(4, info.icyBrKbps / 8.0 * 0.9);
        } else {
            floor = info.audio ? LIVE_AUDIO_FLOOR_KBPS : LIVE_VIDEO_FLOOR_KBPS;
        }
        return Math.min(minSpeed, floor);
    }

    /** 将异常归类为 TIMEOUT / HTTP_ERROR / DNS / OTHER，用于智能重试策略 */
    private String classifyFailure(Exception e) {
        if (e == null) return "OTHER";
        if (isTimeout(e)) return "TIMEOUT";
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        if (msg.contains("http ")) return "HTTP_ERROR";
        if (msg.contains("unknownhost") || msg.contains("unable to resolve")) return "DNS";
        return "OTHER";
    }

    private static boolean isTimeout(Exception e) {
        if (e instanceof SocketTimeoutException) return true;
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return msg.contains("timeout") || msg.contains("timed out");
    }

    /**
     * 打开首个请求：测延迟、嗅探是否为 m3u8；
     * 若为 HLS 则解析并采样测分片，否则按直链测速。
     */
    private MeasureInfo measure(String url, Probe probe, SpeedTestResult result) throws Exception {
        MeasureInfo info = new MeasureInfo();
        Response resp = null;
        InputStream in = null;
        try {
            long t0 = System.currentTimeMillis();
            resp = open(url, probe);
            // 延迟 = 发出请求到最终（跟随重定向后）响应头到达，与播放器起播前的等待一致
            long delay = System.currentTimeMillis() - t0;
            result.setLatency(delay);
            result.setConnectTimeout(delay);

            if (!isOk(resp.code)) {
                result.setLatency(-1);
                throw new Exception("HTTP " + resp.code);
            }

            HttpURLConnection conn = resp.conn;
            String contentType = conn.getContentType();
            String finalUrl = resp.finalUrl;

            // 计时从响应头到达开始：预读的 head 字节连同读取它的耗时一起计入。
            // 以前先读 8KB 再开始计时，几 KB 的错误页一次读完会算出上万 KB/s 的虚高速度
            long bodyStart = System.currentTimeMillis();
            in = conn.getInputStream();

            // 嗅探首块，判断是否为 m3u8 文本
            byte[] head = new byte[8192];
            int headLen = Math.max(0, in.read(head));

            boolean isM3u8 = looksLikeM3u8(contentType, finalUrl)
                    || (headLen > 0 && startsWithExtm3u(head, headLen));

            if (isM3u8) {
                // 记下嗅探结论：无 .m3u8 扩展名的 HLS 线路，播放器据此按 HLS 打开
                result.setHls(true);
                // 读取完整播放列表文本（很小），再去测真实分片
                String playlist = readRemainingAsText(head, headLen, in, probe.deadline);
                closeQuietly(in);
                in = null;
                disconnectQuietly(resp.conn);
                resp = null;
                measureHls(finalUrl, playlist, probe, result);
            } else {
                // 200 但返回的是 HTML/JSON 错误页（"token 过期"之类）：不是音视频流
                if (headLen > 0 && looksLikeErrorPage(contentType, head, headLen)) {
                    throw new Exception("返回的不是音视频流（错误页/文本）");
                }
                // 直链：用当前已建立的流继续测速（含已读的 head 字节及其耗时）；
                // 同时保留开头的样本，测完后探测有无视频轨与分辨率
                Capture cap = new Capture();
                cap.append(head, 0, headLen);
                StreamStat st = measureStream(in, head, headLen, bodyStart, probe, cap);
                if (st.eof && st.bytes < MIN_BYTES) {
                    // 直播流不会这么快结束；短 body 只能是错误页/占位文件
                    throw new Exception("流提前结束（仅 " + (st.bytes / 1024) + " KB），不是有效的直播流");
                }
                result.setSpeed(st.speed);
                result.setRealtime(st.realtime);
                // 延迟各类线路统一只算到响应头（HLS 也是），首包等待不另加，保持口径一致
                applyMediaProbe(result, cap);
                // 窗口结束时仍在出数据、且没有声明长度 → 直播流（速度≈码率）；
                // 读完了或声明了长度 → 有限文件（速度≈带宽），沿用用户阈值
                info.liveDirect = !st.eof && st.elapsedMs >= MIN_MEASURE_MS && conn.getContentLength() <= 0;
                // 解析不出时间戳（MP3 电台、fMP4 直链等）但整个测量期都在持续出数据的直播流：
                // 至少跟得上实时，记 1×，与其它直链用同一把尺子比较（否则又退回 KB/s 打分）
                // 只给真正解析不出时间戳、且没有卡住的流：解析到了时间戳却没算出倍率的（内容太少），
                // 或测量中卡住的，都不能当成"跟得上"。有声明码率（icy-br）就按实测速率 ÷ 声明码率；
                // 没有就记 0.9×：证明不了跟得上，排在实测 ≥0.95× 的线路之后、明显跟不上的线路之前
                if (info.liveDirect && result.getRealtime() <= 0 && !st.clockSeen && !st.stalled) {
                    double rt = info.icyBrKbps > 0
                            ? clampRealtime(st.speed / (info.icyBrKbps / 8.0)) : 0.9;
                    result.setRealtime(rt > 0 ? rt : 0.9);
                }
                String ct = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
                info.audio = ct.startsWith("audio/")
                        || conn.getHeaderField("icy-name") != null
                        || conn.getHeaderField("icy-br") != null;
                info.icyBrKbps = parseLeadingLong(conn.getHeaderField("icy-br"));
            }
        } finally {
            closeQuietly(in);
            if (resp != null) disconnectQuietly(resp.conn);
        }
        return info;
    }

    /**
     * HLS 测速：解析播放列表 → 若为主列表选最高带宽变体 → 采样下载 TS 分片 → 计算吞吐
     */
    private void measureHls(String playlistUrl, String content, Probe probe, SpeedTestResult result) throws Exception {
        content = stripBom(content);
        if (content == null || !content.contains("#EXTM3U")) {
            throw new Exception("无效的 m3u8 播放列表");
        }

        // 主播放列表（多码率）：选 BANDWIDTH 最大的变体，再取其媒体列表；同时抽取分辨率/编码
        if (content.contains("#EXT-X-STREAM-INF")) {
            VariantInfo best = pickBestVariantInfo(playlistUrl, content);
            if (best != null) {
                result.setBandwidth(best.bandwidth);
                if (best.resolution != null) result.setResolution(best.resolution);
                if (best.codecs != null) result.setCodecs(best.codecs);
                if (best.url != null) {
                    if (remainingMs(probe.deadline) <= 0) {
                        throw new SocketTimeoutException("测速预算耗尽（未取到媒体列表）");
                    }
                    TextResult media = fetchText(best.url, probe);
                    // 变体地址常被 302 到 CDN 边缘节点：相对分片地址必须相对重定向后的最终地址解析，
                    // 与播放器一致，否则分片全部请求到错误的主机/路径
                    playlistUrl = media.finalUrl != null ? media.finalUrl : best.url;
                    content = media.text;
                }
            }
        }

        List<String> segments = parseSegments(playlistUrl, content);
        if (segments.isEmpty()) {
            throw new Exception("m3u8 无可用分片");
        }
        Map<String, Double> durations = parseSegmentDurations(playlistUrl, content);

        // 最新分片优先：最接近播放器实际请求的位置，也最不容易已从 CDN 过期；其余按采样顺序兜底
        List<String> sampled = new ArrayList<>();
        sampled.add(segments.get(segments.size() - 1));
        for (String sg : sampleSegments(segments, MAX_SEGMENT_SAMPLE)) {
            if (!sampled.contains(sg)) sampled.add(sg);
        }

        long bodyBytes = 0;
        long bodyMs = 0;
        long totalMs = 0;
        // 实时倍率：读到的内容时长 ÷ 读它花的时间（只统计能得出内容时长的分片）
        double mediaSecs = 0;
        long mediaMs = 0;
        long fullSegBytes = 0;
        double fullSegSecs = 0;
        boolean earlyAborted = false;
        boolean timedOut = false;
        int lastHttp = 0;
        Exception lastErr = null;
        // 只保留第一个拿到数据的分片作样本，用于探测有无视频轨与分辨率
        Capture cap = new Capture();
        int attempts = 0, passed = 0;
        StreamQualityScorer.Rates rates = new StreamQualityScorer.Rates();
        for (String seg : sampled) {
            // 已读到足够数据，或正文时长已用满：不再读下一个分片
            if (bodyBytes >= HLS_MIN_USEFUL_BYTES || bodyMs >= HLS_MEASURE_BODY_MS || earlyAborted) break;
            if (remainingMs(probe.deadline) <= 0) {
                timedOut = true;
                break;
            }
            attempts++;
            SegmentStat r = downloadSegment(seg, probe, cap.len == 0 ? cap : null,
                    HLS_MEASURE_BYTES - bodyBytes, HLS_MEASURE_BYTES_FAST - bodyBytes,
                    HLS_MEASURE_BODY_MS - bodyMs);
            if (r.bytes > 0) {
                passed++;
                rates.add(r.bytes * 1000.0 / Math.max(1, r.bodyMs));
                bodyBytes += r.bytes;
                bodyMs += r.bodyMs;
                totalMs += r.totalMs;
                if (r.earlyAbort) earlyAborted = true; // 一个分片已经明显跟不上，不再读下一个
                // 内容时长：优先按时间戳；解析不了（fMP4 等）时按"读到的比例 × #EXTINF 时长"
                double secs = r.mediaSecs;
                if (secs <= 0 && r.contentLength > 0) {
                    Double d = durations.get(seg);
                    if (d != null && d > 0) secs = d * Math.min(1.0, (double) r.bytes / r.contentLength);
                }
                if (secs > 0) {
                    mediaSecs += secs;
                    mediaMs += r.bodyMs >= MIN_SEGMENT_BODY_MS ? r.bodyMs : r.totalMs;
                }
                // 完整读完的分片：记下字节数与 #EXTINF 时长，最后兜底算内容码率
                Double fd = durations.get(seg);
                if (r.eof && fd != null && fd > 0) {
                    fullSegBytes += r.bytes;
                    fullSegSecs += fd;
                }
            } else {
                // 没拿到数据的分片不计耗时，一个卡住的分片不拉低本来正常的线路
                if (r.timeout) timedOut = true;
                if (r.httpCode > 0) lastHttp = r.httpCode;
                if (r.error != null) lastErr = r.error;
            }
        }

        result.setSegments(attempts, passed);
        rates.finish(result);
        if (bodyBytes > 0) {
            // 只按正文耗时算吞吐（不含每个分片的建连/首包等待），与直链口径一致；
            // 正文太快读完不足以计时，才退回含首包等待的总耗时
            long ms = bodyMs >= MIN_SEGMENT_BODY_MS ? bodyMs : totalMs;
            if (ms <= 0) ms = 1;
            result.setSpeed((bodyBytes / 1024.0) / (ms / 1000.0));
            if (mediaSecs >= MIN_MEDIA_SPAN_S && mediaMs > 0) {
                result.setRealtime(clampRealtime(mediaSecs / (Math.max(MIN_SEGMENT_BODY_MS, mediaMs) / 1000.0)));
            } else if (result.getBandwidth() > 0) {
                // 内容时长都拿不到：用清单声明的码率估算
                result.setRealtime(clampRealtime(result.getSpeed() / (result.getBandwidth() / 8.0 / 1024.0)));
            } else if (fullSegBytes > 0 && fullSegSecs > 0) {
                // 也没声明码率：用完整读完的分片算出内容码率（字节 ÷ #EXTINF 时长）
                double rateKBps = fullSegBytes / 1024.0 / fullSegSecs;
                if (rateKBps > 0) result.setRealtime(clampRealtime(result.getSpeed() / rateKBps));
            }
            applyMediaProbe(result, cap);
            return;
        }
        // 采样分片全部失败：把原因抛出去交给 classifyFailure，超时才能触发重试
        if (timedOut || probe.expired) throw new SocketTimeoutException("HLS 分片下载超时");
        if (lastHttp > 0) throw new Exception("HTTP " + lastHttp + "（分片）");
        if (lastErr != null) throw new Exception("分片下载失败: " + lastErr.getMessage());
        result.setSpeed(0);
    }

    /**
     * 用"稳定性窗口提前退出"测量一个字节流的下载速度（KB/s）。
     *
     * @param prefixLen 已经预读的字节数（计入总量）
     * @param start     计时起点（响应头到达时刻，早于预读，预读耗时也计入）
     * @param cap       媒体样本（可为 null）：读到的数据顺带保留开头一段
     */
    private StreamStat measureStream(InputStream in, byte[] prefix, int prefixLen, long start, Probe probe,
                                     Capture cap) throws Exception {
        StreamStat st = new StreamStat();
        byte[] buffer = new byte[16 * 1024];
        long totalBytes = Math.max(0, prefixLen);
        long lastTime = start;
        long lastBytes = 0;
        long lastDataAt = prefixLen > 0 ? System.currentTimeMillis() : -1;
        List<Double> samples = new ArrayList<>();
        // 解析媒体时间戳：算"收到多少秒内容"，得出实时倍率（见 MediaClock）
        MediaClock clock = new MediaClock();
        // 实时倍率从"解析到第一个时间戳"起计时：之前的等待（按需回源、首个关键帧前的空档）
        // 不是"跟不上"，算进分母会让正好 1× 的流测成 0.7×；这段等待另计入延迟
        long clockStartAt = -1;
        if (prefixLen > 0) {
            clock.feed(prefix, 0, prefixLen);
            if (clock.hasTimestamp()) clockStartAt = System.currentTimeMillis();
        }
        // 是否因为读满窗口 / 字节上限而结束（否则是超时、断开：最后一块数据之后的空等也要算进去）
        boolean windowEnd = false;
        boolean stableBreak = false;
        boolean earlyAbort = false;

        while (true) {
            if (System.currentTimeMillis() >= probe.deadline) break;
            if (totalBytes >= DIRECT_MAX_BYTES) {
                windowEnd = true;
                break;
            }

            int n;
            try {
                n = in.read(buffer);
            } catch (java.io.IOException e) {
                // 看门狗在预算用完后断开了连接：已收到的数据照常计速
                if (probe.expired && totalBytes > 0) break;
                throw e;
            }
            if (n == -1) {
                st.eof = true;
                break;
            }
            totalBytes += n;
            if (cap != null) cap.append(buffer, 0, n);
            clock.feed(buffer, 0, n);

            long now = System.currentTimeMillis();
            lastDataAt = now;
            if (clockStartAt < 0 && clock.hasTimestamp()) clockStartAt = now;
            long elapsed = now - start;
            // 能解析时间戳的流（TS / FLV）读满固定窗口：直播服务器开头常突发一段 GOP 缓存（按带宽发），
            // 若在突发阶段就判"稳定"提前停下，测到的是带宽；读到后面才是实时推送的码率——同一条线路两次结果能差几倍。
            // 读满窗口后，实时倍率同时反映"跟不跟得上"和"突发有多大"
            boolean clockKnown = clock.spanSeconds() > 0;
            if (clockKnown && clockStartAt > 0 && now - clockStartAt >= DIRECT_WINDOW_MS) {
                windowEnd = true;
                break;
            }
            // 明显跟不上：读满 1 秒倍率仍不到 0.5×，再读也改变不了结论，提前结束（按卡住处理，给出低倍率）
            if (clockKnown && clockStartAt > 0 && now - clockStartAt >= EARLY_ABORT_AFTER_MS
                    && clock.spanSeconds() / ((now - clockStartAt) / 1000.0) < EARLY_ABORT_REALTIME) {
                earlyAbort = true;
                break;
            }
            // 解析不了时间戳的流（fMP4、MP3 等）：同样读满 3 秒（1.3.3 起不再"速度一稳定就停"，降低网络波动影响）
            if (!clockKnown && elapsed >= DIRECT_WINDOW_MS) {
                windowEnd = true;
                break;
            }
        }

        long totalTime = System.currentTimeMillis() - start;
        st.bytes = totalBytes;
        st.elapsedMs = totalTime;
        st.speed = (totalTime > 0 && totalBytes > 0) ? (totalBytes / 1024.0) / (totalTime / 1000.0) : 0;
        // 实时倍率：内容时长 ÷ 从第一个时间戳到结束的时间。读满窗口时结束于最后一块数据；
        // 超时 / 断开 / 预算用完时结束于循环退出——吐完缓存就卡住的线路，卡住的时间必须算进去
        double span = clock.spanSeconds();
        long loopEnd = System.currentTimeMillis();
        st.clockSeen = clock.hasTimestamp();
        // 卡住：不是读满窗口、也不是速度稳定后停的，而是超时 / 断开，且最后一块数据之后空等了一阵
        st.stalled = earlyAbort || (!windowEnd && !stableBreak
                && (probe.expired || (lastDataAt > 0 ? loopEnd - lastDataAt : totalTime) > STALL_MS));
        if (clockStartAt > 0) {
            long wallMs = (windowEnd ? lastDataAt : loopEnd) - clockStartAt;
            if (wallMs >= MIN_REALTIME_WALL_MS) {
                if (span >= MIN_MEDIA_SPAN_S) {
                    st.realtime = clampRealtime(span / (wallMs / 1000.0));
                } else if (st.stalled) {
                    // 只收到一点内容就卡住了：给出一个很低的倍率（明确"跟不上"），而不是未知
                    st.realtime = clampRealtime(Math.max(0.01, span / (wallMs / 1000.0)));
                }
            }
            st.firstMediaDelayMs = Math.max(0, clockStartAt - start);
        }
        return st;
    }

    /**
     * 下载单个分片的开头部分；cap 不为 null 时顺带保留分片开头作媒体样本。
     * 读够 maxBytes（读得极快时放宽到 fastMaxBytes）、正文读满 maxBodyMs、或预算用完即停止
     */
    private SegmentStat downloadSegment(String segUrl, Probe probe, Capture cap,
                                        long maxBytes, long fastMaxBytes, long maxBodyMs) {
        SegmentStat st = new SegmentStat();
        Response resp = null;
        InputStream in = null;
        long start = System.currentTimeMillis();
        long bodyStart = -1;
        long readEnd = -1;
        try {
            resp = open(segUrl, probe);
            if (!isOk(resp.code)) {
                st.httpCode = resp.code;
                return st;
            }
            bodyStart = System.currentTimeMillis();
            try {
                String cl = resp.conn.getHeaderField("Content-Length");
                if (cl != null) st.contentLength = Long.parseLong(cl.trim());
            } catch (Exception ignore) {
            }
            in = resp.conn.getInputStream();
            byte[] buffer = new byte[16 * 1024];
            MediaClock clock = new MediaClock();
            while (true) {
                long now = System.currentTimeMillis();
                if (now >= probe.deadline) break;
                long body = now - bodyStart;
                if (body >= maxBodyMs || st.bytes >= fastMaxBytes) break;
                if (st.bytes >= maxBytes && body >= HLS_FAST_BODY_MS) break;
                int n = in.read(buffer);
                if (n == -1) {
                    st.eof = true;
                    break;
                }
                st.bytes += n;
                if (cap != null) cap.append(buffer, 0, n);
                clock.feed(buffer, 0, n);
                // 明显跟不上：正文读了 1 秒，下到的内容时长还不到用时的一半，提前结束（结论不会变）
                long bodyNow = System.currentTimeMillis() - bodyStart;
                double spanNow = clock.spanSeconds();
                if (bodyNow >= EARLY_ABORT_AFTER_MS && spanNow > 0
                        && spanNow / (bodyNow / 1000.0) < EARLY_ABORT_REALTIME) {
                    st.earlyAbort = true;
                    break;
                }
            }
            st.mediaSecs = clock.spanSeconds();
            // 读完即计时：读到一半停下时关闭连接要丢弃剩余正文（最多约 100ms），不能算进下载耗时
            readEnd = System.currentTimeMillis();
        } catch (Exception e) {
            // 已读到的部分照常计入；没读到数据时由 measureHls 按超时/其它原因上报
            st.error = e;
            st.timeout = probe.expired || isTimeout(e);
        } finally {
            long end = readEnd > 0 ? readEnd : System.currentTimeMillis();
            closeQuietly(in);
            if (resp != null) disconnectQuietly(resp.conn);
            st.totalMs = end - start;
            st.bodyMs = bodyStart >= 0 ? end - bodyStart : 0;
        }
        return st;
    }

    // ============ HLS / HTTP 辅助 ============

    private static boolean isOk(int code) {
        return code == HttpURLConnection.HTTP_OK || code == HttpURLConnection.HTTP_PARTIAL;
    }

    private static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    /** 线路地址的 host:port（小写，缺省端口按协议补全）；解析失败返回 null */
    private static String hostKeyOf(String url) {
        if (url == null) return null;
        String play = StreamUrl.transportUrl(url);
        if (play == null) return null;
        String lower = play.trim().toLowerCase(Locale.ROOT);
        // RTSP / RTMP：java.net.URL 不认这些协议，按 URI 解析并补默认端口；组播没有"主机"
        int defPort = lower.startsWith("rtsp://") ? 554
                : (lower.startsWith("rtmp://") || lower.startsWith("rtmpt://")) ? (lower.startsWith("rtmpt") ? 80 : 1935)
                : -1;
        try {
            if (defPort > 0) {
                java.net.URI u = new java.net.URI(play.trim());
                String host = u.getHost();
                if (host == null || host.isEmpty()) return null;
                return host.toLowerCase(Locale.ROOT) + ":" + (u.getPort() > 0 ? u.getPort() : defPort);
            }
            URL u = new URL(play);
            String host = u.getHost();
            if (host == null || host.isEmpty()) return null;
            int port = u.getPort() >= 0 ? u.getPort() : u.getDefaultPort();
            return host.toLowerCase(Locale.ROOT) + ":" + port;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 建连阶段异常的类型：TIMEOUT（连接超时）/ DNS / REFUSED（拒绝、不可达）。
     * TLS 握手等其它错误返回 null：不能据此判定整个主机连不上
     */
    private static String connectFailureKind(java.io.IOException e) {
        if (e instanceof java.net.UnknownHostException) return "DNS";
        if (e instanceof SocketTimeoutException) return "TIMEOUT";
        if (e instanceof java.net.ConnectException || e instanceof java.net.NoRouteToHostException) {
            return "REFUSED";
        }
        if (e instanceof javax.net.ssl.SSLException) return null;
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        if (msg.contains("unable to resolve") || msg.contains("unknownhost")) return "DNS";
        if (msg.contains("failed to connect")) {
            return (msg.contains("timed out") || msg.contains("timeout") || msg.contains(" after ")) ? "TIMEOUT" : "REFUSED";
        }
        return null;
    }

    /**
     * 发起请求并手动跟随重定向（最多 MAX_REDIRECTS 跳）。
     * Android 的 HttpURLConnection 不跟随 http↔https 之间的重定向，而播放器允许跨协议重定向，
     * 自动跟随会让 CDN/鉴权网关常见的 "302 → https" 线路被误判为 HTTP 302 失败并删除。
     * 每一跳都重新带上线路请求头，并受同一预算约束。
     */
    private Response open(String url, Probe probe) throws Exception {
        String cur = url;
        for (int hop = 0; ; hop++) {
            long spentBefore = System.currentTimeMillis() - probe.createdAt;
            HttpURLConnection conn = openConnection(cur, probe);
            if (probe.connectInfo != null) {
                // 单独建连：区分"连不上主机"（按主机熔断的依据）与连上之后的 HTTP/读取失败
                try {
                    conn.connect();
                } catch (java.io.IOException e) {
                    String kind = probe.expired ? null : connectFailureKind(e);
                    // 建连超时被本条线路之前的请求耗掉的预算截短（HLS 后续请求常见）：是预算用完，不能算主机连不上。
                    // 第一次建连（之前没花什么时间）即使超时值略低于上限，也是这台主机真的连不上
                    if ("TIMEOUT".equals(kind) && spentBefore > 250
                            && conn.getConnectTimeout() < probe.connectCapMs) {
                        kind = null;
                    }
                    if (kind != null) {
                        probe.connectInfo.failHost = hostKeyOf(cur);
                        probe.connectInfo.failKind = kind;
                    }
                    disconnectQuietly(conn);
                    throw e;
                }
                String hk = hostKeyOf(cur);
                if (hk != null) probe.connectInfo.okHosts.add(hk);
            }
            int code;
            try {
                code = conn.getResponseCode();
            } catch (Exception e) {
                disconnectQuietly(conn);
                throw e;
            }
            if (isRedirect(code) && hop < MAX_REDIRECTS) {
                String loc = conn.getHeaderField("Location");
                String next = null;
                if (loc != null && !loc.trim().isEmpty()) {
                    try {
                        next = new URL(new URL(cur), loc.trim()).toString();
                    } catch (Exception ignore) {
                        next = null;
                    }
                }
                // 没有 Location / 跳到非 http(s)：按原状态码失败
                if (next != null && ProtocolFilter.isSpeedTestable(next)) {
                    disconnectQuietly(conn);
                    cur = next;
                    continue;
                }
            }
            return new Response(conn, code, cur);
        }
    }

    private HttpURLConnection openConnection(String url, Probe probe) throws Exception {
        if (url == null || url.isEmpty()) throw new Exception("empty url");
        long remainMs = remainingMs(probe.deadline);
        if (probe.expired || remainMs <= 0) {
            throw new SocketTimeoutException("测速预算耗尽");
        }
        // 超时不再设 2 秒下限：预算快用完时仍给满 2 秒，会让单条线路的耗时远超配置的测速时长
        int connectTimeout = (int) Math.max(1, Math.min(probe.connectCapMs, remainMs));
        int readTimeout = (int) Math.max(1, Math.min(15000, remainMs));
        URL u;
        try {
            u = new URL(url);
        } catch (Exception e) {
            throw new Exception("malformed url: " + e.getMessage());
        }
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        conn.setConnectTimeout(connectTimeout);
        conn.setReadTimeout(readTimeout);
        conn.setRequestMethod("GET");
        // 重定向由 open() 手动跟随（自动跟随不支持跨协议）
        conn.setInstanceFollowRedirects(false);
        // 默认 UA 与播放器一致；线路自带的请求头（User-Agent / Referer / Cookie 等）随后覆盖
        conn.setRequestProperty("User-Agent", StreamUrl.DEFAULT_USER_AGENT);
        conn.setRequestProperty("Accept", "*/*");
        for (Map.Entry<String, String> e : probe.headers.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            try {
                conn.setRequestProperty(e.getKey(), e.getValue());
            } catch (Exception ignore) {
                // 非法请求头名/值：跳过该项，不影响测速
            }
        }
        probe.active = conn;
        return conn;
    }

    /** 抓取文本（用于获取媒体播放列表），限制大小；同时返回重定向后的最终地址 */
    private TextResult fetchText(String url, Probe probe) throws Exception {
        Response resp = null;
        InputStream in = null;
        try {
            resp = open(url, probe);
            if (!isOk(resp.code)) {
                throw new Exception("HTTP " + resp.code);
            }
            in = resp.conn.getInputStream();
            String text = readRemainingAsText(null, 0, in, probe.deadline);
            return new TextResult(text, resp.finalUrl);
        } finally {
            closeQuietly(in);
            if (resp != null) disconnectQuietly(resp.conn);
        }
    }

    /** 把已读 head 与剩余流合并读为文本（用于 m3u8 列表，体积很小），去掉 UTF-8 BOM */
    private String readRemainingAsText(byte[] head, int headLen, InputStream in, long deadline) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (head != null && headLen > 0) bos.write(head, 0, headLen);
        byte[] buffer = new byte[8192];
        int n;
        // m3u8 一般 < 1MB，限制读取上限避免误把大文件当列表
        while (bos.size() < 1024 * 1024 && System.currentTimeMillis() < deadline
                && (n = in.read(buffer)) != -1) {
            bos.write(buffer, 0, n);
        }
        return stripBom(bos.toString("UTF-8"));
    }

    /** Windows / PHP 生成的列表常带 UTF-8 BOM：不去掉的话 #EXTM3U 识别失败，首行还会被当成一个分片 */
    private static String stripBom(String s) {
        if (s != null && s.startsWith("\uFEFF")) return s.substring(1);
        return s;
    }

    /** HLS 变体的元信息（用于测速时抽取分辨率/带宽/编码） */
    private static class VariantInfo {
        String url;
        long bandwidth;
        String resolution;
        String codecs;
    }

    /**
     * 选择主播放列表中带宽最高的变体，并返回其分辨率/编码/URL 等元信息。
     * 用于测速时把 HLS 声明的目标码率与分辨率并入评分。
     */
    private VariantInfo pickBestVariantInfo(String baseUrl, String content) {
        String[] lines = stripBom(content).split("\\r?\\n");
        long bestBandwidth = -1;
        VariantInfo best = null;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                long bw = parseBandwidth(line);
                String res = parseAttr(line, "RESOLUTION");
                String codecs = parseAttr(line, "CODECS");
                for (int j = i + 1; j < lines.length; j++) {
                    String next = lines[j].trim();
                    // 缺 URI 的残缺条目：遇到下一个变体级标签就放弃本条，
                    // 否则本条的码率/分辨率会安到下一个变体的地址上（外层循环会正常处理下一条）
                    if (next.startsWith("#EXT-X-STREAM-INF")
                            || next.startsWith("#EXT-X-I-FRAME-STREAM-INF")
                            || next.startsWith("#EXT-X-MEDIA:")) {
                        break;
                    }
                    // 其它注释/标签（如 #EXT-X-PROGRAM-ID、厂商私有标签）可以合法地夹在中间
                    if (next.isEmpty() || next.startsWith("#")) continue;
                    if (bw >= bestBandwidth) {
                        bestBandwidth = bw;
                        best = new VariantInfo();
                        best.url = resolveUrl(baseUrl, next);
                        best.bandwidth = bw;
                        best.resolution = res;
                        best.codecs = codecs;
                    }
                    break;
                }
            }
        }
        return best;
    }

    /**
     * 解析 #EXT-X-STREAM-INF 行中的属性值（去除引号）。
     * 属性名必须紧跟在 ':' 或 ',' 之后，否则 CODECS 会匹配到 SUPPLEMENTAL-CODECS、
     * BANDWIDTH 会匹配到 AVERAGE-BANDWIDTH。
     */
    private String parseAttr(String line, String key) {
        try {
            Pattern p = Pattern.compile("(?:^|[:,])\\s*" + Pattern.quote(key) + "=(\"[^\"]*\"|[^,]*)",
                    Pattern.CASE_INSENSITIVE);
            Matcher m = p.matcher(line);
            if (m.find()) {
                String v = m.group(1).trim();
                if (v.startsWith("\"") && v.endsWith("\"") && v.length() >= 2) {
                    v = v.substring(1, v.length() - 1);
                }
                return v.isEmpty() ? null : v;
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** 取峰值 BANDWIDTH 选变体；没有时才退回 AVERAGE-BANDWIDTH */
    private long parseBandwidth(String streamInfLine) {
        long bw = parseLeadingLong(parseAttr(streamInfLine, "BANDWIDTH"));
        if (bw > 0) return bw;
        return parseLeadingLong(parseAttr(streamInfLine, "AVERAGE-BANDWIDTH"));
    }

    /** 解析字符串开头的数字（如 "128"、"128,128"），失败返回 0 */
    private static long parseLeadingLong(String s) {
        if (s == null) return 0;
        String t = s.trim();
        int end = 0;
        while (end < t.length() && end < 18 && Character.isDigit(t.charAt(end))) end++;
        if (end == 0) return 0;
        try {
            return Long.parseLong(t.substring(0, end));
        } catch (Exception e) {
            return 0;
        }
    }

    /** 解析媒体播放列表中的分片 URL（绝对化） */
    /** 媒体列表里每个分片的时长（#EXTINF，秒），按解析后的分片地址索引 */
    private Map<String, Double> parseSegmentDurations(String baseUrl, String content) {
        Map<String, Double> out = new java.util.HashMap<>();
        double pending = -1;
        for (String raw : content.split("\\r?\\n")) {
            String line = stripBom(raw.trim());
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXTINF:")) {
                String v = line.substring(8);
                int comma = v.indexOf(',');
                if (comma >= 0) v = v.substring(0, comma);
                try {
                    pending = Double.parseDouble(v.trim());
                } catch (NumberFormatException e) {
                    pending = -1;
                }
                continue;
            }
            if (line.startsWith("#")) continue;
            if (pending > 0) out.put(resolveUrl(baseUrl, line), pending);
            pending = -1;
        }
        return out;
    }

    private List<String> parseSegments(String baseUrl, String content) {
        List<String> segments = new ArrayList<>();
        for (String raw : content.split("\\r?\\n")) {
            String line = stripBom(raw.trim());
            if (line.isEmpty() || line.startsWith("#")) continue;
            segments.add(resolveUrl(baseUrl, line));
        }
        return segments;
    }

    /** 均匀采样分片（对齐 iptv-api 的 sample_segment_urls） */
    private List<String> sampleSegments(List<String> segments, int limit) {
        int total = segments.size();
        if (limit >= total) return segments;
        if (limit == 1) {
            List<String> one = new ArrayList<>();
            one.add(segments.get(total / 2));
            return one;
        }
        List<String> sampled = new ArrayList<>();
        for (int i = 0; i < limit; i++) {
            int idx = (int) Math.round((double) i * (total - 1) / (limit - 1));
            String s = segments.get(idx);
            if (!sampled.contains(s)) sampled.add(s);
        }
        return sampled;
    }

    private String resolveUrl(String baseUrl, String ref) {
        if (ref == null) return null;
        String lower = ref.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) return ref;
        try {
            URI base = URI.create(baseUrl);
            // "http://host" 这种空路径基址，URI.resolve 会拼成 "http://hostseg.ts"
            if (base.getRawPath() == null || base.getRawPath().isEmpty()) {
                base = URI.create(baseUrl + "/");
            }
            return base.resolve(ref).toString();
        } catch (Exception e) {
            // 地址里有空格、'|'、'{' 等 URI 不接受的字符：退回更宽松的 java.net.URL 解析
            // （与播放器的宽松解析一致），不能直接返回相对地址，否则请求必然失败
            try {
                return new URL(new URL(baseUrl), ref).toString();
            } catch (Exception e2) {
                return ref;
            }
        }
    }

    private boolean looksLikeM3u8(String contentType, String url) {
        if (contentType != null) {
            String ct = contentType.toLowerCase(Locale.ROOT);
            if (ct.contains("mpegurl") || ct.contains("vnd.apple.mpegurl")) return true;
        }
        String u = url.toLowerCase(Locale.ROOT);
        int q = u.indexOf('?');
        String path = q >= 0 ? u.substring(0, q) : u;
        return path.endsWith(".m3u8") || path.endsWith(".m3u");
    }

    /** 跳过开头的 UTF-8 BOM（EF BB BF）与空白，返回第一个有效字节的位置 */
    private static int skipBomAndSpace(byte[] data, int len) {
        int i = 0;
        if (len >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF) {
            i = 3;
        }
        while (i < len && (data[i] == ' ' || data[i] == '\t' || data[i] == '\r' || data[i] == '\n')) i++;
        return i;
    }

    private boolean startsWithExtm3u(byte[] data, int len) {
        // 在字节层面跳过 BOM：String.trim() 不会去掉 U+FEFF，带 BOM 的列表以前识别不出来
        int i = skipBomAndSpace(data, len);
        byte[] tag = {'#', 'E', 'X', 'T', 'M', '3', 'U'};
        if (len - i < tag.length) return false;
        for (int k = 0; k < tag.length; k++) {
            if (data[i + k] != tag[k]) return false;
        }
        return true;
    }

    /** 开头是否为常见音视频容器的魔数（TS / FLV / MP4 / MP3 / AAC / Ogg / MKV） */
    private static boolean hasMediaMagic(byte[] d, int len) {
        if (len >= 1 && (d[0] & 0xFF) == 0x47) return true;                        // MPEG-TS 同步字节
        if (len >= 3 && d[0] == 'F' && d[1] == 'L' && d[2] == 'V') return true;     // FLV
        if (len >= 3 && d[0] == 'I' && d[1] == 'D' && d[2] == '3') return true;     // MP3/AAC 带 ID3
        if (len >= 2 && (d[0] & 0xFF) == 0xFF && (d[1] & 0xE0) == 0xE0) return true; // MPEG 音频 / ADTS 帧头
        if (len >= 4 && d[0] == 'O' && d[1] == 'g' && d[2] == 'g' && d[3] == 'S') return true; // Ogg
        if (len >= 4 && (d[0] & 0xFF) == 0x1A && (d[1] & 0xFF) == 0x45
                && (d[2] & 0xFF) == 0xDF && (d[3] & 0xFF) == 0xA3) return true;    // MKV/WebM
        if (len >= 8 && d[4] == 'f' && d[5] == 't' && d[6] == 'y' && d[7] == 'p') return true; // MP4
        // 分片 MP4（fMP4 直播常以 styp/moof 开头，没有 ftyp）
        if (len >= 8 && ((d[4] == 's' && d[5] == 't' && d[6] == 'y' && d[7] == 'p')
                || (d[4] == 'm' && d[5] == 'o' && d[6] == 'o' && d[7] == 'f'))) return true;
        // MPEG-PS 打包头 00 00 01 BA
        if (len >= 4 && d[0] == 0 && d[1] == 0 && (d[2] & 0xFF) == 0x01 && (d[3] & 0xFF) == 0xBA) return true;
        return false;
    }

    /**
     * 开头是否基本是文本：跳过 BOM/空白后前 512 字节里可打印 ASCII / 空白 / UTF-8 多字节占 90% 以上。
     * 二进制流（中途切入的 TS、裸 H.264、PS 等）的高位字节和控制字符远多于此。
     */
    private static boolean looksLikeText(byte[] d, int len) {
        int start = skipBomAndSpace(d, len);
        int end = Math.min(len, start + 512);
        int n = end - start;
        if (n <= 0) return false;
        int text = 0;
        for (int i = start; i < end; i++) {
            int b = d[i] & 0xFF;
            if (b == '\t' || b == '\n' || b == '\r' || (b >= 0x20 && b < 0x7F)) {
                text++;
            } else if (b >= 0xC2 && b <= 0xF4) {
                // UTF-8 多字节序列（中文错误页）：首字节 + 后续 0x80-0xBF 都算文本
                int need = b >= 0xF0 ? 3 : (b >= 0xE0 ? 2 : 1);
                int k = 1;
                while (k <= need && i + k < end && ((d[i + k] & 0xFF) & 0xC0) == 0x80) k++;
                if (k == need + 1 || i + k >= end) {
                    text += k;
                    i += k - 1;
                }
            }
        }
        return text * 10 >= n * 9;
    }

    /**
     * 直链返回内容是否为错误页/文本：首个有效字符是 '<'（HTML/XML）、'{' / '['（JSON），
     * 或 Content-Type 为 html/json/xml、开头不是任何音视频魔数且内容基本是文本。
     * 以内容为主判断，避免误杀 Content-Type 配错但内容正常的流：
     * PHP 代理常把 fMP4 / 中途切入的 TS / PS 流标成 text/html，只凭 Content-Type 会把能播的线路删掉。
     */
    private static boolean looksLikeErrorPage(String contentType, byte[] head, int len) {
        if (hasMediaMagic(head, len)) return false;
        int i = skipBomAndSpace(head, len);
        if (i < len) {
            byte b = head[i];
            if (b == '<' || b == '{' || b == '[') return true;
        }
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (!looksLikeText(head, len)) return false;
        return ct.startsWith("text/html") || ct.startsWith("application/json")
                || ct.startsWith("text/xml") || ct.startsWith("application/xml");
    }

    /** 清洗 URL：去掉 '$描述' 与 '|请求头'，得到真正要请求的地址（规则见 StreamUrl） */
    private String cleanUrl(String url) {
        String u = StreamUrl.transportUrl(url);
        return u == null ? "" : u;
    }

    private long remainingMs(long deadline) {
        return Math.max(0, deadline - System.currentTimeMillis());
    }

    private void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static void disconnectQuietly(HttpURLConnection conn) {
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 更新频道最佳指标：最快速度、最优分辨率、最高综合评分。
     * 综合评分从测速缓存里查询同 URL 的结果。
     */
    private void updateChannelBestMetrics(LiveChannel channel, long roundStart) {
        if (channel.getSourceUrls() == null || channel.getSourceUrls().isEmpty()) return;

        double bestSpeed = 0;
        int bestScore = 0;
        String bestResolution = null;
        boolean audio = LineQuality.isAudioChannel(channel);
        for (String url : channel.getSourceUrls()) {
            SpeedTestResult r = getCachedResult(url);
            // 只看本轮测出的结果：本轮没测到的线路，旧评分可能早已失效
            if (r == null || r.getTestTime() < roundStart) continue;
            // 黑屏线路与不可用同等对待，不参与最佳指标
            if (!audio && LineQuality.isBlackLine(url, r)) continue;
            if (r.getSpeed() > bestSpeed) bestSpeed = r.getSpeed();
            if (r.getQualityScore() > bestScore) {
                bestScore = r.getQualityScore();
                if (r.getResolution() != null) bestResolution = r.getResolution();
            }
        }
        // 若评分未命中但 speeds 数组有值，仍保留旧速度回退
        if (bestSpeed == 0 && channel.getSpeeds() != null) {
            for (double s : channel.getSpeeds()) if (s > bestSpeed) bestSpeed = s;
        }
        channel.setBestSpeed(bestSpeed);
        channel.setBestQualityScore(bestScore);
        if (bestResolution != null) channel.setBestResolution(bestResolution);
    }

    /**
     * 移除本轮测速中标记为不可用（available=false）的线路。
     * 保护策略：若全部线路本轮测速均不可用，则不做任何移除，
     * 避免频道变为无源可播（可能是网络临时波动导致全部误判）。
     * 未在本轮测速结果中出现的 URL（未测试）保持不变：缓存里 testTime 早于本轮开始的结果
     * （超出每频道配额没测到、上一轮残留、从 Hawk 恢复的旧失败）一律视为未测，不据此删除。
     *
     * <p>注意这里"保留全部不可用线路"只是<b>保留数据</b>，便于下轮测速重试与
     * 线路管理界面查看；该频道在展示列表与本地节目列表中仍会被隐藏
     * （见 ChannelManager#hasPlayableSource / #pickBestSource），
     * 因此不会出现"点进去只能黑屏"的频道。
     *
     * <p>画质过滤（filterQuality）：本轮测得可用、但为黑屏线路（{@link LineQuality#isBlackLine}，
     * 含播放时的黑屏标记）或低分辨率（{@link LineQuality#isLowResolution}）的线路也一并移除。
     * 广播/电台频道不做画质过滤；不可测速的线路不判定；置顶线路不删；
     * 频道里须至少留下一条本轮实测可用且画质合格的线路，否则一条都不按画质删。
     */
    private void removeUnavailableSources(LiveChannel channel, long roundStart, ChannelManager channelManager,
                                          boolean filterUnavailable, boolean filterQuality) {
        if (channel == null || channel.getSourceUrls() == null || channel.getSourceUrls().isEmpty()) return;
        List<String> urls = new ArrayList<>(channel.getSourceUrls());
        List<String> toRemove = new ArrayList<>();
        List<String> unavailable = new ArrayList<>();
        List<String> lowQuality = new ArrayList<>();
        boolean checkQuality = filterQuality && !LineQuality.isAudioChannel(channel);
        int tested = 0;
        int good = 0;
        for (String url : urls) {
            SpeedTestResult r = getCachedResult(url);
            // 只认本轮的结果：旧失败可能是几天前的网络波动，线路早已恢复
            if (r == null || r.getTestTime() < roundStart) continue;
            // UNTESTABLE（RTSP/RTMP 等流式协议）只是无法测速，线路本身可能可播，不能删
            if (UNTESTABLE.equals(r.getFailureType())) continue;
            // 经 udpxy 测的组播线路失败不删、也不计入：代理宕机或并发已满时所有组播线路一起失败，
            // 与线路本身坏了分不清（不可用的组播线路由播放时的超时换线兜底）
            if (!r.isAvailable() && com.github.tvbox.osc.util.MulticastUrl.isMulticast(url)) continue;
            tested++;
            if (!r.isAvailable()) {
                unavailable.add(url);
            } else if (checkQuality && (LineQuality.isBlackLine(url, r) || LineQuality.isLowResolution(url, r))) {
                lowQuality.add(url);
            } else if (!isOnlineUnknownSpeed(r)) {
                // 本轮实测可用、且画质合格（或不做画质判断）的线路才算"正常线路"。
                // RTSP 只确认了在线（DESCRIBE 成功不代表一定拉得到流），不算：不能凭它放开删除其它线路
                good++;
            }
        }
        if (filterUnavailable) toRemove.addAll(unavailable);
        if (toRemove.isEmpty() && lowQuality.isEmpty()) return;
        int removed = 0;
        if (!toRemove.isEmpty()) {
            // "全部失败"按本轮实际测到的线路算（置顶线路的失败也计入；置顶线路在下面删除时再跳过）：本轮测到的全挂了，多半是网络临时波动，一条都不删
            if (toRemove.size() >= tested) {
                Timber.w("频道 %s 本轮测到的线路全部不可用，保留原有线路避免误删", channel.getChannelName());
                return;
            }
            for (String url : toRemove) {
                // 用户置顶的线路不删：用户确认能播，测速可能因缺请求头/阈值误判；删掉后置顶偏好随之静默失效
                if (isPinnedQuietly(channelManager, channel, url)) continue;
                // 正在播放的线路不删：播放器还在用它，删掉后卡断时"原线路重连"会连到别的线路
                if (LiveChannel.isPlayingUrl(channel, url)) continue;
                if (channel.removeSource(url)) removed++;
            }
            if (removed > 0) Timber.d("频道 %s 移除 %d 条不可用线路", channel.getChannelName(), removed);
        }
        if (lowQuality.isEmpty()) return;
        // 画质过滤后频道里至少要留一条本轮实测可用且画质合格的线路（未测 / 旧结果 / 不可测速的线路不算，无法确认能播），
        // 否则全部保留：宁可播低清或可能黑屏的线路，也不能让频道只剩未经确认的线路
        if (good == 0) {
            Timber.d("频道 %s 有 %d 条黑屏/低分辨率线路，但没有其它可用线路，全部保留",
                    channel.getChannelName(), lowQuality.size());
            return;
        }
        int removedBlack = 0, removedLow = 0;
        for (String url : lowQuality) {
            if (isPinnedQuietly(channelManager, channel, url)) continue;
            // 正在播放的线路不按画质删：用户正在看，实际画面比测速采样更可信
            if (LiveChannel.isPlayingUrl(channel, url)) continue;
            boolean isBlack = LineQuality.isBlackLine(url, getCachedResult(url));
            if (channel.removeSource(url)) {
                if (isBlack) removedBlack++;
                else removedLow++;
            }
        }
        if (removedBlack + removedLow > 0) {
            Timber.d("频道 %s 移除 %d 条黑屏线路、%d 条低分辨率线路（低于 %dP）",
                    channel.getChannelName(), removedBlack, removedLow, LineQuality.minHeight());
        }
    }

    private static boolean isPinnedQuietly(ChannelManager channelManager, LiveChannel channel, String url) {
        if (channelManager == null) return false;
        try {
            return channelManager.isSourcePinned(channel, url);
        } catch (Throwable ignore) {
            return false;
        }
    }

    /**
     * 本轮是否疑似网络不可用（统计本轮结果，同一 URL 只算一次，不含无法测速的线路），
     * 判定规则复用 {@link ChannelManager#isNetworkDownRound}：没有任何可用线路，
     * 或可用不足 2% 且 90% 以上的失败是网络类（DNS/连接/超时）。
     */
    static boolean fullNetworkAbort(List<SpeedTestResult> all, List<SpeedTestResult> live,
                                    java.util.concurrent.Callable<Boolean> reachable) throws Exception {
        if (isNetworkDownRound(all)) return true;
        // 混合轮次可能只有缓存成功。所有实测均为网络故障时再独立确认，避免误删频道。
        return live.size() < all.size() && isPartialNetworkAbort(live) && !reachable.call();
    }

    private static boolean isNetworkDownRound(List<SpeedTestResult> results) {
        List<SpeedTestResult> snapshot;
        synchronized (results) {
            snapshot = new ArrayList<>(results);
        }
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        long tested = 0, ok = 0, netFail = 0;
        for (SpeedTestResult r : snapshot) {
            if (r == null || r.getUrl() == null || !seen.add(r.getUrl())) continue;
            if (UNTESTABLE.equals(r.getFailureType())) continue;
            tested++;
            if (r.isAvailable()) {
                ok++;
            } else if (ChannelManager.isNetworkFailure(r.getFailureType())) {
                netFail++;
            }
        }
        return ChannelManager.isNetworkDownRound(new long[]{tested, ok, netFail, 0});
    }

    /**
     * 局部轮次是否疑似网络异常：没有任何可用结果，且所有失败均为网络类（DNS/连接/超时）。
     * 只在"测前有可用线路"时调用（见 runRound），否则无从区分死频道与断网。
     */
    private static boolean isPartialNetworkAbort(List<SpeedTestResult> results) {
        List<SpeedTestResult> snapshot;
        synchronized (results) {
            snapshot = new ArrayList<>(results);
        }
        long tested = 0, netFail = 0;
        for (SpeedTestResult r : snapshot) {
            if (r == null || UNTESTABLE.equals(r.getFailureType())) continue;
            tested++;
            if (r.isAvailable()) return false;
            if (ChannelManager.isNetworkFailure(r.getFailureType())) netFail++;
        }
        return tested > 0 && netFail == tested;
    }

    /** 缓存回滚后重算单频道的速度与最佳指标。 */
    private void restoreChannelMetrics(List<LiveChannel> channels, List<SpeedTestTask> tasks) {
        if (channels == null) return;
        java.util.Set<String> touched = new java.util.HashSet<>();
        for (SpeedTestTask task : tasks) touched.add(task.logical);
        long fullRoundStart = lastRoundStartedAt;
        for (LiveChannel ch : channels) {
            if (ch == null) continue;
            try {
                synchronized (ch) {
                    List<String> urls = ch.getSourceUrls();
                    List<Double> sp = ch.getSpeeds();
                    if (urls == null || sp == null) continue;
                    for (int i = 0; i < urls.size() && i < sp.size(); i++) {
                        String u = urls.get(i);
                        if (u == null || !touched.contains(u)) continue;
                        SpeedTestResult r = getCachedResult(u);
                        sp.set(i, r != null ? r.getSpeed() : 0d);
                    }
                }
                updateChannelBestMetrics(ch, fullRoundStart);
            } catch (Throwable t) {
                Timber.w(t, "回滚频道测速值失败: %s", ch.getChannelName());
            }
        }
    }

    /** 外网连通性探测地址：返回任意 HTTP 状态码即视为可达（只判断网络通不通，不关心内容） */
    private static final String[] CONNECTIVITY_PROBES = {
            "http://connect.rom.miui.com/generate_204",
            "http://www.qualcomm.cn/generate_204",
            "https://www.baidu.com/",
    };

    /**
     * 独立探测外网是否可达（任一探测地址返回 HTTP 响应即为可达）。
     * 用于区分"这个频道的线路都坏了"和"网断了"：单频道测速的失败本身无法区分这两者。
     * 在测速线程上调用，最多耗时约 3 × 3 秒。
     */
    private static boolean isInternetReachable() {
        for (String probe : CONNECTIVITY_PROBES) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(probe).openConnection();
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(3000);
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                if (conn.getResponseCode() > 0) return true;
            } catch (Throwable ignore) {
            } finally {
                disconnectQuietly(conn);
            }
        }
        return false;
    }

    /**
     * 按综合评分对频道的线路重排。
     * 只用本轮结果：本轮可用的按评分在前；本轮未测（含旧结果）与不可测速的记 0 保持相对顺序；
     * 本轮测得不可用的记 -1 排到最后。旧的 90 分不会压过本轮刚测的 70 分。
     * 黑屏线路（本轮测得无视频轨，或播放时被标记黑屏）同样记 -1；低分辨率交给评分器的分辨率分项。
     */
    private void sortChannelByScores(LiveChannel channel, long roundStart) {
        if (channel.getSourceUrls() == null) return;
        boolean audio = LineQuality.isAudioChannel(channel);
        List<Integer> scores = new ArrayList<>();
        for (String url : channel.getSourceUrls()) {
            SpeedTestResult r = getCachedResult(url);
            boolean fresh = r != null && r.getTestTime() >= roundStart;
            int score;
            // 旧结果的"无视频轨"可能已过时，只认本轮的；播放时的黑屏标记自带有效期，任何时候都认
            if (!audio && LineQuality.isBlackLine(url, fresh ? r : null)) {
                score = -1;
            } else if (!fresh || UNTESTABLE.equals(r.getFailureType())) {
                score = 0;
            } else if (r.isAvailable()) {
                score = Math.max(0, r.getQualityScore());
            } else {
                score = -1;
            }
            scores.add(score);
        }
        channel.sortSourcesByScores(scores);
    }

    /** 按本轮结果更新频道的最佳指标，并按配置模式重排线路（逐频道更新与整轮收尾共用） */
    private void applyChannelResults(LiveChannel channel, long roundStart, boolean sortSources, int sortMode) {
        if (channel == null) return;
        // 多个频道共用一次物理探测，最终统一按逻辑线路回填速度。
        synchronized (channel) {
            List<String> urls = channel.getSourceUrls();
            List<Double> speeds = channel.getSpeeds();
            if (urls != null && speeds != null) {
                for (int i = 0; i < Math.min(urls.size(), speeds.size()); i++) {
                    SpeedTestResult r = getCachedResult(urls.get(i));
                    if (r != null && r.getTestTime() >= roundStart) speeds.set(i, r.getSpeed());
                }
            }
        }
        updateChannelBestMetrics(channel, roundStart);
        if (sortSources) {
            if (sortMode == HawkConfig.SORT_MODE_QUALITY_SCORE) {
                sortChannelByScores(channel, roundStart);
            } else {
                channel.sortSourcesBySpeed();
            }
        }
    }

    /**
     * 一条线路测完（含异常）后调用：该频道本轮的线路全部测完时，立即按本轮结果更新这个频道并回调
     * onChannelComplete，让界面逐个频道刷新，而不是整轮结束才一次性刷新。
     * 本轮已取消/被顶替/进入收尾时不再更新：收尾会统一处理全部频道。
     */
    private void onChannelTaskDone(SpeedTestTask task, Round round, long roundStart,
                                   boolean sortSources, int sortMode,
                                   AtomicInteger channelsDone, int channelTotal) {
        if (task.tracker == null || task.tracker.remaining.decrementAndGet() != 0) return;
        if (round.cancelled.get() || round.superseded) return;
        int done;
        // 与收尾同锁：收尾开始（finished）后不再逐频道改动，避免与整轮剔除/排序交错
        synchronized (round) {
            if (round.finished) return;
            try {
                applyChannelResults(task.channel, roundStart, sortSources, sortMode);
            } catch (Throwable t) {
                Timber.w(t, "更新频道测速结果失败: %s", task.channel.getChannelName());
            }
            done = channelsDone.incrementAndGet();
        }
        SpeedTestCallback callback = round.callback;
        if (callback == null || round.cancelled.get() || isFinished(round)) return;
        try {
            callback.onChannelComplete(task.channel, done, channelTotal);
        } catch (Throwable t) {
            Timber.w(t, "频道测速完成回调异常");
        }
    }

    /** 本轮私有线程池：后台优先级，与播放器的加载/解码线程争 CPU 时让播放优先 */
    private static ExecutorService newBackgroundPool(int threads, final String name) {
        return Executors.newFixedThreadPool(threads, r -> new Thread(() -> {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            } catch (Throwable ignore) {
            }
            r.run();
        }, name));
    }

    /** 同主机代表线路复核仍连不上时，其余线路的失败结果（与代表线路同一失败类型，断网判定口径不变） */
    private static SpeedTestResult hostDownResult(SpeedTestTask t, SpeedTestResult rep) {
        SpeedTestResult r = new SpeedTestResult(t.url, t.channel.getChannelName());
        r.setDetailed(true);
        r.setAvailable(false);
        r.setStatus(3);
        r.setLatency(-1);
        r.setFailureType(rep.getFailureType());
        r.setErrorMsg("同主机线路连接失败: " + rep.getErrorMsg());
        r.setTestTime(System.currentTimeMillis());
        return r;
    }

    /** 执行一次尝试，仅对超时失败按配置次数重试（对齐 ISEP：确定无效的源不浪费资源重试） */
    private static SpeedTestResult withTimeoutRetry(java.util.concurrent.Callable<SpeedTestResult> attempt,
                                                    AtomicBoolean cancelled, String url) throws Exception {
        SpeedTestResult result = attempt.call();
        int maxRetry = Hawk.get(HawkConfig.SPEED_TEST_RETRY, HawkConfig.DEFAULT_SPEED_TEST_RETRY);
        int retry = 0;
        while (retry < maxRetry && !cancelled.get() && result.isTimeoutFailure()) {
            retry++;
            Timber.d("超时重试 %d/%d: %s", retry, maxRetry, url);
            result = attempt.call();
            result.setRetried(true);
        }
        return result;
    }

    /** 关闭指定轮次的线程池（只关自己那一轮的，绝不经共享字段关到别的轮次） */
    private static void shutdownPool(ExecutorService pool) {
        try {
            if (pool != null && !pool.isShutdown()) {
                pool.shutdownNow();
            }
        } catch (Throwable ignore) {}
    }

    /**
     * 根据运行时最大堆内存计算并发上限，低内存设备自动降级以控制内存峰值。
     * 小米盒子等 1G/2G 内存机型上，过多线程的堆栈 + 下载缓冲区叠加会触发 OOM。
     */
    private int adaptiveConcurrencyCap() {
        try {
            long maxMemMB = Runtime.getRuntime().maxMemory() / (1024 * 1024);
            if (maxMemMB <= 0) return 32;
            if (maxMemMB <= 96) return 3;
            if (maxMemMB <= 128) return 4;
            if (maxMemMB <= 192) return 6;
            if (maxMemMB <= 256) return 8;
            return 32;
        } catch (Throwable t) {
            return 32;
        }
    }

    /** 内部任务类 */
    private static class SpeedTestTask {
        final LiveChannel channel;
        final String url;
        final int sourceIndex;
        final ChannelTracker tracker;

        final String logical;
        SpeedTestTask(LiveChannel channel, String logical, String url, int sourceIndex, ChannelTracker tracker) {
            this.logical = logical;
            this.channel = channel;
            this.url = url;
            this.sourceIndex = sourceIndex;
            this.tracker = tracker;
        }
    }

    /**
     * 单个频道本轮的进度。remaining：尚未出结论的线路数（为 0 时该频道本轮测完）。
     * 其余字段是"只实测最有希望的前 K 条"的调度状态，读写都在 synchronized(tracker) 内
     */
    private static final class ChannelTracker {
        final AtomicInteger remaining = new AtomicInteger(0);
        /** 尚未得出验证结论的线路数（延后到末尾复核的线路在延后时即扣除） */
        int verifyPending;
        /** 全部线路验证完毕（不含延后复核的）后置位，此后才挑选候选去实测 */
        boolean ranked;
        /** 验证通过、等待实测的候选 */
        final List<Candidate> pending = new ArrayList<>();
        /** 已提交实测、尚未出结果的条数 */
        int inflight;
        /** 实测可用的条数 */
        int measuredOk;
    }

    /** 验证通过的候选线路及其排序依据 */
    private static final class Candidate {
        final SpeedTestTask task;
        final SpeedTestResult verified;
        /** 置顶线路与正在播放的线路：通过验证就一定实测 */
        final boolean forced;
        /** 上一轮的综合评分（上一轮不可用或没测过为 -1） */
        final int prevScore;

        Candidate(SpeedTestTask task, SpeedTestResult verified, boolean forced, int prevScore) {
            this.task = task;
            this.verified = verified;
            this.forced = forced;
            this.prevScore = prevScore;
        }

        long latencyKey() {
            long l = verified != null ? verified.getLatency() : -1;
            return l > 0 ? l : Long.MAX_VALUE;
        }
    }

    /** 候选实测顺序：强制项 → 上一轮评分高 → 验证延迟低 → 原线路顺序 */
    private static final java.util.Comparator<Candidate> CANDIDATE_ORDER = (a, b) -> {
        if (a.forced != b.forced) return a.forced ? -1 : 1;
        if (a.prevScore != b.prevScore) return a.prevScore > b.prevScore ? -1 : 1;
        int c = Long.compare(a.latencyKey(), b.latencyKey());
        if (c != 0) return c;
        return Integer.compare(a.task.sourceIndex, b.task.sourceIndex);
    };

    /**
     * 每个频道最多实测的线路数（验证通过的按 CANDIDATE_ORDER 取前 K 条；实测不合格的按序补测，
     * 直到凑够 K 条可用或候选用完）。其余通过验证的线路本轮不实测，按"未测"保留，
     * 最终仍按"单频道最多线路"裁剪。K 大于该上限，留出余量挑出最好的几条
     */
    private static final int MEASURE_TOP_K = 10;

    /**
     * 本轮的主机健康表（只用于验证阶段）：同一 host:port 连续 HOST_DEAD_AFTER 次在建连阶段失败即判为死主机，
     * 该主机的其余线路不再逐条等超时，延后到末尾按主机复核一次。任一请求连上即清零
     */
    private static final int HOST_DEAD_AFTER = 2;

    private static final class HostBook {
        private final java.util.Map<String, Integer> fails = new java.util.HashMap<>();
        private final java.util.Set<String> dead = new java.util.HashSet<>();

        synchronized boolean isDead(String host) {
            return host != null && dead.contains(host);
        }

        synchronized void record(ConnectInfo ci) {
            if (ci == null) return;
            synchronized (ci.okHosts) {
                for (String h : ci.okHosts) {
                    fails.remove(h);
                    dead.remove(h);
                }
            }
            String h = ci.failHost;
            if (h == null) return;
            Integer n = fails.get(h);
            int c = n == null ? 1 : n + 1;
            fails.put(h, c);
            if (c >= HOST_DEAD_AFTER) dead.add(h);
        }
    }

    /** 延后到末尾复核的线路 */
    private static final class Deferred {
        final SpeedTestTask task;
        final String host;

        Deferred(SpeedTestTask task, String host) {
            this.task = task;
            this.host = host;
        }
    }

    public static final String FAILURE_UNSUPPORTED = UNTESTABLE, FAILURE_HIGH_LATENCY = "HIGH_LATENCY";
    private final PlaybackHistory history = new PlaybackHistory();
    private final SourceHealth health = new SourceHealth();
    public PlaybackHistory history() { return history; }
    public SourceHealth health() { return health; }
    static String key(String network, String url) { return network.length() + ":" + network + url; }
    public void networkChanged() { cancel(); health.clear(); }
    public void recoveredByDiscovery(SpeedTestResult old) {
        if (old == null || old.isAvailable()) return;
        synchronized (resultCache) {
            if (resultCache.get(old.getUrl()) == old) resultCache.remove(old.getUrl());
        }
    }
    public boolean isCooling(String url, boolean test) {
        return health.cooling(url, System.currentTimeMillis(), transportResult(url), test);
    }
    public PlaybackHistory.Rating rating(String network, String url, boolean feedback) {
        String historyUrl = url;
        if (url.indexOf('|') >= 0 && MulticastEndpoint.fromRelay(StreamUrl.transportUrl(url)) != null)
            historyUrl = StreamUrl.transportUrl(url);
        return history.rating(key(network, MulticastEndpoint.healthKey(historyUrl)),
                resultCache.lookup(network, url), feedback, System.currentTimeMillis());
    }

}
