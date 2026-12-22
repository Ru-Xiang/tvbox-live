package com.github.tvbox.osc.discovery;

import android.content.Context;
import android.util.AtomicFile;
import androidx.work.*;
import com.github.tvbox.osc.App;
import com.github.tvbox.osc.api.ChannelManager;
import com.github.tvbox.osc.player.MulticastCircuit;
import com.google.gson.Gson;
import com.orhanobut.hawk.Hawk;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 独立的地区库任务不启动手工订阅、SAP 或全库测速。 */
public final class RegionalLibrary {
    public static final String JOB = "regional_library", ENABLED = "regional_enabled",
            INDEX = "regional_extra_index", AUTO = "regional_auto";
    private static final String TIMER = JOB + "_timer";
    private static final long DAY = TimeUnit.DAYS.toMillis(1);
    private static final Gson JSON = new Gson();
    private final NetworkProfile profile = NetworkDefaults.current();
    private final String extra = Hawk.get(INDEX, "");
    private final String id = UUID.nameUUIDFromBytes((profile.key() + "\n" + extra)
            .getBytes(StandardCharsets.UTF_8)).toString();
    private final String status = "regional_status_" + id;
    private final String next = "regional_next_" + id;

    public static boolean enabled() { return Hawk.get(ENABLED, true); }

    public static String status() {
        if (!enabled()) return "地区频道库已关闭";
        RegionalLibrary lib = new RegionalLibrary();
        if (!lib.profile.complete()) return "等待识别地区和运营商，也可手动填写";
        return lib.profile.region + lib.profile.isp + " · " + Hawk.get(lib.status, "尚未更新");
    }

    public static boolean validIndex(String value) {
        return value.isEmpty() || (value.length() <= 2048 && value.startsWith("https://") && Probe.http(value));
    }

    public static void save(boolean enabled, boolean auto, String extra) {
        if (!validIndex(extra)) throw new IllegalArgumentException("地区索引应为 HTTPS 地址");
        boolean changed = enabled != enabled() || !extra.equals(Hawk.get(INDEX, ""));
        if (!changed && auto == Hawk.get(AUTO, true)) return;
        Hawk.put(ENABLED, enabled);
        Hawk.put(AUTO, auto);
        Hawk.put(INDEX, extra);
        Context context = App.getInstance();
        WorkManager.getInstance(context).cancelUniqueWork(JOB);
        schedule(context);
        if (changed) ChannelManager.getInstance(context).reloadDiscovery();
        if (enabled && auto) request(false, true);
    }

    static void schedule(Context context) {
        WorkManager wm = WorkManager.getInstance(context);
        if (!enabled() || !Hawk.get(AUTO, true)) {
            wm.cancelUniqueWork(TIMER);
            return;
        }
        wm.enqueueUniquePeriodicWork(TIMER, ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(Tick.class, 24, TimeUnit.HOURS)
                        .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                        .build());
    }

    public static final class Tick extends Worker {
        public Tick(Context context, WorkerParameters params) { super(context, params); }
        @Override public Result doWork() {
            NetworkDefaults.awaitLookup();
            request(false, false);
            return Result.success();
        }
    }

    public static void request(boolean manual, boolean replace) {
        if (!enabled()) return;
        RegionalLibrary lib = new RegionalLibrary();
        OneTimeWorkRequest.Builder work = new OneTimeWorkRequest.Builder(DiscoveryWorker.class)
                .setInputData(new Data.Builder().putBoolean(JOB, true).putBoolean("manual", manual).build());
        if (!manual) {
            if (!Hawk.get(AUTO, true) || !lib.profile.complete() || lib.profile.preferHttp()
                    || lib.profile.link == NetworkProfile.Link.OFFLINE) return;
            long remaining = Hawk.get(lib.next, 0L) - System.currentTimeMillis();
            if (remaining > TimeUnit.MINUTES.toMillis(10) && remaining <= DAY) return;
            work.setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build());
        }
        WorkManager.getInstance(App.getInstance()).enqueueUniqueWork(JOB,
                replace ? ExistingWorkPolicy.REPLACE : ExistingWorkPolicy.KEEP, work.build());
    }

    private AtomicFile file() {
        return new AtomicFile(new File(App.getInstance().getNoBackupFilesDir(), "regional-" + id + ".json"));
    }

    static List<Candidate> visible() {
        if (!enabled()) return Collections.emptyList();
        return new RegionalLibrary().read(System.currentTimeMillis());
    }

    private List<Candidate> read(long now) {
        List<Candidate> result = new ArrayList<>();
        if (!profile.complete()) return result;
        synchronized (RegionalLibrary.class) {
            try (Reader reader = new InputStreamReader(file().openRead(), StandardCharsets.UTF_8)) {
                Candidate[] data = JSON.fromJson(reader, Candidate[].class);
                for (Candidate c : data) {
                    if (c != null && c.name != null && c.url != null && c.group != null
                            && RegionalCatalog.regional(c.origin) && profile.key().equals(c.profile)
                            && c.seen >= now - Candidate.TTL) result.add(c);
                }
            } catch (IOException | RuntimeException ignored) { }
        }
        return result;
    }

    private void store(Collection<Candidate> rows) throws IOException {
        synchronized (RegionalLibrary.class) {
            AtomicFile file = file();
            FileOutputStream out = file.startWrite();
            try {
                Writer writer = new OutputStreamWriter(out, StandardCharsets.UTF_8);
                JSON.toJson(rows, writer);
                writer.flush();
                file.finishWrite(out);
            } catch (Exception e) {
                file.failWrite(out);
                throw new IOException(e);
            }
        }
    }

    boolean update(DiscoveryWorker worker, Probe probe, Map<String, Candidate> pool,
                   long network, boolean manual) throws Exception {
        if (!enabled() || !profile.complete() || (!manual && (!Hawk.get(AUTO, true) || profile.preferHttp())))
            return true;
        long now = System.currentTimeMillis();
        List<Candidate> old = read(now);
        List<Candidate> fresh = new ArrayList<>();
        Set<String> urls = new LinkedHashSet<>();
        int errors = 0;
        if (!extra.isEmpty()) {
            try { urls.addAll(RegionalCatalog.custom(profile, probe.directory(extra, RegionalCatalog.LIVE))); }
            catch (IOException | RuntimeException e) { errors++; }
        }
        try {
            String index = probe.directory(RegionalCatalog.INDEX, RegionalCatalog.LIVE);
            if (!index.contains(RegionalCatalog.BASE + "m3u/")) errors++;
            else urls.addAll(RegionalCatalog.find(profile, index));
        } catch (IOException | RuntimeException e) { errors++; }
        for (String url : urls) {
            if (worker.isStopped() || network != MulticastCircuit.NETWORK.generation()) return false;
            try {
                List<Candidate> rows = RegionalCatalog.parse(profile, probe.directory(url, RegionalCatalog.LIVE), now);
                if (rows.isEmpty()) errors++;
                fresh.addAll(rows);
            } catch (IOException | RuntimeException e) { errors++; }
        }
        RegionalCatalog.reconcile(pool, old, fresh, errors > 0, profile.key(), now);
        int checked = worker.verify(Collections.emptyMap(), true, now, true);
        if (worker.isStopped() || network != MulticastCircuit.NETWORK.generation()
                || !enabled() || !profile.key().equals(MulticastHistory.profile()) || !extra.equals(Hawk.get(INDEX, "")))
            return false;
        int live = 0, groups = 0, liveOk = 0, groupsOk = 0;
        for (Candidate c : pool.values()) {
            boolean good = c.valid && c.tested >= now - Candidate.TTL;
            if (RegionalCatalog.LIVE.equals(c.origin)) { live++; if (good) liveOk++; }
            else { groups++; if (good) groupsOk++; }
        }
        store(pool.values());
        String report = (urls.isEmpty() ? (errors > 0 ? "索引不可用" : "无精确匹配") + "，" : "")
                + (fresh.isEmpty() && !pool.isEmpty() ? "复用缓存，" : "")
                + "可用/候选 HTTP " + liveOk + "/" + live + "，组播 " + groupsOk + "/" + groups
                + "，本轮验证 " + checked + (errors == 0 ? "" : "，载入异常 " + errors + " 次");
        Hawk.put(status, report);
        Hawk.put(next, now + (errors == 0 ? DAY : TimeUnit.HOURS.toMillis(1)));
        ChannelManager.getInstance(App.getInstance()).reloadDiscovery();
        return true;
    }
}
