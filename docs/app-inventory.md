# 管理 App 应用清单

本文面向维护管理 App 应用列表的开发者，说明清单查询、跨进程传输与首屏缓存之间的边界。用户侧的多用户切换与刷新操作见 [README](../README.md)；构建和测试命令见[构建流程](build-process.md)。

## 查询路径

`SrxRepository` 通过 `PackageInventory` 读取 Android 用户和应用信息。默认实现 `RootInventoryClient` 绑定 `AppInventoryService`：连接状态在主线程管理，Binder 调用和管道读取在 IO dispatcher 执行。同一绑定可供并发查询复用；连接未建立或 Binder 断开时解除绑定，已连接时的普通查询异常不主动解除绑定。

用户身份由 Android 用户 ID 与 serial number 共同表示。`listUsers()` 返回交替排列的 ID/serial 数组；客户端拒绝空数组、奇数长度、负数、越界 ID 和重复 ID。查询把选中的 ID 与 serial 一并发给服务端，服务端在读取包清单前后复核该身份，避免查询期间用户被删除或身份发生变化。

`query()` 接收包名集合和 `all` 标记。`all=true` 时先读取该用户的已安装应用，再补查请求集合中尚未出现在清单里的包；`all=false` 时只查请求集合。服务端验证包名、包名唯一性和 UID 所属用户；应用标签读取遇到 `Resources.NotFoundException` 时回退到包名。仓库再把返回清单与该用户已配置的包名合并，因此已配置但当前未安装的应用仍可作为未安装配置项显示。

## 管道协议与失败边界

查询结果通过 reliable `ParcelFileDescriptor` pipe 传输，不把完整应用清单放进 Binder transaction。每条记录包含包名、标签、系统应用标记和 `ApplicationInfo` 的 Parcel 字节；头部携带用户 ID、serial 和记录数，末尾带结束标记。读取端同时校验用户身份、包名、重复项、UID 归属、记录大小、结束标记及 EOF；不完整或附带额外数据的响应都会整体拒绝。

读取端接受的记录数上限为 100,000，单条 Parcel 上限为 1 MiB。服务端写入异常通过 pipe 的错误状态返回，并在写入结束后关闭描述符；客户端连接等待最多 15 秒，管道读取默认最多 30 秒。读取超时或协程取消会关闭 pipe 并等待读取任务结束，避免留下仍阻塞在管道上的协程。相关实现见 [AIDL 接口](../app/src/main/aidl/org/srx/manager/data/IAppInventory.aidl)、[管道协议](../app/src/main/java/org/srx/manager/data/PackageInventory.kt)、[RootService](../app/src/main/java/org/srx/manager/data/AppInventoryService.kt) 和[客户端](../app/src/main/java/org/srx/manager/data/RootInventoryClient.kt)。

## 首屏快照

刷新先读取 Android 用户身份，再按 `(user ID, serial)` 查询进程内缓存或磁盘快照，用可用快照先填充首屏，然后执行完整清单查询。只有完整查询成功后，仓库才替换磁盘快照；失败时保留上一次已确认的快照。用户切换会取消旧列表任务并清空旧用户的列表状态，查询结果发布前还会确认当前选择仍是原用户。

磁盘快照位于应用 cache 目录下，每个用户单独保存。快照只序列化列表展示和配置状态字段，不把 PackageManager 返回的 `ApplicationInfo` 写入 JSON；读出的条目会在完整清单刷新后补齐。当前格式版本为 3，并绑定 Android 用户 serial；JSON 无法解析、版本不符、用户身份不符或文件大小超限时视为缓存未命中，不影响后续完整查询。安全校验失败的包名条目会被忽略。单个快照文件上限为 4 MiB；写入先生成临时文件，再以原子替换更新快照，失败只记录告警。

快照编解码与读写边界见 [AppListSnapshotStore](../app/src/main/java/org/srx/manager/data/AppListSnapshotStore.kt)，首屏预热和查询结果发布见 [SrxViewModel](../app/src/main/java/org/srx/manager/ui/SrxViewModel.kt) 与 [SrxRepository](../app/src/main/java/org/srx/manager/data/SrxRepository.kt)。
