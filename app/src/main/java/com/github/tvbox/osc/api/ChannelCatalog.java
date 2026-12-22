package com.github.tvbox.osc.api;

import com.github.tvbox.osc.bean.ChannelGroup;
import com.github.tvbox.osc.bean.LiveChannel;

import com.github.tvbox.osc.player.MulticastEndpoint;
import java.util.Iterator;
import java.util.List;

/** 仅对新拉取的候选列表进行清理，不修改已发布的频道。 */
public final class ChannelCatalog {
    private ChannelCatalog() {}

    /** 全局顺序同时保留分组与频道位置。 */
    public static int prepare(List<ChannelGroup> groups) {
        int count = 0;
        for (Iterator<ChannelGroup> it = groups.iterator(); it.hasNext();) {
            ChannelGroup group = it.next();
            for (Iterator<LiveChannel> rows = group.getChannels().iterator(); rows.hasNext();) {
                LiveChannel channel = rows.next();
                if (channel == null || channel.getChannelName() == null
                        || channel.getChannelName().trim().isEmpty() || !hasSource(channel)) {
                    rows.remove();
                    continue;
                }
                channel.setSortWeight(++count);
            }
            if (group.getChannelCount() == 0) it.remove();
        }
        return count;
    }

    private static boolean hasSource(LiveChannel channel) {
        if (channel.getSourceUrls() == null) return false;
        for (String url : channel.getSourceUrls()) {
            if (isPlayable(url)) return true;
        }
        return false;
    }

    /** 与播放入口使用同一协议范围，拒绝空地址与只含协议头的条目。 */
    public static boolean isPlayable(String url) {
        if (url == null) return false;
        String value = url.trim();
        int end = value.indexOf("://");
        if (end <= 0 || end + 3 >= value.length()) return false;
        switch (value.substring(0, end).toLowerCase(java.util.Locale.ROOT)) {
            case "http": case "https": case "rtmpt": case "rtmp": case "rtsp":
            case "file": case "content":
                return true;
            case "udp": case "rtp": case "igmp":
                return MulticastEndpoint.parse(com.github.tvbox.osc.util.StreamUrl.transportUrl(value)) != null || com.github.tvbox.osc.util.MulticastUrl.playable(value);
            default: return false;
        }
    }

    public static boolean needsConfirmation(int previous, int next) {
        return next > 0 && 10L * next < 3L * previous;
    }
}
