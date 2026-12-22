package com.github.tvbox.osc.bean;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 频道分组数据模型
 * 表示一个频道组，如 "央视频道"、"卫视频道"、"地方频道" 等
 */
public class ChannelGroup implements Serializable {

    /** 分组名称 */
    private String groupName;

    /** 分组内的频道列表 */
    private List<LiveChannel> channels;

    /** 分组图标 */
    private String groupIcon;

    /** 排序序号 */
    private int sortOrder;

    /** 分组索引（在列表中的位置） */
    private int groupIndex;

    /** 是否展开 */
    private boolean expanded = true;

    public ChannelGroup() {
        this.channels = new ArrayList<>();
    }

    public ChannelGroup(String groupName) {
        this();
        this.groupName = groupName;
    }

    public ChannelGroup(String groupName, int sortOrder) {
        this(groupName);
        this.sortOrder = sortOrder;
    }

    /** 添加频道到分组（会把频道的分组名设置为本分组名） */
    public void addChannel(LiveChannel channel) {
        if (channel != null && !channels.contains(channel)) {
            channel.setGroupName(this.groupName);
            channels.add(channel);
        }
    }

    /**
     * 添加频道引用但不修改其原始分组名
     * 用于构建"收藏"等虚拟分组，保证频道的稳定 key 不被破坏
     */
    public void addChannelRef(LiveChannel channel) {
        if (channel != null && !channels.contains(channel)) {
            channels.add(channel);
        }
    }

    /** 获取分组中的频道数量 */
    public int getChannelCount() {
        return channels != null ? channels.size() : 0;
    }

    /** 根据频道名称查找频道 */
    public LiveChannel findChannelByName(String name) {
        if (name == null || channels == null) return null;
        for (LiveChannel channel : channels) {
            if (name.equals(channel.getChannelName())) {
                return channel;
            }
        }
        return null;
    }

    /** 移除无效频道（没有播放源的） */
    public void removeInvalidChannels() {
        if (channels == null) return;
        for (java.util.Iterator<LiveChannel> it = channels.iterator(); it.hasNext();) {
            if (it.next().getSourceCount() == 0) it.remove();
        }
    }

    // ============ Getter / Setter ============

    public String getGroupName() { return groupName; }
    public void setGroupName(String groupName) { this.groupName = groupName; }

    public List<LiveChannel> getChannels() { return channels; }
    public void setChannels(List<LiveChannel> channels) { this.channels = channels; }

    public String getGroupIcon() { return groupIcon; }
    public void setGroupIcon(String groupIcon) { this.groupIcon = groupIcon; }

    public int getSortOrder() { return sortOrder; }
    public void setSortOrder(int sortOrder) { this.sortOrder = sortOrder; }

    public int getGroupIndex() { return groupIndex; }
    public void setGroupIndex(int groupIndex) { this.groupIndex = groupIndex; }

    public boolean isExpanded() { return expanded; }
    public void setExpanded(boolean expanded) { this.expanded = expanded; }

    @Override
    public String toString() {
        return "ChannelGroup{" +
                "groupName='" + groupName + '\'' +
                ", channelCount=" + getChannelCount() +
                '}';
    }
}
