package com.github.tvbox.osc.player;

import java.util.ArrayDeque;

/** 主线程使用，所有时间均为单调时钟毫秒。每次 BUFFERING 最多记一次。 */
public final class PlaybackRecovery {
    public enum Action { WAIT, RECONNECT, SWITCH }
    public static final long NOTICE_MS = 2_000L;
    public static final long SWITCH_MS = 5_000L;
    public static final long STALL_MS = 8_000L;
    private static final long WINDOW_MS = 60_000L;
    private final ArrayDeque<Long> stalls = new ArrayDeque<>();
    private boolean started;
    private boolean counted;
    private long since = -1;

    public void start(boolean reconnect) {
        started = false;
        since = -1;
        if (!reconnect) resetNetwork();
    }

    public void resetNetwork() {
        stalls.clear();
        counted = false;
        since = -1;
    }

    public boolean hasStarted() {
        return started;
    }

    public void pause() {
        since = -1;
    }

    public void ready() {
        started = true;
        since = -1;
    }

    public boolean buffering(long now) {
        if (!started || since >= 0) return false;
        since = now;
        counted = false;
        return true;
    }

    /** 视频必须渲染首帧，未确定轨道时继续等待，纯音频可在真正开始播放后通过。 */
    public static boolean started(boolean playing, boolean rendered, boolean video, boolean audio) {
        return playing && (rendered || (audio && !video));
    }

    public long elapsed(long now) { return since < 0 ? 0 : Math.max(0, now - since); }

    public long nextCheck(long now) {
        long age = elapsed(now);
        long next = age < NOTICE_MS ? NOTICE_MS : age < SWITCH_MS ? SWITCH_MS : STALL_MS;
        return Math.max(1, next - age);
    }

    /** 有备选时优先换源，单线路的重连次数由 PlaybackAttempts 限制。 */
    public Action check(long now, boolean hasAlternative) {
        if (since < 0 || now - since < NOTICE_MS) return Action.WAIT;
        while (!stalls.isEmpty() && now - stalls.peekFirst() >= WINDOW_MS) stalls.removeFirst();
        if (!counted) {
            stalls.addLast(now);
            counted = true;
        }
        if (hasAlternative && (stalls.size() >= 3 || now - since >= SWITCH_MS)) return Action.SWITCH;
        if (now - since < STALL_MS) return Action.WAIT;
        return Action.RECONNECT;
    }
}
