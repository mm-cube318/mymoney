package com.mmcube.mymoney;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/**
 * v0.3.9 后台常驻前台服务：
 * - 用低优先级常驻通知把进程保活，降低 OriginOS / 其他 ROM 清理后台后监听被解绑的概率；
 * - 内置看门狗每 15 秒检查一次：通知监听已授权但未连接时自动 requestRebind；无障碍已开启但未连接时在通知里提示；
 * - START_STICKY：被系统回收后自动重建，并在 onStartCommand 里立即重新请求绑定。
 */
public class KeepAliveService extends Service {

    public static final String CHANNEL_ID = "listener_keepalive";
    public static final int NOTIFY_ID = 1003;
    private static final long WATCHDOG_MS = 15L * 1000L;

    private static volatile boolean sRunning = false;
    private Handler handler;
    private Runnable watchdog;

    public static boolean isRunning() {
        return sRunning;
    }

    /** 在应用处于前台时调用（MainActivity.onResume / 开机广播 / 覆盖安装广播），避免后台启动前台服务限制。 */
    public static void start(Context ctx) {
        if (ctx == null) return;
        try {
            Intent it = new Intent(ctx.getApplicationContext(), KeepAliveService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.getApplicationContext().startForegroundService(it);
            else ctx.getApplicationContext().startService(it);
        } catch (Throwable ignored) {
        }
    }

    public static void stop(Context ctx) {
        try {
            ctx.getApplicationContext().stopService(new Intent(ctx.getApplicationContext(), KeepAliveService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sRunning = true;
        createChannel();
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFY_ID, n);
            }
        } catch (Throwable ignored) {
        }
        handler = new Handler(Looper.getMainLooper());
        watchdog = new Runnable() {
            @Override
            public void run() {
                tick();
                if (handler != null) handler.postDelayed(this, WATCHDOG_MS);
            }
        };
        handler.post(watchdog);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 被系统回收后重建：立即尝试重绑
        try {
            PayNotifyListener.ensureBound(this);
        } catch (Throwable ignored) {
        }
        updateNotification();
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 用户从最近任务划掉应用时保持服务，并立刻请求重绑
        try {
            PayNotifyListener.ensureBound(this);
        } catch (Throwable ignored) {
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        sRunning = false;
        try {
            if (handler != null && watchdog != null) handler.removeCallbacks(watchdog);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void tick() {
        try {
            boolean notifEnabled = PayNotifyListener.isEnabled(this);
            if (notifEnabled && !PayNotifyListener.isLiveConnected() && !PayNotifyListener.isRebinding()) {
                PayNotifyListener.ensureBound(this);
            }
            updateNotification();
        } catch (Throwable ignored) {
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "支付监听后台常驻", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("保持支付通知监听与无障碍兜底在后台运行，清理后台后自动重连");
                ch.setShowBadge(false);
                ch.enableVibration(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
        } catch (Throwable ignored) {
        }
    }

    private String statusText() {
        try {
            boolean notifEnabled = PayNotifyListener.isEnabled(this);
            boolean conn = PayNotifyListener.isLiveConnected();
            boolean axEnabled = PayNotifyListener.isAccessibilityEnabled(this);
            boolean axConn = PayNotifyListener.isAccessibilityConnected();
            String s = "通知监听：" + (!notifEnabled ? "未授权" : (conn ? "已连接" : "重连中"));
            s += " · 无障碍：" + (!axEnabled ? "未开启" : (axConn ? "已连接" : "已开启未连接"));
            return s;
        } catch (Throwable e) {
            return "正在运行";
        }
    }

    private Notification buildNotification() {
        Intent it = new Intent(this, MainActivity.class);
        it.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, it,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String text = statusText();
        Notification.Builder bd = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return bd.setSmallIcon(R.drawable.ic_stat_money)
                .setContentTitle("我的记账 · 支付监听后台常驻")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text + "\n清理后台后会自动重连，点此返回应用查看诊断"))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(pi)
                .build();
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFY_ID, buildNotification());
        } catch (Throwable ignored) {
        }
    }
}
