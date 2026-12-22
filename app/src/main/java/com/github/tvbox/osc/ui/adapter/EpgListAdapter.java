package com.github.tvbox.osc.ui.adapter;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.EpgProgram;

import java.util.ArrayList;
import java.util.List;

/**
 * EPG 节目单列表适配器
 *
 * 显示：时间列（起始/结束）、节目标题、当前节目高亮 + 进度条、时长/正在播 标签。
 * 只有查看"今天"时才会有当前节目高亮；其它日期全部按普通条目展示。
 */
public class EpgListAdapter extends RecyclerView.Adapter<EpgListAdapter.VH> {

    private final List<EpgProgram> programs = new ArrayList<>();
    /** 当前正在播出的节目在列表中的位置；-1 表示无（非今日或列表为空） */
    private int currentIndex = -1;
    /** 当前节目的播放进度百分比 0-100 */
    private int currentProgress = 0;

    public void setData(List<EpgProgram> data, int currentIndex, int currentProgress) {
        programs.clear();
        if (data != null) programs.addAll(data);
        this.currentIndex = currentIndex;
        this.currentProgress = Math.max(0, Math.min(100, currentProgress));
        notifyDataSetChanged();
    }

    public int getCurrentIndex() {
        return currentIndex;
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_epg, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        if (position < 0 || position >= programs.size()) return;
        EpgProgram p = programs.get(position);
        if (p == null) return;

        h.tvStart.setText(p.getStart() != null ? p.getStart() : "");
        h.tvEnd.setText(p.getEnd() != null ? p.getEnd() : "");
        h.tvTitle.setText(p.getTitle() != null ? p.getTitle() : "");

        boolean isCurrent = position == currentIndex;
        h.vNowDot.setVisibility(isCurrent ? View.VISIBLE : View.INVISIBLE);

        if (isCurrent) {
            h.itemView.setSelected(true);
            h.pbProgress.setVisibility(View.VISIBLE);
            h.pbProgress.setProgress(currentProgress);
            h.tvBadge.setVisibility(View.VISIBLE);
            h.tvBadge.setText("正在播 " + currentProgress + "%");
        } else {
            h.itemView.setSelected(false);
            h.pbProgress.setVisibility(View.GONE);
            int minutes = p.durationMinutes();
            if (minutes > 0) {
                h.tvBadge.setVisibility(View.VISIBLE);
                h.tvBadge.setText(formatDuration(minutes));
            } else {
                h.tvBadge.setVisibility(View.GONE);
            }
        }

        // 聚焦动效复用现有工具
        ChannelListAdapter.resetFocusScale(h.itemView);
        h.itemView.setOnFocusChangeListener((v, hasFocus)
                -> ChannelListAdapter.animateFocus(v, hasFocus));
    }

    private String formatDuration(int minutes) {
        if (minutes < 60) return minutes + " 分钟";
        int h = minutes / 60;
        int m = minutes % 60;
        return m == 0 ? h + " 小时" : h + " 小时 " + m + " 分";
    }

    @Override
    public int getItemCount() {
        return programs.size();
    }

    static class VH extends RecyclerView.ViewHolder {
        final View vNowDot;
        final TextView tvStart;
        final TextView tvEnd;
        final TextView tvTitle;
        final ProgressBar pbProgress;
        final TextView tvBadge;

        VH(@NonNull View itemView) {
            super(itemView);
            vNowDot = itemView.findViewById(R.id.v_now_dot);
            tvStart = itemView.findViewById(R.id.tv_epg_start);
            tvEnd = itemView.findViewById(R.id.tv_epg_end);
            tvTitle = itemView.findViewById(R.id.tv_epg_title);
            pbProgress = itemView.findViewById(R.id.pb_epg_progress);
            tvBadge = itemView.findViewById(R.id.tv_epg_badge);
        }
    }
}
