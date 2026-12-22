package com.github.tvbox.osc.player;

import java.util.EnumMap;

/** 主线程播放会话。恢复预算、退避与定时器都使用 uptimeMillis，评分时钟独立。 */
public final class PlaybackRecoveryController {
    public enum State { STOPPED, CONNECTING, PLAYING, BUFFERING, RETRY, OFFLINE, FAILED }
    public enum RecoveryAction { SWITCH_SOURCE, RETRY_SOURCE, WAIT_NETWORK, RESUME_SESSION, START_SESSION, STOP }

    public static final class Decision {
        public final RecoveryAction action;
        public final long delayMs;
        private Decision(RecoveryAction action, long delayMs) {
            this.action = action;
            this.delayMs = delayMs;
        }
    }

    private static final Decision SWITCH = new Decision(RecoveryAction.SWITCH_SOURCE, 0);
    private static final Decision END = new Decision(RecoveryAction.STOP, 0);
    private String manualChannel, manualSource;

    public enum Timer { START, STALL, STABLE, RETRY }
    public interface Scheduler {
        void post(Runnable task, long delay);
        void remove(Runnable task);
    }
    private final Scheduler scheduler;
    private final EnumMap<Timer, Runnable> tasks = new EnumMap<>(Timer.class);
    public final PlaybackAttempts attempts = new PlaybackAttempts();
    public final PlaybackRecovery recovery = new PlaybackRecovery();
    private State state = State.STOPPED;
    private long retryAt;
    private long launchDeadline = -1;
    private long pausedAt = -1;

    public PlaybackRecoveryController(Scheduler scheduler) { this.scheduler = scheduler; }
    public State state() { return state; }
    public boolean active() { return state != State.STOPPED && state != State.FAILED; }

    public void requestManual(String channel, String source) {
        manualChannel = channel;
        manualSource = source;
    }

    public String takeManual(String channel, java.util.List<String> sources) {
        String url = manualSource;
        boolean matches = channel != null && channel.equals(manualChannel);
        manualChannel = manualSource = null;
        return matches && url != null && sources != null && sources.contains(url) ? url : null;
    }

    public RecoveryAction foreground(boolean sameChannel, boolean offline, long generation) {
        if (!active()) return RecoveryAction.STOP;
        if (!sameChannel) return RecoveryAction.START_SESSION;
        if (offline) return RecoveryAction.WAIT_NETWORK;
        if (state == State.OFFLINE || !attempts.sameConnection(generation)) return RecoveryAction.START_SESSION;
        return RecoveryAction.RESUME_SESSION;
    }

    public void start(long connection) {
        cancelAll();
        attempts.reset(connection);
        pausedAt = -1;
        connecting(false);
    }

    public void connecting(boolean sameRoute) {
        launchDeadline = -1;
        recovery.start(sameRoute);
        state = State.CONNECTING;
    }

    /** 暂停后接着计算本次连接的超时，不能重新获得完整的起播时间。 */
    public long launchTimeout(long now, int seconds, boolean restoring) {
        if (launchDeadline < 0) launchDeadline = now + attempts.timeout(now, seconds, restoring);
        return Math.max(0, launchDeadline - now);
    }

    /** 播放器被系统抑制时也可能报错，离开旧播放器前解除其暂停状态。 */
    public void failure(long now) {
        resume(now);
        attempts.begin(now);
    }

    public void playing(long now) {
        launchDeadline = -1;
        if (!recovery.hasStarted()) attempts.started(now);
        else attempts.pause(now);
        recovery.ready();
        state = State.PLAYING;
    }

    public boolean buffering(long now) {
        if (!recovery.buffering(now)) return false;
        attempts.begin(now);
        state = State.BUFFERING;
        return true;
    }

    public long stallDelay(long now) {
        return Math.min(recovery.nextCheck(now), attempts.remaining(now));
    }

    /** 未尝试线路不消耗退避次数，刷新和播放错误使用同一决策。 */
    public Decision decide(long now, boolean fresh, boolean retryable) {
        if (!active()) return END;
        if (state == State.OFFLINE) return new Decision(RecoveryAction.WAIT_NETWORK, 0);
        attempts.begin(now);
        if (attempts.remaining(now) == 0) return END;
        if (fresh) return SWITCH;
        if (!retryable) return END;
        long delay = attempts.nextDelay(now);
        return delay < 0 ? END : new Decision(RecoveryAction.RETRY_SOURCE, delay);
    }

    /** 已等待过的重试只重新校验候选和预算，不能再次消耗退避次数。 */
    public Decision afterDelay(long now, boolean available) {
        return active() && state != State.OFFLINE && available && attempts.remaining(now) > 0 ? SWITCH : END;
    }

    /** 在同一连接上重建播放器，保留被暂停的首帧截止时间。 */
    public void reopen() {
        recovery.start(true);
        state = State.CONNECTING;
    }

    public boolean offline() {
        if (!active() || state == State.OFFLINE) return false;
        cancelAll();
        state = State.OFFLINE;
        return true;
    }

    public void stop(boolean failed) {
        manualChannel = manualSource = null;
        cancelAll();
        state = failed ? State.FAILED : State.STOPPED;
    }

    public void retry(long now, long delay, Runnable action) {
        state = State.RETRY;
        retryAt = now + delay;
        schedule(Timer.RETRY, delay, action);
    }

    public void pause(long now) {
        if (pausedAt >= 0) return;
        pausedAt = now;
        attempts.pause(now);
        recovery.pause();
        for (Timer timer : Timer.values()) {
            if (timer != Timer.RETRY) cancel(timer);
            else if (pending(timer)) scheduler.remove(tasks.get(timer));
        }
    }

    public void resume(long now) {
        if (pausedAt < 0) return;
        if (launchDeadline >= 0) launchDeadline += now - pausedAt;
        if (state != State.PLAYING) attempts.resume(now);
        if (pending(Timer.RETRY)) {
            retryAt += now - pausedAt;
            scheduler.post(tasks.get(Timer.RETRY), Math.max(0, retryAt - now));
        }
        pausedAt = -1;
    }

    public boolean pending(Timer timer) { return tasks.containsKey(timer); }
    public void cancel(Timer timer) {
        Runnable old = tasks.remove(timer);
        if (old != null) scheduler.remove(old);
    }
    public void cancelAll() {
        for (Timer timer : Timer.values()) cancel(timer);
    }

    /** 每次换源都废弃上轮回调，即使任务已经出队。 */
    public void schedule(Timer timer, long delay, Runnable action) {
        cancel(timer);
        Runnable guarded = new Runnable() {
            @Override public void run() {
                if (tasks.get(timer) != this || pausedAt >= 0) return;
                tasks.remove(timer);
                action.run();
            }
        };
        tasks.put(timer, guarded);
        scheduler.post(guarded, delay);
    }

    /** 仅真实连接代次变化可唤醒失败终态；普通网络通知不能重置预算。 */
    public boolean restartAfterFailure(long connection, boolean connected) {
        return state == State.FAILED && connected && !attempts.sameConnection(connection);
    }

    public long liveTimeout(long now, int configured, boolean restoring, boolean reconnect) {
        int seconds = reconnect && configured > 0 ? Math.max(15, configured) : configured;
        return launchTimeout(now, seconds, restoring || reconnect);
    }

}
