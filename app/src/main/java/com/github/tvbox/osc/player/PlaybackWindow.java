package com.github.tvbox.osc.player;

/**
 * 一次播放尝试的前台采样，所有时间均为单调时钟毫秒。
 * 仅真实播放后计算卡顿，切台、暂停和取消不会产生起播失败。
 */
public final class PlaybackWindow {
    public enum End { NORMAL, RECONNECT, FAILURE, TIMEOUT }
    public static final long CHECKPOINT_MS = 60_000;
    private static final long MIN_WATCH_MS = 10_000;
    private static final long MIN_STALL_MS = 500;

    public static final class Sample {
        public final long startupMs, playingMs, stalledMs;
        public final int stalls;
        public final End end;
        private final double impact;

        private Sample(long startup, long playing, long stalled, int stalls, End end, double impact) {
            this.impact = impact;
            this.startupMs = startup;
            this.playingMs = playing;
            this.stalledMs = stalled;
            this.stalls = stalls;
            this.end = end;
        }

        /** 归并故障只影响失败项，已有观看贡献保持不变。 */
        public Sample withImpact(double scale) {
            return new Sample(startupMs, playingMs, stalledMs, stalls, end, scale);
        }

        public double failureWeight() {
            if (end == End.NORMAL) return 0;
            return impact * (end == End.RECONNECT ? 0.25 : 0.5);
        }

        public double quality() {
            return watchQuality(playingMs, stalledMs, stalls, Math.max(0, startupMs), startupMs < 0 ? 0 : 1);
        }
    }

    /** 在合并后的累计量上计算卡顿占比、每分钟卡顿次数和首帧耗时。 */
    public static double watchQuality(double playing, double stalled, double stalls,
                                      double startup, double starts) {
        if (playing <= 0) return 0;
        double duration = playing + stalled;
        double minutes = Math.max(1, duration / CHECKPOINT_MS);
        double delay = starts <= 0 ? 0 : Math.min(20, Math.max(0, startup / starts - 1000) / 250.0);
        return Math.max(0, 100 - delay * Math.min(1, starts / minutes)
                - Math.min(75, 300 * stalled / duration) - Math.min(25, stalls * 8 / minutes));
    }

    private final long start;
    private long startup = -1, playingSince = -1, bufferingSince = -1;
    private long played, stalled;
    private int stalls;
    private boolean started, closed, checkpointed;
    private long suppressedSince = -1, suppressedStartupMs;

    /** 系统抑制与网络缓冲互斥。恢复后若仍在缓冲，从恢复时刻另计。 */
    public void suppress(long now) {
        if (closed || suppressedSince >= 0) return;
        stopPlaying(now);
        finishBuffering(now);
        suppressedSince = now;
    }

    public void resume(long now) {
        if (closed || suppressedSince < 0) return;
        if (!started) suppressedStartupMs += Math.max(0, now - suppressedSince);
        suppressedSince = -1;
    }

    public PlaybackWindow(long now) { start = now; }

    public void playing(long now) {
        if (closed || playingSince >= 0 || suppressedSince >= 0) return;
        if (!started) {
            startup = Math.max(0, now - start - suppressedStartupMs);
            started = true;
        }
        finishBuffering(now);
        playingSince = now;
    }

    public void buffering(long now) {
        if (closed || !started || suppressedSince >= 0 || bufferingSince >= 0) return;
        stopPlaying(now);
        bufferingSince = now;
    }

    /** 暂时被系统抑制时停止累计观看时长，不能把它计为网络卡顿。 */
    public void stopPlaying(long now) {
        if (playingSince >= 0) played += Math.max(0, now - playingSince);
        playingSince = -1;
    }

    private void finishBuffering(long now) {
        if (bufferingSince < 0) return;
        long duration = now - bufferingSince;
        if (duration >= MIN_STALL_MS) {
            stalls++;
            stalled += duration;
        }
        bufferingSince = -1;
    }

    /** 长时间播放按窗口结算，缓冲过程不切断，起播延迟只计一次。 */
    public Sample checkpoint(long now) {
        if (closed || playingSince < 0 || played + now - playingSince < MIN_WATCH_MS) return null;
        stopPlaying(now);
        Sample result = sample(End.NORMAL);
        playingSince = now;
        checkpointed = true;
        startup = -1;
        played = stalled = 0;
        stalls = 0;
        return result;
    }

    public Sample finish(long now, End end) {
        if (closed) return null;
        closed = true;
        stopPlaying(now);
        finishBuffering(now);
        if (end == End.NORMAL && ((!checkpointed && played < MIN_WATCH_MS)
                || (played == 0 && stalled == 0))) return null;
        return sample(end);
    }

    private Sample sample(End end) {
        return new Sample(startup, played, stalled, stalls, end, 1);
    }
    /** 画像补全时抛弃旧窗口，已在播放的线路不重复计入首帧或建连耗时。 */
    public static PlaybackWindow rebind(long now, boolean playing) {
        PlaybackWindow next = new PlaybackWindow(now);
        if (playing) {
            next.playing(now);
            next.startup = -1;
        }
        return next;
    }

}
