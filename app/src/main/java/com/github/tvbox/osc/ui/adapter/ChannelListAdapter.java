package com.github.tvbox.osc.ui.adapter;

import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.LiveChannel;

import java.util.ArrayList;
import java.util.List;

/**
 * 频道列表适配器（直播频道列表右侧栏）
 *
 * 支持：
 * - 显示台标、频道名、源数量、测速等级
 * - 收藏星标
 * - 当前播放高亮
 * - 单击播放、长按弹出收藏/黑名单菜单
 */
public class ChannelListAdapter extends RecyclerView.Adapter<ChannelListAdapter.ChannelViewHolder> {

    public interface OnChannelActionListener {
        void onChannelClick(int position, LiveChannel channel);
        void onChannelLongClick(int position, LiveChannel channel);
    }

    private final List<LiveChannel> channels = new ArrayList<>();
    private int playingIndex = -1;
    /** 首个频道的全局序号（与数字键换台编号一致） */
    private int firstNumber = 1;
    private OnChannelActionListener listener;

    private RecyclerView recyclerView;

    @Override
    public void onAttachedToRecyclerView(@NonNull RecyclerView rv) {
        super.onAttachedToRecyclerView(rv);
        recyclerView = rv;
    }

    @Override
    public void onDetachedFromRecyclerView(@NonNull RecyclerView rv) {
        super.onDetachedFromRecyclerView(rv);
        if (recyclerView == rv) recyclerView = null;
    }

    /**
     * 安全刷新：焦点回调等可能发生在 RecyclerView 布局/滚动计算期间，
     * 此时直接 notify 会抛 IllegalStateException，改为下一帧执行。
     */
    private void runNotify(Runnable notify) {
        RecyclerView rv = recyclerView;
        if (rv != null && rv.isComputingLayout()) {
            rv.post(notify);
        } else {
            notify.run();
        }
    }

    public void setOnChannelActionListener(OnChannelActionListener listener) {
        this.listener = listener;
    }

    public void setChannels(List<LiveChannel> data) {
        setChannels(data, 1);
    }

    /** @param firstNumber 列表首项的全局频道序号，用于显示可直接用数字键输入的编号 */
    public void setChannels(List<LiveChannel> data, int firstNumber) {
        // 数据替换与刷新必须同时进行：只推迟 notify 会让 RecyclerView 看到条数不一致而崩溃
        final List<LiveChannel> copy = data != null ? new ArrayList<>(data) : new ArrayList<>();
        final int first = Math.max(1, firstNumber);
        runNotify(() -> {
            this.firstNumber = first;
            channels.clear();
            channels.addAll(copy);
            notifyDataSetChanged();
        });
    }

    public void setPlayingIndex(int index) {
        final int old = playingIndex;
        playingIndex = index;
        runNotify(() -> {
            if (old >= 0 && old < channels.size()) notifyItemChanged(old);
            if (index >= 0 && index < channels.size()) notifyItemChanged(index);
        });
    }

    public LiveChannel getItem(int position) {
        if (position < 0 || position >= channels.size()) return null;
        return channels.get(position);
    }

    @NonNull
    @Override
    public ChannelViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_channel, parent, false);
        return new ChannelViewHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull ChannelViewHolder holder, int position) {
        if (position < 0 || position >= channels.size()) return;
        LiveChannel channel = channels.get(position);
        if (channel == null) return;

        holder.tvName.setText(channel.getChannelName() != null ? channel.getChannelName() : "");
        holder.tvSub.setText((firstNumber + position) + " · " + channel.getSourceCount() + " 个源");

        // 当前播放高亮
        holder.itemView.setSelected(position == playingIndex);

        // 频道级收藏已移除，不再显示星标
        holder.ivFavorite.setVisibility(View.GONE);

        // 测速等级
        double speed = channel.getBestSpeed();
        if (speed > 0) {
            holder.tvSpeed.setVisibility(View.VISIBLE);
            holder.tvSpeed.setText(speedLevel(speed));
        } else {
            holder.tvSpeed.setVisibility(View.GONE);
        }

        // 台标：Glide 在 Activity 已 destroy 时会抛 IllegalArgumentException
        try {
            if (!TextUtils.isEmpty(channel.getLogoUrl())) {
                Glide.with(holder.ivLogo.getContext())
                        .load(channel.getLogoUrl())
                        .placeholder(R.drawable.ic_launcher)
                        .error(R.drawable.ic_launcher)
                        .into(holder.ivLogo);
            } else {
                holder.ivLogo.setImageResource(R.drawable.ic_launcher);
            }
        } catch (Exception ignore) {
            holder.ivLogo.setImageResource(R.drawable.ic_launcher);
        }

        // Apple 风格聚焦放大动效；复用的视图可能残留放大状态，先复位
        resetFocusScale(holder.itemView);
        holder.itemView.setOnFocusChangeListener((v, hasFocus) -> animateFocus(v, hasFocus));

        holder.itemView.setOnClickListener(v -> {
            int pos = holder.getBindingAdapterPosition();
            if (listener != null && pos >= 0 && pos < channels.size()) {
                listener.onChannelClick(pos, channels.get(pos));
            }
        });
        holder.itemView.setOnLongClickListener(v -> {
            int pos = holder.getBindingAdapterPosition();
            if (listener != null && pos >= 0 && pos < channels.size()) {
                listener.onChannelLongClick(pos, channels.get(pos));
                return true;
            }
            return false;
        });
    }

    /** Apple 风格聚焦：平滑放大 + 抬升 */
    static void animateFocus(View v, boolean hasFocus) {
        if (v == null) return;
        try {
            float scale = hasFocus ? 1.04f : 1f;
            v.animate().scaleX(scale).scaleY(scale)
                    .translationZ(hasFocus ? 12f : 0f)
                    .setDuration(220)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.5f))
                    .start();
        } catch (Exception ignore) {}
    }

    /** 未聚焦的复用视图复位缩放/抬升，避免出现"没聚焦却放大"的条目 */
    static void resetFocusScale(View v) {
        if (v == null || v.hasFocus()) return;
        v.animate().cancel();
        v.setScaleX(1f);
        v.setScaleY(1f);
        v.setTranslationZ(0f);
    }

    private String speedLevel(double speed) {
        if (speed >= 1000) return "极速";
        if (speed >= 500) return "流畅";
        if (speed >= 200) return "正常";
        if (speed >= 50) return "较慢";
        return "卡顿";
    }

    @Override
    public int getItemCount() {
        return channels.size();
    }

    static class ChannelViewHolder extends RecyclerView.ViewHolder {
        final ImageView ivLogo;
        final ImageView ivFavorite;
        final TextView tvName;
        final TextView tvSub;
        final TextView tvSpeed;

        ChannelViewHolder(@NonNull View itemView) {
            super(itemView);
            ivLogo = itemView.findViewById(R.id.iv_channel_logo);
            ivFavorite = itemView.findViewById(R.id.iv_favorite);
            tvName = itemView.findViewById(R.id.tv_channel_name);
            tvSub = itemView.findViewById(R.id.tv_channel_sub);
            tvSpeed = itemView.findViewById(R.id.tv_channel_speed);
        }
    }
}
