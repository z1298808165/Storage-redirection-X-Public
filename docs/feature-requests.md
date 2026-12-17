# 功能建议跟踪（Feature Requests）

本文件公开跟踪来自 Issue 的功能建议及其处理进展，便于报告者与用户了解每条建议的当前状态与结论。

## 状态定义

| 状态 | 含义 |
| --- | --- |
| 待评估 | 新登记条目的默认状态，尚未给出结论 |
| 计划中 | 已决定实现，尚未随版本发布 |
| 暂缓 | 有价值但当前不做；备注注明重启评估的条件或时点 |
| 已实现 | 已随版本发布；备注注明版本与对应 commit |
| 不考虑 | 明确不实现；备注说明理由（设计边界、与既有功能重叠等） |

## 维护说明

- 编号 `FR-NNN` 全局递增、不复用；
- 「来源」为 Issue 或评论的永久链接，可直达讨论上下文；
- 状态变更在「备注」追加原因与决策日期，不删除历史记录；
- 建议实现发布后，在「备注」回填版本与 commit，并在对应 Issue 中回复建议者；
- 「不考虑」条目的理由写在备注；需要展开设计依据时在对应 Issue 中讨论；
- 欢迎在 Issue 中继续提出功能建议，会登记到本表统一跟踪。

## 跟踪表

| 编号 | 功能建议 | 建议者 | 来源 | 提出日期 | 状态 | 备注 |
| --- | --- | --- | --- | --- | --- | --- |
| FR-001 | 应用列表添加刷新按钮 | [yqk100](https://github.com/yqk100) | [Issue #1](https://github.com/z1298808165/Storage-redirection-X-Public/issues/1) | 2026-10-24 | 已实现 | 2.2.0-ci.1，commit `6bed6761`（应用列表标题栏新增常驻刷新按钮）；建议者评论中顺带反馈的「新装应用自动开启存储定向失效」同版一并修复；Issue #1 已关闭（2026-10-26） |
| FR-002 | 监视记录页查看时自动刷新并回到顶部最新 | [Oosl](https://github.com/Oosl) | [Issue #2 评论](https://github.com/z1298808165/Storage-redirection-X-Public/issues/2#issuecomment-6487944785) | 2026-10-29 | 已实施 | 进入页面时回到顶部；停留期间的自动刷新不动滚动位置（2026-11-28） |
| FR-003 | 监视记录按应用合并折叠展示 | [Oosl](https://github.com/Oosl) | [Issue #2 评论](https://github.com/z1298808165/Storage-redirection-X-Public/issues/2#issuecomment-6487944785) | 2026-10-29 | 已实施 | 「明细 / 按应用」视图切换，选择持久化在 UiPreferences.logsGroupedByApp（2026-11-28） |
| FR-004 | FuseFixer 对未开启重定向的应用也全局生效 | [Oosl](https://github.com/Oosl) | [Issue #24](https://github.com/z1298808165/Storage-redirection-X-Public/issues/24) | 2026-12-12 | 已实现 | 2.3.2-ci.21 首版清理后仍会因原始专用目录路径继续交给 Java 判定而暴露；回归修复在清理后命中裸 `Android/data`、`Android/obb` 时直接拒绝，且不再为该形态安装 BPF backing，同时移除非必要 user 路径 hook；系统 UID 与 FuseDaemon 自身 UID 保持 AOSP 原判定；待新构建与建议者复测后再回填版本和提交；2026-12-17：2.3.2-ci.23（commit `36ac8f5b`）补齐共享宿主 `monitor_only`/`mapping_mode_only` 的原生私有目录语义、前 2~3 段零宽/大小写归一化、裸目录 `stat/access` 与 `opendir` EACCES 分级、映射优先与目录缓存跨 UID 隔离，并加固 MediaProvider 核心 hook 判定与 Android 17 开机补装武装；Android 15/16/17 CI 测试流全部通过，Issue #24 已回复并关闭（2026-12-17） |
