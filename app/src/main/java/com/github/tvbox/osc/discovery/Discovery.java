package com.github.tvbox.osc.discovery;

import android.content.Context;
import android.util.AtomicFile;
import androidx.work.*;
import com.github.tvbox.osc.App;
import com.github.tvbox.osc.api.ChannelManager;
import com.google.gson.Gson;
import com.orhanobut.hawk.Hawk;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import timber.log.Timber;

/** 配置和独立候选缓存。周期触发与手动触发共用唯一工作。 */
public final class Discovery {
    public static final String FEEDS = "discovery_feeds", SAP = "discovery_sap",
            AUTO = "discovery_auto", RETRY = "discovery_retry", MERGE = "discovery_merge",
            STATUS = "discovery_status", JOB = "discover_live_sources";
    private static final String TIMER = JOB + "_daily";
    final Set<String> roots = new LinkedHashSet<>();
    final boolean sap = Hawk.get(SAP, true), retry = Hawk.get(RETRY, true);
    final String profile = MulticastHistory.profile();
    final String feeds = Hawk.get(FEEDS, "");

    Discovery() {
        for (String line : feeds.split("\\r?\\n")) {
            String url = line.trim();
            if (url.length() <= 2048 && Probe.http(url)) roots.add(url);
            if (roots.size() >= 16) break;
        }
    }

    public static void run(Context context) {
        WorkManager.getInstance(context).enqueueUniqueWork(JOB, ExistingWorkPolicy.KEEP,
                new OneTimeWorkRequest.Builder(DiscoveryWorker.class).build());
    }

    public static void schedule(Context context) {
        RegionalLibrary.schedule(context);
        WorkManager wm = WorkManager.getInstance(context);
        if (!Hawk.get(AUTO, false)) {
            wm.cancelUniqueWork(TIMER);
            return;
        }
        wm.enqueueUniquePeriodicWork(TIMER, ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(Daily.class, 24, TimeUnit.HOURS)
                        .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                        .build());
    }

    public static final class Daily extends Worker {
        public Daily(Context context, WorkerParameters parameters) { super(context, parameters); }
        @Override public Result doWork() {
            if (Hawk.get(AUTO, false)) run(getApplicationContext());
            return Result.success();
        }
    }

    public static synchronized void save(String feeds, boolean sap, boolean retry, boolean merge, boolean auto) {
        boolean changed = !feeds.equals(Hawk.get(FEEDS, "")) || sap != Hawk.get(SAP, true)
                || retry != Hawk.get(RETRY, true);
        boolean visibility = merge != Hawk.get(MERGE, true);
        boolean timer = auto != Hawk.get(AUTO, false);
        if (!changed && !visibility && !timer) return;
        Context context = App.getInstance();
        Hawk.put(FEEDS, feeds);
        Hawk.put(SAP, sap);
        Hawk.put(RETRY, retry);
        Hawk.put(MERGE, merge);
        Hawk.put(AUTO, auto);
        if (changed || (timer && !auto)) WorkManager.getInstance(context).cancelUniqueWork(JOB);
        if (changed || visibility) ChannelManager.getInstance(context).reloadDiscovery();
        if (timer || changed) schedule(context);
    }

    private static AtomicFile file() {
        return new AtomicFile(new File(App.getInstance().getNoBackupFilesDir(), "live-discovery.json"));
    }

    public static synchronized List<Candidate> visible() {
        if (!Hawk.get(MERGE, true)) return Collections.emptyList();
        Discovery config = new Discovery();
        List<Candidate> rows = config.read();
        rows.addAll(RegionalLibrary.visible());
        NetworkDiagnosis.appendVerified(rows, config.profile);
        return rows;
    }

    List<Candidate> read() {
        synchronized (Discovery.class) {
            List<Candidate> result = new ArrayList<>();
            long cutoff = System.currentTimeMillis() - Candidate.TTL;
            try (Reader reader = new InputStreamReader(file().openRead(), StandardCharsets.UTF_8)) {
                Candidate[] rows = new Gson().fromJson(reader, Candidate[].class);
                for (Candidate c : rows) {
                    if (c != null && c.name != null && c.group != null && c.url != null && c.seen >= cutoff
                            && (roots.contains(c.origin) || (profile.equals(c.profile)
                            && ((sap && Sap.ORIGIN.equals(c.origin)) || MulticastHistory.LOCAL.equals(c.origin)))))
                        result.add(c);
                    if (result.size() >= Candidate.CAP) break;
                }
            } catch (FileNotFoundException firstRun) {
                // 首次运行没有缓存。
            } catch (Exception e) {
                Timber.w("发现缓存读取失败");
            }
            return result;
        }
    }

    void write(Collection<Candidate> rows, String status) throws IOException {
        synchronized (Discovery.class) {
            if (!profile.equals(MulticastHistory.profile()) || !feeds.equals(Hawk.get(FEEDS, "")) || sap != Hawk.get(SAP, true)
                    || retry != Hawk.get(RETRY, true)) return;
            AtomicFile file = file();
            FileOutputStream out = file.startWrite();
            try {
                Writer writer = new OutputStreamWriter(out, StandardCharsets.UTF_8);
                new Gson().toJson(rows, writer);
                writer.flush();
                file.finishWrite(out);
            } catch (Exception e) {
                file.failWrite(out);
                throw new IOException(e);
            }
            Hawk.put(STATUS, status);
        }
        ChannelManager.getInstance(App.getInstance()).reloadDiscovery();
    }
}
