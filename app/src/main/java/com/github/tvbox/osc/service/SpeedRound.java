package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.player.MulticastEndpoint;
import com.github.tvbox.osc.player.PlaybackRoute;
import com.github.tvbox.osc.util.StreamUrl;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 由主线测速线程池执行。一次物理探测可供多个频道使用。 */
final class SpeedRound {
    private final SpeedPlan plan;
    private final Set<String> scheduled = new HashSet<>();
    final long generation;
    private final int hours;

    SpeedRound(boolean direct, String proxy, long generation, int hours) {
        plan = new SpeedPlan(direct, proxy);
        this.generation = generation;
        this.hours = hours;
    }

    static List<String> targets(String source, boolean direct, String proxy) {
        return targets(source, new SpeedPlan(direct, proxy));
    }

    List<String> targets(String source) { return targets(source, plan); }

    private static List<String> targets(String source, SpeedPlan plan) {
        String base = StreamUrl.transportUrl(source);
        if (MulticastEndpoint.parse(base) == null) {
            // SSM 和单播端口仍走主线数据源。仅代理模式须保留主线改写。
            if (com.github.tvbox.osc.util.MulticastUrl.isMulticast(base) && !plan.proxy.isEmpty()) {
                String group = com.github.tvbox.osc.util.MulticastUrl.groupAndPort(base);
                if (group != null && !group.startsWith(":"))
                    return Collections.singletonList(PlaybackRoute.probeAddress(source, plan.proxy + (base.regionMatches(true, 0, "rtp", 0, 3)
                            ? "/rtp/" : "/udp/") + group));
            }
            return Collections.singletonList(source);
        }
        List<String> routes = plan.routes(base);
        // 保留代理请求头。原生套接字不使用 HTTP 头。
        if (!routes.isEmpty()) {
            int last = routes.size() - 1;
            routes.set(last, PlaybackRoute.probeAddress(source, routes.get(last)));
        }
        return routes;
    }

    boolean schedule(String url) { return scheduled.add(StreamUrl.withoutMeta(url)); }

    boolean reusable(SpeedTestResult old, long now, boolean force) {
        return !force && old != null && !SpeedTestEngine.UNTESTABLE.equals(old.getFailureType())
                && !SpeedPlan.due(old, now, hours);
    }

    static String key(String network, String url) {
        return SpeedTestEngine.key(network, StreamUrl.withoutMeta(url));
    }

    static void record(SpeedTestResult result, SpeedTestResult previous, String network) {
        result.setMetricNetwork(network);
        int prior = previous == null ? 0 : previous.getFailureStreak();
        // 熔断或无法判断不代表真实失败，也不清除已有的失败历史。
        if (SpeedTestEngine.UNTESTABLE.equals(result.getFailureType())) result.setFailureStreak(prior);
        else result.setFailureStreak(result.isAvailable() ? 0 : Math.min(8, prior + 1));
    }
}
