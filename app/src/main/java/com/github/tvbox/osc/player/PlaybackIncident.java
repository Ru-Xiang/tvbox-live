package com.github.tvbox.osc.player;

import java.util.ArrayList;
import java.util.List;

/** 只延迟归因网络错误，直到本轮连接成功、结束或网络变化，再统一决定是否扣分。 */
public final class PlaybackIncident {
    public interface Sink {
        void accept(String url, PlaybackWindow.Sample sample, boolean penalize, long timestamp);
    }

    private static final class Entry {
        final String url;
        final PlaybackWindow.Sample sample;
        final long timestamp;
        Entry(String url, PlaybackWindow.Sample sample, long timestamp) {
            this.url = url;
            this.sample = sample;
            this.timestamp = timestamp;
        }
    }

    private final List<Entry> pending = new ArrayList<>();

    public void defer(String url, PlaybackWindow.Sample sample, long timestamp) {
        pending.add(new Entry(url, sample, timestamp));
    }

    /** 先按旧事件结算，再解除豁免。解码错误等本地失败不能证明网络恢复。 */
    public void beforeFailure(PlaybackAttempts attempts, PlaybackFailure reason, Sink sink) {
        if (!reason.responseReceived()) return;
        settle(attempts.networkFault(), sink);
        attempts.clearIncident();
    }

    public void discard() { pending.clear(); }

    public void settle(boolean networkFault, Sink sink) {
        for (Entry entry : pending) {
            PlaybackWindow.Sample sample = entry.sample;
            if (networkFault && sample != null) {
                sample = sample.playingMs > 0 ? sample.withImpact(0) : null;
            }
            sink.accept(entry.url, sample, !networkFault, entry.timestamp);
        }
        pending.clear();
    }
}
