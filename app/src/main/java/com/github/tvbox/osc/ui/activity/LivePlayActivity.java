package com.github.tvbox.osc.ui.activity;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.github.tvbox.osc.player.PlaybackRecovery;
import com.github.tvbox.osc.discovery.NetworkDefaults;
import com.github.tvbox.osc.player.PlaybackWindow;
import com.github.tvbox.osc.player.PlaybackAttempts;
import com.github.tvbox.osc.player.PlaybackRecoveryController;
import com.github.tvbox.osc.player.PlaybackRecoveryController.Timer;
import com.github.tvbox.osc.player.PlaybackFailure;
import com.github.tvbox.osc.player.PlaybackIncident;
import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.Tracks;
import com.github.tvbox.osc.service.PlaybackHistory;
import com.github.tvbox.osc.player.MulticastDataSource;
import com.github.tvbox.osc.player.MulticastScope;
import com.github.tvbox.osc.player.MulticastCircuit;
import com.github.tvbox.osc.discovery.MulticastHistory;
import com.github.tvbox.osc.player.MulticastEndpoint;
import com.github.tvbox.osc.player.PlaybackRoute;
import com.google.android.exoplayer2.source.ProgressiveMediaSource;
import com.google.android.exoplayer2.upstream.DefaultLoadErrorHandlingPolicy;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.SimpleItemAnimator;

import com.bumptech.glide.Glide;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ChannelManager;
import com.github.tvbox.osc.api.ChannelCatalog;
import com.github.tvbox.osc.api.EpgService;
import com.github.tvbox.osc.bean.ChannelGroup;
import com.github.tvbox.osc.bean.EpgProgram;
import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.service.BackgroundSpeedTestService;
import com.github.tvbox.osc.service.SpeedTestEngine;
import com.github.tvbox.osc.service.NetworkTaskScheduler;
import com.github.tvbox.osc.service.NetworkTaskScheduler.State;
import com.github.tvbox.osc.ui.adapter.ChannelListAdapter;
import com.github.tvbox.osc.ui.adapter.GroupListAdapter;
import com.github.tvbox.osc.ui.dialog.EpgDialog;
import com.github.tvbox.osc.ui.dialog.ScanConfigDialog;
import com.github.tvbox.osc.util.HawkConfig;
import com.google.android.exoplayer2.ExoPlayer;
import com.google.android.exoplayer2.MediaItem;
import com.google.android.exoplayer2.PlaybackException;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.source.DefaultMediaSourceFactory;
import com.google.android.exoplayer2.ui.AspectRatioFrameLayout;
import com.google.android.exoplayer2.ui.StyledPlayerView;
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource;
import com.google.android.exoplayer2.video.VideoSize;
import com.orhanobut.hawk.Hawk;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.util.List;
import java.util.Collections;

import timber.log.Timber;

/**
 * 直播播放界面
 *
 * 适配安卓电视的直播播放器主界面，支持：
 * 1. 遥控器方向键换台
 * 2. 数字键快速换台
 * 3. 频道列表侧边栏（分组 + 频道，收藏置顶）
 * 4. 频道信息弹窗
 * 5. 测速信息显示
 * 6. 收藏 / 黑名单管理（频道列表长按）
 * 7. ExoPlayer 播放，源失败自动切换下一个源
 * 8. 测速：仅手动 或 周期性打开时提示
 */
public class LivePlayActivity extends AppCompatActivity {

    // ============ UI 组件 ============
    private FrameLayout playerContainer;
    private StyledPlayerView playerView;
    private LinearLayout channelInfoPanel;
    private LinearLayout channelListPanel;
    private RecyclerView groupListView;
    private RecyclerView channelListView;
    private ImageView ivInfoLogo;
    private ImageView ivInfoFavorite;
    private TextView tvChannelName;
    private TextView tvChannelNum;
    private TextView tvSourceInfo;
    private TextView tvSpeedInfo;
    private TextView tvEpgInfo;
    private TextView tvInputNum;
    private ProgressBar loadingProgress;
    private LinearLayout speedTestBar;
    private ProgressBar speedTestProgress;
    private TextView tvSpeedTestInfo;

    // ============ 播放器 ============
    private ExoPlayer exoPlayer;

    // ============ 适配器 ============
    private GroupListAdapter groupAdapter;
    private ChannelListAdapter channelAdapter;

    // ============ 管理器 ============
    private ChannelManager channelManager;
    private SpeedTestEngine speedTestEngine;
    private EpgService epgService;
    private Handler handler;
    private ScanConfigDialog scanConfigDialog;
    private EpgDialog epgDialog;

    // ============ 状态 ============
    private boolean isChannelListVisible = false;
    private boolean dataLoaded = false;
    private boolean speedTestChecked = false;
    private boolean okLongPressed = false;
    private boolean sourceKeyLongPressed = false;
    private final StringBuilder numInputBuilder = new StringBuilder();
    private Runnable numInputRunnable;
    private Runnable hideChannelInfoRunnable;
    /** 频道列表侧边栏中当前浏览的分组索引（与正在播放的分组可能不同） */
    private int browsingGroupIndex = 0;
    /** 退到后台时已停止播放，回到前台需重新起播 */
    private boolean stoppedInBackground = false;
    private boolean catalogDirty;
    /** 当前视频原始尺寸（"原始"缩放模式使用） */
    private int videoWidth = 0;
    private int videoHeight = 0;

    // 数字输入等待时长
    private static final int NUM_INPUT_DELAY = 2000;

    // ============ 播放超时换源 ============
    /** 超时换源定时器 */
    private Runnable playTimeoutRunnable;
    /** 每次连接持有独立的监听器和资源，旧回调不能操作新线路。 */
    private MulticastScope activeAttempt;
    private Player.Listener attemptListener;
    private PlaybackFailure pendingFailure;
    private final PlaybackIncident incident = new PlaybackIncident();
    private LiveChannel playingChannel;
    private String playingUrl;
    private PlaybackRoute route;
    private boolean nativeMulticast = true;
    private String udpxy = "";
    private final PlaybackRecoveryController session = new PlaybackRecoveryController(
            new PlaybackRecoveryController.Scheduler() {
                public void post(Runnable task, long delay) { handler.postDelayed(task, delay); }
                public void remove(Runnable task) { handler.removeCallbacks(task); }
            });
    private final PlaybackRecovery recovery = session.recovery;
    private boolean recoveryEnabled;
    private boolean useTestCooldown;
    private boolean resumed;
    private final PlaybackAttempts attempts = session.attempts;
    private boolean suppressed;
    private void onStablePlayback() {
        if (resumed && recovery.hasStarted() && exoPlayer != null && exoPlayer.isPlaying() && playingUrl != null) {
            if (!sameNetwork()) return;
            priority(State.STABLE);
            attempts.recovered();
            speedTestEngine.health().recovered(playingUrl);
            if (feedbackEnabled && playingChannel != null)
                speedTestEngine.history().remember(sampleNetwork, playingChannel.getKey(), playingUrl);
        }
    }
    private boolean reconnecting;
    private boolean feedbackEnabled;
    private boolean rendered;
    private String sampleNetwork;
    private long sampleGeneration;
    private PlaybackWindow window;
    private final Runnable checkpoint = this::checkpointPlayback;

    private boolean sameNetwork() {
        return sampleGeneration == MulticastCircuit.NETWORK.generation()
                && NetworkDefaults.metricKey().equals(sampleNetwork);
    }

    private void beginWindow() {
        handler.removeCallbacks(checkpoint);
        sampleGeneration = MulticastCircuit.NETWORK.generation();
        sampleNetwork = NetworkDefaults.metricKey();
        window = feedbackEnabled && resumed && activeAttempt != null
                ? new PlaybackWindow(SystemClock.elapsedRealtime()) : null;
        if (window != null) handler.postDelayed(checkpoint, PlaybackWindow.CHECKPOINT_MS);
    }

    private boolean syncAttemptNetwork() {
        if (!attempts.sync(MulticastCircuit.NETWORK.generation())) return false;
        incident.discard();
        recovery.resetNetwork();
        session.cancel(Timer.STALL);
        cancelStablePlayback();
        allSourcesTimeoutPrompted = false;
        if (activeAttempt != null && exoPlayer != null && resumed && !suppressed) {
            if (exoPlayer.getPlaybackState() == Player.STATE_BUFFERING) watchBuffering();
            else if (recovery.hasStarted() && exoPlayer.isPlaying()) scheduleStablePlayback();
        }
        return true;
    }

    /** READY 只表示准备完毕，视频首次出帧或确认纯音频后才结束起播超时。 */
    private void observePlaying() {
        if (!resumed || activeAttempt == null || exoPlayer == null || suppressed || !exoPlayer.isPlaying()) return;
        syncAttemptNetwork();
        Tracks tracks = exoPlayer.getCurrentTracks();
        if (!PlaybackRecovery.started(true, rendered,
                tracks.isTypeSelected(C.TRACK_TYPE_VIDEO) || exoPlayer.getVideoFormat() != null,
                tracks.isTypeSelected(C.TRACK_TYPE_AUDIO))) return;
        if (!sameNetwork()) beginWindow();
        if (window != null) window.playing(SystemClock.elapsedRealtime());
        if (!recovery.hasStarted()) {
            settleIncident();
            if (playingChannel != null) MulticastHistory.remember(playingChannel, playingUrl);
        }
        session.playing(SystemClock.uptimeMillis());
        cancelPlayTimeout();
        session.cancel(Timer.STALL);
        priority(State.PLAYING);
        scheduleStablePlayback();
    }

    /** 暂停超时和卡顿计时。与 Activity 退后台不同，系统暂时抑制不会结束当前采样窗口。 */
    private void updateSuppression() {
        if (!resumed || exoPlayer == null || activeAttempt == null) return;
        boolean next = !exoPlayer.getPlayWhenReady()
                || exoPlayer.getPlaybackSuppressionReason() != Player.PLAYBACK_SUPPRESSION_REASON_NONE;
        if (next == suppressed) return;
        suppressed = next;
        long now = SystemClock.elapsedRealtime();
        if (suppressed) {
            session.pause(SystemClock.uptimeMillis());
            if (window != null) window.suppress(now);
            cancelPlayTimeout();
            priority(State.IDLE);
        } else {
            session.resume(SystemClock.uptimeMillis());
            if (window != null) window.resume(now);
            resumeAttempt();
        }
    }

    private void resumeAttempt() {
        if (suppressed || activeAttempt == null || !resumed) return;
        if (!recovery.hasStarted() && playTimeoutRunnable == null) startPlayTimeout(reconnecting);
        if (exoPlayer.getPlaybackState() == Player.STATE_BUFFERING) {
            if (window != null) window.buffering(SystemClock.elapsedRealtime());
            priority(State.BUFFERING);
            watchBuffering();
        } else observePlaying();
    }

    private void checkpointPlayback() {
        if (window == null || !resumed || activeAttempt == null) return;
        if (!sameNetwork()) {
            // 换网时若仍在缓冲，旧请求的失败不能归入新网络。真正恢复播放后再开启采样。
            window = null;
            observePlaying();
            return;
        }
        PlaybackWindow.Sample sample = window.checkpoint(SystemClock.elapsedRealtime());
        if (sample != null && sample.stalls == 0 && sample.playingMs >= 30_000 && sameNetwork())
            speedTestEngine.health().recovered(playingUrl);
        recordWindow(sample);
        handler.postDelayed(checkpoint, PlaybackWindow.CHECKPOINT_MS);
    }

    private PlaybackWindow.Sample endWindow(PlaybackWindow.End reason) {
        handler.removeCallbacks(checkpoint);
        PlaybackWindow ending = window;
        window = null;
        return ending == null ? null : ending.finish(SystemClock.elapsedRealtime(), reason);
    }

    private void finishWindow(PlaybackWindow.End reason) {
        recordWindow(endWindow(reason));
    }

    private void settleIncident() {
        if (!sameNetwork() || NetworkDefaults.offline()) {
            incident.discard();
            return;
        }
        incident.settle(attempts.networkFault(), this::commitFailure);
    }

    private void commitFailure(String url, PlaybackWindow.Sample sample, boolean penalize, long timestamp) {
        if (penalize) speedTestEngine.health().failed(url, timestamp);
        if (sample != null && (sample.playingMs > 0 || sample.failureWeight() > 0))
            channelManager.recordPlayback(sampleNetwork, url, sample);
    }

    private void recordWindow(PlaybackWindow.Sample sample) {
        if (sample == null || playingUrl == null || !sameNetwork()) return;
        channelManager.recordPlayback(sampleNetwork, playingUrl, sample);
    }

    private void priority(State state) {
        NetworkTaskScheduler.SHARED.playback(this, resumed ? state : State.IDLE);
    }

    /** 是否已经为当前频道弹出过"全部超时"提醒，避免重复弹窗 */
    private boolean allSourcesTimeoutPrompted = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_live_play);

        handler = new Handler(Looper.getMainLooper());
        channelManager = ChannelManager.getInstance(this);
        speedTestEngine = SpeedTestEngine.getInstance();
        epgService = EpgService.getInstance();

        initViews();
        initAdapters();
        EventBus.getDefault().register(this);
        NetworkDefaults.status().observe(this, ignored -> onConnectivityChanged());

        loadChannelData();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (!stoppedInBackground) session.resume(SystemClock.uptimeMillis());
        feedbackEnabled = Hawk.get(HawkConfig.PLAYBACK_FEEDBACK, true);
        loadMulticastSettings();
        recoveryEnabled = Hawk.get(HawkConfig.LIVE_STALL_RECOVERY, true);
        useTestCooldown = Hawk.get(HawkConfig.SPEED_FILTER_UNAVAILABLE, true);
        // 从设置页返回时缩放模式可能已改变
        applyScaleMode();
        if (stoppedInBackground) {
            stoppedInBackground = false;
            catalogDirty = false;
            if (dataLoaded) {
                refreshGroupAdapter();
                restoreForeground(channelManager.getCurrentChannel());
            }
        } else if (session.state() == PlaybackRecoveryController.State.OFFLINE || NetworkDefaults.offline()) {
            onConnectivityChanged();
        } else if (pendingFailure != null) {
            PlaybackFailure reason = pendingFailure;
            pendingFailure = null;
            handleSourceFailure(false, reason);
        } else if (exoPlayer != null && activeAttempt != null && exoPlayer.getPlaybackState() != Player.STATE_IDLE) {
            syncAttemptNetwork();
            if (sameNetwork() || exoPlayer.isPlaying()) beginWindow();
            suppressed = false;
            exoPlayer.setPlayWhenReady(true);
            updateSuppression();
            resumeAttempt();
        }
        if (catalogDirty) {
            catalogDirty = false;
            syncCatalog();
        }
    }

    /** 仅重建媒体资源。退避、首帧截止时间及失败排除表属于会话。 */
    private void restoreForeground(LiveChannel channel) {
        if (channel == null) {
            stopCurrentSource();
            return;
        }
        if (playingChannel == null) {
            playChannel(channel);
            return;
        }
        boolean same = channel.getKey().equals(playingChannel.getKey());
        switch (session.foreground(same, NetworkDefaults.offline(), MulticastCircuit.NETWORK.generation())) {
            case STOP: return;
            case START_SESSION:
                if (same) restartConnection(channel);
                else playChannel(channel);
                return;
            case WAIT_NETWORK:
                bindChannel(channel);
                waitForNetwork();
                return;
            case RESUME_SESSION: break;
            default: throw new IllegalStateException("Unexpected foreground decision");
        }
        bindChannel(channel);
        session.resume(SystemClock.uptimeMillis());
        if (session.pending(Timer.RETRY)) {
            showLoading(true);
            return;
        }
        if (pendingFailure != null) {
            PlaybackFailure failure = pendingFailure;
            pendingFailure = null;
            handleSourceFailure(false, failure);
            return;
        }
        // 当前线路可能已经下架，或组播设置、代理地址、熔断状态发生了变化。
        if (route == null || !route.url.equals(playingUrl)
                || !route.canResume(nativeMulticast, udpxy, MulticastCircuit.NETWORK.blocked(SystemClock.elapsedRealtime()))
                || !channel.selectSource(route.source)) {
            replaceRemovedRoute();
            return;
        }
        showChannelInfo(channel);
        initPlayer(playingUrl, reconnecting || recovery.hasStarted(), true);
    }

    @Override
    protected void onStop() {
        super.onStop();
        stoppedInBackground = true;
        // onPause 已冻结任务，保留重试回调，立即关闭组播套接字并解绑播放器。
        detachPlayer(State.IDLE);
    }

    @Override
    protected void onPause() {
        super.onPause();
        session.pause(SystemClock.uptimeMillis());
        finishWindow(PlaybackWindow.End.NORMAL);
        resumed = false;
        priority(State.IDLE);
        cancelPlayTimeout();
        if (exoPlayer != null) {
            exoPlayer.setPlayWhenReady(false);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try { EventBus.getDefault().unregister(this); } catch (Exception ignore) {}
        try { handler.removeCallbacksAndMessages(null); } catch (Exception ignore) {}
        if (scanConfigDialog != null) scanConfigDialog.dismissAndStop();
        if (epgDialog != null) {
            epgDialog.dismiss();
            epgDialog = null;
        }
        settleIncident();
        if (playingChannel != null) playingChannel.markPlaying(false);
        releasePlayer();
    }

    // ============ 初始化 ============

    private void initViews() {
        playerContainer = findViewById(R.id.player_container);
        playerView = findViewById(R.id.player_view);
        channelInfoPanel = findViewById(R.id.channel_info_panel);
        channelListPanel = findViewById(R.id.channel_list_panel);
        groupListView = findViewById(R.id.rv_group_list);
        channelListView = findViewById(R.id.rv_channel_list);
        ivInfoLogo = findViewById(R.id.iv_info_logo);
        ivInfoFavorite = findViewById(R.id.iv_info_favorite);
        tvChannelName = findViewById(R.id.tv_channel_name);
        tvChannelNum = findViewById(R.id.tv_channel_num);
        tvSourceInfo = findViewById(R.id.tv_source_info);
        tvSpeedInfo = findViewById(R.id.tv_speed_info);
        tvEpgInfo = findViewById(R.id.tv_epg_info);
        tvInputNum = findViewById(R.id.tv_input_num);
        loadingProgress = findViewById(R.id.loading_progress);
        speedTestBar = findViewById(R.id.speed_test_bar);
        speedTestProgress = findViewById(R.id.speed_test_progress);
        tvSpeedTestInfo = findViewById(R.id.tv_speed_test_info);

        if (groupListView != null) {
            groupListView.setLayoutManager(new LinearLayoutManager(this));
            disableChangeAnimation(groupListView);
            groupListView.setLayoutAnimation(android.view.animation.AnimationUtils
                    .loadLayoutAnimation(this, R.anim.layout_anim_fall_down));
        }
        if (channelListView != null) {
            channelListView.setLayoutManager(new LinearLayoutManager(this));
            disableChangeAnimation(channelListView);
            channelListView.setLayoutAnimation(android.view.animation.AnimationUtils
                    .loadLayoutAnimation(this, R.anim.layout_anim_fall_down));
        }

        if (channelInfoPanel != null) channelInfoPanel.setVisibility(View.GONE);
        if (channelListPanel != null) channelListPanel.setVisibility(View.GONE);
        if (speedTestBar != null) speedTestBar.setVisibility(View.GONE);
        if (tvInputNum != null) tvInputNum.setVisibility(View.GONE);

        applyScaleMode();
    }

    /**
     * 关闭条目刷新的交叉淡入动画：notifyItemChanged 时动画会用新 ViewHolder 替换旧视图，
     * 正在聚焦的条目会因此丢失焦点，遥控器操作时表现为焦点乱跳。
     */
    private void disableChangeAnimation(RecyclerView rv) {
        if (rv.getItemAnimator() instanceof SimpleItemAnimator) {
            ((SimpleItemAnimator) rv.getItemAnimator()).setSupportsChangeAnimations(false);
        }
    }

    private void initAdapters() {
        groupAdapter = new GroupListAdapter();
        channelAdapter = new ChannelListAdapter();

        groupAdapter.setOnGroupActionListener((position, group) -> {
            // 焦点回到当前分组时不重复刷新，保留频道列表滚动位置
            if (position == browsingGroupIndex && channelAdapter.getItemCount() > 0) return;
            browsingGroupIndex = position;
            channelAdapter.setChannels(group.getChannels(), channelNumberOffset(position));
            // 若浏览的是当前播放分组，高亮正在播放的频道
            channelAdapter.setPlayingIndex(
                    position == channelManager.getCurrentGroupIndex()
                            ? channelManager.getCurrentChannelIndex() : -1);
        });

        channelAdapter.setOnChannelActionListener(new ChannelListAdapter.OnChannelActionListener() {
            @Override
            public void onChannelClick(int position, LiveChannel channel) {
                if (channelManager.selectChannel(channel)) {
                    playChannel(channel);
                    channelAdapter.setPlayingIndex(position);
                }
                hideChannelList();
            }

            @Override
            public void onChannelLongClick(int position, LiveChannel channel) {
                // 长按频道：管理该频道的线路（置顶 / 删除拉黑）
                showSourceManageDialog(channel);
            }
        });

        if (groupListView != null) groupListView.setAdapter(groupAdapter);
        if (channelListView != null) channelListView.setAdapter(channelAdapter);
    }

    private void loadChannelData() {
        showLoading(true);
        channelManager.loadChannels(new ChannelManager.ChannelCallback() {
            @Override
            public void onChannelsLoaded(List<ChannelGroup> groups) {
                runOnUiThread(() -> {
                    showLoading(false);
                    dataLoaded = true;
                    if (groups.isEmpty()) {
                        // 首次打开 / 尚未配置：自动展示扫码配置二维码
                        showScanConfigForFirstRun();
                        return;
                    }
                    refreshGroupAdapter();
                    LiveChannel channel = channelManager.restoreLastChannel();
                    if (channel != null) {
                        playChannel(channel);
                    }
                    Timber.i("频道加载完成: %d 个分组, %d 个频道",
                            groups.size(), channelManager.getTotalChannelCount());
                    checkSpeedTestOnLaunch();
                });
            }

            @Override
            public void onChannelsUpdated(List<ChannelGroup> groups, int newCount) {
                runOnUiThread(() -> {
                    showLoading(false);
                    Toast.makeText(LivePlayActivity.this,
                            "已更新 " + newCount + " 个频道", Toast.LENGTH_SHORT).show();
                });
            }

            @Override
            public void onRefreshWarning(String message) {
                runOnUiThread(() -> {
                    if (isAlive()) Toast.makeText(LivePlayActivity.this, message, Toast.LENGTH_LONG).show();
                });
            }

            @Override
            public void onError(String errorMsg) {
                runOnUiThread(() -> {
                    showLoading(false);
                    dataLoaded = true;
                    showError(errorMsg);
                    // 无可用频道时同样引导用手机扫码配置
                    if (channelManager.getChannelGroups().isEmpty()) {
                        showScanConfigForFirstRun();
                    }
                });
            }
        });
    }

    /**
     * 首次打开或尚无可用直播源时，自动弹出扫码配置二维码，
     * 引导用户用手机完成配置；手机提交后自动重新加载频道。
     */
    private void showScanConfigForFirstRun() {
        if (scanConfigDialog == null) {
            scanConfigDialog = new ScanConfigDialog(this);
        }
        scanConfigDialog.show("欢迎使用 · 请用手机扫码配置直播源", () -> {
            Toast.makeText(this, "配置已接收，正在重新加载直播源...", Toast.LENGTH_SHORT).show();
            // 配置变更后强制从网络刷新
            channelManager.refreshChannels(new ChannelManager.ChannelCallback() {
                @Override
                public void onChannelsLoaded(List<ChannelGroup> groups) {
                    runOnUiThread(() -> handleReloadedChannels(groups));
                }

                @Override
                public void onChannelsUpdated(List<ChannelGroup> groups, int newCount) {
                    runOnUiThread(() -> handleReloadedChannels(groups));
                }

                @Override
                public void onError(String errorMsg) {
                    runOnUiThread(() -> showError("刷新失败: " + errorMsg));
                }
            });
        });
    }

    private void handleReloadedChannels(List<ChannelGroup> groups) {
        loadMulticastSettings();
        if (groups == null || groups.isEmpty()) {
            showError("仍未获取到直播源，请检查配置");
            return;
        }
        if (scanConfigDialog != null) scanConfigDialog.dismissAndStop();
        refreshGroupAdapter();
        LiveChannel channel = channelManager.restoreLastChannel();
        if (channel != null) playChannel(channel);
        Toast.makeText(this, "直播源加载完成", Toast.LENGTH_SHORT).show();
    }

    /** 刷新后绑定新的展示对象，当前 URL 仍在列表中时不中断现有直播。 */
    private void syncCatalog() {
        if (!isAlive() || !dataLoaded || stoppedInBackground) return;
        refreshGroupAdapter();
        LiveChannel current = channelManager.getCurrentChannel();
        if (current == null) {
            if (playingChannel != null) stopCurrentSource();
            return;
        }
        if (current == playingChannel || (playingChannel != null && !session.active())) return;
        if (playingChannel == null && scanConfigDialog != null) {
            handleReloadedChannels(channelManager.getChannelGroups());
            return;
        }
        if (playingChannel != null && current.getKey().equals(playingChannel.getKey())) {
            bindChannel(current);
            if (route != null && current.selectSource(route.source)) return;
            if (session.state() == PlaybackRecoveryController.State.OFFLINE || session.pending(Timer.RETRY)) return;
            if (NetworkDefaults.offline() || sampleGeneration != MulticastCircuit.NETWORK.generation()) {
                playChannel(current);
                return;
            }
            replaceRemovedRoute();
        } else {
            playChannel(current);
        }
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onCatalogChanged(ChannelManager.CatalogChanged event) {
        if (!resumed) {
            catalogDirty = true;
            return;
        }
        syncCatalog();
        onConnectivityChanged();
        if (resumed && activeAttempt != null && !sameNetwork()) {
            observePlaying();
            updateRouteSpeed();
        }
    }

    private void refreshGroupAdapter() {
        List<ChannelGroup> groups = channelManager.getChannelGroups();
        groupAdapter.setGroups(groups);
        int playingGroup = channelManager.getCurrentGroupIndex();
        browsingGroupIndex = Math.max(0, Math.min(playingGroup, groups.size() - 1));
        groupAdapter.setSelectedIndex(browsingGroupIndex);
        if (!groups.isEmpty()) {
            channelAdapter.setChannels(groups.get(browsingGroupIndex).getChannels(),
                    channelNumberOffset(browsingGroupIndex));
            channelAdapter.setPlayingIndex(
                    browsingGroupIndex == playingGroup ? channelManager.getCurrentChannelIndex() : -1);
        }
    }

    /** 指定分组首个频道的全局序号（与数字键换台的编号一致，从 1 开始） */
    private int channelNumberOffset(int groupIndex) {
        List<ChannelGroup> groups = channelManager.getChannelGroups();
        int offset = 1;
        for (int g = 0; g < groupIndex && g < groups.size(); g++) {
            offset += groups.get(g).getChannelCount();
        }
        return offset;
    }

    // ============ 播放控制 ============

    private void waitForNetwork() {
        if (!session.offline()) return;
        incident.discard();
        stopAttempt();
        Toast.makeText(this, "网络已断开，恢复后将自动播放", Toast.LENGTH_SHORT).show();
        showLoading(true);
    }

    private void onConnectivityChanged() {
        if (!resumed || stoppedInBackground || playingChannel == null || !session.active() || !isAlive()) return;
        if (NetworkDefaults.offline()) {
            // 仍能播放的本地组播不主动打断，连接失败或等待重试时暂停。
            if (session.pending(Timer.RETRY) || activeAttempt == null || exoPlayer == null || !exoPlayer.isPlaying())
                waitForNetwork();
            return;
        }
        if (session.state() == PlaybackRecoveryController.State.OFFLINE) {
            restartConnection(playingChannel);
        } else if (syncAttemptNetwork()) {
            if (session.pending(Timer.RETRY) || !recovery.hasStarted()) restartConnection(playingChannel);
            else observePlaying();
        } else if (!sameNetwork()) {
            // 运营商识别完成：丢弃旧统计，不改变当前线路、排除表或倒计时。
            incident.discard();
            observePlaying();
        }
    }

    private void playChannel(LiveChannel channel) {
        playChannel(channel, false);
    }

    private void playChannel(LiveChannel channel, boolean manualSource) {
        if (channel == null || !isAlive() || stoppedInBackground) return;
        session.requestManual(channel.getKey(), manualSource ? channel.getCurrentSourceUrl() : null);
        restartConnection(channel);
    }

    private void bindChannel(LiveChannel channel) {
        if (playingChannel != null && playingChannel != channel) playingChannel.markPlaying(false);
        playingChannel = channel;
        channel.markPlaying(true);
    }

    private void restartConnection(LiveChannel channel) {
        settleIncident();
        bindChannel(channel);
        session.start(MulticastCircuit.NETWORK.generation());
        if (NetworkDefaults.offline()) {
            route = null;
            waitForNetwork();
            return;
        }
        String selected = session.takeManual(channel.getKey(), channel.getSourceUrls());
        boolean manualSource = selected != null;
        String preferred = manualSource ? selected : channel.pinnedSource();
        PlaybackRoute first = findRoute(channel, preferred, manualSource, null, PlaybackRoute.Mode.FALLBACK);
        if (first == null || !channel.selectSource(first.source)) {
            stopCurrentSource();
            String message = MulticastCircuit.NETWORK.blocked(SystemClock.elapsedRealtime())
                    ? "当前网络组播已熔断，可在线路管理中手动试播" : "无可用线路，请检查组播和 udpxy 设置";
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            return;
        }
        route = first;
        allSourcesTimeoutPrompted = false;
        showChannelInfo(channel);
        initPlayer(route.url);
        loadEpgForChannel(channel);
    }

    /** 加载当前频道节目单，更新信息栏当前节目 */
    private void loadEpgForChannel(final LiveChannel channel) {
        if (!Hawk.get(HawkConfig.IPTV_ENABLE_EPG, true)) {
            channel.setCurrentEpgInfo(null);
            return;
        }
        epgService.loadEpg(channel.getChannelName(), new EpgService.EpgCallback() {
            @Override
            public void onEpgLoaded(List<EpgProgram> programs, EpgProgram current) {
                runOnUiThread(() -> {
                    if (current != null) {
                        channel.setCurrentEpgInfo("正在播放: " + current.display());
                    } else {
                        channel.setCurrentEpgInfo(null);
                    }
                    // 若该频道仍是当前频道且信息栏可见，刷新 EPG 文本
                    if (channel == channelManager.getCurrentChannel()
                            && channelInfoPanel != null
                            && channelInfoPanel.getVisibility() == View.VISIBLE
                            && tvEpgInfo != null) {
                        String epg = channel.getCurrentEpgInfo();
                        tvEpgInfo.setVisibility(epg != null && !epg.isEmpty() ? View.VISIBLE : View.GONE);
                        if (epg != null) tvEpgInfo.setText(epg);
                    }
                });
            }

            @Override
            public void onEpgError(String msg) {
                runOnUiThread(() -> channel.setCurrentEpgInfo(null));
            }
        });
    }

    /**
     * 显示当前频道完整节目单弹窗（新版：日期切换 + 高亮 + 进度条）
     */
    private void showEpgDialog() {
        LiveChannel channel = channelManager.getCurrentChannel();
        if (channel == null) return;
        if (!Hawk.get(HawkConfig.IPTV_ENABLE_EPG, true)) {
            Toast.makeText(this, "未启用 EPG 节目单", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!isAlive()) return;
        try {
            if (epgDialog == null) epgDialog = new EpgDialog(this);
            epgDialog.show(channel);
        } catch (Exception e) {
            Timber.w(e, "显示 EPG 弹窗失败");
        }
    }

    /**
     * 初始化 / 切换 ExoPlayer 播放源。
     * 所有 ExoPlayer 调用做异常保护，失败后异步（post 到主线程）触发换源，
     * 避免 ExoPlayer 在 onPlayerError 中同步递归调用 setMediaItem 引发状态混乱与崩溃。
     */
    private void initPlayer(String url) {
        initPlayer(url, false);
    }

    private void initPlayer(String url, boolean reconnect) {
        initPlayer(url, reconnect, false);
    }

    private void initPlayer(String url, boolean reconnect, boolean reopening) {
        if (playerView == null || stoppedInBackground || !isAlive()) return;
        stopAttempt(State.BUFFERING);
        final MulticastScope attempt = new MulticastScope();
        activeAttempt = attempt;
        reconnecting = reconnect;
        if (reopening) session.reopen();
        else session.connecting(reconnect && url.equals(playingUrl));
        playingUrl = url;
        rendered = false;
        suppressed = false;
        attempts.sync(MulticastCircuit.NETWORK.generation());
        attempts.tried(url, SystemClock.elapsedRealtime());
        beginWindow();
        if (!ChannelCatalog.isPlayable(url)) {
            Timber.w("initPlayer: URL 无效, 触发换源: %s", url);
            postSourceFailure(false, PlaybackFailure.PERMANENT);
            return;
        }
        if (exoPlayer == null) {
            try {
                // 自定义 HTTP 数据源：允许跨协议重定向（http<->https）、放宽超时、
                // 使用通用浏览器 UA（部分 IPTV 源会拒绝 ExoPlayer 默认 UA），
                // 这些差异是导致"其他播放器能播、ExoPlayer 播不了"的常见原因。
                DefaultHttpDataSource.Factory httpDataSourceFactory = new DefaultHttpDataSource.Factory()
                        .setUserAgent("Mozilla/5.0 (Linux; Android 10) ExoPlayerLib/2.19.1")
                        .setConnectTimeoutMs(15000)
                        .setReadTimeoutMs(15000)
                        .setAllowCrossProtocolRedirects(true);
                DefaultMediaSourceFactory mediaSourceFactory = new DefaultMediaSourceFactory(this)
                        .setDataSourceFactory(httpDataSourceFactory);
                exoPlayer = new ExoPlayer.Builder(this)
                        .setMediaSourceFactory(mediaSourceFactory)
                        .build();
                playerView.setPlayer(exoPlayer);
            } catch (Exception e) {
                Timber.e(e, "ExoPlayer 创建失败");
                session.stop(true);
                releasePlayer();
                showLoading(false);
                showError("无法启动播放器");
                return;
            }
        }

        try {
            attemptListener = new Player.Listener() {
                @Override public void onRenderedFirstFrame() {
                    if (attempt != activeAttempt) return;
                    rendered = true;
                    observePlaying();
                }

                @Override public void onIsPlayingChanged(boolean playing) {
                    if (attempt != activeAttempt) return;
                    updateSuppression();
                    if (playing) observePlaying();
                    else {
                        cancelStablePlayback();
                        if (window != null) window.stopPlaying(SystemClock.elapsedRealtime());
                    }
                }

                @Override public void onPlaybackSuppressionReasonChanged(int reason) {
                    if (attempt == activeAttempt) updateSuppression();
                }

                @Override public void onPlayWhenReadyChanged(boolean ready, int reason) {
                    if (attempt == activeAttempt) updateSuppression();
                }

                @Override public void onTracksChanged(@NonNull Tracks tracks) {
                    if (attempt == activeAttempt && !recovery.hasStarted()) observePlaying();
                }

                @Override
                public void onPlaybackStateChanged(int state) {
                    if (attempt != activeAttempt) return;
                    if (state == Player.STATE_ENDED) {
                        cancelPlayTimeout();
                        postSourceFailure(false, PlaybackFailure.TEMPORARY);
                        return;
                    }
                    showLoading(state == Player.STATE_BUFFERING);
                    if (!resumed || suppressed) return;
                    if (state == Player.STATE_BUFFERING) {
                        if (NetworkDefaults.offline()) {
                            handler.post(() -> {
                                if (attempt == activeAttempt) onConnectivityChanged();
                            });
                            return;
                        }
                        cancelStablePlayback();
                        if (window != null) window.buffering(SystemClock.elapsedRealtime());
                        priority(State.BUFFERING);
                        watchBuffering();
                    } else {
                        session.cancel(Timer.STALL);
                        if (state == Player.STATE_READY) observePlaying();
                    }
                }

                @Override
                public void onVideoSizeChanged(@NonNull VideoSize videoSize) {
                    if (attempt != activeAttempt) return;
                    float par = videoSize.pixelWidthHeightRatio > 0 ? videoSize.pixelWidthHeightRatio : 1f;
                    videoWidth = (int) (videoSize.width * par);
                    videoHeight = videoSize.height;
                    if (Hawk.get(HawkConfig.LIVE_PLAYER_SCALE, 0) == SCALE_ORIGINAL) {
                        applyScaleMode();
                    }
                }

                @Override
                public void onPlayerError(@NonNull PlaybackException error) {
                    if (attempt != activeAttempt) return;
                    Timber.w("播放出错: %s", error.getMessage());
                    cancelPlayTimeout();
                    // 异步换源，避免同步递归调用 setMediaItem 引发 IllegalStateException
                    postSourceFailure(false, PlaybackFailure.classify(error));
                }
            };
            exoPlayer.addListener(attemptListener);
            MediaItem item = MediaItem.fromUri(Uri.parse(url));
            if (MulticastEndpoint.parse(url) != null) {
                // 单独指定组播数据源，不把 HTTP 请求头、重定向策略或重试应用到 UDP。
                ProgressiveMediaSource.Factory factory = new ProgressiveMediaSource.Factory(
                        () -> new MulticastDataSource(getApplicationContext(), attempt));
                factory.setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy(0) {
                    @Override public long getRetryDelayMsFor(LoadErrorInfo error) {
                        return com.google.android.exoplayer2.C.TIME_UNSET;
                    }
                });
                exoPlayer.setMediaSource(factory.createMediaSource(item));
            } else {
                exoPlayer.setMediaItem(item);
            }
            exoPlayer.prepare();
            exoPlayer.setPlayWhenReady(resumed);
            updateSuppression();
            resumeAttempt();
        } catch (Exception e) {
            Timber.e(e, "播放器初始化失败: %s", url);
            cancelPlayTimeout();
            postSourceFailure(false, PlaybackFailure.classify(e));
        }
    }

    /**
     * 把源失败处理异步 post 到主线程，避免任何同步递归调用带来的
     * ExoPlayer 状态混乱和栈溢出；相邻的多次失败也会因排队而串行执行。
     */
    private void postSourceFailure(final boolean byTimeout, PlaybackFailure reason) {
        if (!isAlive() || handler == null) return;
        final MulticastScope attempt = activeAttempt;
        final Runnable timeout = playTimeoutRunnable;
        if (attempt == null) return;
        handler.post(() -> {
            if (!isAlive() || stoppedInBackground || playingChannel == null || attempt != activeAttempt) return;
            if (byTimeout && (timeout == null || timeout != playTimeoutRunnable)) return;
            if (!resumed) {
                pendingFailure = reason;
                return;
            }
            handleSourceFailure(byTimeout, reason);
        });
    }

    private void cancelStablePlayback() {
        session.cancel(Timer.STABLE);
    }

    private void scheduleStablePlayback() {
        cancelStablePlayback();
        if (!resumed) return;
        session.schedule(Timer.STABLE, 30_000L, this::onStablePlayback);
    }

    private void watchBuffering() {
        if (resumed && !suppressed && recoveryEnabled && session.buffering(SystemClock.uptimeMillis())) {
            session.schedule(Timer.STALL, session.stallDelay(SystemClock.uptimeMillis()), this::checkStall);
        }
    }

    private void checkStall() {
        if (!isAlive() || !resumed || stoppedInBackground || playingChannel == null
                || exoPlayer == null || !exoPlayer.getPlayWhenReady()
                || exoPlayer.getPlaybackState() != Player.STATE_BUFFERING) return;
        if (suppressed || syncAttemptNetwork()) return;
        long now = SystemClock.uptimeMillis();
        PlaybackRoute healthy = findRoute(playingChannel, null, false, playingUrl, PlaybackRoute.Mode.HEALTHY);
        PlaybackRecovery.Action action = recovery.check(now, healthy != null);
        if (action == PlaybackRecovery.Action.WAIT && attempts.remaining(now) > 0) {
            session.schedule(Timer.STALL, session.stallDelay(now), this::checkStall);
            return;
        }
        handleSourceFailure(false, PlaybackFailure.STALL);
    }

    /** 重连沿用用户设置，所有候选线路及退避时间共用剩余预算。 */
    private void startPlayTimeout(boolean restoring) {
        cancelPlayTimeout();
        if (!resumed) return;
        int configured = Hawk.get(HawkConfig.LIVE_PLAY_TIMEOUT, HawkConfig.DEFAULT_LIVE_PLAY_TIMEOUT);
        if (configured <= 0 && !restoring) return;
        long timeout = session.launchTimeout(SystemClock.uptimeMillis(), configured, restoring);
        playTimeoutRunnable = () -> postSourceFailure(true, PlaybackFailure.NETWORK);
        session.schedule(Timer.START, timeout, playTimeoutRunnable);
    }

    /** 取消播放超时定时器 */
    private void cancelPlayTimeout() {
        if (playTimeoutRunnable != null) {
            session.cancel(Timer.START);
            playTimeoutRunnable = null;
        }
    }

    private void handleSourceFailure(boolean byTimeout, PlaybackFailure failure) {
        LiveChannel channel = playingChannel;
        if (channel == null) return;
        if (NetworkDefaults.offline()) {
            waitForNetwork();
            return;
        }
        syncAttemptNetwork();
        if (sampleGeneration != MulticastCircuit.NETWORK.generation()) {
            playChannel(channel);
            return;
        }
        session.cancel(Timer.STALL);
        cancelPlayTimeout();
        cancelStablePlayback();
        long now = SystemClock.uptimeMillis();
        session.failure(now);
        PlaybackWindow.End reason = byTimeout ? PlaybackWindow.End.TIMEOUT :
                failure == PlaybackFailure.STALL ? PlaybackWindow.End.RECONNECT : PlaybackWindow.End.FAILURE;
        PlaybackWindow.Sample sample = endWindow(reason);
        if (!sameNetwork()) {
            incident.discard();
            sample = null;
            sampleNetwork = NetworkDefaults.metricKey();
        }
        if (playingUrl != null) {
            incident.beforeFailure(attempts, failure, this::commitFailure);
            SpeedTestEngine.DisplaySettings settings = new SpeedTestEngine.DisplaySettings();
            String stable = speedTestEngine.lastStable(channel.getKey(), settings);
            double impact = attempts.failed(playingUrl, failure, speedTestEngine.priority(playingUrl, settings),
                    playingUrl.equals(stable), SystemClock.elapsedRealtime());
            PlaybackWindow.Sample scaled = sample == null ? null : sample.withImpact(impact);
            if (failure == PlaybackFailure.NETWORK) {
                incident.defer(playingUrl, scaled, System.currentTimeMillis());
            } else {
                commitFailure(playingUrl, scaled, true, System.currentTimeMillis());
            }
        }
        PlaybackRoute.Mode mode = failure == PlaybackFailure.STALL
                ? PlaybackRoute.Mode.HEALTHY : PlaybackRoute.Mode.FALLBACK;
        recoverRoute(mode, false);
    }

    private void replaceRemovedRoute() {
        session.failure(SystemClock.uptimeMillis());
        recoverRoute(PlaybackRoute.Mode.FALLBACK, false);
    }

    /** 刷新、播放失败和退避到期共用当前频道快照，重试前重新校验线路。 */
    private void recoverRoute(PlaybackRoute.Mode mode, boolean waited) {
        LiveChannel channel = playingChannel;
        if (channel == null || !session.active()) return;
        if (NetworkDefaults.offline()) {
            waitForNetwork();
            return;
        }
        if (syncAttemptNetwork() || sampleGeneration != MulticastCircuit.NETWORK.generation()) {
            restartConnection(channel);
            return;
        }
        PlaybackRoute next = findRoute(channel, null, false, playingUrl, mode);
        PlaybackRoute retry = next == null && recoveryEnabled ? retryCandidate(channel) : null;
        long now = SystemClock.uptimeMillis();
        PlaybackRecoveryController.Decision decision = waited
                ? session.afterDelay(now, next != null || retry != null)
                : session.decide(now, next != null, retry != null);
        switch (decision.action) {
            case SWITCH_SOURCE:
                if (!connectRoute(next != null ? next : retry, !waited)) endRecovery();
                break;
            case RETRY_SOURCE:
                scheduleRetry(decision.delayMs, mode);
                break;
            case WAIT_NETWORK: waitForNetwork(); break;
            case STOP: endRecovery(); break;
            default: throw new IllegalStateException("Unexpected recovery decision");
        }
    }

    private boolean connectRoute(PlaybackRoute next, boolean announce) {
        if (playingChannel == null || !playingChannel.selectSource(next.source)) return false;
        route = next;
        updateRouteSpeed();
        String info = sourceDescription(playingChannel);
        if (tvSourceInfo != null) tvSourceInfo.setText(info);
        if (announce) Toast.makeText(this, "切换到" + info, Toast.LENGTH_SHORT).show();
        initPlayer(next.url, true);
        return true;
    }

    private PlaybackRoute retryCandidate(LiveChannel channel) {
        return findRoute(channel, null, false, null, PlaybackRoute.Mode.RETRY);
    }

    private void endRecovery() {
        session.stop(true);
        settleIncident();
        stopAttempt();
        showLoading(false);
        if (playingChannel != null) showAllSourcesTimeoutOnce(playingChannel);
    }

    private void scheduleRetry(long delay, PlaybackRoute.Mode mode) {
        stopAttempt();
        showLoading(true);
        String prefix = attempts.networkFault() ? "多个服务器连接失败，" : "";
        Toast.makeText(this, prefix + delay / 1000 + " 秒后重试", Toast.LENGTH_SHORT).show();
        session.retry(SystemClock.uptimeMillis(), delay, () -> {
            if (resumed && !stoppedInBackground && isAlive()) recoverRoute(mode, true);
        });
    }

    private void loadMulticastSettings() {
        nativeMulticast = Hawk.get(HawkConfig.NATIVE_MULTICAST, true);
        udpxy = MulticastEndpoint.proxyBase(Hawk.get(HawkConfig.UDPXY_BASE, ""));
    }

    private PlaybackRoute findRoute(LiveChannel channel, String preferred, boolean manual, String current,
                                    PlaybackRoute.Mode mode) {
        SpeedTestEngine.DisplaySettings settings = new SpeedTestEngine.DisplaySettings();
        boolean retry = mode == PlaybackRoute.Mode.RETRY;
        return PlaybackRoute.choose(channel.getSourceUrls(), preferred, manual, nativeMulticast, udpxy,
                retry ? Collections.emptySet() : attempts.excluded(current, SystemClock.elapsedRealtime()),
                url -> speedTestEngine.isCooling(url, useTestCooldown),
                MulticastCircuit.NETWORK.blocked(SystemClock.elapsedRealtime()),
                NetworkDefaults.preferHttp(), retry ? attempts::retryPriority : url -> speedTestEngine.priority(url, settings),
                retry ? null : speedTestEngine.lastStable(channel.getKey(), settings), mode);
    }

    private String sourceDescription(LiveChannel channel) {
        return "源 " + (channel.getSourceIndex() + 1) + "/" + channel.getSourceCount()
                + (route == null ? "" : " · " + route.label);
    }

    /** 弹窗只弹一次，且允许当前频道有 0 源的场景友好提示 */
    private void showAllSourcesTimeoutOnce(LiveChannel channel) {
        if (!allSourcesTimeoutPrompted) {
            allSourcesTimeoutPrompted = true;
            showAllSourcesTimeoutDialog(channel);
        }
    }

    /** 频道所有源均超时/不可用时，弹窗引导手动测速检测线路 */
    private void showAllSourcesTimeoutDialog(LiveChannel channel) {
        if (isFinishing()) return;
        String name = channel != null ? channel.getChannelName() : "当前频道";
        showDialogSafely(new AlertDialog.Builder(this)
                .setTitle("线路均无法播放")
                .setMessage("频道「" + name + "」暂时无法恢复播放。\n是否立即测速检测线路可用性？")
                .setPositiveButton("立即测速", (dialog, which) -> startBackgroundSpeedTest())
                .setNegativeButton("重试本频道", (dialog, which) -> {
                    if (channel != null && channel == playingChannel) {
                        channel.setSourceIndex(0);
                        // 直接从 0 号源试起，playChannel 内会自动跳过无效源
                        playChannel(channel);
                    }
                })
                .setNeutralButton("取消", (dialog, which) -> {
                    if (channel == playingChannel && !session.active()) session.stop(false);
                })
                );
    }

    // 缩放模式（与设置页下拉框顺序一致）
    private static final int SCALE_FILL = 1;
    private static final int SCALE_16_9 = 2;
    private static final int SCALE_4_3 = 3;
    private static final int SCALE_ORIGINAL = 4;

    /**
     * 应用缩放模式：
     * 自适应=等比完整显示；填充=拉伸铺满；16:9 / 4:3=在居中的固定比例区域内拉伸；
     * 原始=按视频像素尺寸显示（超出屏幕时等比缩小）。
     */
    private void applyScaleMode() {
        if (playerView == null || playerContainer == null) return;
        int scale = Hawk.get(HawkConfig.LIVE_PLAYER_SCALE, 0);
        switch (scale) {
            case SCALE_FILL:
                setPlayerViewSize(-1, -1, AspectRatioFrameLayout.RESIZE_MODE_FILL);
                break;
            case SCALE_16_9:
                setPlayerViewAspect(16f / 9f);
                break;
            case SCALE_4_3:
                setPlayerViewAspect(4f / 3f);
                break;
            case SCALE_ORIGINAL:
                if (videoWidth > 0 && videoHeight > 0) {
                    playerContainer.post(() -> {
                        int cw = playerContainer.getWidth();
                        int ch = playerContainer.getHeight();
                        if (cw <= 0 || ch <= 0) return;
                        float shrink = Math.min(1f, Math.min((float) cw / videoWidth, (float) ch / videoHeight));
                        setPlayerViewSize(Math.round(videoWidth * shrink), Math.round(videoHeight * shrink),
                                AspectRatioFrameLayout.RESIZE_MODE_FILL);
                    });
                } else {
                    // 尚未拿到视频尺寸：先按自适应显示，onVideoSizeChanged 后再调整
                    setPlayerViewSize(-1, -1, AspectRatioFrameLayout.RESIZE_MODE_FIT);
                }
                break;
            default:
                setPlayerViewSize(-1, -1, AspectRatioFrameLayout.RESIZE_MODE_FIT);
                break;
        }
    }

    /** 在播放区域内居中放置指定宽高比的画面框，画面拉伸填满该框 */
    private void setPlayerViewAspect(float ratio) {
        playerContainer.post(() -> {
            int cw = playerContainer.getWidth();
            int ch = playerContainer.getHeight();
            if (cw <= 0 || ch <= 0) return;
            int w = cw;
            int h = Math.round(cw / ratio);
            if (h > ch) {
                h = ch;
                w = Math.round(ch * ratio);
            }
            setPlayerViewSize(w, h, AspectRatioFrameLayout.RESIZE_MODE_FILL);
        });
    }

    /** 设置画面尺寸（-1 表示铺满容器）与 ExoPlayer 缩放方式 */
    private void setPlayerViewSize(int width, int height, int resizeMode) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                width > 0 ? width : FrameLayout.LayoutParams.MATCH_PARENT,
                height > 0 ? height : FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER);
        playerView.setLayoutParams(lp);
        playerView.setResizeMode(resizeMode);
    }

    /** 主线程先使所有回调失效，再唤醒阻塞的组播读，最后停止播放器。 */
    private void stopAttempt() { stopAttempt(State.IDLE); }

    private void stopAttempt(State next) {
        session.cancelAll();
        pendingFailure = null;
        detachPlayer(next);
    }

    private void detachPlayer(State next) {
        finishWindow(PlaybackWindow.End.NORMAL);
        MulticastScope old = activeAttempt;
        activeAttempt = null;
        priority(next);
        cancelPlayTimeout();
        if (old != null) old.close();
        if (exoPlayer != null) {
            if (attemptListener != null) exoPlayer.removeListener(attemptListener);
            attemptListener = null;
            try { exoPlayer.stop(); } catch (Exception e) { Timber.w(e, "停止播放失败"); }
            try { exoPlayer.clearMediaItems(); } catch (Exception e) { Timber.w(e, "清空媒体失败"); }
        }
    }

    private void stopCurrentSource() {
        session.stop(false);
        settleIncident();
        stopAttempt();
        playingUrl = null;
        route = null;
        if (playingChannel != null) playingChannel.markPlaying(false);
        playingChannel = null;
        showLoading(false);
    }

    private void releasePlayer() {
        stopAttempt();
        if (exoPlayer != null) {
            try {
                exoPlayer.release();
            } catch (Exception e) {
                Timber.w(e, "ExoPlayer release 异常");
            }
            exoPlayer = null;
        }
    }

    // ============ 遥控器按键处理 ============

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        try {
            return handleKeyDown(keyCode, event);
        } catch (Exception e) {
            Timber.w(e, "按键处理异常 keyCode=%d", keyCode);
            return super.onKeyDown(keyCode, event);
        }
    }

    private boolean handleKeyDown(int keyCode, KeyEvent event) {
        // 频道列表显示时，方向键交给列表处理
        if (isChannelListVisible) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                hideChannelList();
                return true;
            }
            // 左右切换栏时，焦点落到"当前分组 / 正在播放的频道"上，
            // 而不是按几何位置就近落点（否则会误选别的分组、频道列表随之跳变）
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && isFocusIn(channelListView)) {
                focusListItem(groupListView, groupAdapter.getSelectedIndex());
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && isFocusIn(groupListView)) {
                focusListItem(channelListView, playingIndexInBrowsingGroup());
                return true;
            }
            return super.onKeyDown(keyCode, event);
        }

        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
                switchToPrevChannel();
                return true;

            case KeyEvent.KEYCODE_DPAD_DOWN:
                switchToNextChannel();
                return true;

            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                // 长按左/右：打开线路管理；短按：切换上/下一个源（在 onKeyUp 处理短按）
                if (event != null) {
                    event.startTracking();
                }
                return true;

            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                // 长按 OK 显示节目单，短按打开频道列表（在 onKeyUp 处理短按）
                if (event != null) {
                    event.startTracking();
                }
                return true;

            case KeyEvent.KEYCODE_GUIDE:
            case KeyEvent.KEYCODE_PROG_GREEN:
                // 部分遥控器的节目单 / 绿键
                showEpgDialog();
                return true;

            case KeyEvent.KEYCODE_MENU:
                openSettings();
                return true;

            case KeyEvent.KEYCODE_BACK:
                showExitDialog();
                return true;

            case KeyEvent.KEYCODE_INFO:
                showCurrentChannelInfo();
                return true;

            case KeyEvent.KEYCODE_0:
            case KeyEvent.KEYCODE_1:
            case KeyEvent.KEYCODE_2:
            case KeyEvent.KEYCODE_3:
            case KeyEvent.KEYCODE_4:
            case KeyEvent.KEYCODE_5:
            case KeyEvent.KEYCODE_6:
            case KeyEvent.KEYCODE_7:
            case KeyEvent.KEYCODE_8:
            case KeyEvent.KEYCODE_9:
                handleNumInput(keyCode - KeyEvent.KEYCODE_0);
                return true;

            default:
                break;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyLongPress(int keyCode, KeyEvent event) {
        try {
            return handleKeyLongPress(keyCode, event);
        } catch (Exception e) {
            Timber.w(e, "长按处理异常 keyCode=%d", keyCode);
            return super.onKeyLongPress(keyCode, event);
        }
    }

    private boolean handleKeyLongPress(int keyCode, KeyEvent event) {
        if (isChannelListVisible) {
            return super.onKeyLongPress(keyCode, event);
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            // 长按 OK：显示节目单
            okLongPressed = true;
            showEpgDialog();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            // 长按左/右：打开当前频道线路管理
            sourceKeyLongPressed = true;
            showSourceManageDialog(channelManager.getCurrentChannel());
            return true;
        }
        return super.onKeyLongPress(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        try {
            return handleKeyUp(keyCode, event);
        } catch (Exception e) {
            Timber.w(e, "按键处理异常 keyCode=%d", keyCode);
            return super.onKeyUp(keyCode, event);
        }
    }

    private boolean handleKeyUp(int keyCode, KeyEvent event) {
        if (isChannelListVisible) {
            return super.onKeyUp(keyCode, event);
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            if (okLongPressed) {
                okLongPressed = false; // 长按已处理
                return true;
            }
            // 短按 OK：打开频道列表
            toggleChannelList();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            if (sourceKeyLongPressed) {
                sourceKeyLongPressed = false;
                return true;
            }
            switchToPrevSource();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (sourceKeyLongPressed) {
                sourceKeyLongPressed = false;
                return true;
            }
            switchToNextSource();
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    // ============ 频道切换 ============

    private void switchToNextChannel() {
        LiveChannel channel = channelManager.nextChannel();
        if (channel != null) playChannel(channel);
    }

    private void switchToPrevChannel() {
        LiveChannel channel = channelManager.prevChannel();
        if (channel != null) playChannel(channel);
    }

    private void switchToNextSource() {
        LiveChannel channel = channelManager.getCurrentChannel();
        if (channel != null && channel.switchToNextSource()) {
            playChannel(channel, true);
            Toast.makeText(this, "切换到源 " + (channel.getSourceIndex() + 1)
                    + "/" + channel.getSourceCount(), Toast.LENGTH_SHORT).show();
        }
    }

    private void switchToPrevSource() {
        LiveChannel channel = channelManager.getCurrentChannel();
        if (channel != null && channel.switchToPrevSource()) {
            playChannel(channel, true);
            Toast.makeText(this, "切换到源 " + (channel.getSourceIndex() + 1)
                    + "/" + channel.getSourceCount(), Toast.LENGTH_SHORT).show();
        }
    }

    /** 数字键快速换台（按全局序号） */
    private void handleNumInput(int num) {
        // 限制最长 5 位，避免 Integer.parseInt 溢出与 StringBuilder 无限累积
        if (numInputBuilder.length() >= 5) {
            numInputBuilder.setLength(0);
        }
        numInputBuilder.append(num);
        if (tvInputNum != null) {
            tvInputNum.setVisibility(View.VISIBLE);
            tvInputNum.setText(numInputBuilder.toString());
        }

        if (numInputRunnable != null) {
            handler.removeCallbacks(numInputRunnable);
        }

        numInputRunnable = () -> {
            try {
                int channelNum = Integer.parseInt(numInputBuilder.toString());
                switchToChannelByNum(channelNum);
            } catch (NumberFormatException ignored) {
            }
            numInputBuilder.setLength(0);
            if (tvInputNum != null) tvInputNum.setVisibility(View.GONE);
        };

        handler.postDelayed(numInputRunnable, NUM_INPUT_DELAY);
    }

    private void switchToChannelByNum(int num) {
        int index = 0;
        List<ChannelGroup> groups = channelManager.getChannelGroups();
        for (int g = 0; g < groups.size(); g++) {
            ChannelGroup group = groups.get(g);
            for (int c = 0; c < group.getChannels().size(); c++) {
                index++;
                if (index == num) {
                    LiveChannel channel = group.getChannels().get(c);
                    if (channelManager.selectChannel(channel)) playChannel(channel);
                    return;
                }
            }
        }
        Toast.makeText(this, "未找到频道 " + num, Toast.LENGTH_SHORT).show();
    }

    // ============ UI 显示 ============

    private void updateRouteSpeed() {
        if (tvSpeedInfo == null) return;
        SpeedTestResult result = route == null ? null : speedTestEngine.getCachedResult(route.url);
        if (result != null && result.isAvailable() && Hawk.get(HawkConfig.LIVE_SHOW_SPEED_INFO, true)) {
            tvSpeedInfo.setText(String.format(result.isDetailed() ? "%.0f KB/s" : "初筛 %.0f KB/s", result.getSpeed()));
            tvSpeedInfo.setVisibility(View.VISIBLE);
        } else {
            tvSpeedInfo.setVisibility(View.GONE);
        }
    }

    private void showChannelInfo(LiveChannel channel) {
        if (channelInfoPanel == null || channel == null || !isAlive()) return;

        if (tvChannelName != null) tvChannelName.setText(channel.getChannelName());
        if (tvChannelNum != null) tvChannelNum.setText(channel.getGroupName());
        if (tvSourceInfo != null) {
            tvSourceInfo.setText(sourceDescription(channel));
        }
        if (ivInfoFavorite != null) {
            // 频道级收藏已移除，隐藏该星标
            ivInfoFavorite.setVisibility(View.GONE);
        }
        if (ivInfoLogo != null) {
            try {
                if (channel.getLogoUrl() != null && !channel.getLogoUrl().isEmpty() && isAlive()) {
                    Glide.with(this).load(channel.getLogoUrl())
                            .placeholder(R.drawable.ic_launcher)
                            .error(R.drawable.ic_launcher)
                            .into(ivInfoLogo);
                } else {
                    ivInfoLogo.setImageResource(R.drawable.ic_launcher);
                }
            } catch (Exception e) {
                Timber.w(e, "加载台标失败");
            }
        }
        updateRouteSpeed();
        if (tvEpgInfo != null) {
            String epg = channel.getCurrentEpgInfo();
            tvEpgInfo.setVisibility(epg != null && !epg.isEmpty() ? View.VISIBLE : View.GONE);
            if (epg != null) tvEpgInfo.setText(epg);
        }

        boolean showInfo = Hawk.get(HawkConfig.LIVE_SHOW_CHANNEL_INFO, true);
        if (!showInfo) {
            channelInfoPanel.setVisibility(View.GONE);
            return;
        }

        if (channelInfoPanel.getVisibility() != View.VISIBLE) {
            channelInfoPanel.setVisibility(View.VISIBLE);
            channelInfoPanel.startAnimation(android.view.animation.AnimationUtils
                    .loadAnimation(this, R.anim.info_slide_up));
        }

        if (hideChannelInfoRunnable != null) {
            handler.removeCallbacks(hideChannelInfoRunnable);
        }
        int duration = Hawk.get(HawkConfig.LIVE_CHANNEL_INFO_DURATION, 5) * 1000;
        hideChannelInfoRunnable = this::hideChannelInfoAnimated;
        handler.postDelayed(hideChannelInfoRunnable, duration);
    }

    private void hideChannelInfoAnimated() {
        if (channelInfoPanel == null || channelInfoPanel.getVisibility() != View.VISIBLE) return;
        try {
            android.view.animation.Animation out = android.view.animation.AnimationUtils
                    .loadAnimation(this, R.anim.info_slide_down);
            out.setAnimationListener(new android.view.animation.Animation.AnimationListener() {
                @Override public void onAnimationStart(android.view.animation.Animation a) {}
                @Override public void onAnimationRepeat(android.view.animation.Animation a) {}
                @Override public void onAnimationEnd(android.view.animation.Animation a) {
                    try {
                        if (channelInfoPanel != null) channelInfoPanel.setVisibility(View.GONE);
                    } catch (Exception ignore) {}
                }
            });
            channelInfoPanel.startAnimation(out);
        } catch (Exception e) {
            // 动画加载失败直接隐藏
            channelInfoPanel.setVisibility(View.GONE);
        }
    }

    private void showCurrentChannelInfo() {
        LiveChannel channel = channelManager.getCurrentChannel();
        if (channel != null) showChannelInfo(channel);
    }

    private void toggleChannelList() {
        if (isChannelListVisible) {
            hideChannelList();
        } else {
            showChannelList();
        }
    }

    private void showChannelList() {
        if (channelListPanel == null || !dataLoaded) return;
        refreshGroupAdapter();
        if (groupListView != null) groupListView.scrollToPosition(browsingGroupIndex);
        channelListPanel.setVisibility(View.VISIBLE);
        channelListPanel.startAnimation(android.view.animation.AnimationUtils
                .loadAnimation(this, R.anim.panel_slide_in_left));
        // 触发列表逐项进入动画
        if (channelListView.getLayoutAnimation() != null) {
            channelListView.scheduleLayoutAnimation();
        }
        isChannelListVisible = true;
        // 聚焦到正在播放的频道（不在可见范围时先滚动过去）
        focusListItem(channelListView, playingIndexInBrowsingGroup());
    }

    /** 正在播放的频道在当前浏览分组中的位置；不在该分组则返回 0 */
    private int playingIndexInBrowsingGroup() {
        return browsingGroupIndex == channelManager.getCurrentGroupIndex()
                ? Math.max(0, channelManager.getCurrentChannelIndex()) : 0;
    }

    private boolean isFocusIn(RecyclerView rv) {
        View focused = getCurrentFocus();
        return rv != null && focused != null && (focused == rv || rv.findContainingItemView(focused) != null);
    }

    /** 聚焦列表指定位置；条目尚未布局时先滚动到该位置再聚焦 */
    private void focusListItem(RecyclerView rv, int position) {
        if (rv == null || rv.getAdapter() == null) return;
        int count = rv.getAdapter().getItemCount();
        if (count == 0) {
            rv.requestFocus();
            return;
        }
        final int pos = Math.max(0, Math.min(position, count - 1));
        RecyclerView.ViewHolder vh = rv.findViewHolderForAdapterPosition(pos);
        if (vh != null) {
            vh.itemView.requestFocus();
            return;
        }
        rv.scrollToPosition(pos);
        rv.post(() -> {
            RecyclerView.ViewHolder h = rv.findViewHolderForAdapterPosition(pos);
            if (h != null) {
                h.itemView.requestFocus();
            } else {
                rv.requestFocus();
            }
        });
    }

    private void hideChannelList() {
        if (channelListPanel == null) return;
        try {
            android.view.animation.Animation out = android.view.animation.AnimationUtils
                    .loadAnimation(this, R.anim.panel_slide_out_left);
            out.setAnimationListener(new android.view.animation.Animation.AnimationListener() {
                @Override public void onAnimationStart(android.view.animation.Animation a) {}
                @Override public void onAnimationRepeat(android.view.animation.Animation a) {}
                @Override public void onAnimationEnd(android.view.animation.Animation a) {
                    try {
                        if (channelListPanel != null) channelListPanel.setVisibility(View.GONE);
                    } catch (Exception ignore) {}
                }
            });
            channelListPanel.startAnimation(out);
        } catch (Exception e) {
            channelListPanel.setVisibility(View.GONE);
        }
        isChannelListVisible = false;
    }

    private void showLoading(boolean show) {
        if (loadingProgress != null) {
            loadingProgress.setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    private void showError(String message) {
        if (isFinishing() || isDestroyed()) return;
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    /**
     * 安全弹出对话框：Activity 已在关闭/销毁时 show() 会抛 BadTokenException，
     * 异步回调（拉源、测速、换源失败）里弹窗尤其容易撞上。
     */
    private void showDialogSafely(AlertDialog.Builder builder) {
        if (!isAlive()) return;
        try {
            builder.show();
        } catch (Exception e) {
            Timber.w(e, "显示对话框失败");
        }
    }

    /** Activity 是否仍处于可安全操作 UI 的存活状态 */
    private boolean isAlive() {
        return !isFinishing() && !isDestroyed();
    }

    private void showExitDialog() {
        if (!isAlive()) return;
        showDialogSafely(new AlertDialog.Builder(this)
                .setTitle("退出直播")
                .setMessage("确定要退出吗？")
                .setPositiveButton("确定", (dialog, which) -> finish())
                .setNegativeButton("取消", null)
                );
    }

    private void openSettings() {
        Intent intent = new Intent(this, LiveSettingsActivity.class);
        startActivity(intent);
    }

    // ============ 线路（源）管理：置顶 / 删除拉黑 ============

    /**
     * 弹出指定频道的线路列表，可对单条线路置顶或删除并加入黑名单（仅该频道内生效）。
     */
    private void showSourceManageDialog(final LiveChannel channel) {
        if (!isAlive()) return;
        if (channel == null) {
            Toast.makeText(this, "当前无频道", Toast.LENGTH_SHORT).show();
            return;
        }
        SpeedTestEngine.DisplaySettings settings = new SpeedTestEngine.DisplaySettings();
        speedTestEngine.applyMetrics(channel, settings);
        final List<String> urls = channel.getSourceUrls();
        if (urls == null || urls.isEmpty()) {
            Toast.makeText(this, "该频道无可用线路", Toast.LENGTH_SHORT).show();
            return;
        }

        int playingIdx = channel.getSourceIndex();
        final int count = urls.size();
        CharSequence[] items = new CharSequence[count];
        for (int i = 0; i < count; i++) {
            boolean isPlaying = i == playingIdx;
            String target = urls.get(i);
            MulticastEndpoint ep = MulticastEndpoint.parse(target);
            if (ep != null) {
                if (isPlaying && channel == playingChannel && route != null) target = route.url;
                else {
                    PlaybackRoute candidate = PlaybackRoute.choose(java.util.Collections.singletonList(target),
                            null, false, nativeMulticast, udpxy, java.util.Collections.emptySet(),
                            url -> speedTestEngine.isCooling(url, useTestCooldown),
                            MulticastCircuit.NETWORK.blocked(SystemClock.elapsedRealtime()), NetworkDefaults.preferHttp());
                    if (candidate != null) target = candidate.url;
                }
            }
            String state = speedTestEngine.isCooling(target, useTestCooldown) ? "（冷却中）" : "";
            PlaybackHistory.Rating rating = speedTestEngine.rating(target, settings);
            SpeedTestResult probe = speedTestEngine.getCachedResult(target);
            String info = rating.playback < 0 && probe == null ? "" : " · 综合 " + rating.score;
            if (probe != null) info += (probe.isDetailed() ? " · 精测 " : " · 初筛 ") + probe.getQualityScore();
            if (rating.playback >= 0) info += " · 实播 " + rating.playback;
            items[i] = (isPlaying ? "▶ " : "   ") + "线路 " + (i + 1) + info + state
                    + "\n" + shortUrl(urls.get(i));
        }

        try {
            showDialogSafely(new AlertDialog.Builder(this)
                    .setTitle(channel.getChannelName() + " · 线路管理（共 " + count + " 条）")
                    .setItems(items, (dialog, which) -> {
                        if (which >= 0 && which < count) {
                            showSingleSourceActionDialog(channel, which, urls.get(which));
                        }
                    })
                    .setNegativeButton("关闭", null)
                    );
        } catch (Exception e) {
            Timber.w(e, "显示线路管理对话框失败");
        }
    }

    private void playManagedChannel(LiveChannel channel) {
        if (channelManager.selectChannel(channel)) {
            playChannel(channel, true);
        } else {
            Toast.makeText(this, "频道列表已更新，请重新选择", Toast.LENGTH_SHORT).show();
        }
    }

    /** 针对某条线路的操作菜单：置顶 / 删除并拉黑 / 切换播放 */
    private void showSingleSourceActionDialog(final LiveChannel channel, final int sourceIndex,
                                              final String url) {
        if (!isAlive() || channel == null || url == null) return;
        String[] actions = {"播放此线路", "置顶此线路", "删除并加入黑名单"};
        showDialogSafely(new AlertDialog.Builder(this)
                .setTitle("线路 " + (sourceIndex + 1))
                .setItems(actions, (dialog, which) -> {
                    switch (which) {
                        case 0: // 播放此线路
                            if (!channel.selectSource(url)) {
                                Toast.makeText(this, "该线路已失效，请重新选择", Toast.LENGTH_SHORT).show();
                                return;
                            }
                            playManagedChannel(channel);
                            break;
                        case 1: // 置顶
                            if (channelManager.pinSource(channel, url)) {
                                Toast.makeText(this, "已置顶该线路", Toast.LENGTH_SHORT).show();
                                // 置顶后从首条线路开始播放
                                playManagedChannel(channel);
                            } else {
                                Toast.makeText(this, "该线路已在首位", Toast.LENGTH_SHORT).show();
                            }
                            break;
                        case 2: // 删除并拉黑
                            boolean playingRemoved = channel == playingChannel
                                    && url.equals(channel.getCurrentSourceUrl());
                            channelManager.blacklistSource(channel, url);
                            Toast.makeText(this, "已删除该线路并加入黑名单", Toast.LENGTH_SHORT).show();
                            if (channel.getSourceCount() == 0) {
                                if (playingRemoved) stopCurrentSource();
                                Toast.makeText(this, "该频道已无可用线路", Toast.LENGTH_SHORT).show();
                            } else if (playingRemoved) {
                                // 正在播放的线路被删除，切到当前索引指向的线路
                                playChannel(channel);
                            }
                            break;
                        default:
                            break;
                    }
                    refreshGroupAdapter();
                }));
    }

    /** 截短 URL 用于展示 */
    private String shortUrl(String url) {
        if (url == null) return "";
        if (url.length() <= 42) return url;
        return url.substring(0, 20) + "..." + url.substring(url.length() - 18);
    }

    // ============ 测速相关 ============

    private void checkSpeedTestOnLaunch() {
        if (speedTestChecked) return;
        speedTestChecked = true;
        if (speedTestEngine.shouldPromptOnLaunch()) {
            showSpeedTestPrompt();
        }
    }

    private void showSpeedTestPrompt() {
        if (!isAlive()) return;
        String lastTestDesc = speedTestEngine.getLastTestTimeDescription();
        showDialogSafely(new AlertDialog.Builder(this)
                .setTitle("直播源测速提醒")
                .setMessage("上次测速: " + lastTestDesc
                        + "\n已超过设定的测速周期，是否立即测速？"
                        + "\n（只测新增和到期线路，播放缓冲时暂停）")
                .setPositiveButton("立即测速", (dialog, which) -> startBackgroundSpeedTest())
                .setNegativeButton("稍后再说", null)
                .setNeutralButton("不再提醒", (dialog, which) ->
                        Hawk.put(HawkConfig.SPEED_TEST_MODE, HawkConfig.SPEED_MODE_MANUAL))
                );
    }

    private void startBackgroundSpeedTest() {
        if (speedTestBar != null) {
            speedTestBar.setVisibility(View.VISIBLE);
        }
        BackgroundSpeedTestService.startSpeedTest(this, channelManager.getAllChannelsFlat());
    }

    // ============ EventBus 事件处理 ============

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onSpeedTestProgress(BackgroundSpeedTestService.SpeedTestProgressEvent event) {
        if (speedTestBar != null) speedTestBar.setVisibility(View.VISIBLE);
        if (speedTestProgress != null) {
            speedTestProgress.setMax(event.total);
            speedTestProgress.setProgress(event.current);
        }
        if (tvSpeedTestInfo != null) {
            tvSpeedTestInfo.setText(String.format("测速中: %s (%d/%d)",
                    event.channelName, event.current, event.total));
        }
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onSpeedTestComplete(BackgroundSpeedTestService.SpeedTestCompleteEvent event) {
        if (!isAlive()) return;
        if (speedTestBar != null) speedTestBar.setVisibility(View.GONE);
        if (!event.cancelled) {
            int available = 0;
            for (SpeedTestResult r : event.results) {
                if (r.isAvailable()) available++;
            }
            if (resumed) Toast.makeText(this, event.results.isEmpty() ? "测速缓存有效，无需重复检测" : String.format("测速完成: %d/%d 个源可用",
                    available, event.results.size()), Toast.LENGTH_SHORT).show();
            updateRouteSpeed();
            // 刷新列表以反映最新速度排序
            refreshGroupAdapter();
        }
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onSpeedTestError(BackgroundSpeedTestService.SpeedTestErrorEvent event) {
        if (speedTestBar != null) speedTestBar.setVisibility(View.GONE);
        if (resumed) Toast.makeText(this, "测速失败: " + event.errorMsg, Toast.LENGTH_SHORT).show();
    }
}
