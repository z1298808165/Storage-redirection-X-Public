package org.srx.manager.data;

import android.os.ParcelFileDescriptor;

/** 供管理 App 查询 Android 用户身份和通过 pipe 读取应用清单的内部接口。 */
interface IAppInventory {
    long[] listUsers();
    ParcelFileDescriptor query(int userId, long userSerial, in String[] packages, boolean all);
}
