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
    private final LinkedHashMap<String, SpeedTestResult> rows = new LinkedHashMap<>(256, 0.75f, true);

    ProbeCache(int limit, Network network) {
        this.limit = limit;
        this.network = network;
    }

    synchronized SpeedTestResult get(String url) { return lookup(network.current(), url); }

    synchronized SpeedTestResult lookup(String partition, String url) {
        return url == null ? null : rows.get(SpeedRound.key(partition, url));
    }

    synchronized void put(String url, SpeedTestResult row) {
        rows.put(SpeedRound.key(row.getMetricNetwork(), url), row);
        if (rows.size() > limit) rows.remove(rows.keySet().iterator().next());
    }

    synchronized void remove(String url) { rows.remove(SpeedRound.key(network.current(), url)); }
    synchronized void clear() { rows.clear(); }
    synchronized int size() { return rows.size(); }
    synchronized ArrayList<SpeedTestResult> values() { return new ArrayList<>(rows.values()); }

    synchronized void promote(String old, String next) {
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
            put(copy.getUrl(), copy);
        }
    }
}
