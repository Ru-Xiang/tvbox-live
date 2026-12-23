package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.LiveChannel;
import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** 本轮独立的站点预检。只连接线路指定的服务端口，不下载流、不保存失败记录。 */
final class SiteSurvey {
    static final int FAILED = -1, UNKNOWN = -2;
    private static final int RETRY = 1000000;
    private final Map<String, Integer> ranks = new LinkedHashMap<>();
    int blocked, uncertain;

    interface Connector { int connect(String site, int timeoutMs); }
    interface Stop { boolean requested(); }
    interface Progress { void update(int done, int total); }

    // 系统解析可能忽略中断。跨轮共享有界线程池，避免取消/重测后残留线程无限累积。
    private static final ThreadPoolExecutor DNS = new ThreadPoolExecutor(12, 12, 15,
            TimeUnit.SECONDS, new ArrayBlockingQueue<>(12), r -> new Thread(r, "SpeedSiteDns"));
    static { DNS.allowCoreThreadTimeOut(true); }

    static int tcp(String site, int timeoutMs) {
        return tcp(site, timeoutMs, InetAddress::getAllByName);
    }

    interface Resolver { InetAddress[] resolve(String host) throws UnknownHostException; }

    static int tcp(String site, int timeoutMs, Resolver resolver) {
        try {
            URI uri = URI.create(site);
            if (uri.getHost() == null || uri.getPort() <= 0 || uri.getPort() > 65535) return UNKNOWN;
            FutureTask<InetAddress[]> lookup = new FutureTask<>(() -> resolver.resolve(uri.getHost()));
            DNS.execute(lookup);
            InetAddress[] addresses;
            try {
                addresses = lookup.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (ExecutionException e) {
                return e.getCause() instanceof UnknownHostException ? FAILED : UNKNOWN;
            } catch (TimeoutException e) {
                return UNKNOWN;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return UNKNOWN;
            } finally {
                if (lookup.cancel(true)) DNS.remove(lookup);
            }
            if (addresses.length == 0) return UNKNOWN;
            long start = System.nanoTime();
            for (int i = 0; i < addresses.length; i++) {
                if (Thread.currentThread().isInterrupted()) return UNKNOWN;
                long left = timeoutMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                if (left <= 0) return UNKNOWN;
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(addresses[i], uri.getPort()),
                            Math.max(1, (int) left / (addresses.length - i)));
                    return (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                } catch (ConnectException | NoRouteToHostException | SocketTimeoutException ignored) {
                    // 双栈域名不能只凭第一个 IP 失败判死。
                }
            }
            return FAILED;
        } catch (IOException | RuntimeException e) {
            return UNKNOWN;
        }
    }

    private static String key(String url) {
        String key = SpeedTestEngine.hostKeyOf(url);
        if (key == null) return null;
        return key.startsWith("http://") || key.startsWith("https://") || key.startsWith("rtsp://")
                || key.startsWith("rtmp://") || key.startsWith("rtmpt://") ? key : null;
    }

    int size() { return ranks.size(); }

    // 原生组播没有 TCP 耗时，不能用 0ms 挤掉已验证站点。同一逻辑线路内仍优先原生。
    // 没有站点预检结果时保留原生优先的默认顺序。
    int rank(String url) {
        String key = key(url);
        if (key == null && (url.regionMatches(true, 0, "udp://", 0, 6)
                || url.regionMatches(true, 0, "rtp://", 0, 6))) return ranks.isEmpty() ? 0 : Integer.MAX_VALUE - 1;
        Integer value = ranks.get(key);
        return value == null || value == UNKNOWN ? Integer.MAX_VALUE : value;
    }

    /** 先归集全库，再按并发窗口投递。控制线程独占 ranks，迟到的 DNS 回调不能改写结果。 */
    boolean run(List<LiveChannel> channels, SpeedRound round, ExecutorService pool, int window,
                Connector connector, Stop stop, Progress progress) {
        try {
            if (window <= 0) throw new IllegalArgumentException("window must be positive");
            for (LiveChannel channel : channels) {
                if (channel == null || channel.getSourceUrls() == null) continue;
                for (String source : channel.getSourceUrls()) {
                    if (stop.requested()) return false;
                    if (source == null || source.isEmpty()) continue;
                    for (String url : round.targets(source)) {
                        String site = key(url);
                        if (site != null) ranks.put(site, UNKNOWN);
                    }
                }
            }
            if (size() == 0) return !stop.requested();
            progress.update(0, size());
            CompletionService<Map.Entry<String,Integer>> results = new ExecutorCompletionService<>(pool);
            Iterator<String> sites = ranks.keySet().iterator();
            int done = 0, pending = 0;
            long lastProgress = System.nanoTime();
            while (done < size()) {
                if (stop.requested()) return false;
                while (pending < window && sites.hasNext()) {
                    if (stop.requested()) return false;
                    String site = sites.next();
                    results.submit(() -> {
                        if (stop.requested()) return new AbstractMap.SimpleImmutableEntry<>(site, UNKNOWN);
                        int value = connector.connect(site, 1500);
                        if (value == FAILED && !Thread.currentThread().isInterrupted() && !stop.requested()) {
                            value = connector.connect(site, 3000);
                            if (value >= 0) value += RETRY;
                        }
                        return new AbstractMap.SimpleImmutableEntry<>(site, value);
                    });
                    pending++;
                }
                Future<Map.Entry<String,Integer>> ready = results.poll(100, TimeUnit.MILLISECONDS);
                if (ready == null) continue;
                long last = System.nanoTime();
                try {
                    Map.Entry<String,Integer> reply = ready.get();
                    ranks.put(reply.getKey(), reply.getValue());
                } catch (ExecutionException ignored) { /* 保留 UNKNOWN */ }
                pending--;
                done++;
                if (stop.requested()) return false;
                if (done == size() || last - lastProgress >= TimeUnit.MILLISECONDS.toNanos(250)) {
                    progress.update(done, size());
                    lastProgress = last;
                }
            }
            for (int value : ranks.values()) {
                if (value == FAILED) blocked++;
                if (value == UNKNOWN) uncertain++;
            }
            return !stop.requested();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            pool.shutdownNow();
        }
    }
}
