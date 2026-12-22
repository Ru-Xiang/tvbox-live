package com.github.tvbox.osc.ui.dialog;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.service.ConfigHttpServer;
import com.github.tvbox.osc.util.NetworkUtil;
import com.github.tvbox.osc.util.QrCodeUtil;

import timber.log.Timber;

/**
 * 扫码配置弹窗封装
 *
 * 启动局域网内置 HTTP 服务器并展示二维码，手机扫码即可在网页编辑配置。
 * 设置页与首次打开的播放页共用，统一管理服务器生命周期。
 */
public class ScanConfigDialog {

    public interface OnConfigSavedCallback {
        void onConfigSaved();
    }

    private final Activity activity;
    private ConfigHttpServer configServer;
    private AlertDialog dialog;

    /** NanoHTTPD socket 读取超时（毫秒） */
    private static final int SOCKET_TIMEOUT = 5000;

    public ScanConfigDialog(Activity activity) {
        this.activity = activity;
    }

    /**
     * 显示扫码配置弹窗
     *
     * @param title    弹窗标题（为 null 时使用布局默认标题）
     * @param callback 手机端提交配置后的回调（已在主线程）
     */
    public void show(String title, OnConfigSavedCallback callback) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        String ip = NetworkUtil.getLocalIpAddress();
        if (ip == null) {
            Toast.makeText(activity, "未获取到局域网地址，请检查网络连接", Toast.LENGTH_LONG).show();
            return;
        }

        int port = ConfigHttpServer.DEFAULT_PORT;
        try {
            // 先关闭旧弹窗并停掉旧服务器，避免弹窗叠加、端口占用
            dismissAndStop();
            configServer = new ConfigHttpServer(port);
            configServer.setOnConfigSavedListener(() -> activity.runOnUiThread(() -> {
                if (callback != null) callback.onConfigSaved();
            }));
            configServer.start(SOCKET_TIMEOUT, false);
        } catch (Exception e) {
            Timber.e(e, "启动配置服务器失败");
            Toast.makeText(activity, "启动配置服务失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }

        String url = "http://" + ip + ":" + port + "/";
        View view = LayoutInflater.from(activity).inflate(R.layout.dialog_qr_config, null);
        if (title != null) {
            TextView tvTitle = view.findViewById(R.id.tv_qr_title);
            if (tvTitle != null) tvTitle.setText(title);
        }
        ImageView ivQr = view.findViewById(R.id.iv_qr_code);
        TextView tvUrl = view.findViewById(R.id.tv_qr_url);
        tvUrl.setText(url);
        Bitmap qr = QrCodeUtil.createQrCode(url, 480);
        if (qr != null) ivQr.setImageBitmap(qr);

        // OnDismiss 是异步回调的，只允许停掉属于本弹窗的那台服务器
        final ConfigHttpServer ownServer = configServer;
        dialog = new AlertDialog.Builder(activity)
                .setView(view)
                .setPositiveButton("完成", null)
                .setOnDismissListener(d -> {
                    if (configServer == ownServer) stopServer();
                })
                .create();
        try {
            dialog.show();
        } catch (Exception e) {
            // Activity 正在关闭时 show 会抛 BadTokenException：停掉刚启动的服务器
            Timber.w(e, "显示扫码配置弹窗失败");
            dismissAndStop();
        }
    }

    /** 关闭弹窗并停止服务器（在 Activity 的 onDestroy 中调用以释放资源） */
    public void dismissAndStop() {
        if (dialog != null && dialog.isShowing()) {
            try {
                dialog.dismiss();
            } catch (Exception ignored) {
            }
        }
        dialog = null;
        stopServer();
    }

    private void stopServer() {
        if (configServer != null) {
            try {
                configServer.stop();
            } catch (Exception ignored) {
            }
            configServer = null;
        }
    }
}
