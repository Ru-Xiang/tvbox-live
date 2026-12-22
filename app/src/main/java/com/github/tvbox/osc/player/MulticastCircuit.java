package com.github.tvbox.osc.player;

import java.util.HashSet;
import java.util.Set;

/** 仅按原生首包结果判定网络可达性。时间为单调时钟毫秒，旧网络的结果无效。 */
public final class MulticastCircuit {
    public static final MulticastCircuit NETWORK = new MulticastCircuit();
    private static final long WINDOW = 90_000L, BACKOFF = 300_000L;
    private final Set<String> groups = new HashSet<>();
    private long generation, first, until;

    public synchronized long generation() { return generation; }

    public synchronized void reset() {
        generation++;
        groups.clear();
        until = 0;
    }

    public synchronized boolean blocked(long now) { return now < until; }

    public synchronized void report(long network, String group, boolean received, long now) {
        if (network != generation) return;
        if (received) {
            groups.clear();
            until = 0;
            return;
        }
        if (now < until) return;
        if (until != 0) {
            // 冷却结束后第一次试探仍然失败。
            until = now + BACKOFF;
            return;
        }
        if (groups.isEmpty() || now - first > WINDOW) {
            groups.clear();
            first = now;
        }
        groups.add(group);
        if (groups.size() >= 3) until = now + BACKOFF;
    }
}
