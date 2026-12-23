package com.github.tvbox.osc.service;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.github.tvbox.osc.api.ChannelManager;
import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import timber.log.Timber;

/**
 * 定时测速 Worker
 * 
 * 通过 WorkManager 调度，在后台定期执行直播源测速任务
 * 支持网络状态约束，仅在有网络连接时执行
 */
public class SpeedTestWorker extends Worker {

    public SpeedTestWorker(@NonNull Context context, @NonNull WorkerParameters workerParams) {
        super(context, workerParams);
    }

    @NonNull
    @Override
    public Result doWork() {
        Timber.i("定时测速 Worker 开始执行");

        try {
            // 检查是否启用测速
            boolean enabled = Hawk.get(HawkConfig.SPEED_TEST_ENABLED, true);
            if (!enabled) {
                Timber.d("测速已禁用，跳过");
                return Result.success();
            }

            // 已有测速在进行（用户手动 / 前台服务发起）：本次定时测速直接跳过。
            // 引擎"重新测速"会顶替正在进行的一轮，若 Worker 照常启动，会把用户的测速取消掉
            if (SpeedTestEngine.getInstance().isRunning()) {
                Timber.i("已有测速在进行，跳过本次定时测速");
                return Result.success();
            }

            // 获取频道管理器
            ChannelManager channelManager = ChannelManager.getInstance(getApplicationContext());

            // 同步执行：先重新拉取全量源（自定义源 + 远程订阅源），再对全部线路测速
            CountDownLatch latch = new CountDownLatch(1);
            AtomicBoolean success = new AtomicBoolean(false);
            // 记下本 Worker 发起的测速回调：超时取消时只取消自己这一轮
            final AtomicReference<SpeedTestEngine.SpeedTestCallback> myCallback = new AtomicReference<>();
            // 最近一次测速推进（有线路测完/进度回调）的时间，用于判断长轮次是否仍在推进
            final AtomicLong lastProgressAt = new AtomicLong(System.currentTimeMillis());

            // reloadForSpeedTest 会联网重新拉取并合并/过滤，回调返回待测的全量频道
            channelManager.reloadForSpeedTest(channels -> {
                if (channels == null || channels.isEmpty()) {
                    Timber.d("重新拉取后无频道数据，跳过测速");
                    latch.countDown();
                    return;
                }
                // 拉源可能耗时数十秒，期间用户可能已手动开始测速：同样不去顶替它
                if (SpeedTestEngine.getInstance().isRunning()) {
                    Timber.i("拉源期间已有其它测速开始，跳过本次定时测速");
                    success.set(true);
                    latch.countDown();
                    return;
                }
                SpeedTestEngine.SpeedTestCallback callback =
                        new SpeedTestEngine.SpeedTestCallback() {
                            @Override
                            public void onItemComplete(SpeedTestResult result, int current, int total) {
                                // 后台运行，不需要 UI 更新；只记录推进时间
                                lastProgressAt.set(System.currentTimeMillis());
                            }

                            @Override
                            public void onAllComplete(List<SpeedTestResult> results, long totalTime) {
                                int available = 0;
                                for (SpeedTestResult r : results) {
                                    if (r.isAvailable()) available++;
                                }
                                Timber.i("定时测速完成: %d/%d 可用, 耗时 %d ms",
                                        available, results.size(), totalTime);
                                // 测速完成后：生成最佳线路本地播放列表并持久化
                                try {
                                    channelManager.persistAfterSpeedTest();
                                } catch (Exception e) {
                                    Timber.w(e, "定时测速后持久化本地播放列表失败");
                                }
                                success.set(true);
                                latch.countDown();
                            }

                            @Override
                            public void onError(String errorMsg) {
                                Timber.e("定时测速失败: %s", errorMsg);
                                latch.countDown();
                            }

                            @Override
                            public void onSiteProgress(int current, int total) {
                                lastProgressAt.set(System.currentTimeMillis());
                            }

                            @Override
                            public void onProgress(int current, int total, String currentChannel) {
                                // 后台运行，不需要 UI 更新；只记录推进时间
                                lastProgressAt.set(System.currentTimeMillis());
                            }

                            @Override
                            public void onCancelled(int completed, int total) {
                                Timber.w("定时测速被取消: %d/%d", completed, total);
                                latch.countDown();
                            }
                        };
                myCallback.set(callback);
                SpeedTestEngine.getInstance().testChannels(channels, callback);
            });

            // 基础等待 30 分钟；播放期间测速会限并发让带宽，整轮耗时变长，
            // 只要仍在推进（最近 2 分钟内有站点或线路测完）就继续等，最多 90 分钟
            long start = System.currentTimeMillis();
            long baseDeadline = start + TimeUnit.MINUTES.toMillis(30);
            long hardDeadline = start + TimeUnit.MINUTES.toMillis(90);
            boolean finished = false;
            while (true) {
                if (latch.await(30, TimeUnit.SECONDS)) {
                    finished = true;
                    break;
                }
                long now = System.currentTimeMillis();
                if (now >= hardDeadline) break;
                if (now >= baseDeadline
                        && now - lastProgressAt.get() > TimeUnit.MINUTES.toMillis(2)) break;
            }

            if (!finished) {
                Timber.w("定时测速超时");
                // 只取消本 Worker 发起的一轮：若期间用户手动发起了新测速，不能把它一并取消
                SpeedTestEngine.getInstance().cancel(myCallback.get());
                return Result.retry();
            }

            return success.get() ? Result.success() : Result.retry();

        } catch (Exception e) {
            Timber.e(e, "定时测速 Worker 异常");
            return Result.failure();
        }
    }
}
