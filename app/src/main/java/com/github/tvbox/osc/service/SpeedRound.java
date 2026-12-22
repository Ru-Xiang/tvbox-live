package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.discovery.NetworkDefaults;
import com.github.tvbox.osc.discovery.Probe;
import com.github.tvbox.osc.player.MulticastCircuit;
import com.github.tvbox.osc.player.MulticastEndpoint;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.StreamQualityScorer;
import com.orhanobut.hawk.Hawk;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** 一轮探测独占取消域。工作线程不接触频道和数据库，协调线程只发布本轮最终结果。 */
final class SpeedRound implements Closeable {
    final String network = NetworkDefaults.metricKey();
    final long generation = MulticastCircuit.NETWORK.generation();
    final SpeedPlan plan = new SpeedPlan(Hawk.get(HawkConfig.NATIVE_MULTICAST, true), Hawk.get(HawkConfig.UDPXY_BASE, ""));
    final int interval = Hawk.get(HawkConfig.SPEED_TEST_INTERVAL, HawkConfig.DEFAULT_SPEED_TEST_INTERVAL);
    final Map<String, SpeedTestResult> results = new LinkedHashMap<>();
    private final Probe probe = new Probe(plan.nativeEnabled, plan.proxy);
    private final int concurrency = Math.max(1, Math.min(5, Hawk.get(HawkConfig.SPEED_TEST_CONCURRENCY, 5)));
    private final int timeout = Math.max(2, Math.min(30, Hawk.get(HawkConfig.SPEED_TEST_TIMEOUT, 5)));
    private final int retries = Math.max(0, Math.min(3, Hawk.get(HawkConfig.SPEED_TEST_RETRY, 1)));
    private final int minimum = Hawk.get(HawkConfig.SPEED_MIN_THRESHOLD, HawkConfig.DEFAULT_SPEED_MIN_THRESHOLD);
    private final int latency = Hawk.get(HawkConfig.SPEED_TEST_MAX_LATENCY, HawkConfig.DEFAULT_SPEED_TEST_MAX_LATENCY);
    private final SpeedTestEngine.SpeedTestCallback callback;
    private final ExecutorService groups = Executors.newSingleThreadExecutor();
    private volatile boolean cancelled;
    int completed, total, skipped;

    SpeedRound(SpeedTestEngine.SpeedTestCallback callback) { this.callback = callback; }

    boolean current() {
        return !cancelled && generation == MulticastCircuit.NETWORK.generation()
                && network.equals(NetworkDefaults.metricKey());
    }

    void execute(List<String> urls, boolean force) throws Exception {
        phase(urls, false);
        if (!current()) return;
        Set<String> finalists = plan.finalists(results, force);
        phase(finalists, true);
    }

    private void phase(Collection<String> urls, boolean detail) throws Exception {
        if (urls.isEmpty() || !current()) return;
        completed = 0;
        total = urls.size();
        ExecutorService web = Executors.newFixedThreadPool(Math.min(concurrency, detail ? 3 : 5));
        try {
            BlockingQueue<Future<SpeedTestResult>> queue = new LinkedBlockingQueue<>();
            CompletionService<SpeedTestResult> http = new ExecutorCompletionService<>(web, queue);
            CompletionService<SpeedTestResult> udp = new ExecutorCompletionService<>(groups, queue);
            for (String url : urls) {
                if (!current()) return;
                boolean group = MulticastEndpoint.parse(url) != null;
                (group ? udp : http).submit(() -> measure(url, detail, group));
            }
            int pending = urls.size();
            while (pending > 0 && current()) {
                Future<SpeedTestResult> future = queue.poll(150, TimeUnit.MILLISECONDS);
                if (future == null) continue;
                pending--;
                SpeedTestResult r = future.get();
                if (!current()) return;
                completed++;
                if (r == null) skipped++;
                else results.put(r.getUrl(), r);
                if (callback != null) {
                    String label = (detail ? "精测 " : "初筛 ") + (r == null ? "跳过组播" : r.getChannelName());
                    if (r != null) callback.onItemComplete(r, completed, total);
                    callback.onProgress(completed, total, label);
                }
            }
        } finally { web.shutdownNow(); }
    }

    private SpeedTestResult measure(String url, boolean detail, boolean group) throws IOException {
        if (!current()) return null;
        SpeedTestResult r = probe.measure(url, url, plan.names.get(url), detail ? timeout * 1000 : 2000,
                detail, minimum, latency);
        // 浅测超时需要保留类型，只有精测在独立预算内重试。
        for (int i = 0; detail && !group && i < retries && current() && r != null && r.isTimeoutFailure(); i++) {
            r = probe.measure(url, url, plan.names.get(url), timeout * 1000, true, minimum, latency);
            if (r != null) {
                r.setRetried(true);
                StreamQualityScorer.score(r, latency);
            }
        }
        return r;
    }

    @Override public void close() {
        cancelled = true;
        probe.close();
        groups.shutdownNow();
    }
}
