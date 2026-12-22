package com.github.tvbox.osc.discovery;

import com.github.tvbox.osc.bean.ChannelGroup;
import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.player.MulticastEndpoint;
import com.github.tvbox.osc.util.ChannelNameMatcher;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 发现记录与原始频道库分开，失败记录保留供下次轮询。 */
public final class Candidate {
    static final long TTL = TimeUnit.DAYS.toMillis(7);
    static final int CAP = 4000;
    final String origin, group, name, url;
    String profile, serviceName;
    long seen, tested;
    boolean valid;

    Candidate(String origin, String group, String name, String url) {
        this.origin = origin;
        this.group = group;
        this.name = name;
        this.url = url;
    }

    String key() { return origin + "\n" + group + "\n" + name + "\n" + url; }

    boolean due(long now, boolean retry) {
        return tested == 0 || ((valid || retry) && (tested > now || now - tested >=
                (valid ? TimeUnit.HOURS.toMillis(24) : TimeUnit.MINUTES.toMillis(10))));
    }

    /** 每个来源轮流取得验证名额，已验证、首次验证、失败重试分别排队。 */
    static List<Candidate> queue(Collection<Candidate> pool, long now, boolean retry) {
        Map<String, Deque<Candidate>> buckets = new LinkedHashMap<>();
        List<Candidate> ordered = new ArrayList<>(pool);
        Collections.sort(ordered, (a, b) -> Long.compare(a.tested, b.tested));
        for (Candidate c : ordered) {
            if (!c.due(now, retry)) continue;
            String bucket = (c.tested == 0 ? "new" : c.valid ? "ok" : "retry") + c.origin;
            Deque<Candidate> items = buckets.get(bucket);
            if (items == null) {
                items = new ArrayDeque<>();
                buckets.put(bucket, items);
            }
            items.addLast(c);
        }
        ordered.clear();
        while (!buckets.isEmpty()) {
            Iterator<Deque<Candidate>> it = buckets.values().iterator();
            while (it.hasNext()) {
                Deque<Candidate> items = it.next();
                ordered.add(items.removeFirst());
                if (items.isEmpty()) it.remove();
            }
        }
        return ordered;
    }

    static String canonical(String url) {
        MulticastEndpoint ep = MulticastEndpoint.parse(url);
        return ep == null ? url : ep.nativeUrl();
    }

    private static String match(String name) {
        String k = ChannelNameMatcher.normalizeKey(name);
        return k == null || k.isEmpty() ? name : k;
    }

    /** 仅修改尚未发布的展示副本。同名跨组有歧义时，保留公告自己的分组。 */
    public static void merge(List<ChannelGroup> display, List<Candidate> pool, int limit,
                             Map<String, List<String>> blacklist, long now) {
        if (pool.isEmpty()) return;
        Map<String, ChannelGroup> groups = new LinkedHashMap<>();
        Map<String, LiveChannel> local = new HashMap<>(), unique = new HashMap<>();
        for (ChannelGroup g : display) {
            groups.put(g.getGroupName(), g);
            for (LiveChannel c : g.getChannels()) {
                String name = match(c.getChannelName());
                local.put(g.getGroupName() + "\n" + name, c);
                unique.put(name, unique.containsKey(name) ? null : c);
            }
        }
        for (Candidate item : pool) {
            if (!item.valid || item.seen < now - TTL || item.tested < now - TTL) continue;
            String displayName = item.serviceName != null && (item.name.equals("-")
                    || item.name.equalsIgnoreCase("unknown") || item.name.matches("[0-9.:]+")
                    || item.name.startsWith("未知频道")) ? item.serviceName : item.name;
            String name = match(displayName);
            String key = item.group + "\n" + name;
            LiveChannel c = local.get(key);
            if (c == null && (Sap.ORIGIN.equals(item.origin) || RegionalCatalog.regional(item.origin))) c = unique.get(name);
            boolean fresh = c == null;
            if (fresh) c = new LiveChannel(displayName, item.group);
            if (limit > 0 && c.getSourceCount() >= limit) continue;
            if (contains(blacklist.get(c.getKey()), item.url) || contains(c.getSourceUrls(), item.url)) continue;
            c.addSourceUrl(item.url);
            if (fresh) {
                ChannelGroup g = groups.get(item.group);
                if (g == null) {
                    g = new ChannelGroup(item.group);
                    g.setGroupIndex(display.size());
                    display.add(g);
                    groups.put(item.group, g);
                }
                g.getChannels().add(c);
                local.put(key, c);
            }
        }
    }

    private static boolean contains(List<String> urls, String value) {
        if (urls != null) for (String url : urls) if (value.equals(canonical(url))) return true;
        return false;
    }

    /** 同时保留暂时隐藏的订阅和发现频道，避免测速线程修改源库。 */
    public static ArrayList<LiveChannel> speedSnapshot(List<ChannelGroup> raw, List<Candidate> pool,
            Map<String, List<String>> blacklist, long now) {
        ArrayList<ChannelGroup> groups = new ArrayList<>();
        for (ChannelGroup source : new ArrayList<>(raw)) {
            ChannelGroup copy = new ChannelGroup(source.getGroupName());
            for (LiveChannel channel : source.snapshotChannels()) {
                LiveChannel row = channel.displayCopy();
                List<String> blocked = blacklist.get(row.getKey());
                if (blocked != null) for (String url : new ArrayList<>(row.getSourceUrls()))
                    if (contains(blocked, canonical(url))) row.removeSource(url);
                copy.addChannelRef(row);
            }
            groups.add(copy);
        }
        mergeForRanking(groups, pool, blacklist, now);
        ArrayList<LiveChannel> result = new ArrayList<>();
        for (ChannelGroup group : groups) result.addAll(group.getChannels());
        return result;
    }


    /** 仅在合并、排序并恢复置顶后才允许裁剪。 */
    public static void mergeForRanking(List<ChannelGroup> groups, List<Candidate> pool,
            Map<String, List<String>> blacklist, long now) {
        merge(groups, pool, 0, blacklist, now);
    }

}
