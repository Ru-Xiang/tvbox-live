package com.github.tvbox.osc.ui.activity;

import android.app.AlertDialog;
import com.github.tvbox.osc.player.MulticastEndpoint;
import android.os.Bundle;
import com.github.tvbox.osc.discovery.Discovery;
import com.github.tvbox.osc.discovery.MulticastHistory;
import com.github.tvbox.osc.discovery.NetworkDefaults;
import com.github.tvbox.osc.discovery.RegionalLibrary;
import com.github.tvbox.osc.discovery.NetworkProfile;
import com.github.tvbox.osc.discovery.NetworkDiagnosis;
import androidx.work.WorkManager;
import androidx.work.WorkInfo;
import android.text.InputType;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ChannelManager;
import com.github.tvbox.osc.bean.LiveChannel;
import java.util.ArrayList;
import com.github.tvbox.osc.api.IptvApiService;
import com.github.tvbox.osc.service.BackgroundSpeedTestService;
import com.github.tvbox.osc.service.SpeedTestEngine;
import com.github.tvbox.osc.ui.dialog.ScanConfigDialog;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;
import timber.log.Timber;

/**
 * 直播设置界面
 *
 * 专为安卓电视适配的设置界面，支持遥控器操作
 * 包含以下设置组：
 * 1. IPTV-API 直播源配置
 * 2. 测速策略配置
 * 3. 播放器设置
 * 4. 界面显示设置
 */
public class LiveSettingsActivity extends AppCompatActivity {

    // ============ IPTV 源设置 ============
    private EditText etApiUrl;
    private EditText etUdpxy;
    private CheckBox cbNativeMulticast;
    private Spinner spSourceFormat;
    private Spinner spIpVersion;
    private CheckBox cbAutoUpdate;
    private SeekBar sbUpdateInterval;
    private TextView tvUpdateIntervalValue;
    private Button btnRefreshSource;
    private Button btnAddCustomSource;
    private Button btnScanConfig;
    private TextView tvLastUpdateTime;
    private CheckBox cbEnableEpg;
    private EditText etEpgUrl;
    private SeekBar sbUrlsLimit;
    private TextView tvUrlsLimitValue;
    private CheckBox cbTemplateEnabled;
    private EditText etTemplateUrl;
    private EditText etSubscribeUrl;
    private EditText feeds, region, isp, regionalIndex;
    private CheckBox regionalEnabled, regionalAuto;
    private CheckBox sap, retry, merge, daily, autoNetwork;
    private EditText etAliasUrl;

    // ============ 测速设置 ============
    private CheckBox cbSpeedTestEnabled;
    private RadioGroup rgSpeedTestMode;
    private RadioButton rbPeriodicPrompt;
    private RadioButton rbManualOnly;
    private SeekBar sbSpeedTestInterval;
    private TextView tvSpeedTestIntervalValue;
    private SeekBar sbSpeedTestTimeout;
    private TextView tvTimeoutValue;
    private SeekBar sbConcurrency;
    private TextView tvConcurrencyValue;
    private CheckBox cbSortBySpeed;
    private CheckBox cbPlaybackFeedback;
    private CheckBox cbFilterUnavailable;
    private CheckBox cbStallRecovery;
    private SeekBar sbMinSpeed;
    private TextView tvMinSpeedValue;
    private Button btnStartSpeedTest;
    private Button btnClearSpeedCache;
    private TextView tvLastSpeedTestTime;

    // ============ 黑名单 ============
    private TextView tvBlacklistCount;
    private Button btnClearBlacklist;

    // ============ 扫码配置 ============
    private ScanConfigDialog scanConfigDialog;

    // ============ 播放器设置 ============
    private Spinner spPlayerType;
    private Spinner spScaleMode;
    private CheckBox cbShowChannelInfo;
    private SeekBar sbInfoDuration;
    private TextView tvInfoDurationValue;
    private CheckBox cbShowSpeedInfo;
    private SeekBar sbPlayTimeout;
    private TextView tvPlayTimeoutValue;

    private ChannelManager channelManager;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_live_settings);

        channelManager = ChannelManager.getInstance(this);

        initViews();
        loadSettings();
        setupListeners();
    }

    private void initViews() {
        // IPTV 源设置
        etUdpxy = findViewById(R.id.et_udpxy);
        cbNativeMulticast = findViewById(R.id.cb_native_multicast);
        etApiUrl = findViewById(R.id.et_api_url);
        spSourceFormat = findViewById(R.id.sp_source_format);
        spIpVersion = findViewById(R.id.sp_ip_version);
        cbAutoUpdate = findViewById(R.id.cb_auto_update);
        sbUpdateInterval = findViewById(R.id.sb_update_interval);
        tvUpdateIntervalValue = findViewById(R.id.tv_update_interval_value);
        btnRefreshSource = findViewById(R.id.btn_refresh_source);
        btnAddCustomSource = findViewById(R.id.btn_add_custom_source);
        btnScanConfig = findViewById(R.id.btn_scan_config);
        tvLastUpdateTime = findViewById(R.id.tv_last_update_time);
        cbEnableEpg = findViewById(R.id.cb_enable_epg);
        etEpgUrl = findViewById(R.id.et_epg_url);
        sbUrlsLimit = findViewById(R.id.sb_urls_limit);
        tvUrlsLimitValue = findViewById(R.id.tv_urls_limit_value);
        cbTemplateEnabled = findViewById(R.id.cb_template_enabled);
        etTemplateUrl = findViewById(R.id.et_template_url);
        region = findViewById(R.id.iptv_region);
        isp = findViewById(R.id.iptv_isp);
        autoNetwork = findViewById(R.id.iptv_auto_network);
        TextView networkStatus = findViewById(R.id.iptv_network_status);
        android.view.View refresh = findViewById(R.id.iptv_refresh_network);
        NetworkDefaults.status().observe(this, value -> {
            networkStatus.setText(value);
            if (!Hawk.contains(NetworkDiagnosis.REPORT)) {
                TextView diagnosis = findViewById(R.id.multicast_report);
                diagnosis.setText("可运行一键诊断检查当前网络");
            }
        });
        autoNetwork.setOnCheckedChangeListener((button, auto) -> {
            refresh.setEnabled(auto);
            region.setEnabled(!auto);
            isp.setEnabled(!auto);
            if (!auto) {
                NetworkProfile detected = NetworkDefaults.current();
                if (region.getText().length() == 0) region.setText(detected.region);
                if (isp.getText().length() == 0) isp.setText(detected.isp);
            }
        });
        refresh.setOnClickListener(v -> {
            boolean alreadyAuto = NetworkDefaults.automatic();
            saveSettings();
            if (alreadyAuto) NetworkDefaults.retry();
        });
        TextView report = findViewById(R.id.multicast_report);
        android.view.View diagnose = findViewById(R.id.multicast_diagnosis);
        diagnose.setOnClickListener(v -> {
            saveSettings();
            NetworkDiagnosis.run(this, false);
        });
        WorkManager.getInstance(this).getWorkInfosForUniqueWorkLiveData(NetworkDiagnosis.JOB).observe(this, jobs -> {
            boolean active = false;
            boolean failed = false;
            if (jobs != null) for (WorkInfo job : jobs) {
                if (!job.getState().isFinished()) active = true;
                if (job.getState() == WorkInfo.State.FAILED) failed = true;
            }
            diagnose.setEnabled(!active);
            report.setText(active ? "正在验证已知组播线路…" : failed ? "诊断失败，请重试" :
                    Hawk.get(NetworkDiagnosis.REPORT, "换网后自动复测，手动诊断同时检查已配置的 udpxy"));
        });
        regionalEnabled = findViewById(R.id.regional_enabled);
        regionalAuto = findViewById(R.id.regional_auto);
        regionalIndex = findViewById(R.id.regional_index);
        TextView regionalStatus = findViewById(R.id.regional_status);
        android.view.View update = findViewById(R.id.regional_run);
        update.setOnClickListener(v -> {
            if (!RegionalLibrary.validIndex(regionalIndex.getText().toString().trim())) {
                regionalIndex.setError("请填写 HTTPS 地址或留空");
                return;
            }
            saveSettings();
            if (RegionalLibrary.enabled()) RegionalLibrary.request(true, true);
            else regionalStatus.setText(RegionalLibrary.status());
        });
        NetworkDefaults.status().observe(this, value -> regionalStatus.setText(RegionalLibrary.status()));
        WorkManager.getInstance(this).getWorkInfosForUniqueWorkLiveData(RegionalLibrary.JOB).observe(this, jobs -> {
            boolean running = false, failed = false;
            if (jobs != null) for (WorkInfo job : jobs) {
                running |= job.getState() == WorkInfo.State.RUNNING;
                failed |= job.getState() == WorkInfo.State.FAILED;
            }
            update.setEnabled(!running);
            regionalStatus.setText(running ? "正在匹配并验证地区频道，可返回播放" :
                    (failed ? "上次更新未完成 · " : "") + RegionalLibrary.status());
        });
        feeds = findViewById(R.id.discovery_feeds);
        sap = findViewById(R.id.discovery_sap);
        retry = findViewById(R.id.discovery_retry);
        merge = findViewById(R.id.discovery_merge);
        daily = findViewById(R.id.discovery_auto);
        TextView status = findViewById(R.id.discovery_status);
        android.view.View run = findViewById(R.id.discovery_run);
        run.setOnClickListener(v -> {
            saveSettings();
            Discovery.run(this);
        });
        WorkManager.getInstance(this).getWorkInfosForUniqueWorkLiveData(Discovery.JOB).observe(this, jobs -> {
            boolean active = false;
            if (jobs != null) for (WorkInfo job : jobs) if (!job.getState().isFinished()) active = true;
            run.setEnabled(!active);
            status.setText(active ? "正在发现并验证线路，可返回播放" : Hawk.get(Discovery.STATUS, "尚未执行发现"));
        });
        etSubscribeUrl = findViewById(R.id.et_subscribe_url);
        etAliasUrl = findViewById(R.id.et_alias_url);

        // 测速设置
        cbSpeedTestEnabled = findViewById(R.id.cb_speed_test_enabled);
        rgSpeedTestMode = findViewById(R.id.rg_speed_test_mode);
        rbPeriodicPrompt = findViewById(R.id.rb_periodic_prompt);
        rbManualOnly = findViewById(R.id.rb_manual_only);
        sbSpeedTestInterval = findViewById(R.id.sb_speed_test_interval);
        tvSpeedTestIntervalValue = findViewById(R.id.tv_speed_test_interval_value);
        sbSpeedTestTimeout = findViewById(R.id.sb_speed_test_timeout);
        tvTimeoutValue = findViewById(R.id.tv_timeout_value);
        sbConcurrency = findViewById(R.id.sb_concurrency);
        tvConcurrencyValue = findViewById(R.id.tv_concurrency_value);
        cbSortBySpeed = findViewById(R.id.cb_sort_by_speed);
        cbPlaybackFeedback = findViewById(R.id.cb_playback_feedback);
        cbStallRecovery = findViewById(R.id.cb_stall_recovery);
        cbFilterUnavailable = findViewById(R.id.cb_filter_unavailable);
        sbMinSpeed = findViewById(R.id.sb_min_speed);
        tvMinSpeedValue = findViewById(R.id.tv_min_speed_value);
        btnStartSpeedTest = findViewById(R.id.btn_start_speed_test);
        btnClearSpeedCache = findViewById(R.id.btn_clear_speed_cache);
        tvLastSpeedTestTime = findViewById(R.id.tv_last_speed_test_time);

        // 黑名单
        tvBlacklistCount = findViewById(R.id.tv_blacklist_count);
        btnClearBlacklist = findViewById(R.id.btn_clear_blacklist);

        // 播放器设置
        spPlayerType = findViewById(R.id.sp_player_type);
        spScaleMode = findViewById(R.id.sp_scale_mode);
        cbShowChannelInfo = findViewById(R.id.cb_show_channel_info);
        sbInfoDuration = findViewById(R.id.sb_info_duration);
        tvInfoDurationValue = findViewById(R.id.tv_info_duration_value);
        cbShowSpeedInfo = findViewById(R.id.cb_show_speed_info);
        sbPlayTimeout = findViewById(R.id.sb_play_timeout);
        tvPlayTimeoutValue = findViewById(R.id.tv_play_timeout_value);

        // 初始化 Spinner
        setupSpinners();
    }

    private void setupSpinners() {
        // 源格式选择
        if (spSourceFormat != null) {
            ArrayAdapter<String> formatAdapter = new ArrayAdapter<>(this,
                    android.R.layout.simple_spinner_item, new String[]{"TXT 格式", "M3U 格式"});
            formatAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            spSourceFormat.setAdapter(formatAdapter);
        }

        // IP 版本选择
        if (spIpVersion != null) {
            ArrayAdapter<String> ipAdapter = new ArrayAdapter<>(this,
                    android.R.layout.simple_spinner_item, new String[]{"自动", "仅 IPv4", "仅 IPv6"});
            ipAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            spIpVersion.setAdapter(ipAdapter);
        }

        // 播放器类型
        if (spPlayerType != null) {
            ArrayAdapter<String> playerAdapter = new ArrayAdapter<>(this,
                    android.R.layout.simple_spinner_item,
                    new String[]{"系统播放器", "IJK 播放器", "ExoPlayer"});
            playerAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            spPlayerType.setAdapter(playerAdapter);
        }

        // 缩放模式
        if (spScaleMode != null) {
            ArrayAdapter<String> scaleAdapter = new ArrayAdapter<>(this,
                    android.R.layout.simple_spinner_item,
                    new String[]{"自适应", "填充", "16:9", "4:3", "原始"});
            scaleAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            spScaleMode.setAdapter(scaleAdapter);
        }
    }

    private void loadSettings() {
        boolean auto = NetworkDefaults.automatic();
        region.setText(Hawk.get(MulticastHistory.REGION, ""));
        isp.setText(Hawk.get(MulticastHistory.ISP, ""));
        autoNetwork.setChecked(auto);
        region.setEnabled(!auto);
        isp.setEnabled(!auto);
        findViewById(R.id.iptv_refresh_network).setEnabled(auto);
        regionalEnabled.setChecked(RegionalLibrary.enabled());
        regionalAuto.setChecked(Hawk.get(RegionalLibrary.AUTO, true));
        regionalIndex.setText(Hawk.get(RegionalLibrary.INDEX, ""));
        feeds.setText(Hawk.get(Discovery.FEEDS, ""));
        sap.setChecked(Hawk.get(Discovery.SAP, true));
        retry.setChecked(Hawk.get(Discovery.RETRY, true));
        merge.setChecked(Hawk.get(Discovery.MERGE, true));
        daily.setChecked(Hawk.get(Discovery.AUTO, false));
        etUdpxy.setText(Hawk.get(HawkConfig.UDPXY_BASE, ""));
        cbNativeMulticast.setChecked(Hawk.get(HawkConfig.NATIVE_MULTICAST, true));
        // IPTV 源设置
        if (etApiUrl != null) {
            etApiUrl.setText(Hawk.get(HawkConfig.IPTV_API_URL, HawkConfig.DEFAULT_IPTV_API_URL));
        }
        if (spSourceFormat != null) {
            String format = Hawk.get(HawkConfig.IPTV_SOURCE_FORMAT, "txt");
            spSourceFormat.setSelection("m3u".equals(format) ? 1 : 0);
        }
        if (spIpVersion != null) {
            String ipVersion = Hawk.get(HawkConfig.IPTV_IP_VERSION, "all");
            int idx = "ipv4".equals(ipVersion) ? 1 : "ipv6".equals(ipVersion) ? 2 : 0;
            spIpVersion.setSelection(idx);
        }
        if (cbAutoUpdate != null) cbAutoUpdate.setChecked(Hawk.get(HawkConfig.IPTV_AUTO_UPDATE, true));
        if (cbEnableEpg != null) cbEnableEpg.setChecked(Hawk.get(HawkConfig.IPTV_ENABLE_EPG, true));
        if (etEpgUrl != null) etEpgUrl.setText(Hawk.get(HawkConfig.IPTV_EPG_URL, HawkConfig.DEFAULT_IPTV_EPG_URL));
        if (cbTemplateEnabled != null) cbTemplateEnabled.setChecked(Hawk.get(HawkConfig.IPTV_TEMPLATE_ENABLED, false));
        if (etTemplateUrl != null) etTemplateUrl.setText(Hawk.get(HawkConfig.IPTV_TEMPLATE_URL, ""));
        if (etSubscribeUrl != null) etSubscribeUrl.setText(Hawk.get(HawkConfig.IPTV_SUBSCRIBE_LIST_URL, HawkConfig.DEFAULT_SUBSCRIBE_LIST_URL));
        if (etAliasUrl != null) etAliasUrl.setText(Hawk.get(HawkConfig.IPTV_ALIAS_URL, HawkConfig.DEFAULT_ALIAS_URL));

        int urlsLimit = Hawk.get(HawkConfig.IPTV_URLS_LIMIT, HawkConfig.DEFAULT_URLS_LIMIT);
        if (sbUrlsLimit != null) {
            sbUrlsLimit.setMax(20); // 0=不限制, 1-20
            sbUrlsLimit.setKeyProgressIncrement(1);
            sbUrlsLimit.setProgress(urlsLimit);
        }
        if (tvUrlsLimitValue != null) {
            tvUrlsLimitValue.setText(urlsLimit == 0 ? "不限制" : urlsLimit + " 条");
        }

        int updateInterval = Hawk.get(HawkConfig.IPTV_UPDATE_INTERVAL, HawkConfig.DEFAULT_UPDATE_INTERVAL);
        if (sbUpdateInterval != null) {
            sbUpdateInterval.setMax(72);
            sbUpdateInterval.setKeyProgressIncrement(1);
            sbUpdateInterval.setProgress(updateInterval);
        }
        if (tvUpdateIntervalValue != null) tvUpdateIntervalValue.setText(updateInterval + " 小时");

        // 上次更新时间
        long lastUpdate = Hawk.get(HawkConfig.IPTV_LAST_UPDATE_TIME, 0L);
        if (tvLastUpdateTime != null) {
            tvLastUpdateTime.setText(lastUpdate > 0 ? formatTime(lastUpdate) : "从未更新");
        }

        // 测速设置
        if (cbSpeedTestEnabled != null) {
            boolean speedEnabled = Hawk.get(HawkConfig.SPEED_TEST_ENABLED, true);
            cbSpeedTestEnabled.setChecked(speedEnabled);
            // 监听只在勾选变化时触发，初始状态需主动同步一次
            updateSpeedTestSettingsVisibility(speedEnabled);
        }

        int mode = Hawk.get(HawkConfig.SPEED_TEST_MODE, HawkConfig.SPEED_MODE_MANUAL);
        if (mode == HawkConfig.SPEED_MODE_PERIODIC_PROMPT) {
            if (rbPeriodicPrompt != null) rbPeriodicPrompt.setChecked(true);
        } else {
            if (rbManualOnly != null) rbManualOnly.setChecked(true);
        }

        int speedTestInterval = Hawk.get(HawkConfig.SPEED_TEST_INTERVAL, HawkConfig.DEFAULT_SPEED_TEST_INTERVAL);
        if (sbSpeedTestInterval != null) {
            sbSpeedTestInterval.setMax(168); // 最长7天
            sbSpeedTestInterval.setKeyProgressIncrement(6);
            sbSpeedTestInterval.setProgress(speedTestInterval);
        }
        if (tvSpeedTestIntervalValue != null) tvSpeedTestIntervalValue.setText(speedTestInterval + " 小时");

        if (cbSortBySpeed != null) cbSortBySpeed.setChecked(Hawk.get(HawkConfig.SPEED_SORT_SOURCES, true));
        cbPlaybackFeedback.setChecked(Hawk.get(HawkConfig.PLAYBACK_FEEDBACK, true));
        cbStallRecovery.setChecked(Hawk.get(HawkConfig.LIVE_STALL_RECOVERY, true));
        if (cbFilterUnavailable != null) cbFilterUnavailable.setChecked(Hawk.get(HawkConfig.SPEED_FILTER_UNAVAILABLE, true));

        int timeout = Math.max(2, Math.min(30, Hawk.get(HawkConfig.SPEED_TEST_TIMEOUT, HawkConfig.DEFAULT_SPEED_TEST_TIMEOUT)));
        if (sbSpeedTestTimeout != null) {
            sbSpeedTestTimeout.setMax(30);
            sbSpeedTestTimeout.setKeyProgressIncrement(1);
            sbSpeedTestTimeout.setProgress(timeout);
        }
        if (tvTimeoutValue != null) tvTimeoutValue.setText(timeout + " 秒");

        int concurrency = Math.max(1, Math.min(5, Hawk.get(HawkConfig.SPEED_TEST_CONCURRENCY, HawkConfig.DEFAULT_SPEED_TEST_CONCURRENCY)));
        if (sbConcurrency != null) {
            sbConcurrency.setMax(5);
            sbConcurrency.setKeyProgressIncrement(1);
            sbConcurrency.setProgress(concurrency);
        }
        if (tvConcurrencyValue != null) tvConcurrencyValue.setText(concurrency + " 线程");

        int minSpeed = Hawk.get(HawkConfig.SPEED_MIN_THRESHOLD, HawkConfig.DEFAULT_SPEED_MIN_THRESHOLD);
        if (sbMinSpeed != null) {
            sbMinSpeed.setMax(500);
            sbMinSpeed.setKeyProgressIncrement(10);
            sbMinSpeed.setProgress(minSpeed);
        }
        if (tvMinSpeedValue != null) tvMinSpeedValue.setText(minSpeed + " KB/s");

        // 上次测速时间
        if (tvLastSpeedTestTime != null) {
            tvLastSpeedTestTime.setText(SpeedTestEngine.getInstance().getLastTestTimeDescription());
        }

        // 线路管理说明
        if (tvBlacklistCount != null) {
            tvBlacklistCount.setText("在播放界面长按左/右方向键（或长按频道列表中的频道）可管理该频道线路。");
        }

        // 播放器设置
        if (spPlayerType != null) {
            // 目前只实现了 ExoPlayer：固定显示且不可选，避免用户以为切换会生效
            spPlayerType.setSelection(2);
            spPlayerType.setEnabled(false);
            spPlayerType.setFocusable(false);
        }
        if (spScaleMode != null) spScaleMode.setSelection(Hawk.get(HawkConfig.LIVE_PLAYER_SCALE, 0));
        if (cbShowChannelInfo != null) cbShowChannelInfo.setChecked(Hawk.get(HawkConfig.LIVE_SHOW_CHANNEL_INFO, true));
        if (cbShowSpeedInfo != null) cbShowSpeedInfo.setChecked(Hawk.get(HawkConfig.LIVE_SHOW_SPEED_INFO, true));

        int infoDuration = Hawk.get(HawkConfig.LIVE_CHANNEL_INFO_DURATION, 5);
        if (sbInfoDuration != null) {
            sbInfoDuration.setMax(15);
            sbInfoDuration.setKeyProgressIncrement(1);
            sbInfoDuration.setProgress(infoDuration);
        }
        if (tvInfoDurationValue != null) tvInfoDurationValue.setText(infoDuration + " 秒");

        int playTimeout = Hawk.get(HawkConfig.LIVE_PLAY_TIMEOUT, HawkConfig.DEFAULT_LIVE_PLAY_TIMEOUT);
        if (sbPlayTimeout != null) {
            sbPlayTimeout.setMax(60); // 0=关闭, 1-60 秒
            sbPlayTimeout.setKeyProgressIncrement(1);
            sbPlayTimeout.setProgress(playTimeout);
        }
        if (tvPlayTimeoutValue != null) {
            tvPlayTimeoutValue.setText(playTimeout == 0 ? "关闭" : playTimeout + " 秒");
        }
    }

    private ChannelManager.ChannelCallback catalogCallback(String action) {
        return new ChannelManager.ChannelCallback() {
            @Override public void onChannelsLoaded(java.util.List<com.github.tvbox.osc.bean.ChannelGroup> groups) {}

            @Override public void onLargeDrop(int previous, int next, Runnable accept) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    new AlertDialog.Builder(LiveSettingsActivity.this)
                            .setTitle("频道数量大幅减少")
                            .setMessage("原有 " + previous + " 个频道，新列表只有 " + next + " 个。是否替换？")
                            .setPositiveButton("替换", (d, w) -> accept.run())
                            .setNegativeButton("保留原列表", null).show();
                });
            }

            @Override public void onChannelsUpdated(java.util.List<com.github.tvbox.osc.bean.ChannelGroup> groups,
                                                     int newCount) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(LiveSettingsActivity.this, action + "完成，共 " + newCount + " 个频道",
                            Toast.LENGTH_SHORT).show();
                    if (tvLastUpdateTime != null) tvLastUpdateTime.setText(formatTime(System.currentTimeMillis()));
                });
            }

            @Override public void onError(String message) {
                runOnUiThread(() -> Toast.makeText(LiveSettingsActivity.this,
                        action + "失败：" + message, Toast.LENGTH_LONG).show());
            }
        };
    }

    private void setupListeners() {
        btnRefreshSource.setOnClickListener(v -> {
            saveSettings();
            Toast.makeText(this, "正在刷新直播源...", Toast.LENGTH_SHORT).show();
            channelManager.refreshChannels(catalogCallback("刷新"));
        });
        findViewById(R.id.btn_restore_channels).setOnClickListener(v ->
                new AlertDialog.Builder(this)
                        .setTitle("恢复上一版频道列表？")
                        .setMessage("只交换本地频道列表，订阅地址、模板和线路偏好保持不变。")
                        .setPositiveButton("恢复", (dialog, which) ->
                                channelManager.restorePreviousCatalog(catalogCallback("恢复")))
                        .setNegativeButton("取消", null).show());

        // 添加自定义源按钮
        if (btnAddCustomSource != null) {
            btnAddCustomSource.setOnClickListener(v -> showAddCustomSourceDialog());
        }

        // 扫码配置按钮
        if (btnScanConfig != null) {
            btnScanConfig.setOnClickListener(v -> showScanConfigDialog());
        }

        if (btnStartSpeedTest != null) btnStartSpeedTest.setOnClickListener(v -> startSpeedTest(false));
        findViewById(R.id.btn_full_speed_test).setOnClickListener(v -> startSpeedTest(true));
        if (btnClearSpeedCache != null) {
            btnClearSpeedCache.setOnClickListener(v -> {
                if (SpeedTestEngine.getInstance().isRunning()) {
                    Toast.makeText(this, "请先结束测速", Toast.LENGTH_SHORT).show();
                    return;
                }
                channelManager.clearMetrics(success -> runOnUiThread(() -> {
                    if (!success) {
                        Toast.makeText(this, "清除失败，请在测速结束后重试", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    Toast.makeText(this, "测速缓存已清除", Toast.LENGTH_SHORT).show();
                    if (tvLastSpeedTestTime != null) tvLastSpeedTestTime.setText("从未测速");
                }));
            });
        }

        findViewById(R.id.btn_clear_playback_feedback).setOnClickListener(v -> {
            String network = NetworkDefaults.metricKey();
            new AlertDialog.Builder(this)
                    .setTitle("清除当前网络的播放评分")
                    .setMessage("只清除本网络的实播统计，保留测速结果、置顶和黑名单。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("清除", (dialog, which) -> channelManager.clearPlayback(network,
                            ok -> runOnUiThread(() -> Toast.makeText(this,
                                    ok ? "播放评分已清除" : "清除失败，请重试", Toast.LENGTH_SHORT).show())))
                    .show();
        });

        // 清空线路黑名单（恢复所有被删除的线路及自定义置顶顺序）
        if (btnClearBlacklist != null) {
            btnClearBlacklist.setOnClickListener(v -> {
                new AlertDialog.Builder(this)
                        .setTitle("重置线路")
                        .setMessage("将清空所有频道的线路黑名单与置顶顺序，并从本地频道列表恢复线路，确定吗？")
                        .setPositiveButton("确定", (d, w) -> {
                            channelManager.clearSourcePrefs();
                            Toast.makeText(this, "已恢复本地线路", Toast.LENGTH_SHORT).show();
                        })
                        .setNegativeButton("取消", null)
                        .show();
            });
        }

        // SeekBar 监听
        // 显示的最小值需与 saveSettingsInternal 保存时的下限一致
        setupSeekBarListener(sbUpdateInterval, tvUpdateIntervalValue, " 小时", 1);
        setupSeekBarListener(sbSpeedTestInterval, tvSpeedTestIntervalValue, " 小时", 1);
        setupSeekBarListener(sbSpeedTestTimeout, tvTimeoutValue, " 秒", 2);
        setupSeekBarListener(sbConcurrency, tvConcurrencyValue, " 线程", 1);
        setupSeekBarListener(sbMinSpeed, tvMinSpeedValue, " KB/s", 0);
        setupSeekBarListener(sbInfoDuration, tvInfoDurationValue, " 秒", 1);

        // 最大线路数（0 显示"不限制"）
        if (sbUrlsLimit != null) {
            sbUrlsLimit.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (tvUrlsLimitValue != null) {
                        tvUrlsLimitValue.setText(progress == 0 ? "不限制" : progress + " 条");
                    }
                }
                @Override public void onStartTrackingTouch(SeekBar seekBar) {}
                @Override public void onStopTrackingTouch(SeekBar seekBar) {}
            });
        }

        // 播放超时换源（0 显示"关闭"）
        if (sbPlayTimeout != null) {
            sbPlayTimeout.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (tvPlayTimeoutValue != null) {
                        tvPlayTimeoutValue.setText(progress == 0 ? "关闭" : progress + " 秒");
                    }
                }
                @Override public void onStartTrackingTouch(SeekBar seekBar) {}
                @Override public void onStopTrackingTouch(SeekBar seekBar) {}
            });
        }

        // 测速启用/禁用联动
        if (cbSpeedTestEnabled != null) {
            cbSpeedTestEnabled.setOnCheckedChangeListener((buttonView, isChecked) -> {
                updateSpeedTestSettingsVisibility(isChecked);
            });
        }
    }

    private void setupSeekBarListener(SeekBar seekBar, TextView valueText, String suffix, int min) {
        if (seekBar == null) return;
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int value = Math.max(min, progress);
                if (valueText != null) valueText.setText(value + suffix);
            }
            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });
    }

    /**
     * 测速关闭时整行置灰禁用（而非只隐藏控件本身，那样会留下残缺的标题/数值）。
     * 禁用的控件不会获得焦点，遥控器自然跳过。
     */
    private void updateSpeedTestSettingsVisibility(boolean enabled) {
        View[] rows = {
                rgSpeedTestMode,
                parentOf(sbSpeedTestInterval),
                parentOf(sbSpeedTestTimeout),
                parentOf(sbConcurrency),
                cbFilterUnavailable,
                parentOf(sbMinSpeed),
                parentOf(btnStartSpeedTest),
        };
        for (View row : rows) {
            if (row == null) continue;
            setEnabledRecursive(row, enabled);
            row.setAlpha(enabled ? 1f : 0.4f);
        }
    }

    private static View parentOf(View v) {
        return v != null && v.getParent() instanceof View ? (View) v.getParent() : v;
    }

    private static void setEnabledRecursive(View v, boolean enabled) {
        v.setEnabled(enabled);
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) setEnabledRecursive(g.getChildAt(i), enabled);
        }
    }



    private void showAddCustomSourceDialog() {
        EditText input = new EditText(this);
        input.setHint("请输入直播源URL（支持 M3U/TXT 格式）");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setPadding(40, 20, 40, 20);

        new AlertDialog.Builder(this)
                .setTitle("添加自定义直播源")
                .setView(input)
                .setPositiveButton("添加", (dialog, which) -> {
                    String url = input.getText().toString().trim();
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        addCustomSource(url);
                        Toast.makeText(this, "自定义源已添加", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, "请输入有效的HTTP URL", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void addCustomSource(String url) {
        // 走 JSON 解析/序列化：旧实现直接拼字符串，存量为空串时 substring 会越界崩溃，
        // 且按子串判重会把 "a.m3u" 误判为已包含于 "a.m3u8"
        java.util.List<String> urls = IptvApiService.parseCustomSourceUrls(
                Hawk.get(HawkConfig.IPTV_CUSTOM_SOURCES, "[]"));
        if (!urls.contains(url)) {
            urls.add(url);
            Hawk.put(HawkConfig.IPTV_CUSTOM_SOURCES, IptvApiService.buildCustomSourcesJson(urls));
        }
    }

    private void saveSettings() {
        try {
            saveSettingsInternal();
        } catch (Exception e) {
            Timber.w(e, "保存设置失败");
        }
    }

    private void saveSettingsInternal() {
        String input = etUdpxy.getText().toString().trim();
        String proxy = MulticastEndpoint.proxyBase(input);
        if (!input.isEmpty() && proxy.isEmpty()) {
            Toast.makeText(this, "udpxy 地址无效，保留原配置。请填写 http://主机:端口", Toast.LENGTH_LONG).show();
        } else {
            Hawk.put(HawkConfig.UDPXY_BASE, proxy);
            Hawk.put(HawkConfig.NATIVE_MULTICAST, cbNativeMulticast.isChecked());
        }
        // IPTV 源设置
        if (etApiUrl != null) Hawk.put(HawkConfig.IPTV_API_URL, etApiUrl.getText().toString().trim());

        if (spSourceFormat != null) {
            Hawk.put(HawkConfig.IPTV_SOURCE_FORMAT, spSourceFormat.getSelectedItemPosition() == 1 ? "m3u" : "txt");
        }
        if (spIpVersion != null) {
            String[] ipVersions = {"all", "ipv4", "ipv6"};
            Hawk.put(HawkConfig.IPTV_IP_VERSION, ipVersions[spIpVersion.getSelectedItemPosition()]);
        }
        if (cbAutoUpdate != null) Hawk.put(HawkConfig.IPTV_AUTO_UPDATE, cbAutoUpdate.isChecked());
        if (sbUpdateInterval != null) Hawk.put(HawkConfig.IPTV_UPDATE_INTERVAL, Math.max(1, sbUpdateInterval.getProgress()));
        if (cbEnableEpg != null) Hawk.put(HawkConfig.IPTV_ENABLE_EPG, cbEnableEpg.isChecked());
        if (etEpgUrl != null) Hawk.put(HawkConfig.IPTV_EPG_URL, etEpgUrl.getText().toString().trim());
        if (cbTemplateEnabled != null) Hawk.put(HawkConfig.IPTV_TEMPLATE_ENABLED, cbTemplateEnabled.isChecked());
        if (etTemplateUrl != null) Hawk.put(HawkConfig.IPTV_TEMPLATE_URL, etTemplateUrl.getText().toString().trim());
        if (etSubscribeUrl != null) Hawk.put(HawkConfig.IPTV_SUBSCRIBE_LIST_URL, etSubscribeUrl.getText().toString().trim());
        if (etAliasUrl != null) Hawk.put(HawkConfig.IPTV_ALIAS_URL, etAliasUrl.getText().toString().trim());
        if (sbUrlsLimit != null) Hawk.put(HawkConfig.IPTV_URLS_LIMIT, sbUrlsLimit.getProgress());
        NetworkDefaults.configure(autoNetwork.isChecked(), region.getText().toString(), isp.getText().toString());
        String index = regionalIndex.getText().toString().trim();
        if (RegionalLibrary.validIndex(index)) {
            RegionalLibrary.save(regionalEnabled.isChecked(), regionalAuto.isChecked(), index);
        } else regionalIndex.setError("请填写 HTTPS 地址或留空");
        Discovery.save(feeds.getText().toString().trim(), sap.isChecked(), retry.isChecked(),
                merge.isChecked(), daily.isChecked());

        // 测速设置
        if (cbSpeedTestEnabled != null) Hawk.put(HawkConfig.SPEED_TEST_ENABLED, cbSpeedTestEnabled.isChecked());

        if (rgSpeedTestMode != null) {
            int mode = HawkConfig.SPEED_MODE_MANUAL;
            int checkedId = rgSpeedTestMode.getCheckedRadioButtonId();
            if (checkedId == R.id.rb_periodic_prompt) mode = HawkConfig.SPEED_MODE_PERIODIC_PROMPT;
            else if (checkedId == R.id.rb_manual_only) mode = HawkConfig.SPEED_MODE_MANUAL;
            Hawk.put(HawkConfig.SPEED_TEST_MODE, mode);
        }

        if (sbSpeedTestInterval != null) Hawk.put(HawkConfig.SPEED_TEST_INTERVAL, Math.max(1, sbSpeedTestInterval.getProgress()));
        if (sbSpeedTestTimeout != null) Hawk.put(HawkConfig.SPEED_TEST_TIMEOUT, Math.max(2, sbSpeedTestTimeout.getProgress()));
        if (sbConcurrency != null) Hawk.put(HawkConfig.SPEED_TEST_CONCURRENCY, Math.max(1, sbConcurrency.getProgress()));
        boolean reorder = Hawk.get(HawkConfig.SPEED_SORT_SOURCES, true) != cbSortBySpeed.isChecked()
                || Hawk.get(HawkConfig.PLAYBACK_FEEDBACK, true) != cbPlaybackFeedback.isChecked();
        Hawk.put(HawkConfig.SPEED_SORT_SOURCES, cbSortBySpeed.isChecked());
        Hawk.put(HawkConfig.PLAYBACK_FEEDBACK, cbPlaybackFeedback.isChecked());
        if (reorder) channelManager.reloadDiscovery();
        Hawk.put(HawkConfig.LIVE_STALL_RECOVERY, cbStallRecovery.isChecked());
        if (cbFilterUnavailable != null) Hawk.put(HawkConfig.SPEED_FILTER_UNAVAILABLE, cbFilterUnavailable.isChecked());
        if (sbMinSpeed != null) Hawk.put(HawkConfig.SPEED_MIN_THRESHOLD, sbMinSpeed.getProgress());

        // 播放器设置
        if (spPlayerType != null) Hawk.put(HawkConfig.LIVE_PLAYER_TYPE, spPlayerType.getSelectedItemPosition());
        if (spScaleMode != null) Hawk.put(HawkConfig.LIVE_PLAYER_SCALE, spScaleMode.getSelectedItemPosition());
        if (cbShowChannelInfo != null) Hawk.put(HawkConfig.LIVE_SHOW_CHANNEL_INFO, cbShowChannelInfo.isChecked());
        if (cbShowSpeedInfo != null) Hawk.put(HawkConfig.LIVE_SHOW_SPEED_INFO, cbShowSpeedInfo.isChecked());
        if (sbInfoDuration != null) Hawk.put(HawkConfig.LIVE_CHANNEL_INFO_DURATION, Math.max(1, sbInfoDuration.getProgress()));
        if (sbPlayTimeout != null) Hawk.put(HawkConfig.LIVE_PLAY_TIMEOUT, sbPlayTimeout.getProgress());

        Timber.d("设置已保存");
    }

    // ============ 扫码配置 ============

    private void showScanConfigDialog() {
        // 先把当前 UI 设置落盘，避免 onPause 的 saveSettings 覆盖网页提交结果
        saveSettings();
        if (scanConfigDialog == null) {
            scanConfigDialog = new ScanConfigDialog(this);
        }
        scanConfigDialog.show("手机扫码配置", () -> {
            loadSettings();
            Toast.makeText(this, "手机已提交配置，已更新", Toast.LENGTH_SHORT).show();
        });
    }

    private void startSpeedTest(boolean force) {
        if (SpeedTestEngine.getInstance().isRunning()) {
            Toast.makeText(this, "测速正在进行中", Toast.LENGTH_SHORT).show();
            return;
        }
        saveSettings();
        ArrayList<LiveChannel> channels = channelManager.getAllChannelsFlat();
        if (channels.isEmpty()) {
            Toast.makeText(this, "暂无可测速的频道", Toast.LENGTH_SHORT).show();
            return;
        }
        tvLastSpeedTestTime.setText(force ? "正在准备全量测速" : "正在检查测速缓存");
        BackgroundSpeedTestService.startSpeedTest(this, channels, force);
    }

    @Override protected void onStart() {
        super.onStart();
        EventBus.getDefault().register(this);
        if (tvLastSpeedTestTime != null) tvLastSpeedTestTime.setText(SpeedTestEngine.getInstance().isRunning()
                ? "测速进行中" : SpeedTestEngine.getInstance().getLastTestTimeDescription());
    }

    @Override protected void onStop() {
        EventBus.getDefault().unregister(this);
        super.onStop();
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onSpeedProgress(BackgroundSpeedTestService.SpeedTestProgressEvent event) {
        tvLastSpeedTestTime.setText(event.channelName + " (" + event.current + "/" + event.total + ")");
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onSpeedComplete(BackgroundSpeedTestService.SpeedTestCompleteEvent event) {
        tvLastSpeedTestTime.setText(SpeedTestEngine.getInstance().getLastTestTimeDescription());
        Toast.makeText(this, event.cancelled ? "测速已取消" : event.results.isEmpty()
                ? "测速缓存有效，无需重复检测" : "测速完成", Toast.LENGTH_SHORT).show();
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onSpeedError(BackgroundSpeedTestService.SpeedTestErrorEvent event) {
        tvLastSpeedTestTime.setText(SpeedTestEngine.getInstance().getLastTestTimeDescription());
        Toast.makeText(this, event.errorMsg, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveSettings();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (scanConfigDialog != null) scanConfigDialog.dismissAndStop();
    }

    private String formatTime(long timeMillis) {
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA);
        return sdf.format(new java.util.Date(timeMillis));
    }
}
