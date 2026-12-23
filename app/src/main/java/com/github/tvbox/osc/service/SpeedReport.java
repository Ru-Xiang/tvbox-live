package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.RunLog;
import com.orhanobut.hawk.Hawk;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** 与本次拉源绑定，界面和运行日志只输出计数，不写线路凭据。 */
public final class SpeedReport extends ArrayList<LiveChannel> {
    public static final String MODE = "speed_mode_142", LAST = "speed_report_142";
    public static final int FULL = 0, SMART = 1, INCREMENTAL = 2;
    public static final String[] MODES = {"全量", "智能", "增量"};
    public final String source;
    final AtomicInteger cached = new AtomicInteger(), skipped = new AtomicInteger(),
            verified = new AtomicInteger(), measured = new AtomicInteger(), valid = new AtomicInteger();

    public SpeedReport(String source) { this.source = source; }

    public static int mode() {
        int value = Hawk.get(MODE, Hawk.get(HawkConfig.SPEED_INCREMENTAL, true) ? INCREMENTAL : FULL);
        return value >= FULL && value <= INCREMENTAL ? value : FULL;
    }

    String summary(int mode, SpeedRound.Stats stats) {
        return source + "\n" + MODES[mode] + " · " + size() + " 频道 · " + stats.logical
                + " 条原始线路"
                + "\n站点 " + stats.sites + " · 两次不可达 " + stats.blocked + " · 未确认 " + stats.uncertain
                + " · 过滤线路 " + stats.filtered + " · 单频道超 200 省略 " + stats.capped
                + "\n重复 " + stats.duplicates + " · 独立地址 " + stats.candidates
                + " · 入队 " + stats.queued + " · 配额外 " + (stats.candidates - stats.queued)
                + "\n发起验证 " + verified.get() + " · 精测 " + measured.get()
                + " · 缓存复用 " + cached.get() + " · 同站跳过 " + skipped.get()
                + " · 可用 " + valid.get();
    }

    public void publish(String message) {
        try {
            Hawk.put(LAST, message);
            RunLog.i("测速诊断 " + message);
        } catch (RuntimeException ignored) { /* 诊断失败不影响测速。 */ }
    }
}
