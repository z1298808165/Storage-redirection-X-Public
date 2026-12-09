package org.srx.manager.data;

import android.os.ParcelFileDescriptor;

/** 供管理 App 查询 Android 用户身份和通过 pipe 读取应用清单的内部接口。 */
interface IAppInventory {
    long[] listUsers();
    ParcelFileDescriptor query(int userId, long userSerial, in String[] packages, boolean all);

    /**
     * 用运行时 RRO 改写目标包图标的配色资源（需要 root，服务本身已具备）。
     * colors 依次对应 ic_tile / ic_bar / ic_dot_top / ic_dot_bottom 四个 ARGB 值。
     */
    boolean applyIconOverlay(String packageName, in int[] colors);

    /**
     * 结束桌面进程，强迫它重新读取图标（桌面只在进程重建后才重读 RRO 之后的图标颜色）。
     * 只由用户手动触发（设置里的「刷新桌面图标」），不参与自动流程。
     * @return Launcher 进程是否实际收到终止信号
     */
    boolean restartLauncher();
}
