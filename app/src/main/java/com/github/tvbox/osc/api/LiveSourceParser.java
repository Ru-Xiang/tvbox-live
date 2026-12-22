package com.github.tvbox.osc.api;

import com.github.tvbox.osc.bean.ChannelGroup;
import com.github.tvbox.osc.bean.LiveChannel;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import com.github.tvbox.osc.player.MulticastEndpoint;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import timber.log.Timber;

/**
 * 直播源解析器
 * 
 * 支持解析以下格式：
 * 1. M3U/M3U8 格式 - 标准 IPTV 播放列表格式
 * 2. TXT 格式 - iptv-api 输出的纯文本格式
 * 3. 自动识别混合格式
 * 
 * 自动分类规则：
 * - 从 group-title 属性获取分组
 * - 从 TXT 格式的分组标记获取
 * - 根据频道名称关键词智能分类
 */
public class LiveSourceParser {

    // M3U 标签正则
    private static final Pattern EXTINF_PATTERN = Pattern.compile(
            "#EXTINF:\\s*-?\\d+\\s*(.*?)\\s*,\\s*(.+)$"
    );
    private static final Pattern GROUP_TITLE_PATTERN = Pattern.compile(
            "group-title\\s*=\\s*\"([^\"]*)\""
    );
    private static final Pattern TVG_ID_PATTERN = Pattern.compile(
            "tvg-id\\s*=\\s*\"([^\"]*)\""
    );
    private static final Pattern TVG_NAME_PATTERN = Pattern.compile(
            "tvg-name\\s*=\\s*\"([^\"]*)\""
    );
    private static final Pattern TVG_LOGO_PATTERN = Pattern.compile(
            "tvg-logo\\s*=\\s*\"([^\"]*)\""
    );

    // 仅在 # 后面紧跟另一个播放协议时拆分，保留 HTTP URL 自身的片段。
    private static final Pattern SOURCE_SEPARATOR = Pattern.compile("#(?= *(?:https?|udp|rtp|igmp)://)");

    // TXT 格式分组标记
    private static final Pattern TXT_GROUP_PATTERN = Pattern.compile(
            "^(.+),\\s*#genre#\\s*$"
    );

    // normalizeChannelName 用到的正则（预编译，避免逐行解析时反复编译）
    private static final Pattern CCTV_NAME_PATTERN = Pattern.compile("(?i)cctv-?(\\d+)");
    private static final Pattern QUALITY_SUFFIX_PATTERN = Pattern.compile("(?i)\\s*(高清|HD|标清|SD)\\s*$");
    private static final Pattern MULTI_SPACE_PATTERN = Pattern.compile("\\s+");

    // 分类关键词映射
    private static final Map<String, String[]> CATEGORY_KEYWORDS = new LinkedHashMap<>();

    static {
        CATEGORY_KEYWORDS.put("央视", new String[]{
                "CCTV", "cctv", "央视", "中央"
        });
        CATEGORY_KEYWORDS.put("卫视", new String[]{
                "卫视", "湖南", "浙江", "江苏", "东方", "北京", "广东", "深圳",
                "天津", "重庆", "黑龙江", "吉林", "辽宁", "河北", "河南",
                "山东", "山西", "陕西", "四川", "云南", "贵州", "广西",
                "江西", "安徽", "福建", "海南", "甘肃", "青海", "宁夏",
                "新疆", "西藏", "内蒙古", "东南", "厦门"
        });
        CATEGORY_KEYWORDS.put("港澳台", new String[]{
                "凤凰", "TVB", "tvb", "翡翠", "明珠", "香港", "澳门",
                "台湾", "中天", "TVBS", "三立", "民视", "华视", "中视"
        });
        CATEGORY_KEYWORDS.put("体育", new String[]{
                "体育", "足球", "篮球", "SPORT", "sport", "ESPN", "NBA",
                "五星体育", "劲爆体育", "CCTV5", "cctv5"
        });
        CATEGORY_KEYWORDS.put("电影", new String[]{
                "电影", "影院", "大片", "经典", "MOVIE", "movie", "CHC"
        });
        CATEGORY_KEYWORDS.put("新闻", new String[]{
                "新闻", "资讯", "NEWS", "news", "CCTV13", "CCTV-13"
        });
        CATEGORY_KEYWORDS.put("少儿", new String[]{
                "少儿", "卡通", "动画", "儿童", "金鹰卡通", "CCTV14", "CCTV-14"
        });
        CATEGORY_KEYWORDS.put("纪录", new String[]{
                "纪录", "纪实", "探索", "发现", "CCTV9", "CCTV-9"
        });
    }

    /**
     * 解析 M3U 格式的直播源数据
     * 
     * 标准 M3U 格式示例：
     * #EXTM3U
     * #EXTINF:-1 tvg-id="CCTV1" tvg-name="CCTV-1" group-title="央视",CCTV-1 综合
     * http://example.com/live/cctv1.m3u8
     */
    public List<ChannelGroup> parseM3U(String content) {
        Map<String, ChannelGroup> groupMap = new LinkedHashMap<>();
        Map<String, LiveChannel> channelIndex = new HashMap<>();
        List<ChannelGroup> groups = new ArrayList<>();

        if (content == null || content.isEmpty()) return groups;

        try (BufferedReader reader = new BufferedReader(new StringReader(content))) {
            String line;
            String currentExtInf = null;

            while ((line = reader.readLine()) != null) {
                line = line.trim();

                // 跳过空行和 M3U 头
                if (line.isEmpty() || line.equals("#EXTM3U")) continue;

                // 解析 #EXTINF 行
                if (line.startsWith("#EXTINF")) {
                    currentExtInf = line;
                    continue;
                }

                // 跳过其他注释行
                if (line.startsWith("#")) continue;

                // 这是一个URL行，配合前面的 EXTINF 解析
                if (currentExtInf != null && isValidUrl(line)) {
                    parseM3UEntry(currentExtInf, line, groupMap, channelIndex);
                    currentExtInf = null;
                }
            }
        } catch (IOException e) {
            Timber.e(e, "解析 M3U 数据失败");
        }

        // 转换为列表并设置索引
        int index = 0;
        for (ChannelGroup group : groupMap.values()) {
            group.setGroupIndex(index++);
            group.removeInvalidChannels();
            if (group.getChannelCount() > 0) {
                groups.add(group);
            }
        }

        Timber.d("M3U 解析完成: %d 个分组", groups.size());
        return groups;
    }

    /**
     * 解析 TXT 格式的直播源数据
     * 
     * iptv-api TXT 格式示例：
     * 央视,#genre#
     * CCTV-1 综合,http://example.com/live/cctv1.m3u8
     * CCTV-2 财经,http://example.com/live/cctv2.m3u8
     * 
     * 卫视,#genre#
     * 湖南卫视,http://example.com/live/hunan.m3u8
     */
    public List<ChannelGroup> parseTxt(String content) {
        Map<String, ChannelGroup> groupMap = new LinkedHashMap<>();
        Map<String, LiveChannel> channelIndex = new HashMap<>();
        List<ChannelGroup> groups = new ArrayList<>();

        if (content == null || content.isEmpty()) return groups;

        String currentGroupName = "未分类";

        try (BufferedReader reader = new BufferedReader(new StringReader(content))) {
            String line;

            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;

                // 检查是否为分组标记行
                Matcher groupMatcher = TXT_GROUP_PATTERN.matcher(line);
                if (groupMatcher.matches()) {
                    currentGroupName = groupMatcher.group(1).trim();
                    Timber.d("检测到频道分组: %s", currentGroupName);
                    continue;
                }

                // 解析频道行：频道名,URL
                int commaIndex = line.indexOf(',');
                if (commaIndex > 0 && commaIndex < line.length() - 1) {
                    String channelName = line.substring(0, commaIndex).trim();
                    String url = line.substring(commaIndex + 1).trim();

                    if (channelName.isEmpty()) continue;
                    for (String part : SOURCE_SEPARATOR.split(url)) {
                        String source = part.trim();
                        if (isValidUrl(source)) {
                            addChannelToGroup(groupMap, channelIndex, currentGroupName, channelName, source, null, null);
                        }
                    }
                }
            }
        } catch (IOException e) {
            Timber.e(e, "解析 TXT 数据失败");
        }

        // 转换并过滤
        int index = 0;
        for (ChannelGroup group : groupMap.values()) {
            group.setGroupIndex(index++);
            group.removeInvalidChannels();
            if (group.getChannelCount() > 0) {
                groups.add(group);
            }
        }

        Timber.d("TXT 解析完成: %d 个分组", groups.size());
        return groups;
    }

    /**
     * 智能解析 - 自动识别格式并解析
     */
    public List<ChannelGroup> autoParse(String content) {
        if (content == null || content.isEmpty()) {
            return new ArrayList<>();
        }

        String trimmed = content.trim();

        // 判断是否为 M3U 格式
        if (trimmed.startsWith("#EXTM3U") || trimmed.contains("#EXTINF")) {
            return parseM3U(content);
        }

        // 默认按 TXT 格式解析
        return parseTxt(content);
    }

    /**
     * 对频道名称进行智能分类
     * 当数据源未提供分组信息时，根据频道名称关键词自动归类
     */
    public String autoClassifyChannel(String channelName) {
        if (channelName == null) return "其他";

        for (Map.Entry<String, String[]> entry : CATEGORY_KEYWORDS.entrySet()) {
            for (String keyword : entry.getValue()) {
                if (channelName.contains(keyword)) {
                    return entry.getKey();
                }
            }
        }
        return "其他";
    }

    /**
     * 标准化频道名称
     * 统一格式，方便合并去重
     */
    public String normalizeChannelName(String name) {
        if (name == null) return "";
        // 统一大小写
        name = name.trim();
        // 替换常见变体
        name = CCTV_NAME_PATTERN.matcher(name).replaceAll("CCTV-$1");
        // 剥离末尾画质后缀（高清/HD/标清/SD，可叠加如 "标清 HD"）
        for (int i = 0; i < 4; i++) {
            String stripped = QUALITY_SUFFIX_PATTERN.matcher(name).replaceAll("");
            if (stripped.equals(name)) break;
            name = stripped;
        }
        name = MULTI_SPACE_PATTERN.matcher(name).replaceAll(" ");
        return name;
    }

    // ============ 私有方法 ============

    private void parseM3UEntry(String extInfLine, String url, Map<String, ChannelGroup> groupMap,
                               Map<String, LiveChannel> channelIndex) {
        Matcher infMatcher = EXTINF_PATTERN.matcher(extInfLine);
        if (!infMatcher.find()) return;

        String attributes = infMatcher.group(1);
        String channelName = infMatcher.group(2).trim();

        // 提取分组名称
        String groupName = extractAttribute(attributes, GROUP_TITLE_PATTERN);
        if (groupName == null || groupName.isEmpty()) {
            groupName = autoClassifyChannel(channelName);
        }

        // 提取其他属性
        String epgId = extractAttribute(attributes, TVG_ID_PATTERN);
        String logoUrl = extractAttribute(attributes, TVG_LOGO_PATTERN);

        // 标准化频道名称
        channelName = normalizeChannelName(channelName);

        addChannelToGroup(groupMap, channelIndex, groupName, channelName, url, epgId, logoUrl);
    }

    private String extractAttribute(String attributes, Pattern pattern) {
        if (attributes == null) return null;
        Matcher matcher = pattern.matcher(attributes);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * @param channelIndex "分组\u0001频道名" -> 频道，避免每行都线性查找分组内频道
     */
    private void addChannelToGroup(Map<String, ChannelGroup> groupMap,
                                    Map<String, LiveChannel> channelIndex,
                                    String groupName, String channelName,
                                    String url, String epgId, String logoUrl) {
        // 获取或创建分组
        ChannelGroup group = groupMap.get(groupName);
        if (group == null) {
            group = new ChannelGroup(groupName, groupMap.size());
            groupMap.put(groupName, group);
        }

        // 查找已有频道
        String key = groupName + "\u0001" + channelName;
        LiveChannel channel = channelIndex.get(key);
        if (channel == null) {
            channel = new LiveChannel(channelName, groupName);
            if (epgId != null) channel.setEpgId(epgId);
            if (logoUrl != null) channel.setLogoUrl(logoUrl);
            group.getChannels().add(channel);
            channelIndex.put(key, channel);
        }

        // 添加播放源
        MulticastEndpoint endpoint = MulticastEndpoint.parse(url);
        channel.addSourceUrl(endpoint == null ? url : endpoint.nativeUrl());
    }

    private boolean isValidUrl(String url) {
        return url != null && (url.startsWith("http://") || url.startsWith("https://")
                || url.startsWith("rtmp://") || url.startsWith("rtsp://")
                || MulticastEndpoint.parse(url) != null);
    }
}
