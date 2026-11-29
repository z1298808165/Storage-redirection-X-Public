# 服务阶段（late_start）：补上 prog 维度，把 early 阶段只写了意图的快照定型。
# vold 早已启动，因此这里读到的属性链就是本开机的最终答案。
if [ -r "$MODDIR/fuse_bpf_state.sh" ]; then
  . "$MODDIR/fuse_bpf_state.sh"
  srx_write_fuse_bpf_state full
fi
