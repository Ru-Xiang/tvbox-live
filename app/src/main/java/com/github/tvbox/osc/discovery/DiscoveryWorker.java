package com.github.tvbox.osc.discovery;

import android.content.Context;
import androidx.work.*;
import com.github.tvbox.osc.api.ChannelManager;
import com.github.tvbox.osc.api.LiveSourceParser;
import com.github.tvbox.osc.bean.*;
import com.github.tvbox.osc.player.MulticastEndpoint;
import com.github.tvbox.osc.player.MulticastCircuit;
import com.github.tvbox.osc.player.ProgramInfo;
import com.github.tvbox.osc.service.SpeedTestEngine;
import com.orhanobut.hawk.Hawk;
import java.util.*;
import java.util.concurrent.*;
import timber.log.Timber;

/** 每次只展开一级订阅目录，HTTP 最多并行 5 路，组播串行。 */
public final class DiscoveryWorker extends Worker {
    private final Probe probe = new Probe();
    private final ExecutorService web = Executors.newFixedThreadPool(5);
    private final ExecutorService multicast = Executors.newSingleThreadExecutor();
    private final Map<String, Candidate> pool = new LinkedHashMap<>();
    private final Map<String, Integer> counts = new HashMap<>();
    private int quota, failures, groupChecks, httpChecks;
    private long deadline, network;
    private String profile;

    public DiscoveryWorker(Context context, WorkerParameters params) { super(context, params); }

    @Override public void onStopped() { close(); }

    private void close() {
        probe.close();
        web.shutdownNow();
        multicast.shutdownNow();
    }

    @Override public Result doWork() {
        try {
            if (isStopped()) return Result.failure();
            NetworkDefaults.awaitLookup();
            if (isStopped()) return Result.failure();
            network = MulticastCircuit.NETWORK.generation();
            if (getInputData().getBoolean(RegionalLibrary.JOB, false)) {
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(150);
                boolean done = new RegionalLibrary().update(this, probe, pool, network,
                        getInputData().getBoolean("manual", false));
                return done ? Result.success() : Result.failure();
            }
            Discovery config = new Discovery();
            long now = System.currentTimeMillis();
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(150);
            profile = config.profile;
            quota = Candidate.CAP / (1 + config.roots.size() + (config.sap ? 1 : 0));
            for (Candidate c : config.read()) offer(c, c.seen);
            ChannelManager manager = ChannelManager.getInstance(getApplicationContext());
            for (Candidate c : MulticastHistory.known(manager, profile)) offer(c, now);
            List<Candidate> announcements = new ArrayList<>();
            Future<?> listener = config.sap && !NetworkDefaults.preferHttp() ? multicast.submit(() -> {
                probe.listen(announcements);
                return null;
            }) : null;
            List<String[]> children = load(config.roots, now);
            for (String[] child : children) {
                if (isStopped() || remaining() < 90000) break;
                read(child[0], child[1], now, null);
            }
            if (listener != null) {
                try {
                    listener.get();
                    for (Candidate c : announcements) offer(c, now);
                } catch (ExecutionException e) { failures++; }
            }
            if (isStopped()) return Result.failure();
            Map<String, SpeedTestResult> history = config.retry
                    ? ChannelManager.getInstance(getApplicationContext()).failedSources() : Collections.emptyMap();
            int checked = verify(history, config.retry, now, false);
            if (isStopped()) return Result.failure();
            if (network != MulticastCircuit.NETWORK.generation()) {
                Hawk.put(Discovery.STATUS, "网络已变化，保留上次结果，请重新发现");
                return Result.failure();
            }
            int valid = 0;
            for (Candidate c : pool.values()) if (c.valid) valid++;
            config.write(pool.values(), "候选 " + pool.size() + " 条，可用 " + valid + " 条，本次检测 " + checked
                    + " 条，目录或公告接收失败 " + failures + " 次");
            return Result.success();
        } catch (Exception e) {
            if (!isStopped() && !getInputData().getBoolean(RegionalLibrary.JOB, false)) {
                Hawk.put(Discovery.STATUS, "发现失败，请检查配置和网络");
                Timber.w("自动发现异常 %s", e.getClass().getSimpleName());
            }
            return Result.failure();
        } finally {
            close();
        }
    }

    private long remaining() { return TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()); }

    private List<String[]> load(Set<String> roots, long now) {
        List<String[]> children = new ArrayList<>();
        for (String root : roots) {
            if (isStopped() || remaining() < 90000) break;
            read(root, root, now, children);
        }
        return children;
    }

    private void read(String url, String root, long now, List<String[]> children) {
        try {
            String body = probe.directory(url, root);
            if (body.contains("#EXT-X-")) { failures++; return; }
            if (children != null && !body.contains("#EXTINF")) {
                boolean directory = false;
                for (String line : body.split("\\r?\\n")) {
                    String link = line.trim();
                    if (link.length() > 2048 || !Probe.http(link)) continue;
                    directory = true;
                    if (!root.equals(link) && children.size() < 32) children.add(new String[]{link, root});
                }
                if (directory) return;
            }
            List<ChannelGroup> groups = new LiveSourceParser().autoParse(body);
            if (groups.isEmpty()) failures++;
            for (ChannelGroup group : groups) for (LiveChannel c : group.getChannels()) {
                if (c.getChannelName().length() > 128 || group.getGroupName().length() > 128) continue;
                for (String address : c.getSourceUrls()) {
                    if (address.length() <= 2048 && (Probe.http(address) || MulticastEndpoint.parse(address) != null)) {
                        offer(new Candidate(root, group.getGroupName(), c.getChannelName(), address), now);
                        MulticastEndpoint ep = MulticastEndpoint.fromRelay(address);
                        if (ep != null) offer(new Candidate(root, group.getGroupName(), c.getChannelName(), ep.nativeUrl()), now);
                    }
                }
            }
        } catch (Exception e) { failures++; }
    }

    private void offer(Candidate item, long now) {
        if (MulticastHistory.LOCAL.equals(item.origin) || Sap.ORIGIN.equals(item.origin)) item.profile = profile;
        String key = item.key();
        Candidate existing = pool.get(key);
        if (existing != null) existing.seen = now;
        else if (pool.size() < Candidate.CAP) {
            Integer count = counts.get(item.origin);
            if (count != null && count >= quota) return;
            counts.put(item.origin, count == null ? 1 : count + 1);
            item.seen = now;
            pool.put(key, item);
        }
    }

    int verify(Map<String, SpeedTestResult> history, boolean retry, long now, boolean regional) throws Exception {
        List<Candidate> queue = regional ? RegionalCatalog.queue(pool.values()) : Candidate.queue(pool.values(), now, retry);
        Map<String, Future<Probe.Outcome>> checks = new LinkedHashMap<>();
        List<String> failed = new ArrayList<>(history.keySet());
        Collections.shuffle(failed);
        for (String url : failed) {
            if (checks.size() >= 12) break;
            if (now - history.get(url).getMeasuredTime() < TimeUnit.MINUTES.toMillis(10)) continue;
            submit(checks, url, url);
        }
        for (Candidate c : queue) submit(checks, c.url, c.origin);
        Map<String, Boolean> results = new HashMap<>();
        int count = 0;
        for (Map.Entry<String, Future<Probe.Outcome>> entry : checks.entrySet()) {
            if (isStopped() || network != MulticastCircuit.NETWORK.generation()) break;
            Future<Probe.Outcome> check = entry.getValue();
            Probe.Outcome ok;
            try { ok = check.get(Math.max(1, remaining()), TimeUnit.MILLISECONDS); }
            catch (TimeoutException | ExecutionException e) { continue; }
            if (ok == null || ok == Probe.Outcome.SKIPPED) continue;
            count++;
            String url = entry.getKey();
            if (ok == Probe.Outcome.DIRECT && history.containsKey(url) && network == MulticastCircuit.NETWORK.generation())
                SpeedTestEngine.getInstance().recoveredByDiscovery(history.get(url));
            results.put(url, ok != Probe.Outcome.FAILED);
        }
        for (Candidate c : pool.values()) {
            Boolean ok = results.get(c.url);
            if (ok == null) continue;
            ProgramInfo info = probe.program(c.url);
            if (info != null && info.name() != null) c.serviceName = info.name();
            c.tested = now;
            c.valid = ok;
        }
        return count;
    }

    private void submit(Map<String, Future<Probe.Outcome>> checks, String url, String root) {
        if (checks.containsKey(url) || checks.size() >= 180) return;
        boolean group = MulticastEndpoint.parse(url) != null;
        if (group) {
            if (groupChecks >= 60 || NetworkDefaults.preferHttp()) return;
            groupChecks++;
        } else {
            if (httpChecks >= 120 || !Probe.http(url)) return;
            httpChecks++;
        }
        checks.put(url, (group ? multicast : web).submit(() -> {
            if (isStopped() || network != MulticastCircuit.NETWORK.generation() || remaining() < 10000) return null;
            return probe.check(url, root);
        }));
    }
}
