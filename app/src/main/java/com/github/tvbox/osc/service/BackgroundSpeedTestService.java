package com.github.tvbox.osc.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.bean.SpeedTestResult;

import org.greenrobot.eventbus.EventBus;

import java.util.ArrayList;
import java.util.List;

import timber.log.Timber;

/**
 * 后台测速服务
 *
 * 以 Android 前台服务方式运行，在后台对直播源进行测速
 * 支持以下触发方式：
 * 1. 应用启动时自动触发
 * 2. 应用退出时触发
 * 3. 定时周期触发
 * 4. 手动触发
 * 
 * 通过 EventBus 广播测速进度和结果
 */
public class BackgroundSpeedTestService extends Service {

    private static final String CHANNEL_ID = "speed_test_channel";
    private static final String CHANNEL_NAME = "直播源测速";
    private static final int NOTIFICATION_ID = 10086;

    public static final String ACTION_START_TEST = "com.github.tvbox.osc.ACTION_START_SPEED_TEST";
    public static final String ACTION_STOP_TEST = "com.github.tvbox.osc.ACTION_STOP_SPEED_TEST";

    /**
     * 待测速频道列表的静态持有。
     * 避免通过 Intent 序列化大列表导致 TransactionTooLargeException（Binder 1MB 限制）。
     */
    private static volatile List<LiveChannel> pendingChannels;

    private SpeedTestEngine speedTestEngine;
    private NotificationManager notificationManager;

    /** 通知刷新最小间隔：系统对高频 notify 会限流丢弃，且每条重建 Notification 开销不小 */
    private static final long NOTIFY_INTERVAL_MS = 500;
    private volatile long lastNotifyTime = 0;
    /** 本服务是否正在驱动一轮测速（区分"自己发起的测速"与其它入口发起的测速） */
    private volatile boolean testing = false;

    // ============ 事件类 ============

    /** 测速进度事件 */
    public static class SpeedTestProgressEvent {
        public final int current;
        public final int total;
        public final String channelName;

        public SpeedTestProgressEvent(int current, int total, String channelName) {
            this.current = current;
            this.total = total;
            this.channelName = channelName;
        }
    }

    /** 测速完成事件 */
    public static class SpeedTestCompleteEvent {
        public final List<SpeedTestResult> results;
        public final long totalTime;
        public final boolean cancelled;

        public SpeedTestCompleteEvent(List<SpeedTestResult> results, long totalTime, boolean cancelled) {
            this.results = results;
            this.totalTime = totalTime;
            this.cancelled = cancelled;
        }
    }

    /** 测速错误事件 */
    public static class SpeedTestErrorEvent {
        public final String errorMsg;

        public SpeedTestErrorEvent(String errorMsg) {
            this.errorMsg = errorMsg;
        }
    }

    // ============ 生命周期 ============

    @Override
    public void onCreate() {
        super.onCreate();
        speedTestEngine = SpeedTestEngine.getInstance();
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        createNotificationChannel();
        Timber.d("后台测速服务已创建");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        String action = intent.getAction();

        if (ACTION_STOP_TEST.equals(action)) {
            if (testing) speedTestEngine.cancel();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_START_TEST.equals(action)) {
            // 通过 startForegroundService 启动时必须尽快调用 startForeground，否则系统会杀进程
            try {
                startForeground(NOTIFICATION_ID, createNotification("正在准备测速...", 0, 0));
            } catch (Exception e) {
                // Android 12+ 后台启动前台服务受限等情况：放弃本次测速，不让异常导致闪退
                Timber.e(e, "启动前台测速服务失败");
                pendingChannels = null;
                stopSelf();
                return START_NOT_STICKY;
            }

            // 从静态持有获取频道数据
            List<LiveChannel> channels = pendingChannels;
            pendingChannels = null;

            if (speedTestEngine.isRunning()) {
                // 已有测速在进行：重复点击时保持现状；若不是本服务发起的，只撤掉刚才的通知。
                // 注意不能走 stopSelf→onDestroy 的取消路径，否则会把正在进行的测速取消掉
                Timber.d("测速已在进行中，忽略重复启动");
                if (!testing) {
                    stopForeground(true);
                    stopSelf();
                }
                return START_NOT_STICKY;
            }

            if (channels == null || channels.isEmpty()) {
                Timber.w("没有频道数据，停止服务");
                stopSelf();
                return START_NOT_STICKY;
            }

            performSpeedTest(channels, intent.getBooleanExtra("force", false));
        }

        return START_NOT_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        // 只取消本服务发起的测速
        if (testing && speedTestEngine.isRunning()) {
            speedTestEngine.cancel();
        }
        Timber.d("后台测速服务已销毁");
    }

    // ============ 测速逻辑 ============

    private void performSpeedTest(List<LiveChannel> channels, boolean force) {
        testing = true;
        SpeedTestEngine.SpeedTestCallback callback = new SpeedTestEngine.SpeedTestCallback() {
            @Override
            public void onItemComplete(SpeedTestResult result, int current, int total) {}

            @Override
            public void onAllComplete(List<SpeedTestResult> results, long totalTime) {
                testing = false;
                if (!results.isEmpty()) com.github.tvbox.osc.api.ChannelManager.getInstance(
                        getApplicationContext()).reloadDiscovery();

                // 广播完成事件
                EventBus.getDefault().post(new SpeedTestCompleteEvent(results, totalTime, false));

                // 统计结果
                int available = 0;
                double avgSpeed = 0;
                for (SpeedTestResult r : results) {
                    if (r.isAvailable()) {
                        available++;
                        avgSpeed += r.getSpeed();
                    }
                }
                if (available > 0) avgSpeed /= available;

                Timber.i("后台测速完成: %d/%d 可用, 平均速度 %.1f KB/s, 耗时 %d ms",
                        available, results.size(), avgSpeed, totalTime);

                // 移除进行中通知，避免旧的取消按钮作用于下一轮。
                stopForeground(true);
                stopSelf();
            }

            @Override
            public void onError(String errorMsg) {
                testing = false;
                EventBus.getDefault().post(new SpeedTestErrorEvent(errorMsg));
                stopForeground(true);
                stopSelf();
            }

            @Override
            public void onProgress(int current, int total, String currentChannel) {
                long now = System.currentTimeMillis();
                if (now - lastNotifyTime < NOTIFY_INTERVAL_MS && current > 1 && current < total) return;
                EventBus.getDefault().post(new SpeedTestProgressEvent(current, total, currentChannel));
                lastNotifyTime = now;
                updateNotification("正在测速: " + currentChannel, current, total);
            }

            @Override
            public void onCancelled(int completed, int total) {
                testing = false;
                EventBus.getDefault().post(new SpeedTestCompleteEvent(new ArrayList<>(), 0, true));
                stopForeground(true);
                stopSelf();
            }
        };
        if (force) speedTestEngine.testChannels(channels, callback);
        else speedTestEngine.testChannelsIncremental(channels, callback);
    }

    // ============ 通知管理 ============

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("直播源后台测速通知");
            channel.setShowBadge(false);
            notificationManager.createNotificationChannel(channel);
        }
    }

    private Notification createNotification(String text, int current, int total) {
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("直播源测速")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_rotate)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .setAutoCancel(false);

        if (total > 0) {
            builder.setProgress(total, current, false);
        } else {
            builder.setProgress(0, 0, true);
        }

        // 添加取消按钮
        Intent stopIntent = new Intent(this, BackgroundSpeedTestService.class);
        stopIntent.setAction(ACTION_STOP_TEST);
        PendingIntent stopPendingIntent = PendingIntent.getService(
                this, 0, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", stopPendingIntent);

        return builder.build();
    }

    private void updateNotification(String text, int current, int total) {
        Notification notification = createNotification(text, current, total);
        notificationManager.notify(NOTIFICATION_ID, notification);
    }

    // ============ 静态工具方法 ============

    /**
     * 启动后台测速服务
     */
    public static void startSpeedTest(Context context, ArrayList<LiveChannel> channels) {
        startSpeedTest(context, channels, false);
    }

    public static void startSpeedTest(Context context, ArrayList<LiveChannel> channels, boolean force) {
        // 通过静态持有传递，避免 Intent 序列化大列表导致的崩溃
        pendingChannels = channels;

        Intent intent = new Intent(context, BackgroundSpeedTestService.class);
        intent.setAction(ACTION_START_TEST);
        intent.putExtra("force", force);

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Exception e) {
            // 后台启动受限（IllegalStateException / ForegroundServiceStartNotAllowedException）
            Timber.e(e, "启动测速服务失败");
            pendingChannels = null;
            EventBus.getDefault().post(new SpeedTestErrorEvent("无法启动后台测速服务"));
        }
    }

    /**
     * 停止后台测速服务
     */
    public static void stopSpeedTest(Context context) {
        Intent intent = new Intent(context, BackgroundSpeedTestService.class);
        intent.setAction(ACTION_STOP_TEST);
        try {
            context.startService(intent);
        } catch (Exception e) {
            // 应用在后台时 startService 会抛 IllegalStateException；直接取消引擎即可
            Timber.w(e, "停止测速服务失败，直接取消测速");
            SpeedTestEngine.getInstance().cancel();
        }
    }
}
