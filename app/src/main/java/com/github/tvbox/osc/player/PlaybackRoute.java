package com.github.tvbox.osc.player;

import com.github.tvbox.osc.api.ChannelCatalog;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** source 用于频道操作，url 用于连接。动态代理线路不写入频道或改变上限。 */
public final class PlaybackRoute {
    private static final Pattern RELAY = Pattern.compile(
            "^https?://[^/?#]+(?:/[^?#]*)?/(?:udp|rtp)/(?:[0-9.]+@)?(?:22[4-9]|23[0-9])(?:[.][0-9]{1,3}){3}:[0-9]+(?:[/?#].*)?$",
            Pattern.CASE_INSENSITIVE);

    public interface Cooling { boolean contains(String url); }
    public interface Quality { int priority(String url); }
    public enum Mode { HEALTHY, FALLBACK, RETRY }
    private static final int SWITCH_MARGIN = 8;

    public final String source;
    public final String url;
    public final String label;

    private PlaybackRoute(String source, String url, String label) {
        this.source = source;
        this.url = url;
        this.label = label;
    }

    /** 前台恢复只校验原连接，避免按协议优先级重新选中已失败的原生组播。 */
    public boolean canResume(boolean nativeEnabled, String proxy, boolean blocked) {
        MulticastEndpoint endpoint = endpointOf(source);
        if (endpoint == null) return ChannelCatalog.isPlayable(source) && source.equals(url);
        if (url.equals(endpoint.nativeUrl())) return nativeEnabled && !blocked;
        return !proxy.isEmpty() && url.equals(endpoint.relay(proxy));
    }

    /** 同优先级保持原有排序。手选或置顶优先，失败后仍依次尝试三种传输方式。 */
    public static PlaybackRoute choose(List<String> urls, String preferred, boolean manual,
                                       boolean nativeEnabled, String proxy, Set<String> attempted,
                                       Cooling cooling) {
        return choose(urls, preferred, manual, nativeEnabled, proxy, attempted, cooling, false);
    }

    public static PlaybackRoute choose(List<String> urls, String preferred, boolean manual,
                                       boolean nativeEnabled, String proxy, Set<String> attempted,
                                       Cooling cooling, boolean blocked) {
        return choose(urls, preferred, manual, nativeEnabled, proxy, attempted, cooling, blocked, false);
    }

    public static PlaybackRoute choose(List<String> urls, String preferred, boolean manual,
                                       boolean nativeEnabled, String proxy, Set<String> attempted,
                                       Cooling cooling, boolean blocked, boolean preferHttp) {
        return choose(urls, preferred, manual, nativeEnabled, proxy, attempted, cooling, blocked, preferHttp, url -> 0);
    }

    /** 仅在协议、用户偏好、熔断状态和冷却等级相同时比较播放质量。 */
    public static PlaybackRoute choose(List<String> urls, String preferred, boolean manual,
                                       boolean nativeEnabled, String proxy, Set<String> attempted,
                                       Cooling cooling, boolean blocked, boolean preferHttp, Quality quality) {
        return choose(urls, preferred, manual, nativeEnabled, proxy, attempted, cooling,
                blocked, preferHttp, quality, null);
    }

    public static PlaybackRoute choose(List<String> urls, String preferred, boolean manual,
                                       boolean nativeEnabled, String proxy, Set<String> attempted,
                                       Cooling cooling, boolean blocked, boolean preferHttp, Quality quality,
                                       String lastStable) {
        return choose(urls, preferred, manual, nativeEnabled, proxy, attempted, cooling, blocked,
                preferHttp, quality, lastStable, Mode.FALLBACK);
    }

    /** 主动自愈只考虑健康线路。整轮重试由质量回调排除不可恢复的地址。 */
    public static PlaybackRoute choose(List<String> urls, String preferred, boolean manual,
                                       boolean nativeEnabled, String proxy, Set<String> attempted,
                                       Cooling cooling, boolean blocked, boolean preferHttp, Quality quality,
                                       String lastStable, Mode policy) {
        if (urls == null) return null;
        PlaybackRoute incumbent = null;
        int incumbentRank = Integer.MAX_VALUE, incumbentScore = 0;
        PlaybackRoute best = null;
        int bestQuality = Integer.MIN_VALUE;
        int bestRank = Integer.MAX_VALUE;
        for (String source : urls) {
            if (!ChannelCatalog.isPlayable(source)) continue;
            MulticastEndpoint endpoint = endpointOf(source);
            boolean explicitRelay = endpoint == null && isRelay(source);
            boolean preferredSource = source.equals(preferred);
            for (int mode = 0; mode < 3; mode++) {
                String url;
                String label;
                if (mode == 0 && endpoint != null && nativeEnabled) {
                    // 接收器按报文识别 RTP。两个协议名指向同一组和端口时只需入组一次。
                    String alias = (endpoint.rtp ? "udp://" : "rtp://") + endpoint.group + ":" + endpoint.port;
                    if (attempted.contains(alias)) continue;
                    url = endpoint.nativeUrl();
                    label = endpoint.rtp ? "原生 RTP" : "原生 UDP";
                } else if (mode == 1 && endpoint != null && !proxy.isEmpty()) {
                    url = endpoint.relay(proxy);
                    label = "udpxy";
                } else if (mode == 1 && explicitRelay) {
                    url = source;
                    label = "udpxy";
                } else if (mode == 2 && endpoint == null && !explicitRelay) {
                    url = source;
                    label = source.startsWith("http") ? "HTTP" : "直连";
                } else continue;
                if (attempted.contains(url)) continue;
                boolean priority = preferredSource && (mode != 1 || explicitRelay || !nativeEnabled);
                int rank = priority ? -1 : (preferHttp ? 2 - mode : mode);
                if (blocked && mode == 0 && !(manual && priority)) continue;
                String probe = probeAddress(source, url);
                if (policy == Mode.RETRY) {
                    rank = 0;
                } else if (!(manual && priority) && (cooling.contains(url) || (!probe.equals(url) && cooling.contains(probe))
                        || (mode == 0 && !source.equals(url) && cooling.contains(source)))) {
                    if (policy == Mode.HEALTHY) continue;
                    rank += 10;
                }
                if (rank > bestRank) continue;
                int score = quality.priority(policy == Mode.RETRY ? url : probe);
                if (policy == Mode.RETRY && score == Integer.MIN_VALUE) continue;
                if (url.equals(lastStable) && rank < incumbentRank) {
                    incumbentRank = rank;
                    incumbentScore = score;
                    incumbent = new PlaybackRoute(source, url, label);
                }
                if (rank < bestRank || score > bestQuality) {
                    bestQuality = score;
                    bestRank = rank;
                    best = new PlaybackRoute(source, url, label);
                }
            }
        }
        if (incumbent != null && incumbentRank == bestRank && bestQuality - incumbentScore < SWITCH_MARGIN)
            return incumbent;
        return best;
    }

    /** 限制线路数时为组播和 HTTP 各留一席，其他线路仍按订阅顺序选取。 */
    public static List<String> limit(List<String> urls, int max) {
        if (max <= 0 || urls.size() <= max) return urls;
        String multicast = null;
        String relay = null;
        String http = null;
        for (String url : urls) {
            if (url == null) continue;
            if (multicast == null && endpointOf(url) != null) multicast = url;
            if (isRelay(url)) {
                if (relay == null) relay = url;
            } else if (http == null && (url.startsWith("http://") || url.startsWith("https://"))) {
                http = url;
            }
        }
        List<String> selected = new ArrayList<>(max);
        if (multicast != null) selected.add(multicast);
        if (selected.size() < max && relay != null) selected.add(relay);
        if (selected.size() < max && http != null) selected.add(http);
        for (String url : urls) {
            if (selected.size() == max) break;
            if (!selected.contains(url)) selected.add(url);
        }
        return selected;
    }
    private static boolean isRelay(String source) {
        return RELAY.matcher(com.github.tvbox.osc.util.StreamUrl.transportUrl(source)).matches();
    }

    private static MulticastEndpoint endpointOf(String source) {
        return MulticastEndpoint.parse(com.github.tvbox.osc.util.StreamUrl.transportUrl(source));
    }

    /** 列表、删除与测速收尾只比较原订阅地址。 */
    public static String logical(PlaybackRoute route, String playing) {
        return route != null && route.url.equals(playing) ? route.source : playing;
    }

    public static Quality priority(boolean retry, boolean byQuality, PlaybackAttempts attempts, Quality scores) {
        if (retry) return attempts::retryPriority;
        // 纯速度模式沿用测速排好的顺序，同一传输层级内不再按评分覆盖。
        return byQuality ? scores : url -> 0;
    }

    public boolean canRetryStable(PlaybackFailure reason) {
        return endpointOf(source) == null && (reason == PlaybackFailure.NETWORK
                || reason == PlaybackFailure.TEMPORARY || reason == PlaybackFailure.HTTP_TEMPORARY);
    }

    public static boolean blacklisted(boolean enabled, boolean audio, boolean marked) {
        return enabled && !audio && marked;
    }

    /** 判断实际在播线路是否仍属于本频道，不能将动态生成的代理地址与订阅串直接比较。 */
    public static boolean retained(PlaybackRoute route, String playing, List<String> subscription, List<String> display) {
        String logical = logical(route, playing);
        return logical != null && (subscription != null && subscription.contains(logical)
                || display != null && display.contains(logical));
    }


    /** 动态代理沿用订阅的请求头，重试和频道操作仍分别使用实际 URL 与逻辑 URL。 */
    public static String probeAddress(String source, String url) {
        if (source == null || url == null || source.equals(url) || !url.startsWith("http")) return url;
        int suffix = source.indexOf('|');
        return suffix < 0 ? url : url + source.substring(suffix);
    }

}
