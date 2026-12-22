package com.github.tvbox.osc.bean;

import java.io.Serializable;

/**
 * 测速结果数据模型
 * 记录单个播放源的测速信息
 */
public class SpeedTestResult implements Serializable, Cloneable {
    private String metricNetwork;
    public String getMetricNetwork() { return metricNetwork; }
    public void setMetricNetwork(String value) { metricNetwork = value; }

    /** 实测时间不随增量命中而刷新；字段仅含不可变值。 */
    public SpeedTestResult forRound(long now) {
        try {
            SpeedTestResult copy = (SpeedTestResult) super.clone();
            copy.measuredTime = getMeasuredTime();
            copy.testTime = now;
            return copy;
        } catch (CloneNotSupportedException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** 测试的URL */
    private String url;

    /** 对应的频道名称 */
    private String channelName;

    /** 下载速度（KB/s） */
    private double speed;

    /** 延迟（ms） */
    private long latency;

    /** 是否可用 */
    private boolean available;

    /** 分辨率信息（如 "1920x1080"） */
    private String resolution;

    /** 测试时间戳 */
    private long testTime;

    /** 测试状态：0=未测试, 1=测试中, 2=测试完成, 3=测试失败 */
    private int status;

    /** 错误信息 */
    private String errorMsg;

    /** 连接超时时间 */
    private long connectTimeout;

    /** HLS 播放列表声明的目标码率（bps），未知为 0 */
    private long bandwidth;

    /** 编码格式（如 avc1.640028,mp4a.40.2），HLS 播放列表 CODECS 属性 */
    private String codecs;

    /** 是否为重试后成功（仅用于日志/统计） */
    private boolean retried;

    /** 综合质量评分（0-100，越高越好），由 StreamQualityScorer 计算 */
    private int qualityScore;

    /**
     * 失败原因分类：TIMEOUT / HTTP_ERROR / DNS / OTHER / UNTESTABLE，
     * 以及无异常但判为不可用时的 ZERO_SPEED（没测到数据）/ BELOW_MIN（低于速度阈值），用于智能重试判定
     */
    private String failureType;

    /**
     * 测速时按内容嗅探（#EXTM3U 头 / mpegurl Content-Type / .m3u8 扩展名）判定为 HLS。
     * 播放器只按扩展名推断类型，无扩展名的 HLS（如 tv.php?id=1）需要据此显式指定 HLS，
     * 否则会按渐进式流打开而黑屏。
     */
    private boolean hls;
    /**
     * 实时倍率（1.3.2）：收到的内容时长 ÷ 花掉的时间，见 MediaClock。
     * HLS 分片常在 3–10×，直播直链 / RTMP / 组播健康的约 1× 以上，&lt;1 表示跟不上。0 表示未知
     */
    private double realtime;
    /**
     * 速度 / 倍率真正实测的时间（1.3.4）。沿用近期结果时 testTime 会更新为本轮，measuredTime 保持原值：
     * 沿用只能在实测后的一段时间内发生，不会一轮轮无限续期。0＝与 testTime 相同
     */
    private long measuredTime;

    /** 测速时探测到的视频轨情况：VIDEO_UNKNOWN / VIDEO_PRESENT / VIDEO_MISSING（只有音频） */
    private int videoState;
    public static final int VIDEO_UNKNOWN = 0;
    public static final int VIDEO_PRESENT = 1;
    public static final int VIDEO_MISSING = 2;

    public int getVideoState() { return videoState; }
    public void setVideoState(int videoState) { this.videoState = videoState; }
    /** 测速确认这条线路没有视频轨（只有声音，播放时黑屏） */
    public boolean isVideoMissing() { return videoState == VIDEO_MISSING; }

    public SpeedTestResult() {
        this.testTime = System.currentTimeMillis();
        this.status = 0;
    }

    public SpeedTestResult(String url, String channelName) {
        this();
        this.url = url;
        this.channelName = channelName;
    }

    /** 判断是否为高清源 */
    public boolean isHD() {
        if (resolution == null) return false;
        try {
            String[] parts = resolution.split("x");
            if (parts.length == 2) {
                int width = Integer.parseInt(parts[0].trim());
                return width >= 1280;
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** 判断速度是否合格（>=200KB/s 认为可正常播放） */
    public boolean isSpeedQualified() {
        return available && speed >= 200;
    }

    /** 获取速度等级描述 */
    public String getSpeedLevel() {
        if (!available) return "不可用";
        if (speed >= 1000) return "极速";
        if (speed >= 500) return "流畅";
        if (speed >= 200) return "正常";
        if (speed >= 50) return "较慢";
        return "卡顿";
    }

    // ============ Getter / Setter ============

    public String getUrl() { return url; }
    public void setUrl(String url) { this.url = url; }

    public String getChannelName() { return channelName; }
    public void setChannelName(String channelName) { this.channelName = channelName; }

    public double getSpeed() { return speed; }
    public void setSpeed(double speed) { this.speed = speed; }

    public long getLatency() { return latency; }
    public void setLatency(long latency) { this.latency = latency; }

    public boolean isAvailable() { return available; }
    public void setAvailable(boolean available) { this.available = available; }

    public String getResolution() { return resolution; }
    public void setResolution(String resolution) { this.resolution = resolution; }

    public long getTestTime() { return testTime; }
    public void setTestTime(long testTime) { this.testTime = testTime; }

    public int getStatus() { return status; }
    public void setStatus(int status) { this.status = status; }

    public String getErrorMsg() { return errorMsg; }
    public void setErrorMsg(String errorMsg) { this.errorMsg = errorMsg; }

    public long getConnectTimeout() { return connectTimeout; }
    public void setConnectTimeout(long connectTimeout) { this.connectTimeout = connectTimeout; }

    public long getBandwidth() { return bandwidth; }
    public void setBandwidth(long bandwidth) { this.bandwidth = bandwidth; }

    public String getCodecs() { return codecs; }
    public void setCodecs(String codecs) { this.codecs = codecs; }

    public boolean isRetried() { return retried; }
    public void setRetried(boolean retried) { this.retried = retried; }

    public int getQualityScore() { return qualityScore; }
    public void setQualityScore(int qualityScore) { this.qualityScore = qualityScore; }

    public String getFailureType() { return failureType; }
    public void setFailureType(String failureType) { this.failureType = failureType; }

    public boolean isHls() { return hls; }
    public void setHls(boolean hls) { this.hls = hls; }

    public double getRealtime() { return realtime; }

    public long getMeasuredTime() { return measuredTime > 0 ? measuredTime : testTime; }
    public void setMeasuredTime(long measuredTime) { this.measuredTime = measuredTime; }
    public void setRealtime(double realtime) { this.realtime = realtime; }

    /** 是否为超时失败（用于智能重试判定） */
    public boolean isTimeoutFailure() {
        return !available && "TIMEOUT".equals(failureType);
    }

    @Override
    public String toString() {
        return "SpeedTestResult{" +
                "url='" + url + '\'' +
                ", speed=" + speed + " KB/s" +
                ", latency=" + latency + " ms" +
                ", available=" + available +
                ", level=" + getSpeedLevel() +
                '}';
    }
    private Double variation;
    public Double getVariation() { return variation; }
    public void setVariation(double value) { variation = value; }

    private boolean detailed;
    private int samples, passed, failureStreak;
    public boolean isDetailed() { return detailed; }
    public void setDetailed(boolean value) { detailed = value; }
    public int getSamples() { return samples; }
    public int getPassed() { return passed; }
    public void setSegments(int total, int good) { samples = total; passed = good; }
    public int getFailureStreak() { return failureStreak; }
    public void setFailureStreak(int value) { failureStreak = value; }


}
