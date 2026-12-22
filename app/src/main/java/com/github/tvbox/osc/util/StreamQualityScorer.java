package com.github.tvbox.osc.util;

import com.github.tvbox.osc.bean.SpeedTestResult;

/** 仅计算探测分。播放反馈独立保存，避免排序时反复混入历史。 */
public final class StreamQualityScorer {
    private StreamQualityScorer() {}

    /** 流式计算变异系数，分片或等时长窗口只占用常数空间。 */
    public static final class Rates {
        private int count;
        private double mean, m2;

        public void add(double rate) {
            if (rate < 0 || Double.isInfinite(rate) || Double.isNaN(rate)) return;
            double delta = rate - mean;
            mean += delta / ++count;
            m2 += delta * (rate - mean);
        }

        public void finish(SpeedTestResult result) {
            if (count > 1 && mean > 0) result.setVariation(Math.sqrt(Math.max(0, m2 / count)) / mean);
        }
    }

    public static int score(SpeedTestResult r) {
        return score(r, HawkConfig.DEFAULT_SPEED_TEST_MAX_LATENCY);
    }

    /** 传输能力 45%，稳定性 25%，响应 20%，清晰度 10%。缺少元数据时使用中性分。 */
    public static int score(SpeedTestResult r, int latencyLimit) {
        if (r == null) return 0;
        double speed = r.getSpeed();
        int points = 0;
        if (r.isAvailable() && speed > 0 && !Double.isInfinite(speed)) {
            boolean hls = r.getSamples() > 0;
            double ratio = hls && r.getBandwidth() > 0 ? speed * 8192.0 / r.getBandwidth() : -1;
            // 组播的实收码率并非链路容量，直播直流达到常见码率后收益递减。
            double capacity = ratio > 0 ? Math.min(1, ratio / 1.5) : Math.min(1, Math.sqrt(speed / 1000.0));
            Double variation = r.getVariation();
            double stability = variation == null || Double.isNaN(variation) ? 0.65
                    : 1 - Math.min(1, Math.max(0, variation));
            double response = r.getLatency() <= 0 ? 0.5 : 1 / (1 + r.getLatency() / 500.0);
            double total = 45 * capacity + 25 * stability + 20 * response + 10 * clarity(r.getResolution());
            if (ratio > 0 && ratio < 1) total *= ratio;
            if (hls) total *= Math.max(0, Math.min(1, (double) r.getPassed() / r.getSamples()));
            if (r.isRetried()) total *= 0.85;
            if (latencyLimit > 0 && r.getLatency() > latencyLimit && r.getUrl() != null
                    && r.getUrl().startsWith("http")) total *= 0.9;
            points = (int) Math.round(total);
        }
        r.setQualityScore(points);
        return points;
    }

    private static double clarity(String resolution) {
        if (resolution == null) return 0.5;
        String[] parts = resolution.split("[xX×*]");
        if (parts.length != 2) return 0.5;
        try {
            int width = Integer.parseInt(parts[0].trim());
            int height = Integer.parseInt(parts[1].trim());
            if (width <= 0 || height <= 0) return 0.5;
            return Math.min(1, Math.sqrt((double) width * height / (1920 * 1080)));
        } catch (NumberFormatException invalid) { return 0.5; }
    }
}
