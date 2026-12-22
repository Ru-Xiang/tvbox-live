package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.player.MulticastEndpoint;
import java.util.concurrent.ConcurrentHashMap;

/** 网络探测和实际播放独立计时。手动选择和最后一条备用线路始终允许播放。 */
public final class SourceHealth {
    public static final long COOLDOWN_MS = 10 * 60_000L;
    private final ConcurrentHashMap<String, Long> playbackSuccesses = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> playbackFailures = new ConcurrentHashMap<>();

    /** 网络错误可能延后结算，不能覆盖后续成功或缩短较新故障的冷却时间。 */
    public synchronized void failed(String url, long now) {
        if (url == null) return;
        String key = MulticastEndpoint.healthKey(url);
        Long success = playbackSuccesses.get(key);
        Long failure = playbackFailures.get(key);
        if (success != null && success >= now || failure != null && failure >= now) return;
        playbackFailures.put(key, now);
    }

    public void recovered(String url) {
        recovered(url, System.currentTimeMillis());
    }

    synchronized void recovered(String url, long now) {
        if (url == null) return;
        url = MulticastEndpoint.healthKey(url);
        playbackSuccesses.put(url, now);
        playbackFailures.remove(url);
    }

    public synchronized void clear() {
        playbackFailures.clear();
        playbackSuccesses.clear();
    }

    public boolean cooling(String url, long now, SpeedTestResult test, boolean useTests) {
        if (url == null) return false;
        url = MulticastEndpoint.healthKey(url);
        Long failure = playbackFailures.get(url);
        if (failure != null) {
            if (recent(now, failure)) return true;
            playbackFailures.remove(url, failure);
        }
        Long success = playbackSuccesses.get(url);
        if (success != null && !recent(now, success)) {
            playbackSuccesses.remove(url, success);
            success = null;
        }
        return useTests && test != null && !test.isAvailable()
                && (success == null || success < test.getMeasuredTime())
                && !SpeedTestEngine.FAILURE_UNSUPPORTED.equals(test.getFailureType())
                && !SpeedTestEngine.FAILURE_HIGH_LATENCY.equals(test.getFailureType())
                && recent(now, test.getMeasuredTime());
    }

    private static boolean recent(long now, long when) {
        return when > 0 && now >= when && now - when < COOLDOWN_MS;
    }
}
