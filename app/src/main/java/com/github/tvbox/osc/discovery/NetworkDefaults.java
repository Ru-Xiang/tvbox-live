package com.github.tvbox.osc.discovery;

import android.content.Context;
import android.net.*;
import android.os.*;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import com.github.tvbox.osc.App;
import com.github.tvbox.osc.api.ChannelManager;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import okhttp3.*;
import static com.github.tvbox.osc.discovery.NetworkProfile.Link;

/** 进程启动、默认网络改变或用户主动刷新时查询，手动配置与识别结果独立保存。 */
public final class NetworkDefaults {
    private static final String AUTO = "iptv_auto_network";
    private static final MutableLiveData<String> status = new MutableLiveData<>();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final OkHttpClient client = new OkHttpClient.Builder()
            .callTimeout(4, TimeUnit.SECONDS).followRedirects(false).retryOnConnectionFailure(false).build();
    private static volatile NetworkProfile current = new NetworkProfile(Link.OFFLINE, true, "", "");
    private static Call pending;
    private static boolean diagnoseAfterLookup;
    private static boolean initialized;
    private static boolean profileChanged;

    public static LiveData<String> status() { return status; }
    public static String metricKey() { return current.metricKey; }
    public static NetworkProfile current() { return current; }
    public static boolean offline() { return current.link == Link.OFFLINE; }
    public static boolean preferHttp() { return current.preferHttp(); }

    public static boolean automatic() {
        return Hawk.get(AUTO, NetworkProfile.autoByDefault(Hawk.get(MulticastHistory.REGION, ""),
                Hawk.get(MulticastHistory.ISP, "")));
    }

    private static Link detect(Context context) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return Link.OTHER;
        if (Build.VERSION.SDK_INT >= 23) {
            Network net = cm.getActiveNetwork();
            if (net == null) return Link.OFFLINE;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            if (caps != null) {
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return Link.VPN;
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return Link.ETHERNET;
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return Link.WIFI;
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return Link.CELLULAR;
            }
        }
        NetworkInfo info = cm.getActiveNetworkInfo();
        if (info == null || !info.isConnected()) return Link.OFFLINE;
        switch (info.getType()) {
            case ConnectivityManager.TYPE_ETHERNET: return Link.ETHERNET;
            case ConnectivityManager.TYPE_WIFI: return Link.WIFI;
            case ConnectivityManager.TYPE_VPN: return Link.VPN;
            case ConnectivityManager.TYPE_MOBILE: return Link.CELLULAR;
            default: return Link.OTHER;
        }
    }

    public static synchronized void configure(boolean auto, String region, String isp) {
        region = NetworkProfile.clean(region);
        isp = NetworkProfile.clean(isp);
        boolean changed = auto != current.automatic || (!auto &&
                (!region.equals(current.region) || !isp.equals(current.isp)));
        Hawk.put(AUTO, auto);
        if (!auto) {
            Hawk.put(MulticastHistory.REGION, region);
            Hawk.put(MulticastHistory.ISP, isp);
        }
        if (changed) {
            profileChanged = true;
            refresh(false, false);
        }
    }

    static void start() { refresh(false, false); }

    static void networkChanged(boolean connected) { refresh(true, connected); }

    public static void retry() { refresh(false, false); }

    private static synchronized void refresh(boolean changed, boolean connected) {
        if (pending != null) pending.cancel();
        pending = null;
        if (changed) diagnoseAfterLookup = connected;
        Link link = changed && !connected ? Link.OFFLINE : detect(App.getInstance());
        if (!automatic()) {
            publish(new NetworkProfile(link, false, Hawk.get(MulticastHistory.REGION, ""),
                    Hawk.get(MulticastHistory.ISP, "")), "");
            finish();
            return;
        }
        boolean reuse = !changed && current.automatic && link == current.link && link != Link.OFFLINE;
        publish(reuse ? current : new NetworkProfile(link, true, "", ""),
                link == Link.OFFLINE ? "" : " · 识别中");
        if (link == Link.OFFLINE) { finish(); return; }
        // 每轮使用独立连接池，避免复用已切走的 Wi-Fi 上建立的长连接。
        Call request = client.newBuilder().connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS))
                .build().newCall(new Request.Builder().url("https://ip9.com.cn/get").build());
        pending = request;
        main.postDelayed(() -> {
            if (request.isCanceled()) return;
            request.enqueue(new Callback() {
                @Override public void onFailure(Call call, IOException e) { complete(call, null); }
                @Override public void onResponse(Call call, Response response) {
                    NetworkProfile result = null;
                    try (Response r = response) {
                        if (r.isSuccessful() && r.body() != null && !r.body().source().request(8193))
                            result = NetworkProfile.parse(r.body().string(), link);
                    } catch (IOException | RuntimeException ignored) { }
                    complete(call, result);
                }
            });
        }, changed ? 1000 : 0);
    }

    /** 只供后台 Worker 调用，避免首次启动时使用尚未识别的地区提交结果。 */
    public static synchronized void awaitLookup() {
        long end = SystemClock.elapsedRealtime() + 6000;
        while (pending != null) {
            long left = end - SystemClock.elapsedRealtime();
            if (left <= 0) break;
            try { NetworkDefaults.class.wait(left); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
    }

    private static synchronized void complete(Call request, NetworkProfile result) {
        if (pending != request || request.isCanceled()) return;
        pending = null;
        publish(result == null ? current : result, result == null ? " · 查询失败，可手动设置" : "");
        finish();
    }

    private static void finish() {
        NetworkDefaults.class.notifyAll();
        RegionalLibrary.request(false, diagnoseAfterLookup || profileChanged);
        profileChanged = false;
        if (diagnoseAfterLookup && !current.preferHttp() && current.link != Link.OFFLINE
                && Hawk.get(HawkConfig.NATIVE_MULTICAST, true)) NetworkDiagnosis.run(App.getInstance(), true);
        diagnoseAfterLookup = false;
    }

    private static void publish(NetworkProfile next, String note) {
        NetworkProfile old = current;
        current = next;
        status.postValue(next.summary() + note);
        if (!initialized) {
            initialized = true;
            return;
        }
        if (!old.metricKey.equals(next.metricKey) || old.automatic != next.automatic) {
            // 物理连接变化由 NetworkDiagnosis 处理。地区识别只更新统计分区。
            com.github.tvbox.osc.service.SpeedTestEngine.getInstance().profileResolved(old.metricKey, next.metricKey);
            Hawk.delete(NetworkDiagnosis.REPORT);
            ChannelManager.getInstance(App.getInstance()).reloadDiscovery();
        }
    }
}
