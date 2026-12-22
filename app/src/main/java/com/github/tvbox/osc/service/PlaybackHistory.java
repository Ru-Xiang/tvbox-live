package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.cache.LiveChannelDatabase.LiveChannelDao;
import com.github.tvbox.osc.cache.LiveChannelDatabase.PlaybackStat;
import com.github.tvbox.osc.player.PlaybackWindow;
import com.github.tvbox.osc.player.MulticastEndpoint;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** 以网络和实际播放 URL 隔离。记录只在内存中替换，Room 写入由频道管理器串行调度。 */
public final class PlaybackHistory {
    static final long HALF_LIFE = TimeUnit.DAYS.toMillis(2);
    static final long EXPIRY = TimeUnit.DAYS.toMillis(14);
    private static final long PROBE_HALF_LIFE = TimeUnit.HOURS.toMillis(24);
    private static final long PENALTY_HALF_LIFE = TimeUnit.MINUTES.toMillis(30);

    /** 迟滞只记录本次进程内稳定播放过的频道，按网络分开，限制容量。 */
    private static final class StableRoute {
        final String url;
        final long savedAt = System.currentTimeMillis();
        StableRoute(String url) { this.url = url; }
    }

    private final LinkedHashMap<String, StableRoute> stable = new LinkedHashMap<>(32, 0.75f, true);
    public synchronized void remember(String network, String channel, String url) {
        stable.put(SpeedTestEngine.key(network, channel), new StableRoute(url));
        if (stable.size() > 256) stable.remove(stable.keySet().iterator().next());
    }

    public synchronized String lastStable(String network, String channel) {
        StableRoute route = stable.get(SpeedTestEngine.key(network, channel));
        if (route == null) return null;
        long age = System.currentTimeMillis() - route.savedAt;
        return age >= 0 && age < EXPIRY ? route.url : null;
    }

    private static String playbackKey(String network, String url) {
        return SpeedTestEngine.key(network, MulticastEndpoint.healthKey(url));
    }

    private static double decay(long age, long halfLife) {
        return Math.pow(0.5, age / (double) halfLife);
    }

    private final Map<String, PlaybackStat> records = new ConcurrentHashMap<>();

    private static double weight(PlaybackStat stat, long now) {
        if (stat == null || stat.updatedAt <= 0 || stat.updatedAt > now || now - stat.updatedAt >= EXPIRY
                || !(stat.weight > 0 && stat.weight <= 4) || !(stat.quality >= 0 && stat.quality <= 100)) return 0;
        long age = now - stat.updatedAt;
        // 最后一个半衰期内平滑收敛到零，避免清理瞬间改变线路选择。
        double remaining = Math.min(1, (EXPIRY - age) / (double) HALF_LIFE);
        return stat.weight * decay(age, HALF_LIFE) * remaining;
    }

    public void load(LiveChannelDao dao, long now) {
        List<PlaybackStat> expired = new ArrayList<>();
        for (PlaybackStat row : dao.readPlayback()) {
            if (weight(row, now) == 0 || row.network.startsWith("session:")) expired.add(row);
            else {
                String key = playbackKey(row.network, row.url);
                PlaybackStat existing = records.get(key);
                if (existing != null && existing.updatedAt >= row.updatedAt) expired.add(row);
                else {
                    if (existing != null) expired.add(existing);
                    records.put(key, row);
                }
            }
        }
        if (!expired.isEmpty()) dao.removePlayback(expired);
    }

    private static double penalty(PlaybackStat row, long now) {
        if (row == null || !(row.penalty > 0 && row.penalty <= 60)) return 0;
        return row.penalty * decay(now - row.updatedAt, PENALTY_HALF_LIFE);
    }

    /** 原始累计量统一衰减和合并，检查点只负责保存，不参与分段打分。 */
    public synchronized PlaybackStat record(String network, String url, PlaybackWindow.Sample sample, long now) {
        String key = playbackKey(network, url);
        PlaybackStat old = records.get(key);
        double previous = weight(old, now);
        if (previous <= 0) old = null;
        double scale = old == null ? 0 : previous / old.weight;
        PlaybackStat row = new PlaybackStat();
        row.url = old == null ? MulticastEndpoint.healthKey(url) : old.url;
        row.network = network;
        row.updatedAt = now;
        if (old != null) {
            row.playedMs = old.playedMs * scale;
            row.stalledMs = old.stalledMs * scale;
            row.stallCount = old.stallCount * scale;
            row.startupMs = old.startupMs * scale;
            row.startupCount = old.startupCount * scale;
            row.failureMass = old.failureMass * scale;
            row.legacyMass = old.legacyMass * scale;
            row.legacyPoints = old.legacyPoints * scale;
        }
        row.playedMs += sample.playingMs;
        row.stalledMs += sample.stalledMs;
        row.stallCount += sample.stalls;
        if (sample.startupMs >= 0) {
            row.startupMs += sample.startupMs;
            row.startupCount++;
        }
        double failure = sample.failureWeight();
        row.failureMass += failure;
        double minutes = (row.playedMs + row.stalledMs) / PlaybackWindow.CHECKPOINT_MS;
        double mass = row.legacyMass + minutes + row.failureMass;
        double quality = PlaybackWindow.watchQuality(row.playedMs, row.stalledMs, row.stallCount,
                row.startupMs, row.startupCount);
        row.quality = mass > 0 ? Math.min(100, (row.legacyPoints + quality * minutes) / mass) : 0;
        row.weight = Math.min(4, mass);
        double recent = penalty(old, now);
        row.penalty = Math.min(60, recent * Math.pow(0.5, sample.playingMs / 60000.0) + failure * 44);
        records.put(key, row);
        return row;
    }

    public void persist(LiveChannelDao dao, PlaybackStat row) {
        if (!row.network.startsWith("session:") && records.get(playbackKey(row.network, row.url)) == row)
            dao.savePlayback(row);
    }

    public void clearNetwork(LiveChannelDao dao, String network) {
        List<PlaybackStat> rows = new ArrayList<>();
        for (PlaybackStat row : records.values()) if (network.equals(row.network)) rows.add(row);
        if (!rows.isEmpty()) dao.removePlayback(rows);
        for (PlaybackStat row : rows) records.remove(playbackKey(network, row.url), row);
        synchronized (this) {
            String prefix = SpeedTestEngine.key(network, "");
            Iterator<String> keys = stable.keySet().iterator();
            while (keys.hasNext()) if (keys.next().startsWith(prefix)) keys.remove();
        }
    }

    /** 在最后观测时刻固定测速与实播的相对权重，随后只衰减置信度和短期故障惩罚。 */
    Rating rating(String key, SpeedTestResult test, boolean enabled, long now) {
        PlaybackStat stat = enabled ? records.get(key) : null;
        double liveNow = weight(stat, now);
        boolean valid = test != null && !SpeedTestEngine.UNTESTABLE.equals(test.getFailureType())
                && test.getMeasuredTime() > 0 && test.getMeasuredTime() <= now;
        long probeAt = valid ? test.getMeasuredTime() : 0;
        long anchor = Math.max(probeAt, liveNow > 0 ? stat.updatedAt : 0);
        double probe = valid ? decay(anchor - probeAt, PROBE_HALF_LIFE) : 0;
        int measured = 0;
        if (valid && test.isAvailable()) {
            if (!test.isDetailed()) probe *= 0.25;
            measured = Math.max(0, Math.min(100, test.getQualityScore()));
        }
        double live = liveNow > 0 ? weight(stat, anchor) : 0;
        double baseline = (50 * 0.25 + probe * measured) / (0.25 + probe);
        double share = Math.min(0.80, live / (0.25 + probe + live));
        double estimate = live > 0 ? baseline + share * (stat.quality - baseline) : baseline;
        double confidence = (1 - share) * decay(now - anchor, PROBE_HALF_LIFE)
                + (live > 0 ? share * liveNow / live : 0);
        double combined = 50 + (estimate - 50) * confidence - (live > 0 ? penalty(stat, now) : 0);
        return new Rating((int) Math.round(Math.max(0, Math.min(100, combined))),
                liveNow > 0 ? (int) Math.round(stat.quality) : -1);
    }

    public static final class Rating {
        public final int score;
        public final int playback;

        Rating(int score, int playback) {
            this.score = score;
            this.playback = playback;
        }

        int priority() { return score; }
    }
}
