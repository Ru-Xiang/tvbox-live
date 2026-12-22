package com.github.tvbox.osc.service;

import com.github.tvbox.osc.player.MulticastScope;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.*;

/** 播放自身不排队。所有后台探测共用配额，起播和缓冲时中断采样，恢复后重新采样。 */
public final class NetworkTaskScheduler {
    public enum State { IDLE, BUFFERING, PLAYING, STABLE }
    public interface Job<T> { T run(MulticastScope attempt) throws IOException; }
    public static final NetworkTaskScheduler SHARED = new NetworkTaskScheduler();

    private final Map<MulticastScope, Boolean> active = new LinkedHashMap<>();
    private State state = State.IDLE;
    private Object player;

    public void playback(Object owner, State next) {
        List<MulticastScope> pause = new ArrayList<>();
        synchronized (this) {
            if (next == State.IDLE && owner != player) return;
            player = next == State.IDLE ? null : owner;
            state = next;
            int http = 0;
            for (Map.Entry<MulticastScope, Boolean> e : active.entrySet()) {
                if (state == State.BUFFERING || (!e.getValue() && ++http > limit())) pause.add(e.getKey());
            }
            notifyAll();
        }
        for (MulticastScope scope : pause) scope.close();
    }

    private int limit() {
        switch (state) {
            case IDLE: return 5;
            case STABLE: return 2;
            case PLAYING: return 1;
            default: return 0;
        }
    }

    private boolean available(boolean group) {
        if (state == State.BUFFERING) return false;
        int used = 0;
        for (boolean g : active.values()) if (g == group) used++;
        return used < (group ? 1 : limit());
    }

    public <T> T execute(boolean group, MulticastScope owner, Job<T> job) throws IOException {
        while (!owner.isClosed() && !Thread.currentThread().isInterrupted()) {
            MulticastScope attempt = new MulticastScope();
            synchronized (this) {
                while (!available(group) && !owner.isClosed()) {
                    try { wait(100); }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException();
                    }
                }
                if (owner.isClosed()) break;
                active.put(attempt, group);
            }
            MulticastScope.Resource stop = attempt::close;
            try {
                owner.register(stop);
                T value = job.run(attempt);
                if (!attempt.isClosed()) return value;
            } catch (IOException failure) {
                if (!attempt.isClosed()) throw failure;
            } finally {
                owner.unregister(stop);
                attempt.close();
                synchronized (this) {
                    active.remove(attempt);
                    notifyAll();
                }
            }
        }
        throw new InterruptedIOException("任务取消");
    }
}
