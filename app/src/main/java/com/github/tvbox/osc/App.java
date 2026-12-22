package com.github.tvbox.osc;

import android.app.Application;
import android.content.Context;
import android.os.Looper;

import androidx.multidex.MultiDex;
import androidx.work.WorkManager;

import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;
import com.orhanobut.hawk.NoEncryption;

import timber.log.Timber;

/**
 * TVBoxOS-Live 应用入口
 * 
 * 初始化全局组件：
 * 1. Hawk 配置存储
 * 2. Timber 日志
 */
public class App extends Application {

    private static App instance;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        // MultiDex 必须在 attachBaseContext 中安装才能生效
        MultiDex.install(this);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;

        // 安装全局兜底：拦截所有未捕获异常，避免任何角落的 bug 导致整个 App 闪退
        installGlobalCrashHandler();

        try {
            // 初始化日志
            Timber.plant(new Timber.DebugTree());
        } catch (Exception e) {
            // 日志系统失败不应影响启动
        }

        initHawk();

        try {
            // 测速改为手动或"周期性打开时提示"，取消任何已注册的后台周期任务
            cancelPeriodicSpeedTest();
            if (Hawk.isBuilt()) com.github.tvbox.osc.discovery.Discovery.schedule(this);
        } catch (Exception e) {
            Timber.w(e, "取消周期测速任务失败");
        }

        try {
            if (Hawk.isBuilt()) com.github.tvbox.osc.discovery.NetworkDiagnosis.monitor(this);
        } catch (RuntimeException e) {
            Timber.w(e, "无法监听网络变化，仍可手动诊断");
        }

        Timber.i("TVBoxOS-Live 应用启动");
    }

    /**
     * 安装全局未捕获异常处理器。
     * 主线程崩溃通常无救（Looper 已死），但 Toast + 记录后交给默认处理器至少能保留日志；
     * 子线程未捕获异常在这里被吞掉后仅记录，避免连锁杀 App。
     */
    private void installGlobalCrashHandler() {
        final Thread.UncaughtExceptionHandler defaultHandler =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                Timber.e(throwable, "全局未捕获异常 @thread=%s", thread.getName());
            } catch (Throwable ignore) {}
            // 主线程崩溃仍交给系统默认处理，避免僵尸进程；
            // 子线程崩溃仅记录，不再传递，防止连锁杀 App
            if (thread == Looper.getMainLooper().getThread() && defaultHandler != null) {
                defaultHandler.uncaughtException(thread, throwable);
            }
        });
    }

    /**
     * 初始化 Hawk。Hawk 未构建成功时，之后每一次 Hawk.get/put 都会抛 IllegalStateException，
     * 等于整个 App 必然闪退；因此默认加密方式失败（如 Conceal 的 native 库在部分盒子上加载失败）
     * 时降级为不加密存储。降级后读不出的旧加密数据会按默认值处理。
     */
    private void initHawk() {
        try {
            Hawk.init(this).build();
        } catch (Throwable e) {
            Timber.w(e, "Hawk 初始化失败，改用不加密存储重试");
            try {
                Hawk.init(this).setEncryption(new NoEncryption()).build();
            } catch (Throwable e2) {
                Timber.e(e2, "Hawk 降级初始化仍失败");
            }
        }
        if (!Hawk.isBuilt()) return;
        try {
            initDefaultConfig();
        } catch (Exception e) {
            Timber.w(e, "写入默认配置失败");
        }
    }

    public static App getInstance() {
        return instance;
    }

    /**
     * 设置默认配置值
     */
    private void initDefaultConfig() {
        // IPTV 源默认值
        putDefault(HawkConfig.IPTV_API_URL, HawkConfig.DEFAULT_IPTV_API_URL);
        putDefault(HawkConfig.IPTV_SOURCE_FORMAT, "txt");
        putDefault(HawkConfig.IPTV_IP_VERSION, "all");
        putDefault(HawkConfig.IPTV_AUTO_UPDATE, true);
        putDefault(HawkConfig.IPTV_UPDATE_INTERVAL, HawkConfig.DEFAULT_UPDATE_INTERVAL);
        putDefault(HawkConfig.IPTV_ENABLE_EPG, true);
        putDefault(HawkConfig.IPTV_EPG_URL, HawkConfig.DEFAULT_IPTV_EPG_URL);
        putDefault(HawkConfig.IPTV_TEMPLATE_ENABLED, false);
        putDefault(HawkConfig.IPTV_TEMPLATE_URL, "");
        putDefault(HawkConfig.IPTV_URLS_LIMIT, HawkConfig.DEFAULT_URLS_LIMIT);
        putDefault(HawkConfig.IPTV_SUBSCRIBE_LIST_URL, HawkConfig.DEFAULT_SUBSCRIBE_LIST_URL);
        putDefault(HawkConfig.IPTV_ALIAS_URL, HawkConfig.DEFAULT_ALIAS_URL);

        // 测速默认值
        putDefault(HawkConfig.SPEED_TEST_ENABLED, true);
        putDefault(HawkConfig.SPEED_TEST_MODE, HawkConfig.SPEED_MODE_MANUAL); // 默认仅手动
        putDefault(HawkConfig.SPEED_TEST_INTERVAL, HawkConfig.DEFAULT_SPEED_TEST_INTERVAL);
        putDefault(HawkConfig.SPEED_TEST_REMIND, true);
        putDefault(HawkConfig.SPEED_TEST_BACKGROUND, true);
        putDefault(HawkConfig.SPEED_TEST_TIMEOUT, HawkConfig.DEFAULT_SPEED_TEST_TIMEOUT);
        putDefault(HawkConfig.SPEED_TEST_CONCURRENCY, HawkConfig.DEFAULT_SPEED_TEST_CONCURRENCY);
        putDefault(HawkConfig.SPEED_SORT_SOURCES, true);
        putDefault(HawkConfig.SPEED_MIN_THRESHOLD, HawkConfig.DEFAULT_SPEED_MIN_THRESHOLD);
        putDefault(HawkConfig.SPEED_FILTER_UNAVAILABLE, true);

        // 播放器默认值
        putDefault(HawkConfig.LIVE_PLAYER_TYPE, 2); // ExoPlayer
        putDefault(HawkConfig.LIVE_PLAYER_SCALE, 0); // 自适应
        putDefault(HawkConfig.LIVE_SHOW_CHANNEL_INFO, true);
        putDefault(HawkConfig.LIVE_CHANNEL_INFO_DURATION, 5);
        putDefault(HawkConfig.LIVE_SHOW_SPEED_INFO, true);
        putDefault(HawkConfig.LIVE_CHANNEL_SWITCH_MODE, 0);
    }

    /**
     * 仅在未设置时写入默认值
     */
    private <T> void putDefault(String key, T value) {
        if (!Hawk.contains(key)) {
            Hawk.put(key, value);
        }
    }

    /**
     * 取消后台定时测速任务
     * 新策略下测速仅由用户手动触发，或在打开应用时根据周期弹窗提示，
     * 不再在后台静默执行。
     */
    private void cancelPeriodicSpeedTest() {
        try {
            WorkManager.getInstance(this).cancelUniqueWork("periodic_speed_test");
        } catch (Exception e) {
            Timber.w(e, "取消定时测速任务失败");
        }
    }
}
