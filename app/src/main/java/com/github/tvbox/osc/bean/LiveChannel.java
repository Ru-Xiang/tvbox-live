package com.github.tvbox.osc.bean;

import androidx.room.Entity;
import androidx.room.PrimaryKey;
import androidx.room.Ignore;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 直播频道数据模型
 * 代表一个具体的电视频道，包含多个播放源地址和测速信息
 */
@Entity(tableName = "live_channels")
public class LiveChannel implements Serializable {

    @PrimaryKey(autoGenerate = true)
    private long id;

    /** 频道名称，如 "CCTV-1 综合" */
    private String channelName;

    /** 频道编号 */
    private String channelNum;

    /** 分组名称，如 "央视", "卫视", "地方台" */
    private String groupName;

    /** 当前正在使用的播放源索引 */
    private int sourceIndex = 0;

    /** EPG 节目 ID，用于获取节目单 */
    private String epgId;

    /** 频道图标 URL */
    private String logoUrl;

    /** 最后一次测速时间戳 */
    private long lastSpeedTestTime;

    /** 当前最优源的速度（KB/s） */
    private double bestSpeed;

    /** 是否收藏 */
    private boolean favorite;

    /** 是否被加入黑名单（屏蔽，不显示也不参与测速/计数） */
    private boolean blacklisted;

    /** 排序权重 */
    private int sortWeight;

    /** 播放源URL列表（JSON序列化存储） */
    private String sourceUrlsJson;

    /** 各源对应的速度列表（JSON序列化存储） */
    private String speedsJson;

    /** 来源标识：iptv-api / manual / local */
    private String sourceOrigin;

    /** 上次播放时间 */
    private long lastPlayTime;

    /** 当前最优源检测到的分辨率（如 "1920x1080"），无则为空 */
    private String bestResolution;

    /** 当前最优源的综合质量评分（0-100） */
    private int bestQualityScore;

    /*
     * 线路与速度列表采用"写时复制"：测速线程、数据库线程与主线程会同时访问同一频道，
     * 所有删除/重排都生成新列表后整体替换，读方拿到的旧列表不会被并发修改
     * （避免主线程 IndexOutOfBounds / ConcurrentModification 闪退）。
     * 例外：addSourceUrl 仅在频道发布给界面之前的解析/合并阶段使用，原地追加。
     */
    @Ignore
    private volatile List<String> sourceUrls;

    @Ignore
    private volatile List<Double> speeds;

    @Ignore
    private String currentEpgInfo;

    /** 后台排序时保留播放器正在使用的线路，其他频道默认选最快线路。 */
    @Ignore
    private transient boolean playing;

    @Ignore
    private transient String pinnedUrl;

    /** 独立展示副本。线路、排序和测速状态不回写订阅对象。 */
    public LiveChannel displayCopy() {
        LiveChannel copy = new LiveChannel(channelName, groupName);
        copy.id = id;
        copy.channelNum = channelNum;
        copy.logoUrl = logoUrl;
        copy.epgId = epgId;
        copy.sourceOrigin = sourceOrigin;
        copy.sortWeight = sortWeight;
        copy.favorite = favorite;
        copy.lastPlayTime = lastPlayTime;
        if (sourceUrls != null) {
            copy.sourceUrls = new ArrayList<>(sourceUrls);
            copy.speeds = new ArrayList<>(java.util.Collections.nCopies(sourceUrls.size(), 0.0));
        }
        return copy;
    }

    public synchronized void pinUrl(String url) {
        pinnedUrl = url;
        moveSourceToTop(url);
        selectSource(url);
    }

    public synchronized String pinnedSource() { return pinnedUrl; }

    public synchronized boolean isPinned(String url) {
        return url != null && url.equals(pinnedUrl);
    }

    public synchronized void markPlaying(boolean active) {
        playing = active;
    }

    public LiveChannel() {
        this.sourceUrls = new ArrayList<>();
        this.speeds = new ArrayList<>();
    }

    @Ignore
    public LiveChannel(String channelName, String groupName) {
        this();
        this.channelName = channelName;
        this.groupName = groupName;
    }

    // ============ 业务方法 ============

    /** 获取当前播放源URL */
    public synchronized String getCurrentSourceUrl() {
        List<String> urls = sourceUrls;
        int idx = sourceIndex;
        if (urls != null && idx >= 0 && idx < urls.size()) {
            return urls.get(idx);
        }
        return null;
    }

    /** 按 URL 选择线路，菜单打开后线路可能已重排或被过滤。 */
    public synchronized boolean selectSource(String url) {
        if (url == null || sourceUrls == null) return false;
        int index = sourceUrls.indexOf(url);
        if (index < 0) return false;
        sourceIndex = index;
        return true;
    }

    /** 用测速时的 URL 定位当前线路，已删除的线路不再写回。 */
    public synchronized void updateSourceSpeed(String url, double speed) {
        if (url == null || sourceUrls == null || speeds == null) return;
        int index = sourceUrls.indexOf(url);
        if (index >= 0 && index < speeds.size()) speeds.set(index, speed);
    }

    /** 切换到下一个源 */
    public synchronized boolean switchToNextSource() {
        List<String> urls = sourceUrls;
        if (urls != null && sourceIndex < urls.size() - 1) {
            sourceIndex++;
            return true;
        }
        return false;
    }

    /** 切换到上一个源 */
    public synchronized boolean switchToPrevSource() {
        if (sourceIndex > 0) {
            sourceIndex--;
            return true;
        }
        return false;
    }

    /** 添加播放源 */
    public void addSourceUrl(String url) {
        if (sourceUrls == null) {
            sourceUrls = new ArrayList<>();
        }
        if (!sourceUrls.contains(url)) {
            sourceUrls.add(url);
            if (speeds == null) speeds = new ArrayList<>();
            speeds.add(0.0);
        }
    }

    /** 获取源数量 */
    public int getSourceCount() {
        List<String> urls = sourceUrls;
        return urls != null ? urls.size() : 0;
    }

    /**
     * 将指定 URL 的线路置顶（移动到列表首位），speeds 同步移动。
     * 置顶后当前播放源索引复位到 0。
     *
     * @return 是否发生了移动
     */
    public synchronized boolean moveSourceToTop(String url) {
        List<String> urls = sourceUrls;
        if (url == null || urls == null) return false;
        int idx = urls.indexOf(url);
        if (idx <= 0) return false; // 不存在或已在首位
        List<String> newUrls = new ArrayList<>(urls);
        newUrls.add(0, newUrls.remove(idx));
        List<Double> sp = speeds;
        if (sp != null && idx < sp.size()) {
            List<Double> newSpeeds = new ArrayList<>(sp);
            newSpeeds.add(0, newSpeeds.remove(idx));
            speeds = newSpeeds;
        }
        sourceUrls = newUrls;
        sourceIndex = 0;
        return true;
    }

    /**
     * 移除指定 URL 的线路（speeds 同步移除），并修正当前播放源索引。
     *
     * @return 是否成功移除
     */
    public synchronized boolean removeSource(String url) {
        List<String> urls = sourceUrls;
        if (url == null || urls == null) return false;
        int idx = urls.indexOf(url);
        if (idx < 0) return false;
        List<String> newUrls = new ArrayList<>(urls);
        newUrls.remove(idx);
        List<Double> sp = speeds;
        if (sp != null && idx < sp.size()) {
            List<Double> newSpeeds = new ArrayList<>(sp);
            newSpeeds.remove(idx);
            speeds = newSpeeds;
        }
        sourceUrls = newUrls;
        if (url.equals(pinnedUrl)) pinnedUrl = null;
        // 修正当前索引，保持指向有效范围
        if (sourceIndex >= newUrls.size()) {
            sourceIndex = Math.max(0, newUrls.size() - 1);
        } else if (idx < sourceIndex) {
            sourceIndex--;
        }
        return true;
    }

    /**
     * 按给定 URL 顺序重排线路（仅重排列表中已存在的 URL，未列出的保持在其后，
     * speeds 同步跟随）。用于恢复用户自定义的线路置顶顺序。
     */
    public synchronized void reorderSourcesBy(java.util.List<String> orderedUrls) {
        List<String> sourceUrls = this.sourceUrls;
        List<Double> speeds = this.speeds;
        if (orderedUrls == null || orderedUrls.isEmpty()
                || sourceUrls == null || sourceUrls.isEmpty()) {
            return;
        }
        boolean hasSpeeds = speeds != null && speeds.size() == sourceUrls.size();
        List<String> newUrls = new ArrayList<>();
        List<Double> newSpeeds = new ArrayList<>();
        // 先按自定义顺序放入存在的 URL
        for (String u : orderedUrls) {
            int i = sourceUrls.indexOf(u);
            if (i >= 0 && !newUrls.contains(u)) {
                newUrls.add(u);
                if (hasSpeeds) newSpeeds.add(speeds.get(i));
            }
        }
        // 其余未在顺序表中的保持原相对顺序追加在后
        for (int i = 0; i < sourceUrls.size(); i++) {
            String u = sourceUrls.get(i);
            if (!newUrls.contains(u)) {
                newUrls.add(u);
                if (hasSpeeds) newSpeeds.add(speeds.get(i));
            }
        }
        this.sourceUrls = newUrls;
        if (hasSpeeds) this.speeds = newSpeeds;
        sourceIndex = 0;
    }

    /**
     * 获取频道稳定唯一键（分组名 + 频道名）
     * 用于收藏 / 黑名单的持久化，避免依赖不稳定的数据库自增 id
     */
    public String getKey() {
        return (groupName == null ? "" : groupName) + "\u0001" + (channelName == null ? "" : channelName);
    }

    public synchronized void sortSourcesBySpeed() {
        sortSourcesByMetrics(null, null);
    }

    public synchronized void sortSourcesByScores(List<Integer> scores) {
        if (scores != null) sortSourcesByMetrics(scores, null);
    }

    /** 精测通过优先，同级按评分或速度稳定排序。置顶和正在播放的 URL 由 applyOrder 保留。 */
    public synchronized void sortSourcesByMetrics(List<Integer> scores, List<Boolean> verified) {
        if (sourceUrls == null) return;
        int n = sourceUrls.size();
        if (verified != null && verified.size() != n) return;
        if (scores == null ? speeds == null || speeds.size() != n : scores.size() != n) return;
        applyOrder(sortedIndices(n, (a, b) -> {
            if (verified != null) {
                int priority = Boolean.compare(verified.get(b), verified.get(a));
                if (priority != 0) return priority;
            }
            return scores != null ? Integer.compare(scores.get(b), scores.get(a))
                    : Double.compare(speeds.get(b), speeds.get(a));
        }));
    }

    /** 生成按比较器（稳定）排序后的下标序列 */
    private static List<Integer> sortedIndices(int n, java.util.Comparator<Integer> cmp) {
        List<Integer> order = new ArrayList<>(n);
        for (int i = 0; i < n; i++) order.add(i);
        java.util.Collections.sort(order, cmp);
        return order;
    }

    /** 按下标序列生成新的 urls/speeds 列表并整体替换（写时复制） */
    private void applyOrder(List<Integer> order) {
        List<String> urls = sourceUrls;
        List<Double> sp = speeds;
        if (urls == null || order.size() != urls.size()) return;
        if (pinnedUrl != null) {
            int pinned = urls.indexOf(pinnedUrl);
            if (pinned >= 0) {
                order.remove(Integer.valueOf(pinned));
                order.add(0, pinned);
            }
        }
        boolean hasSpeeds = sp != null && sp.size() == urls.size();
        List<String> newUrls = new ArrayList<>(urls.size());
        List<Double> newSpeeds = new ArrayList<>(urls.size());
        for (int i : order) {
            newUrls.add(urls.get(i));
            if (hasSpeeds) newSpeeds.add(sp.get(i));
        }
        sourceUrls = newUrls;
        if (hasSpeeds) speeds = newSpeeds;
        sourceIndex = playing ? Math.max(0, order.indexOf(sourceIndex)) : 0;
    }

    // ============ Getter / Setter ============

    public long getId() { return id; }
    public void setId(long id) { this.id = id; }

    public String getChannelName() { return channelName; }
    public void setChannelName(String channelName) { this.channelName = channelName; }

    public String getChannelNum() { return channelNum; }
    public void setChannelNum(String channelNum) { this.channelNum = channelNum; }

    public String getGroupName() { return groupName; }
    public void setGroupName(String groupName) { this.groupName = groupName; }

    public synchronized int getSourceIndex() { return sourceIndex; }
    public synchronized void setSourceIndex(int sourceIndex) { this.sourceIndex = sourceIndex; }

    public String getEpgId() { return epgId; }
    public void setEpgId(String epgId) { this.epgId = epgId; }

    public String getLogoUrl() { return logoUrl; }
    public void setLogoUrl(String logoUrl) { this.logoUrl = logoUrl; }

    public long getLastSpeedTestTime() { return lastSpeedTestTime; }
    public void setLastSpeedTestTime(long lastSpeedTestTime) { this.lastSpeedTestTime = lastSpeedTestTime; }

    public double getBestSpeed() { return bestSpeed; }
    public void setBestSpeed(double bestSpeed) { this.bestSpeed = bestSpeed; }

    public boolean isFavorite() { return favorite; }
    public void setFavorite(boolean favorite) { this.favorite = favorite; }

    public boolean isBlacklisted() { return blacklisted; }
    public void setBlacklisted(boolean blacklisted) { this.blacklisted = blacklisted; }

    public int getSortWeight() { return sortWeight; }
    public void setSortWeight(int sortWeight) { this.sortWeight = sortWeight; }

    public String getSourceUrlsJson() { return sourceUrlsJson; }
    public void setSourceUrlsJson(String sourceUrlsJson) { this.sourceUrlsJson = sourceUrlsJson; }

    public String getSpeedsJson() { return speedsJson; }
    public void setSpeedsJson(String speedsJson) { this.speedsJson = speedsJson; }

    public String getSourceOrigin() { return sourceOrigin; }
    public void setSourceOrigin(String sourceOrigin) { this.sourceOrigin = sourceOrigin; }

    public long getLastPlayTime() { return lastPlayTime; }
    public void setLastPlayTime(long lastPlayTime) { this.lastPlayTime = lastPlayTime; }

    public String getBestResolution() { return bestResolution; }
    public void setBestResolution(String bestResolution) { this.bestResolution = bestResolution; }

    public int getBestQualityScore() { return bestQualityScore; }
    public void setBestQualityScore(int bestQualityScore) { this.bestQualityScore = bestQualityScore; }

    public List<String> getSourceUrls() { return sourceUrls; }
    public void setSourceUrls(List<String> sourceUrls) { this.sourceUrls = sourceUrls; }

    public List<Double> getSpeeds() { return speeds; }
    public void setSpeeds(List<Double> speeds) { this.speeds = speeds; }

    public String getCurrentEpgInfo() { return currentEpgInfo; }
    public void setCurrentEpgInfo(String currentEpgInfo) { this.currentEpgInfo = currentEpgInfo; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        LiveChannel that = (LiveChannel) o;
        return channelName != null && channelName.equals(that.channelName)
                && groupName != null && groupName.equals(that.groupName);
    }

    @Override
    public int hashCode() {
        int result = channelName != null ? channelName.hashCode() : 0;
        result = 31 * result + (groupName != null ? groupName.hashCode() : 0);
        return result;
    }

    @Override
    public String toString() {
        return "LiveChannel{" +
                "channelName='" + channelName + '\'' +
                ", groupName='" + groupName + '\'' +
                ", sourceCount=" + getSourceCount() +
                ", bestSpeed=" + bestSpeed +
                '}';
    }
}
