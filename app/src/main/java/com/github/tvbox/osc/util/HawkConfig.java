package com.github.tvbox.osc.util;

/**
 * Hawk 配置常量定义
 * 扩展 TVBoxOS 原有配置，增加直播源和测速相关配置项
 */
public class HawkConfig {

    // ============ 原 TVBoxOS 配置项 ============
    public static final String API_URL = "api_url";
    public static final String PLAY_TYPE = "play_type";
    public static final String IJK_CODEC = "ijk_codec";
    public static final String DOH_URL = "doh_url";
    public static final String SEARCH_VIEW = "search_view";
    public static final String HOME_REC = "home_rec";

    // ============ IPTV-API 直播源配置 ============

    /** IPTV-API 服务器地址（如 http://192.168.1.100:8000） */
    public static final String IPTV_API_URL = "iptv_api_url";

    /** 直播源格式偏好：m3u / txt */
    public static final String IPTV_SOURCE_FORMAT = "iptv_source_format";

    /** IP版本偏好：all / ipv4 / ipv6 */
    public static final String IPTV_IP_VERSION = "iptv_ip_version";

    /** 是否启用自动更新直播源 */
    public static final String IPTV_AUTO_UPDATE = "iptv_auto_update";

    /** 自动更新间隔（小时） */
    public static final String IPTV_UPDATE_INTERVAL = "iptv_update_interval";

    /** 上次更新直播源的时间 */
    public static final String IPTV_LAST_UPDATE_TIME = "iptv_last_update_time";

    /** 自定义直播源URL列表（JSON数组） */
    public static final String IPTV_CUSTOM_SOURCES = "iptv_custom_sources";

    /** 是否启用 EPG 节目单 */
    public static final String IPTV_ENABLE_EPG = "iptv_enable_epg";

    /** EPG 数据接口地址（diyp/百川 JSON 接口，形如 https://host/?ch=频道&date=日期） */
    public static final String IPTV_EPG_URL = "iptv_epg_url";

    /** 是否启用频道列表模板（按模板过滤并排序频道） */
    public static final String IPTV_TEMPLATE_ENABLED = "iptv_template_enabled";

    /** 频道列表模板地址（TXT 格式：分组,#genre# + 频道名行） */
    public static final String IPTV_TEMPLATE_URL = "iptv_template_url";

    /** 单频道最多保留线路（源）数，0 表示不限制 */
    public static final String IPTV_URLS_LIMIT = "iptv_urls_limit";

    /** 订阅列表地址（每行一个源 URL，整体作为聚合源） */
    public static final String IPTV_SUBSCRIBE_LIST_URL = "iptv_subscribe_list_url";

    /** 频道改名（别名）规则地址 */
    public static final String IPTV_ALIAS_URL = "iptv_alias_url";

    // ============ 测速相关配置 ============

    /** 是否启用自动测速 */
    public static final String SPEED_TEST_ENABLED = "speed_test_enabled";

    /**
     * 测速模式：
     * 0 = 周期性打开时提示（超过设定周期未测速时，在打开应用时弹窗提示用户）
     * 1 = 仅手动（仅在设置中手动触发）
     */
    public static final String SPEED_TEST_MODE = "speed_test_mode";

    /** 测速模式：周期性打开时提示 */
    public static final int SPEED_MODE_PERIODIC_PROMPT = 0;

    /** 测速模式：仅手动 */
    public static final int SPEED_MODE_MANUAL = 1;

    /** 测速周期（小时），当 mode=2 时生效 */
    public static final String SPEED_TEST_INTERVAL = "speed_test_interval";

    /** 上次测速时间 */
    public static final String SPEED_TEST_LAST_TIME = "speed_test_last_time";

    /** 超过设定周期未测速时是否提示用户 */
    public static final String SPEED_TEST_REMIND = "speed_test_remind";

    /** 是否启用后台自动测速 */
    public static final String SPEED_TEST_BACKGROUND = "speed_test_background";

    /** 测速超时时间（秒） */
    public static final String SPEED_TEST_TIMEOUT = "speed_test_timeout";

    /** 测速并发数 */
    public static final String SPEED_TEST_CONCURRENCY = "speed_test_concurrency";

    /** 测速数据大小（KB） */
    public static final String SPEED_TEST_DATA_SIZE = "speed_test_data_size";

    /** 是否按速度排序频道源 */
    public static final String SPEED_SORT_SOURCES = "speed_sort_sources";
    public static final String PLAYBACK_FEEDBACK = "playback_quality_feedback";

    /** 最低可接受速度（KB/s），低于此值的源会被标记为不可用 */
    public static final String SPEED_MIN_THRESHOLD = "speed_min_threshold";

    /** 保留旧配置键，失败线路只临时降级。 */
    public static final String SPEED_FILTER_UNAVAILABLE = "speed_filter_unavailable";

    /** 测速失败超时重试次数（对齐 ISEP：仅对超时失败自动重试） */
    public static final String SPEED_TEST_RETRY = "speed_test_retry";

    /** HTTP 响应头耗时阈值（ms），超过则降低质量分，<=0 时不额外降分 */
    public static final String SPEED_TEST_MAX_LATENCY = "speed_test_max_latency";

    /** 默认最大可接受时延（ms） */
    public static final int DEFAULT_SPEED_TEST_MAX_LATENCY = 200;

    /** 默认失败超时重试次数 */
    public static final int DEFAULT_SPEED_TEST_RETRY = 1;

    /**
     * 源排序模式：
     * 0 = 按纯下载速度（旧模式）
     * 1 = 按综合质量评分（速度 + 分辨率 + 延迟 + 编码）
     */
    public static final String SPEED_SORT_MODE = "speed_sort_mode";
    public static final int SORT_MODE_SPEED_ONLY = 0;
    public static final int SORT_MODE_QUALITY_SCORE = 1;

    /** 测速结果持久化 JSON（url -> 序列化后的结果） */
    public static final String SPEED_TEST_RESULT_CACHE = "speed_test_result_cache";

    /**
     * 频道去重策略：
     * 0 = 按名称（默认，模糊匹配）
     * 1 = 按 URL（同 URL 视为同一线路）
     * 2 = 按 名称 + URL（同名频道同 URL 才视为重复线路）
     */
    public static final String CHANNEL_DEDUP_MODE = "channel_dedup_mode";
    public static final int DEDUP_MODE_NAME = 0;
    public static final int DEDUP_MODE_URL = 1;
    public static final int DEDUP_MODE_NAME_AND_URL = 2;

    // ============ 直播播放器配置 ============

    /** 直播默认播放器类型：0=系统, 1=IJK, 2=ExoPlayer */
    public static final String LIVE_PLAYER_TYPE = "live_player_type";

    /** 直播播放器缩放模式 */
    public static final String LIVE_PLAYER_SCALE = "live_player_scale";

    /** 是否在直播中显示频道信息栏 */
    public static final String LIVE_SHOW_CHANNEL_INFO = "live_show_channel_info";

    /** 频道信息栏显示时长（秒） */
    public static final String LIVE_CHANNEL_INFO_DURATION = "live_channel_info_duration";

    /** 是否显示测速信息 */
    public static final String LIVE_SHOW_SPEED_INFO = "live_show_speed_info";

    /** 上次播放的频道名称 */
    public static final String LIVE_LAST_CHANNEL = "live_last_channel";

    /** 上次播放的分组名称 */
    public static final String LIVE_LAST_GROUP = "live_last_group";

    /** 换台模式：0=上下键, 1=数字输入, 2=列表选择 */
    public static final String LIVE_CHANNEL_SWITCH_MODE = "live_channel_switch_mode";

    /** 原生组播开关与可选 HTTP 转发服务。 */
    public static final String NATIVE_MULTICAST = "native_multicast";
    public static final String UDPXY_BASE = "udpxy_base";
    /** 播放超时换源时间（秒）。 */
    public static final String LIVE_PLAY_TIMEOUT = "live_play_timeout";

    // ============ 收藏 / 黑名单 ============

    /** 收藏频道键集合（Set<String>，key = 分组名\u0001频道名）——旧频道级功能，已废弃 */
    public static final String LIVE_FAVORITE_KEYS = "live_favorite_keys";

    /** 黑名单频道键集合（Set<String>，key = 分组名\u0001频道名）——旧频道级功能，已废弃 */
    public static final String LIVE_BLACKLIST_KEYS = "live_blacklist_keys";

    /** 收藏虚拟分组名称——旧频道级功能，已废弃 */
    public static final String FAVORITE_GROUP_NAME = "★ 收藏";

    // ============ 线路（源）级 置顶 / 黑名单（仅在所属频道内生效） ============

    /**
     * 线路黑名单（Map<channelKey, List<url>>，JSON）。
     * 仅在对应频道内隐藏这些线路 URL，其它频道相同 URL 不受影响。
     */
    public static final String LIVE_SOURCE_BLACKLIST = "live_source_blacklist";

    /**
     * 线路自定义顺序（Map<channelKey, List<url>>，JSON）。
     * 记录被用户置顶/排序后的线路 URL 顺序，加载频道时据此重排。
     */
    public static final String LIVE_SOURCE_ORDER = "live_source_order";

    // ============ 默认值 ============

    /** 默认 IPTV-API 地址 */
    public static final String DEFAULT_IPTV_API_URL = "https://live.fanmingming.com";

    /** 默认 EPG diyp JSON 接口地址 */
    public static final String DEFAULT_IPTV_EPG_URL = "https://live.fanmingming.com";

    /** 默认订阅列表地址 */
    public static final String DEFAULT_SUBSCRIBE_LIST_URL =
            "https://raw.githubusercontent.com/Ru-Xiang/m3u/refs/heads/main/subscibelist.txt";

    /** 默认频道改名规则地址 */
    public static final String DEFAULT_ALIAS_URL =
            "https://raw.githubusercontent.com/Ru-Xiang/m3u/refs/heads/main/alias.txt";

    /** 默认单频道最多线路数 */
    public static final int DEFAULT_URLS_LIMIT = 5;

    /** 默认测速超时（秒） */
    public static final int DEFAULT_SPEED_TEST_TIMEOUT = 5;

    /** 默认测速并发数 */
    public static final int DEFAULT_SPEED_TEST_CONCURRENCY = 5;

    /** 默认测速周期（小时） */
    public static final int DEFAULT_SPEED_TEST_INTERVAL = 24;

    /** 默认最低速度阈值 */
    public static final int DEFAULT_SPEED_MIN_THRESHOLD = 50;

    /** 默认播放超时换源时间（秒） */
    public static final int DEFAULT_LIVE_PLAY_TIMEOUT = 6;
    public static final String LIVE_STALL_RECOVERY = "live_stall_recovery";

    /** 默认更新间隔（小时） */
    public static final int DEFAULT_UPDATE_INTERVAL = 12;
}
