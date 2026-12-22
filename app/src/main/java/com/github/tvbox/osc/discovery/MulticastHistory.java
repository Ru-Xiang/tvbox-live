package com.github.tvbox.osc.discovery;

import android.content.Context;
import android.content.SharedPreferences;
import com.github.tvbox.osc.App;
import com.github.tvbox.osc.api.ChannelManager;
import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.player.MulticastEndpoint;
import com.google.gson.Gson;
import java.util.*;
import java.util.concurrent.*;

/** 只保留原生端点，不落盘代理凭据或签名查询参数。代理成功也需要单独验证原生。 */
public final class MulticastHistory {
    public static final String REGION = "iptv_region", ISP = "iptv_isp";
    static final String LOCAL = "local-multicast";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Gson JSON = new Gson();

    static String profile() {
        return NetworkDefaults.current().key();
    }

    private static SharedPreferences prefs() {
        return App.getInstance().getSharedPreferences("multicast_history", Context.MODE_PRIVATE);
    }

    static Candidate extract(String group, String name, String url) {
        url = com.github.tvbox.osc.util.StreamUrl.transportUrl(url);
        MulticastEndpoint ep = MulticastEndpoint.parse(url);
        if (ep == null) ep = MulticastEndpoint.fromRelay(url);
        if (ep == null || group == null || name == null) return null;
        return new Candidate(LOCAL, group, name, ep.nativeUrl());
    }

    public static void remember(LiveChannel channel, String url) {
        Candidate c = extract(channel.getGroupName(), channel.getChannelName(), url);
        if (c == null) return;
        NetworkProfile active = NetworkDefaults.current();
        if (!active.complete()) return;
        String key = active.key();
        c.seen = System.currentTimeMillis();
        IO.execute(() -> {
            List<Candidate> rows = read(key);
            for (Iterator<Candidate> it = rows.iterator(); it.hasNext();) {
                if (it.next().key().equals(c.key())) it.remove();
            }
            rows.add(0, c);
            prefs().edit().putString(key, JSON.toJson(rows.subList(0, Math.min(256, rows.size())))).apply();
        });
    }

    static List<Candidate> read(String key) {
        List<Candidate> rows = new ArrayList<>();
        try {
            long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30);
            for (Candidate c : JSON.fromJson(prefs().getString(key, "[]"), Candidate[].class)) {
                if (c != null && c.seen >= cutoff && MulticastEndpoint.parse(c.url) != null
                        && c.group != null && c.name != null) rows.add(c);
            }
        } catch (RuntimeException ignored) { }
        return rows;
    }

    /** 数据库快照可用于后台诊断，避免依赖播放页是否已经打开。 */
    static List<Candidate> known(ChannelManager manager, String profile) throws Exception {
        List<Candidate> rows = read(profile);
        for (LiveChannel channel : manager.catalogSnapshot()) {
            for (String url : channel.getSourceUrls()) {
                if (manager.isSourceBlacklisted(channel, url)) continue;
                Candidate c = extract(channel.getGroupName(), channel.getChannelName(), url);
                if (c != null) rows.add(c);
            }
        }
        for (Iterator<Candidate> it = rows.iterator(); it.hasNext();) {
            Candidate c = it.next();
            if (manager.isSourceBlacklisted(new LiveChannel(c.name, c.group), c.url)) it.remove();
        }
        return rows;
    }
}
