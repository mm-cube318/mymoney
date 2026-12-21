package com.mmcube.mymoney;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * v0.3.9 开机 / 覆盖安装后自动拉起常驻服务；同时让应用出现在系统“自启动管理”清单里。
 * 只做拉起常驻服务与请求监听重绑，不读取任何数据。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (context == null || intent == null) return;
            String action = intent.getAction();
            if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                    && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                    && !"android.intent.action.QUICKBOOT_POWERON".equals(action)) {
                return;
            }
            Context app = context.getApplicationContext();
            if (PayNotifyListener.isEnabled(app) || PayNotifyListener.isAccessibilityEnabled(app)) {
                KeepAliveService.start(app);
            }
        } catch (Throwable ignored) {
        }
    }
}
