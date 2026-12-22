package com.github.tvbox.osc.util;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 频道名模糊匹配工具
 *
 * 通过归一化把不同写法的同一频道映射到同一个 key，用于：
 * 1. 合并去重（CCTV-1 / CCTV1 综合 / 央视一套 → 同一频道）
 * 2. 频道列表模板匹配（模板里的频道名匹配实际源里的频道）
 *
 * 归一化规则：
 * - 全角转半角、去空白与常见分隔符
 * - 去画质后缀（高清/超清/HD/FHD/UHD/标清/SD/蓝光 等）
 * - CCTV 系列统一为 CCTVn（含中文数字、"中央n套/央视n套"）
 * - 别名映射（如 凤凰中文 → 凤凰卫视中文台 的归一）
 */
public class ChannelNameMatcher {

    private ChannelNameMatcher() {}

    /** 中文数字 → 阿拉伯数字 */
    private static final Map<Character, String> CN_NUM = new HashMap<>();
    /** 直接别名映射（归一化后再比较） */
    private static final Map<String, String> ALIAS = new HashMap<>();

    // 预编译正则：normalizeKey 在合并/模板/EPG 匹配中被高频调用，避免每次 replaceAll 重新编译
    private static final Pattern NOISE_WORDS = Pattern.compile("(超高清|超清|高清|蓝光|标清|流畅|备用|测试|轮播|HEVC|H265|H264|265|264)");
    private static final Pattern QUALITY_TAGS = Pattern.compile("(?<![A-Z])(FHD|UHD|HD|SD)(?![A-Z])");
    private static final Pattern RESOLUTION_TAGS = Pattern.compile("\\b(4K|8K|1080P?|720P?|50FPS|60FPS)\\b");
    private static final Pattern PARENS = Pattern.compile("\\((.*?)\\)");
    private static final Pattern BRACKETS = Pattern.compile("\\[(.*?)\\]");
    private static final Pattern SEPARATORS = Pattern.compile("[\\s\\-_·•·.,，、|]");
    private static final Pattern CCTV_PREFIX = Pattern.compile("(中央电视台|央视|中央)");
    private static final Pattern CCTV_SET = Pattern.compile("CCTV(\\d+)套?");
    private static final Pattern CCTV_PLUS = Pattern.compile("CCTV(\\d+)\\+");

    static {
        CN_NUM.put('一', "1");
        CN_NUM.put('二', "2");
        CN_NUM.put('三', "3");
        CN_NUM.put('四', "4");
        CN_NUM.put('五', "5");
        CN_NUM.put('六', "6");
        CN_NUM.put('七', "7");
        CN_NUM.put('八', "8");
        CN_NUM.put('九', "9");
        CN_NUM.put('十', "10");

        ALIAS.put("CCTV1综合", "CCTV1");
        ALIAS.put("CCTV2财经", "CCTV2");
        ALIAS.put("CCTV3综艺", "CCTV3");
        ALIAS.put("CCTV4中文国际", "CCTV4");
        ALIAS.put("CCTV5体育", "CCTV5");
        ALIAS.put("CCTV5PLUS", "CCTV5+");
        ALIAS.put("CCTV5体育赛事", "CCTV5+");
        ALIAS.put("CCTV6电影", "CCTV6");
        ALIAS.put("CCTV7国防军事", "CCTV7");
        ALIAS.put("CCTV8电视剧", "CCTV8");
        ALIAS.put("CCTV9纪录", "CCTV9");
        ALIAS.put("CCTV10科教", "CCTV10");
        ALIAS.put("CCTV11戏曲", "CCTV11");
        ALIAS.put("CCTV12社会与法", "CCTV12");
        ALIAS.put("CCTV13新闻", "CCTV13");
        ALIAS.put("CCTV14少儿", "CCTV14");
        ALIAS.put("CCTV15音乐", "CCTV15");
        ALIAS.put("CCTV16奥林匹克", "CCTV16");
        ALIAS.put("CCTV17农业农村", "CCTV17");
    }

    /**
     * 计算频道名归一化匹配 key
     */
    public static String normalizeKey(String name) {
        if (name == null) return "";
        String s = toHalfWidth(name).toUpperCase();

        // 去掉常见画质/修饰后缀与噪声词
        s = NOISE_WORDS.matcher(s).replaceAll("");
        s = QUALITY_TAGS.matcher(s).replaceAll("");
        s = RESOLUTION_TAGS.matcher(s).replaceAll("");
        s = PARENS.matcher(s).replaceAll("");
        s = BRACKETS.matcher(s).replaceAll("");

        // 去分隔符与空白
        s = SEPARATORS.matcher(s).replaceAll("");

        // 中文数字转阿拉伯（仅在 CCTV/央视/中央 场景附近做整体转换更稳妥，这里整体替换简单处理）
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append(CN_NUM.containsKey(c) ? CN_NUM.get(c) : String.valueOf(c));
        }
        s = sb.toString();

        // 央视/中央 系列统一为 CCTV
        s = CCTV_PREFIX.matcher(s).replaceAll("CCTV");
        s = CCTV_SET.matcher(s).replaceAll("CCTV$1");
        s = CCTV_PLUS.matcher(s).replaceAll("CCTV$1+");

        // 别名表
        if (ALIAS.containsKey(s)) {
            s = ALIAS.get(s);
        }
        return s;
    }

    /**
     * 判断两个频道名是否为同一频道（模糊匹配）
     */
    public static boolean isSameChannel(String a, String b) {
        String ka = normalizeKey(a);
        String kb = normalizeKey(b);
        if (ka.isEmpty() || kb.isEmpty()) return false;
        return ka.equals(kb);
    }

    /** 全角转半角 */
    private static String toHalfWidth(String input) {
        if (input == null) return "";
        char[] chars = input.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            if (chars[i] == 12288) { // 全角空格
                chars[i] = ' ';
            } else if (chars[i] >= 65281 && chars[i] <= 65374) {
                chars[i] -= 65248;
            }
        }
        return new String(chars);
    }
}
