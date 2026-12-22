package com.github.tvbox.osc.discovery;

import android.content.Context;
import android.net.wifi.WifiManager;
import com.github.tvbox.osc.App;
import com.github.tvbox.osc.service.NetworkTaskScheduler;
import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.util.StreamQualityScorer;
import com.github.tvbox.osc.player.*;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import okhttp3.*;

/** 每轮独立取消域，不影响正在播放的套接字。 */
public final class Probe implements Closeable {
    private final MulticastScope scope = new MulticastScope();
    private final OkHttpClient client = new OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS)
            .followRedirects(false).retryOnConnectionFailure(false).build();
    private final OkHttpClient remote = client.newBuilder().proxy(java.net.Proxy.NO_PROXY).dns(host -> {
        List<InetAddress> addresses = Dns.SYSTEM.lookup(host);
        for (InetAddress ip : addresses) requirePublic(ip);
        return addresses;
    }).build();

    private static void requirePublic(InetAddress ip) throws UnknownHostException {
        if (ip.isLoopbackAddress() || ip.isLinkLocalAddress() || ip.isSiteLocalAddress()
                || ip.isMulticastAddress() || ip.isAnyLocalAddress()
                || (ip instanceof Inet6Address && (ip.getAddress()[0] & 254) == 252))
            throw new UnknownHostException();
    }

    private final boolean nativeEnabled;
    private final String proxy;

    Probe() {
        this(Hawk.get(HawkConfig.NATIVE_MULTICAST, true), Hawk.get(HawkConfig.UDPXY_BASE, ""));
    }

    public Probe(boolean nativeEnabled, String proxy) {
        this.nativeEnabled = nativeEnabled;
        this.proxy = MulticastEndpoint.proxyBase(proxy);
    }

    static boolean http(String url) {
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) return false;
        HttpUrl parsed = HttpUrl.parse(url);
        return parsed != null && parsed.username().isEmpty() && parsed.password().isEmpty();
    }

    private final NetworkTaskScheduler scheduler = NetworkTaskScheduler.SHARED;

    /** 明确配置的服务器可位于内网，派生地址跨主机时只允许公网解析。 */
    private StreamProbeEngine.Sample fetch(String url, String origin, int cap, boolean prefix,
                                          long deadline, MulticastScope attempt) throws IOException {
        long start = System.nanoTime();
        if (!http(url)) throw new IOException();
        HttpUrl target = HttpUrl.get(url);
        HttpUrl trusted = http(origin) ? HttpUrl.get(origin) : null;
        for (int hop = 0; hop <= 3; hop++) {
            if (attempt.isClosed()) throw new InterruptedIOException();
            if (System.nanoTime() >= deadline) throw new SocketTimeoutException();
            boolean same = trusted != null && trusted.host().equals(target.host()) && trusted.port() == target.port();
            // OkHttp 对 IP 字面量会跳过 Dns.lookup，重定向后的每一跳也要校验。
            if (!same && (target.host().contains(":") || target.host().matches("[0-9.]+"))) {
                requirePublic(InetAddress.getByName(target.host()));
            }
            Request.Builder request = new Request.Builder().url(target)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 10) ExoPlayerLib/2.19.1");
            if (prefix) request.header("Range", "bytes=0-" + (cap - 1));
            Call call = (same ? client : remote).newCall(request.build());
            MulticastScope.Resource cancel = call::cancel;
            call.timeout().timeout(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            attempt.register(cancel);
            try (Response r = call.execute()) {
                if (r.isRedirect()) {
                    String location = r.header("Location");
                    target = location == null ? null : target.resolve(location);
                    if (target == null || !http(target.toString())) throw new IOException();
                    continue;
                }
                if (!r.isSuccessful() || r.body() == null) throw new IOException("HTTP " + r.code());
                long first = System.nanoTime() - start;
                InputStream in = r.body().byteStream();
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int nextCheck = 564;
                while (bytes.size() < cap) {
                    int n = in.read(chunk, 0, Math.min(chunk.length, cap - bytes.size()));
                    if (n < 0) break;
                    bytes.write(chunk, 0, n);
                    if (prefix && bytes.size() >= nextCheck) {
                        byte[] sample = bytes.toByteArray();
                        // 播放列表需要完整 URI，不能在分段的 URL 中间停止读取。
                        if (sample[0] != '#' && (StreamProbeEngine.payload(sample) || bytes.size() >= 65536)
                                && (cap <= 65536 || System.nanoTime() - start >= 1_000_000_000L)) break;
                        nextCheck = bytes.size() * 2;
                    }
                }
                if (!prefix && bytes.size() == cap && in.read() != -1) throw new IOException();
                return new StreamProbeEngine.Sample(target, bytes.toByteArray(), first, System.nanoTime() - start);
            } finally {
                attempt.unregister(cancel);
            }
        }
        throw new IOException();
    }

    String directory(String url, String root) throws IOException {
        return scheduler.execute(false, scope, attempt -> new String(fetch(url, root, 2 * 1024 * 1024, false,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(5), attempt).data, StandardCharsets.UTF_8).replace("\ufeff", ""));
    }

    static boolean media(byte[] data) {
        return StreamProbeEngine.payload(data) || StreamProbeEngine.playlist(data);
    }

    enum Outcome { DIRECT, RELAY, FAILED, SKIPPED }
    private final Map<String, ProgramInfo> programs = new java.util.concurrent.ConcurrentHashMap<>();
    ProgramInfo program(String url) { return programs.get(url); }

    private boolean lockHeld;
    boolean hadWifiLock() { return lockHeld; }

    /** 显式网络诊断可绕过熔断，普通发现和测速在获取组播配额后再次判断。 */
    boolean nativeCheck(MulticastEndpoint ep) {
        try {
            return scheduler.execute(true, scope, attempt -> {
                SpeedTestResult r = new SpeedTestResult(ep.nativeUrl(), "");
                receive(ep, attempt, r, true);
                return r.getSpeed() > 0;
            });
        } catch (IOException | RuntimeException ignored) { return false; }
    }

    private void receive(MulticastEndpoint ep, MulticastScope attempt, SpeedTestResult result,
                         boolean detailed) throws IOException {
        long start = System.nanoTime();
        try (MulticastDataSource.Session s = new MulticastDataSource.Session(App.getInstance(), ep, attempt)) {
            lockHeld |= s.hasWifiLock();
            ProgramInfo info = new ProgramInfo();
            s.receiver.receive(TransportStreamReceiver.FIRST_PACKET_MS);
            s.receiver.sample(info);
            long first = System.nanoTime();
            result.setLatency(Math.max(1, (first - start) / 1000000));
            long bytes = 0;
            long duration = detailed ? 1200 : 250;
            long end = first + TimeUnit.MILLISECONDS.toNanos(duration);
            long[] windows = new long[detailed ? 4 : 1];
            while (!attempt.isClosed()) {
                long left = end - System.nanoTime();
                if (left <= 0) break;
                try {
                    int n = s.receiver.receive((int) Math.max(1, left / 1000000));
                    int index = (int) Math.min(windows.length - 1,
                            (System.nanoTime() - first) * windows.length / (end - first));
                    windows[index] += n;
                    bytes += n;
                }
                catch (SocketTimeoutException done) { break; }
                s.receiver.sample(info);
            }
            if (bytes == 0) throw new SocketTimeoutException();
            double seconds = Math.max(duration / 1000.0, (System.nanoTime() - first) / 1e9);
            result.setSpeed(bytes / 1024.0 / seconds);
            StreamQualityScorer.Rates rates = new StreamQualityScorer.Rates();
            for (long size : windows) rates.add(size);
            rates.finish(result);
            programs.put(ep.nativeUrl(), info);
        }
    }

    /** 测试实际传输地址；不在原生失败记录上覆盖代理成功。 */
    public SpeedTestResult measure(String url, String origin, String name, int budgetMs,
                                   boolean detailed, int minSpeed, int maxLatency) throws IOException {
        MulticastEndpoint ep = MulticastEndpoint.parse(url);
        return scheduler.execute(ep != null, scope, attempt -> {
            if (ep != null && (!nativeEnabled || MulticastCircuit.NETWORK.blocked(android.os.SystemClock.elapsedRealtime())))
                return null;
            SpeedTestResult r = new SpeedTestResult(url, name);
            r.setDetailed(detailed);
            try {
                if (ep != null) receive(ep, attempt, r, detailed);
                else {
                    long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
                    StreamProbeEngine.measure(url, r, detailed, (link, cap) ->
                            fetch(link, origin, cap, true, end, attempt));
                }
                if (r.getSpeed() <= 0 || (detailed && r.getSpeed() < minSpeed)) r.setFailureType("LOW_SPEED");
                else r.setAvailable(true);
            } catch (IOException | RuntimeException e) {
                String message = e.getMessage();
                r.setFailureType(e instanceof InterruptedIOException ? "TIMEOUT"
                        : e instanceof UnknownHostException ? "DNS"
                        : message != null && message.startsWith("HTTP ") ? "HTTP_ERROR" : "INVALID_MEDIA");
                r.setErrorMsg(r.getFailureType());
            }
            r.setStatus(r.isAvailable() ? 2 : 3);
            r.setTestTime(System.currentTimeMillis());
            StreamQualityScorer.score(r, maxLatency);
            return r;
        });
    }

    Outcome check(String url, String origin) {
        MulticastEndpoint ep = MulticastEndpoint.parse(url);
        boolean skipped = false;
        if (ep != null) {
            try {
                SpeedTestResult nativeResult = measure(ep.nativeUrl(), origin, "", 5000, true, 0, 0);
                skipped = nativeResult == null;
                if (!skipped && nativeResult.isAvailable()) return Outcome.DIRECT;
            } catch (IOException cancelled) {
                return Outcome.SKIPPED;
            }
            if (proxy.isEmpty()) return skipped ? Outcome.SKIPPED : Outcome.FAILED;
            url = ep.relay(proxy);
            origin = proxy;
        }
        try {
            boolean valid = checkStream(url, origin);
            if (!valid) return skipped ? Outcome.SKIPPED : Outcome.FAILED;
            return ep == null ? Outcome.DIRECT : Outcome.RELAY;
        } catch (IOException | RuntimeException ignored) {
            return skipped ? Outcome.SKIPPED : Outcome.FAILED;
        }
    }

    boolean checkStream(String url, String origin) throws IOException {
        return measure(url, origin, "", 5000, false, 0, 0).isAvailable();
    }

    void listen(List<Candidate> results) throws IOException {
        results.addAll(scheduler.execute(true, scope, attempt -> {
            List<Candidate> rows = new ArrayList<>();
            receiveAnnouncements(rows, attempt);
            return rows;
        }));
    }

    private void receiveAnnouncements(List<Candidate> results, MulticastScope attempt) throws IOException {
        WifiManager wifi = (WifiManager) App.getInstance().getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        WifiManager.MulticastLock lock = wifi == null ? null : wifi.createMulticastLock("TVBoxLive:SAP");
        try (MulticastSocket socket = new MulticastSocket(null)) {
            MulticastScope.Resource resource = socket::close;
            attempt.register(resource);
            try {
                if (lock != null) lock.acquire();
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(9875));
                socket.joinGroup(InetAddress.getByName("224.2.127.254"));
                socket.setSoTimeout(300);
                byte[] data = new byte[16385];
                DatagramPacket packet = new DatagramPacket(data, data.length);
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                for (int i = 0; i < 512 && System.nanoTime() < end; i++) {
                    packet.setLength(data.length);
                    try { socket.receive(packet); } catch (SocketTimeoutException timeout) { continue; }
                    if (packet.getLength() >= data.length) continue;
                    Candidate candidate = Sap.parse(data, packet.getLength());
                    if (candidate != null) results.add(candidate);
                }
            } finally {
                attempt.unregister(resource);
            }
        } finally {
            if (lock != null && lock.isHeld()) lock.release();
        }
    }

    @Override public void close() {
        scope.close();
        client.dispatcher().cancelAll();
        client.connectionPool().evictAll();
    }
}
