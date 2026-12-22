package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.player.MulticastEndpoint;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 逻辑源可对应原生与转发两个地址。测速、缓存、排序均使用同一映射。 */
final class SpeedPlan {
    final boolean nativeEnabled;
    final String proxy;
    final Map<String, String> names = new LinkedHashMap<>();
    private final List<List<String>> owners = new ArrayList<>();

    SpeedPlan(boolean enabled, String proxy) {
        this.nativeEnabled = enabled;
        this.proxy = MulticastEndpoint.proxyBase(proxy);
    }

    List<String> routes(String source) {
        List<String> result = new ArrayList<>(2);
        MulticastEndpoint ep = MulticastEndpoint.parse(com.github.tvbox.osc.util.StreamUrl.transportUrl(source));
        if (ep != null) {
            if (nativeEnabled) result.add(ep.nativeUrl());
            if (!proxy.isEmpty()) result.add(ep.relay(proxy));
        } else if (source != null && (source.startsWith("http://") || source.startsWith("https://"))) {
            result.add(source);
        }
        return result;
    }

    void add(LiveChannel channel) {
        Set<String> distinct = new LinkedHashSet<>();
        synchronized (channel) {
            if (channel.getSourceUrls() == null) return;
            for (String logical : channel.getSourceUrls()) distinct.addAll(routes(logical));
        }
        owners.add(new ArrayList<>(distinct));
        for (String url : distinct) if (!names.containsKey(url)) names.put(url, channel.getChannelName());
    }

    static long ttl(SpeedTestResult r, int hours) {
        if (!r.isAvailable()) {
            int shift = Math.max(0, Math.min(7, r.getFailureStreak() - 1));
            return TimeUnit.MINUTES.toMillis(Math.min(1440, 15 << shift));
        }
        int qualityHours = !r.isDetailed() || r.getQualityScore() < 45 ? 3 :
                r.getQualityScore() >= 80 && r.getSamples() == r.getPassed() ? 24 : 12;
        return TimeUnit.HOURS.toMillis(Math.min(Math.max(1, hours), qualityHours));
    }

    static boolean due(SpeedTestResult r, long now, int hours) {
        return r == null || now < r.getMeasuredTime() || now - r.getMeasuredTime() >= ttl(r, hours);
    }

    /** 同一 URL 只提交一次，跨频道共享结果。强制全量时所有通过初筛的源精测。 */
    Set<String> finalists(Map<String, SpeedTestResult> tested, boolean force) {
        Set<String> selected = new LinkedHashSet<>();
        for (List<String> urls : owners) {
            List<String> passed = new ArrayList<>();
            for (String url : urls) {
                SpeedTestResult r = tested.get(url);
                if (r != null && r.isAvailable()) passed.add(url);
            }
            Collections.sort(passed, (a, b) -> Integer.compare(tested.get(b).getQualityScore(), tested.get(a).getQualityScore()));
            selected.addAll(passed.subList(0, force ? passed.size() : Math.min(3, passed.size())));
        }
        return selected;
    }

    static SpeedTestResult better(SpeedTestResult first, SpeedTestResult next) {
        if (next == null) return first;
        if (first == null || (!first.isAvailable() && next.isAvailable())) return next;
        return first;
    }
}
