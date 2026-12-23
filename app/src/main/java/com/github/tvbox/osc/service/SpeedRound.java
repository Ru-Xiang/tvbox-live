package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.player.MulticastEndpoint;
import com.github.tvbox.osc.player.PlaybackRoute;
import com.github.tvbox.osc.util.StreamUrl;
import java.util.Collections;
import java.util.ArrayList;
import java.util.ArrayDeque;
import com.github.tvbox.osc.bean.LiveChannel;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 由主线测速线程池执行。一次物理探测可供多个频道使用。 */
final class SpeedRound {
    final SiteSurvey survey = new SiteSurvey();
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

    interface Queue {
        void submit(LiveChannel channel, String logical, String url, int index);
    }

    static final class Stats {
        int logical, duplicates, candidates, queued;
        int sites, blocked, uncertain, filtered, capped;
    }

    /** 每轮每频道取一个逻辑源，空余名额自然流向仍有候选的频道。双传输不拆分。 */
    Stats plan(List<LiveChannel> channels, int budget, Queue queue) {
        return plan(channels, budget, false, queue);
    }

    Stats plan(List<LiveChannel> channels, int budget, boolean nativeBlocked, Queue queue) {
        Stats stats = new Stats();
        stats.sites = survey.size();
        stats.blocked = survey.blocked;
        stats.uncertain = survey.uncertain;
        ArrayDeque<Cursor> active = new ArrayDeque<>();
        for (LiveChannel ch : channels) {
            if (ch == null || ch.getSourceUrls() == null || ch.getSourceUrls().isEmpty()) continue;
            Cursor cursor = new Cursor(ch, stats, nativeBlocked);
            if (!cursor.lines.isEmpty()) active.add(cursor);
        }
        int remaining = budget <= 0 ? Integer.MAX_VALUE : Math.max(budget, active.size());
        while (!active.isEmpty()) {
            Cursor cursor = active.removeFirst();
            while (cursor.next < cursor.lines.size()) {
                Line line = cursor.lines.get(cursor.next++);
                boolean admitted = false;
                for (String url : line.routes) {
                    if (!schedule(url)) { stats.duplicates++; continue; }
                    stats.candidates++;
                    if (remaining <= 0) continue;
                    queue.submit(cursor.channel, line.source, url, line.index);
                    stats.queued++;
                    admitted = true;
                }
                if (admitted) { remaining--; break; }
            }
            if (cursor.next < cursor.lines.size()) active.addLast(cursor);
        }
        scheduled.clear();
        return stats;
    }

    private static final class Line implements Comparable<Line> {
        final int index;
        final String source;
        final List<String> routes = new ArrayList<>(2);
        int rank = Integer.MAX_VALUE;

        Line(int index, String source) {
            this.index = index;
            this.source = source;
        }

        @Override public int compareTo(Line other) {
            int byRank = Integer.compare(rank, other.rank);
            return byRank != 0 ? byRank : Integer.compare(index, other.index);
        }
    }

    /** 每频道只保留最优的 200 条，索引仍对应原始列表。 */
    private final class Cursor {
        final LiveChannel channel;
        final List<Line> lines;
        int next;

        Cursor(LiveChannel channel, Stats stats, boolean nativeBlocked) {
            this.channel = channel;
            java.util.PriorityQueue<Line> best = new java.util.PriorityQueue<>(8, Collections.reverseOrder());
            // 旧库、不同源的代理改写可能产生完全相同的物理路径。只索引堆内的候选。
            Set<List<String>> retained = new HashSet<>();
            int index = -1;
            for (String source : channel.getSourceUrls()) {
                index++;
                if (source == null || source.isEmpty()) continue;
                stats.logical++;
                Line line = new Line(index, source);
                for (String url : targets(source)) {
                    if (nativeBlocked && com.github.tvbox.osc.util.MulticastUrl.isMulticast(url)) continue;
                    int rank = survey.rank(url);
                    if (rank == SiteSurvey.FAILED) continue;
                    line.routes.add(StreamUrl.withoutMeta(url));
                    line.rank = Math.min(line.rank, rank);
                }
                if (line.routes.isEmpty()) {
                    stats.filtered++;
                    continue;
                }
                if (!retained.add(line.routes)) {
                    stats.duplicates += line.routes.size();
                    continue;
                }
                best.add(line);
                if (best.size() > LiveChannel.MAX_SOURCE_URLS) {
                    retained.remove(best.remove().routes);
                    stats.capped++;
                }
            }
            lines = new ArrayList<>(best);
            Collections.sort(lines);
        }
    }
}
