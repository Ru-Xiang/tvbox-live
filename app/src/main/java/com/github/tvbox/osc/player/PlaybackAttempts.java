package com.github.tvbox.osc.player;

import com.github.tvbox.osc.service.SourceHealth;
import java.util.*;

/** 仅在主线程维护本频道的尝试记录。换网和切台重置，短暂缓冲不会延长其他线路的冷却。 */
public final class PlaybackAttempts {
    private static final long[] BACKOFF_MS = {2000, 4000, 8000};
    public static final long BUDGET_MS = 30_000L;
    private long deadline = -1;
    private long pausedAt = -1;
    private final Map<String, Failure> failures = new HashMap<>();
    private String lastHost;
    private long lastHostAt;
    private boolean networkFault;

    private static final class Failure {
        int count;
        int initialPriority;
        boolean permanent;
    }
    private final Map<String, Long> attempts = new HashMap<>();
    private long generation = -1;
    private int retries;

    public void reset(long network) {
        generation = network;
        attempts.clear();
        recovered();
    }

    public boolean sameConnection(long network) { return generation == network; }

    public boolean sync(long network) {
        if (generation == network) return false;
        reset(network);
        return true;
    }

    public void tried(String url, long now) {
        if (url != null) attempts.put(MulticastEndpoint.healthKey(url), now);
    }

    public Set<String> excluded(String current, long now) {
        Iterator<Long> entries = attempts.values().iterator();
        while (entries.hasNext()) if (now - entries.next() >= SourceHealth.COOLDOWN_MS) entries.remove();
        Set<String> result = new HashSet<>(attempts.keySet());
        // 切后台可能超过冷却期，本轮确定性失败仍不能再次自动选中。
        for (Map.Entry<String, Failure> entry : failures.entrySet()) {
            if (entry.getValue().permanent) result.add(entry.getKey());
        }
        if (current != null) result.add(MulticastEndpoint.healthKey(current));
        return result;
    }

    /** 短暂出帧冻结剩余预算，直到稳定播放后才重置，避免反复出帧导致无限重试。 */
    public void started(long now) {
        pause(now);
        clearIncident();
    }

    void clearIncident() {
        lastHost = null;
        networkFault = false;
    }

    public void recovered() {
        deadline = pausedAt = -1;
        retries = 0;
        failures.clear();
        networkFault = false;
        lastHost = null;
    }

    public void begin(long now) {
        if (deadline < 0) deadline = now + BUDGET_MS;
        else resume(now);
    }

    public void pause(long now) {
        if (deadline >= 0 && pausedAt < 0) pausedAt = now;
    }

    public void resume(long now) {
        if (pausedAt >= 0) deadline += Math.max(0, now - pausedAt);
        pausedAt = -1;
    }

    public long remaining(long now) {
        return deadline < 0 ? BUDGET_MS : Math.max(0, deadline - (pausedAt < 0 ? now : pausedAt));
    }

    /** 0 关闭初次起播超时。自动恢复仍受全局预算限制。 */
    public long timeout(long now, int seconds, boolean restoring) {
        // 用户关闭首次超时时，等到明确报错再启动恢复预算。
        if (!restoring) return 1000L * Math.max(0, seconds);
        begin(now);
        long requested = seconds > 0 ? 1000L * seconds : BUDGET_MS;
        return Math.min(requested, remaining(now));
    }

    /** 对同一地址仅首个故障全额计入，后两次各加 10%，后续不再追加。 */
    public double failed(String url, PlaybackFailure reason, int quality, boolean stable, long now) {
        String key = MulticastEndpoint.healthKey(url);
        tried(url, now);
        Failure entry = failures.get(key);
        if (entry == null) {
            entry = new Failure();
            entry.initialPriority = quality + (stable ? 15 : 0);
            failures.put(key, entry);
        }
        entry.count++;
        entry.permanent |= reason.permanent();
        if (reason == PlaybackFailure.NETWORK && url.startsWith("http")) {
            try {
                String host = java.net.URI.create(com.github.tvbox.osc.util.StreamUrl.transportUrl(url)).getHost();
                if (host != null) {
                    if (lastHost != null && !host.equalsIgnoreCase(lastHost) && now - lastHostAt <= 12_000)
                        networkFault = true;
                    lastHost = host;
                    lastHostAt = now;
                }
            } catch (IllegalArgumentException ignored) { }
        }
        return entry.count == 1 ? 1 : entry.count <= 3 ? 0.1 : 0;
    }

    public boolean networkFault() { return networkFault; }

    /** 使用扣分前的历史质量，随失败次数降级，防止一直重试最后一个地址。 */
    public int retryPriority(String url) {
        Failure entry = failures.get(MulticastEndpoint.healthKey(url));
        if (entry == null || entry.permanent) return Integer.MIN_VALUE;
        return entry.initialPriority - 25 * (entry.count - 1);
    }

    /** 返回 -1 表示已用完连续重连次数。 */
    public long nextDelay(long now) {
        if (retries >= BACKOFF_MS.length || BACKOFF_MS[retries] >= remaining(now)) return -1;
        return BACKOFF_MS[retries++];
    }
}
