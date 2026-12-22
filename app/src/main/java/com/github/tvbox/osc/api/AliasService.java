package com.github.tvbox.osc.api;

import com.github.tvbox.osc.util.ChannelNameMatcher;

import java.io.BufferedReader;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import timber.log.Timber;

/**
 * 频道改名（别名）规则服务
 *
 * 规则文件格式（参照 Ru-Xiang/m3u 的 alias.txt）：
 *   主名,别名1,别名2,...
 * - 以 re: 开头的别名为正则表达式
 * - # 开头为注释，空行用于分组分隔
 *
 * 作用：在聚合/测速之前，把直播源里五花八门的频道名统一改成"主名"，
 * 从而让同一频道的多个源能够正确合并。
 */
public class AliasService {

    /** 普通别名（已归一化 key）-> 主名 */
    private final Map<String, String> plainAlias = new HashMap<>();
    /** 正则别名 -> 主名 */
    private final List<RegexAlias> regexAlias = new ArrayList<>();
    /** 主名归一化 key 集合（命中主名本身时直接返回主名） */
    private final Map<String, String> mainNames = new HashMap<>();

    private boolean loaded = false;

    private static class RegexAlias {
        final Pattern pattern;
        final String mainName;
        RegexAlias(Pattern pattern, String mainName) {
            this.pattern = pattern;
            this.mainName = mainName;
        }
    }

    public boolean isLoaded() {
        return loaded && (!plainAlias.isEmpty() || !regexAlias.isEmpty());
    }

    /**
     * 解析别名规则文本
     */
    public void parse(String content) {
        plainAlias.clear();
        regexAlias.clear();
        mainNames.clear();
        loaded = true;
        if (content == null || content.isEmpty()) return;

        try (BufferedReader reader = new BufferedReader(new StringReader(content))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;

                String[] parts = line.split(",");
                if (parts.length < 1) continue;
                String mainName = parts[0].trim();
                if (mainName.isEmpty()) continue;

                mainNames.put(ChannelNameMatcher.normalizeKey(mainName), mainName);

                for (int i = 1; i < parts.length; i++) {
                    String alias = parts[i].trim();
                    if (alias.isEmpty()) continue;
                    if (alias.startsWith("re:")) {
                        String regex = alias.substring(3).trim();
                        if (!regex.isEmpty()) {
                            try {
                                regexAlias.add(new RegexAlias(Pattern.compile(regex), mainName));
                            } catch (Exception e) {
                                Timber.w("无效的别名正则: %s", regex);
                            }
                        }
                    } else {
                        plainAlias.put(ChannelNameMatcher.normalizeKey(alias), mainName);
                    }
                }
            }
        } catch (Exception e) {
            Timber.w(e, "解析别名规则失败");
        }
        Timber.i("别名规则加载完成: 普通 %d 条, 正则 %d 条", plainAlias.size(), regexAlias.size());
    }

    /**
     * 把频道名按规则映射为主名；无匹配则返回原名
     */
    public String resolve(String channelName) {
        if (channelName == null || channelName.isEmpty()) return channelName;
        if (!isLoaded()) return channelName;

        String key = ChannelNameMatcher.normalizeKey(channelName);

        // 1) 本身就是主名
        String hitMain = mainNames.get(key);
        if (hitMain != null) return hitMain;

        // 2) 普通别名（归一化匹配）
        String hit = plainAlias.get(key);
        if (hit != null) return hit;

        // 3) 正则别名（对原始名匹配）
        for (RegexAlias ra : regexAlias) {
            try {
                if (ra.pattern.matcher(channelName).matches()) {
                    return ra.mainName;
                }
            } catch (Exception ignored) {
            }
        }
        return channelName;
    }
}
