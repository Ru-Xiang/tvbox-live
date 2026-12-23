package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.SpeedTestResult;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;

/** 网络分区共用有界 LRU。查询按当前网络，写入按测量时的网络。 */
final class ProbeCache {
    interface Network { String current(); }
    private final Network network;
    private final int limit;
    private int capacity;
    private final LinkedHashMap<String, SpeedTestResult> rows = new LinkedHashMap<>(256, 0.75f, true);

    ProbeCache(int limit, Network network) {
        this.limit = capacity = limit;
        this.network = network;
    }

    synchronized SpeedTestResult get(String url) { return lookup(network.current(), url); }

    synchronized SpeedTestResult lookup(String partition, String url) {
        return url == null ? null : rows.get(SpeedRound.key(partition, url));
    }

    /** 换轮时收回旧轮的临时容量，保留基础 LRU；本轮收尾排序前不能淘汰早期结果。 */
    synchronized void beginFullRound(int planned) {
        Iterator<String> keys = rows.keySet().iterator();
        while (rows.size() > Math.max(limit, planned) && keys.hasNext()) {
            keys.next();
            keys.remove();
        }
        capacity = Math.max(limit, rows.size() + planned);
    }

    synchronized void put(String url, SpeedTestResult row) {
        rows.put(SpeedRound.key(row.getMetricNetwork(), url), row);
        if (rows.size() > capacity) rows.remove(rows.keySet().iterator().next());
    }

    synchronized void remove(String url) { rows.remove(SpeedRound.key(network.current(), url)); }
    synchronized void clear() { rows.clear(); capacity = limit; }
    synchronized int size() { return rows.size(); }
    synchronized ArrayList<SpeedTestResult> values() { return new ArrayList<>(rows.values()); }

    /** 仅在缓存锁内记账。以写入对象为凭据，不能覆盖后续轮次的结果。 */
    static final class Undo {
        private final java.util.IdentityHashMap<SpeedTestResult, SpeedTestResult> prior =
                new java.util.IdentityHashMap<>();
    }

    synchronized void putTracked(String url, SpeedTestResult row, Undo undo) {
        undo.prior.put(row, lookup(row.getMetricNetwork(), url));
        put(url, row);
    }

    synchronized void rollback(Undo undo) {
        for (SpeedTestResult row : undo.prior.keySet()) {
            String key = SpeedRound.key(row.getMetricNetwork(), row.getUrl());
            if (rows.get(key) != row) continue;
            SpeedTestResult previous = undo.prior.get(row);
            if (previous == null) rows.remove(key);
            else rows.put(key, previous);
        }
        undo.prior.clear();
    }

    synchronized void promote(String old, String next) {
        promote(old, next, null);
    }

    synchronized void promote(String old, String next, Undo undo) {
        if (!old.startsWith("session:") || next.startsWith("session:")) return;
        ArrayList<SpeedTestResult> move = new ArrayList<>();
        Iterator<SpeedTestResult> it = rows.values().iterator();
        while (it.hasNext()) {
            SpeedTestResult row = it.next();
            if (old.equals(row.getMetricNetwork())) {
                it.remove();
                move.add(row);
            }
        }
        for (SpeedTestResult row : move) {
            SpeedTestResult prior = lookup(next, row.getUrl());
            if (prior != null && prior.getMeasuredTime() > row.getMeasuredTime()) continue;
            SpeedTestResult copy = row.forRound(row.getTestTime());
            copy.setMetricNetwork(next);
            // 画像补全会创建新对象，回滚时应恢复目标分区原有记录。
            if (undo != null && undo.prior.containsKey(row)) {
                SpeedTestResult previous = undo.prior.remove(row);
                if (previous != null && (prior == null || previous.getMeasuredTime() > prior.getMeasuredTime())) {
                    prior = previous.forRound(previous.getTestTime());
                    prior.setMetricNetwork(next);
                }
                undo.prior.put(copy, prior);
            }
            put(copy.getUrl(), copy);
        }
    }
}
