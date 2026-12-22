package com.github.tvbox.osc.discovery;

import android.content.*;
import android.net.*;
import android.os.*;
import androidx.work.*;
import com.github.tvbox.osc.api.ChannelManager;
import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.player.*;
import com.github.tvbox.osc.service.SpeedTestEngine;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;
import java.util.*;
import java.util.concurrent.TimeUnit;
import timber.log.Timber;

/** 仅验证当前频道、历史或已配置发现源中出现的组播地址。 */
public final class NetworkDiagnosis extends Worker {
    public static final String JOB = "iptv_diagnose", REPORT = "iptv_report";
    private static final MulticastCircuit CIRCUIT = MulticastCircuit.NETWORK;
    private final Probe probe = new Probe();
    private static volatile Snapshot verified;

    /** 切网复测只为当前网络追加已收到有效 TS 的线路，不覆盖定时发现写入的缓存。 */
    private static final class Snapshot {
        final long network;
        final String profile;
        final List<Candidate> rows;
        Snapshot(long network, String profile, List<Candidate> rows) {
            this.network = network;
            this.profile = profile;
            this.rows = rows;
        }
    }

    static void appendVerified(List<Candidate> rows, String profile) {
        Snapshot snapshot = verified;
        if (snapshot != null && snapshot.network == CIRCUIT.generation() && snapshot.profile.equals(profile))
            rows.addAll(snapshot.rows);
    }

    public NetworkDiagnosis(Context context, WorkerParameters params) { super(context, params); }

    public static void run(Context context, boolean automatic) {
        WorkManager.getInstance(context).enqueueUniqueWork(JOB, ExistingWorkPolicy.REPLACE,
                new OneTimeWorkRequest.Builder(NetworkDiagnosis.class)
                        .setInitialDelay(automatic ? 4 : 0, TimeUnit.SECONDS)
                        .setInputData(new Data.Builder().putBoolean("automatic", automatic).build()).build());
    }

    /** 进程级监听。忽略首次已连接通知，换网时清除旧的失败计数并合并短时间内的事件。 */
    public static void monitor(Context context) {
        NetworkDefaults.start();
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        if (Build.VERSION.SDK_INT >= 24) {
            cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                private Network current = cm.getActiveNetwork();
                @Override public void onAvailable(Network network) {
                    if (network.equals(current)) return;
                    current = network;
                    changed(context, true);
                }
                @Override public void onLost(Network network) {
                    if (!network.equals(current)) return;
                    current = null;
                    changed(context, false);
                }
            });
        } else {
            context.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent intent) {
                    if (isInitialStickyBroadcast()) return;
                    NetworkInfo info = cm.getActiveNetworkInfo();
                    changed(context, info != null && info.isConnected());
                }
            }, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
        }
    }

    private static void changed(Context context, boolean connected) {
        CIRCUIT.reset();
        SpeedTestEngine.getInstance().networkChanged();
        if (verified != null) {
            verified = null;
            ChannelManager.getInstance(context).reloadDiscovery();
        }
        Hawk.delete(REPORT);
        WorkManager.getInstance(context).cancelUniqueWork(JOB);
        NetworkDefaults.networkChanged(connected);
    }

    @Override public void onStopped() { probe.close(); }

    @Override public Result doWork() {
        NetworkDefaults.awaitLookup();
        long network = CIRCUIT.generation();
        String profile = MulticastHistory.profile();
        boolean automatic = getInputData().getBoolean("automatic", false);
        try {
            Context context = getApplicationContext();
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkInfo net = cm == null ? null : cm.getActiveNetworkInfo();
            StringBuilder text = new StringBuilder(NetworkDefaults.current().summary());
            if (cm != null && Build.VERSION.SDK_INT >= 23 && cm.getActiveNetwork() != null) {
                LinkProperties links = cm.getLinkProperties(cm.getActiveNetwork());
                if (links != null) for (LinkAddress addr : links.getLinkAddresses()) {
                    if (addr.getAddress() instanceof java.net.Inet4Address) {
                        text.append(" · ").append(addr.getAddress().getHostAddress());
                        break;
                    }
                }
            }
            boolean enabled = Hawk.get(HawkConfig.NATIVE_MULTICAST, true);
            String proxy = MulticastEndpoint.proxyBase(Hawk.get(HawkConfig.UDPXY_BASE, ""));
            Map<String, MulticastEndpoint> targets = new LinkedHashMap<>();
            Map<String, Candidate> owners = new HashMap<>();
            List<Candidate> recovered = new ArrayList<>();
            ChannelManager manager = ChannelManager.getInstance(context);
            List<Candidate> known = MulticastHistory.known(manager, profile);
            known.addAll(RegionalLibrary.visible());
            known.addAll(new Discovery().read());
            for (Candidate c : known) {
                MulticastEndpoint ep = MulticastEndpoint.parse(c.url);
                if (ep == null) ep = MulticastEndpoint.fromRelay(c.url);
                if (ep == null || targets.containsKey(ep.group)) continue;
                LiveChannel owner = new LiveChannel(c.name, c.group);
                if (manager.isSourceBlacklisted(owner, c.url) || manager.isSourceBlacklisted(owner, ep.nativeUrl())) continue;
                targets.put(ep.group, ep);
                owners.put(ep.group, c);
                if (targets.size() == 3) break;
            }
            if (targets.isEmpty()) text.append("\n暂无已知组播地址，请先导入频道或运行发现");
            for (MulticastEndpoint ep : targets.values()) {
                if (isStopped() || network != CIRCUIT.generation()) return Result.failure();
                text.append("\n").append(ep.group).append(":").append(ep.port).append("  ");
                boolean ok = enabled && probe.nativeCheck(ep);
                text.append(!enabled ? "原生已关闭" : ok ? "收到 TS" : "未确认有效 TS");
                if (isStopped() || network != CIRCUIT.generation()) return Result.failure();
                if (ok) {
                    SpeedTestEngine speed = SpeedTestEngine.getInstance();
                    SpeedTestResult metric = speed.getCachedResult(ep.nativeUrl());
                    if (metric != null && !metric.isAvailable()) speed.recoveredByDiscovery(metric);
                    ProgramInfo program = probe.program(ep.nativeUrl());
                    text.append(" ").append(program.description());
                    Candidate owner = owners.get(ep.group);
                    // 仅恢复本地频道/播放历史，外部目录始终由发现任务依据订阅配置合并。
                    if (MulticastHistory.LOCAL.equals(owner.origin)) {
                        Candidate item = new Candidate(owner.origin, owner.group, owner.name, ep.nativeUrl());
                        item.valid = true;
                        item.tested = item.seen = System.currentTimeMillis();
                        item.serviceName = program.name();
                        recovered.add(item);
                    }
                }
                if (!automatic && !proxy.isEmpty()) {
                    boolean relay = probe.check(ep.relay(proxy), proxy) == Probe.Outcome.DIRECT;
                    text.append(relay ? " · udpxy 可用" : " · udpxy 失败");
                }
                if (automatic && ok) break;
            }
            if (!targets.isEmpty() && enabled && net != null && net.getType() == ConnectivityManager.TYPE_WIFI)
                text.append(probe.hadWifiLock() ? "\n检测时已获取 Wi-Fi 组播锁" : "\n未确认 Wi-Fi 组播锁");
            if (!automatic && proxy.isEmpty()) text.append("\nudpxy 未配置");
            text.append(CIRCUIT.blocked(SystemClock.elapsedRealtime()) ? "\n原生暂时降级，优先转发或 HTTP" : "\n未熔断");
            if (!isStopped() && network == CIRCUIT.generation() && profile.equals(MulticastHistory.profile())) {
                Hawk.put(REPORT, text.toString());
                if (verified != null || !recovered.isEmpty()) {
                    verified = new Snapshot(network, profile, recovered);
                    manager.reloadDiscovery();
                }
            }
            return Result.success();
        } catch (Exception e) {
            if (!isStopped()) Timber.w("组播诊断失败 %s", e.getClass().getSimpleName());
            return Result.failure();
        } finally { probe.close(); }
    }
}
