package com.github.tvbox.osc.ui.adapter;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.ChannelGroup;

import java.util.ArrayList;
import java.util.List;

/**
 * 分组列表适配器（直播频道列表左侧栏）
 */
public class GroupListAdapter extends RecyclerView.Adapter<GroupListAdapter.GroupViewHolder> {

    public interface OnGroupActionListener {
        /** 分组被选中（聚焦或点击） */
        void onGroupSelected(int position, ChannelGroup group);
    }

    private final List<ChannelGroup> groups = new ArrayList<>();
    private int selectedIndex = 0;
    private OnGroupActionListener listener;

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

    public void setOnGroupActionListener(OnGroupActionListener listener) {
        this.listener = listener;
    }

    public void setGroups(List<ChannelGroup> data) {
        // 数据替换与刷新必须同时进行：只推迟 notify 会让 RecyclerView 看到条数不一致而崩溃
        final List<ChannelGroup> copy = data != null ? new ArrayList<>(data) : new ArrayList<>();
        runNotify(() -> {
            groups.clear();
            groups.addAll(copy);
            if (selectedIndex >= groups.size()) selectedIndex = 0;
            notifyDataSetChanged();
        });
    }

    public void setSelectedIndex(int index) {
        if (index < 0 || index >= groups.size() || index == selectedIndex) return;
        final int old = selectedIndex;
        selectedIndex = index;
        runNotify(() -> {
            if (old < groups.size()) notifyItemChanged(old);
            if (index < groups.size()) notifyItemChanged(index);
        });
    }

    public int getSelectedIndex() {
        return selectedIndex;
    }

    @NonNull
    @Override
    public GroupViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_group, parent, false);
        return new GroupViewHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull GroupViewHolder holder, int position) {
        if (position < 0 || position >= groups.size()) return;
        ChannelGroup group = groups.get(position);
        if (group == null) return;
        holder.tvName.setText(group.getGroupName() != null ? group.getGroupName() : "");
        holder.tvCount.setText(String.valueOf(group.getChannelCount()));
        holder.itemView.setSelected(position == selectedIndex);

        ChannelListAdapter.resetFocusScale(holder.itemView);
        holder.itemView.setOnClickListener(v -> selectAndNotify(holder.getBindingAdapterPosition()));
        holder.itemView.setOnFocusChangeListener((v, hasFocus) -> {
            ChannelListAdapter.animateFocus(v, hasFocus);
            if (hasFocus) selectAndNotify(holder.getBindingAdapterPosition());
        });
    }

    private void selectAndNotify(int position) {
        if (position < 0 || position >= groups.size()) return;
        setSelectedIndex(position);
        if (listener != null) listener.onGroupSelected(position, groups.get(position));
    }

    @Override
    public int getItemCount() {
        return groups.size();
    }

    static class GroupViewHolder extends RecyclerView.ViewHolder {
        final TextView tvName;
        final TextView tvCount;

        GroupViewHolder(@NonNull View itemView) {
            super(itemView);
            tvName = itemView.findViewById(R.id.tv_group_name);
            tvCount = itemView.findViewById(R.id.tv_group_count);
        }
    }
}
