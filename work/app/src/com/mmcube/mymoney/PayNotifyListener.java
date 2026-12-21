package com.mmcube.mymoney;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 监听微信 / 支付宝的状态栏通知，解析金额与方向后放入本机待确认队列，并弹出一条确认通知。
 * 不读取聊天内容（仅 Notification extras 的 title / text / bigText / subText / textLines / ticker），不联网。
 *
 * v0.5.0：移除无障碍相关逻辑；入队后自动发“待入账确认”通知；诊断最多保留 20 条，超出自动淘汰最旧。
 */
public class PayNotifyListener extends NotificationListenerService {

    private static final String PREFS = "mymoney_pay_queue";
    private static final String KEY_QUEUE = "queue";
    private static final String KEY_SEEN = "seen";
    private static final String KEY_DIAG = "diag";
    private static final String KEY_META = "meta";
    private static final int MAX_QUEUE = 50;
    private static final int MAX_DIAG = 20;
    private static final long BURST_DEDUP_MS = 12L * 1000L;
    private static final long SEEN_KEEP_MS = 20L * 60L * 1000L;
    private static final long DIAG_KEEP_MS = 24L * 3600L * 1000L;
    public static final String PKG_SELF = "com.mmcube.mymoney";
    public static final String TEST_MARK = "MYMONEY_SELFTEST";
    public static final String CHANNEL_PENDING = "pending_pay";
    public static final int NOTIFY_ID_PENDING = 1004;
    private static final long[] REBIND_DELAYS = {0L, 1000L, 3000L, 7000L, 15000L};

    private static volatile boolean sConnected = false;
    private static volatile long sConnectedAt = 0L;
    private static boolean rebindActive = false;
    private static int rebindAttempts = 0;
    private static Handler rebindHandler;
    private static Runnable rebindTask;
    private static int idSeq = 0;

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        long now = System.currentTimeMillis();
        sConnected = true;
        sConnectedAt = now;
        cancelRebind();
        try {
            SharedPreferences sp = getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONObject meta = readObject(sp, KEY_META);
            meta.put("connected", true);
            meta.put("connectedAt", now);
            meta.put("disconnectedAt", 0L);
            meta.put("rebindAt", 0L);
            sp.edit().putString(KEY_META, meta.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onListenerDisconnected() {
        sConnected = false;
        cancelRebind();
        Context ctx = getApplicationContext();
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONObject meta = readObject(sp, KEY_META);
            meta.put("connected", false);
            meta.put("disconnectedAt", System.currentTimeMillis());
            sp.edit().putString(KEY_META, meta.toString()).apply();
        } catch (Throwable ignored) {
        }
        ensureBound(ctx);
    }

    /** 授权仍在但服务未绑定时，按退避节奏自动请求系统重绑；已连接或未授权时不做任何事。 */
    public static synchronized void ensureBound(final Context ctx) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        if (sConnected) return;
        try {
            if (!isEnabled(app)) return;
        } catch (Throwable e) {
            return;
        }
        Handler h = new Handler(Looper.getMainLooper());
        cancelRebindInternal();
        rebindHandler = h;
        rebindActive = true;
        rebindAttempts = 0;
        try {
            SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONObject meta = readObject(sp, KEY_META);
            meta.put("rebindAt", System.currentTimeMillis());
            meta.put("rebindFailedAt", 0L);
            sp.edit().putString(KEY_META, meta.toString()).apply();
        } catch (Throwable ignored) {
        }
        rebindTask = new Runnable() {
            @Override
            public void run() {
                if (sConnected) {
                    cancelRebindInternal();
                    return;
                }
                try {
                    requestRebind(new ComponentName(app, PayNotifyListener.class));
                } catch (Throwable ignored) {
                }
                rebindAttempts++;
                try {
                    SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                    JSONObject meta = readObject(sp, KEY_META);
                    meta.put("rebindAttempts", rebindAttempts);
                    sp.edit().putString(KEY_META, meta.toString()).apply();
                } catch (Throwable ignored) {
                }
                if (rebindAttempts < REBIND_DELAYS.length) {
                    long next = REBIND_DELAYS[rebindAttempts] - REBIND_DELAYS[rebindAttempts - 1];
                    if (rebindHandler != null && rebindTask != null) {
                        rebindHandler.postDelayed(rebindTask, Math.max(0L, next));
                    }
                } else {
                    rebindActive = false;
                    rebindHandler = null;
                    rebindTask = null;
                    try {
                        SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                        JSONObject meta = readObject(sp, KEY_META);
                        meta.put("rebindFailedAt", System.currentTimeMillis());
                        sp.edit().putString(KEY_META, meta.toString()).apply();
                    } catch (Throwable ignored) {
                    }
                }
            }
        };
        h.post(rebindTask);
    }

    public static boolean isLiveConnected() {
        return sConnected;
    }

    public static boolean isRebinding() {
        return rebindActive;
    }

    public static synchronized void cancelRebind() {
        cancelRebindInternal();
        rebindActive = false;
    }

    private static void cancelRebindInternal() {
        try {
            if (rebindHandler != null && rebindTask != null) {
                rebindHandler.removeCallbacks(rebindTask);
            }
        } catch (Throwable ignored) {
        }
        rebindHandler = null;
        rebindTask = null;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        boolean selfTest = PKG_SELF.equals(pkg);
        if (!selfTest && !PayNotifyParser.PKG_WECHAT.equals(pkg) && !PayNotifyParser.PKG_ALIPAY.equals(pkg)) return;

        Context ctx = getApplicationContext();
        String title = "";
        String text = "";
        String big = "";
        String sub = "";
        String lines = "";
        String ticker = "";
        try {
            Notification n = sbn.getNotification();
            if (n != null) {
                Bundle extras = n.extras;
                if (extras != null) {
                    title = str(extras.getCharSequence(Notification.EXTRA_TITLE));
                    if (title.isEmpty()) title = str(extras.getCharSequence(Notification.EXTRA_TITLE_BIG));
                    text = str(extras.getCharSequence(Notification.EXTRA_TEXT));
                    big = str(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
                    sub = str(extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
                    lines = joinLines(extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES));
                }
                if (n.tickerText != null) ticker = n.tickerText.toString();
            }
        } catch (Throwable ignored) {
        }

        long now = System.currentTimeMillis();
        if (selfTest) {
            String body = firstNonEmpty(text, big, sub, lines, ticker);
            if ((title + " " + body).contains(TEST_MARK) || (title + " " + body).contains("自检测试")) {
                try {
                    synchronized (PayNotifyListener.class) {
                        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                        JSONArray diag = appendDiag(sp, pkg, title, body, 0, "test-ok", now);
                        SharedPreferences.Editor ed = sp.edit();
                        ed.putString(KEY_DIAG, diag.toString());
                        JSONObject meta = readObject(sp, KEY_META);
                        meta.put("selfTestAt", now);
                        meta.put("lastEventAt", now);
                        meta.put("lastPkg", pkg);
                        meta.put("lastOutcome", "test-ok");
                        ed.putString(KEY_META, meta.toString());
                        ed.apply();
                    }
                } catch (Throwable ignored) {
                }
            }
            return;
        }

        try {
            PayNotifyParser.Decision d = PayNotifyParser.parse(pkg, title, text, big, sub, lines, ticker);
            String notifKey = sbn.getKey() == null ? (pkg + ":" + now) : sbn.getKey();
            long postTs = sbn.getPostTime() > 0 ? sbn.getPostTime() : now;
            handleParsed(ctx, pkg, d.source, title, firstNonEmpty(text, big, sub, lines, ticker), notifKey, postTs, now, d);
        } catch (Throwable e) {
            try {
                synchronized (PayNotifyListener.class) {
                    SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                    JSONArray diag = appendDiag(sp, pkg, title, firstNonEmpty(text, big, sub, lines, ticker), 0, "error", now);
                    sp.edit().putString(KEY_DIAG, diag.toString()).apply();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static synchronized void handleParsed(Context ctx, String pkg, String source,
                                                  String title, String text, String notifKey, long postTs, long now,
                                                  PayNotifyParser.Decision d) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String outcome = d.reason;
            boolean enqueued = false;
            JSONArray nextQueue = null;
            if (d.accepted) {
                JSONArray queue = readArray(sp, KEY_QUEUE);
                JSONArray seen = pruneArray(readArray(sp, KEY_SEEN), now - 24L * 3600L * 1000L);
                String anchor = notifKey + "|" + fmtAmount(d.amount) + "|" + d.direction;

                for (int i = 0; i < queue.length(); i++) {
                    JSONObject o = queue.optJSONObject(i);
                    if (o != null && anchor.equals(o.optString("anchor"))) {
                        outcome = "already-queued";
                        break;
                    }
                }
                if (d.reason.equals(outcome)) {
                    for (int i = 0; i < seen.length(); i++) {
                        JSONObject o = seen.optJSONObject(i);
                        if (o != null && anchor.equals(o.optString("anchor"))) {
                            long at = o.optLong("ts", 0L);
                            if (at > 0 && now - at < SEEN_KEEP_MS) {
                                outcome = "ignored-recent";
                                break;
                            }
                        }
                    }
                }
                if (d.reason.equals(outcome)) {
                    for (int i = 0; i < queue.length(); i++) {
                        JSONObject o = queue.optJSONObject(i);
                        if (o == null) continue;
                        long recv = o.optLong("receivedAt", o.optLong("ts", 0L));
                        if (pkg.equals(o.optString("pkg"))
                                && Math.abs(o.optDouble("amount", 0) - d.amount) < 0.005
                                && o.optString("direction", PayNotifyParser.DIR_EXPENSE).equals(d.direction)
                                && now - recv >= 0 && now - recv < BURST_DEDUP_MS) {
                            outcome = "dup";
                            break;
                        }
                    }
                }

                if (d.reason.equals(outcome)) {
                    JSONObject item = new JSONObject();
                    try {
                        item.put("id", idPrefix(pkg) + "_" + now + "_" + (++idSeq));
                        item.put("pkg", pkg);
                        item.put("source", source);
                        item.put("direction", d.direction);
                        item.put("amount", d.amount);
                        item.put("title", clip(title, 60));
                        item.put("text", clip(text, 160));
                        item.put("ts", postTs);
                        item.put("receivedAt", now);
                        item.put("notifKey", notifKey);
                        item.put("anchor", anchor);
                    } catch (Throwable ignored) {
                    }
                    nextQueue = new JSONArray();
                    nextQueue.put(item);
                    for (int i = 0; i < queue.length() && nextQueue.length() < MAX_QUEUE; i++) {
                        nextQueue.put(queue.get(i));
                    }
                    outcome = "queued";
                    enqueued = true;
                }
            }

            JSONArray diag = appendDiag(sp, pkg, title, text, d.amount, outcome, now);
            SharedPreferences.Editor ed = sp.edit();
            if (enqueued && nextQueue != null) ed.putString(KEY_QUEUE, nextQueue.toString());
            ed.putString(KEY_DIAG, diag.toString());
            JSONObject meta = readObject(sp, KEY_META);
            meta.put("lastEventAt", now);
            meta.put("lastPkg", pkg);
            meta.put("lastOutcome", outcome);
            meta.put("lastDirection", d.direction == null ? "" : d.direction);
            ed.putString(KEY_META, meta.toString());
            ed.apply();

            if (enqueued) {
                try {
                    postPendingNotification(ctx, d, title, text);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 入队后立即弹出一条系统通知，提示用户点开确认入账。 */
    private static void postPendingNotification(Context ctx, PayNotifyParser.Decision d, String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (android.os.Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_PENDING) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_PENDING, "待入账确认", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("检测到支付或收入后提醒确认入账");
                nm.createNotificationChannel(ch);
            }
            Intent it = new Intent(ctx, MainActivity.class);
            it.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(ctx, 1004, it,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            boolean inc = PayNotifyParser.DIR_INCOME.equals(d.direction);
            String kind = inc ? "收入" : "支出";
            String head = "发现一笔" + kind + " ¥" + fmtAmount(d.amount) + "，点击确认入账";
            String body = firstNonEmpty(text, title);
            if (body.isEmpty()) body = "来自" + (PayNotifyParser.PKG_WECHAT.equals(d.pkg) ? "微信" : "支付宝");
            Notification.Builder bd = android.os.Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, CHANNEL_PENDING)
                    : new Notification.Builder(ctx);
            bd.setSmallIcon(R.drawable.ic_stat_money)
                    .setContentTitle(head)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(pi);
            nm.notify(NOTIFY_ID_PENDING, bd.build());
        } catch (Throwable ignored) {
        }
    }

    private static JSONArray appendDiag(SharedPreferences sp, String pkg, String title, String text,
                                        double amount, String outcome, long now) {
        JSONArray old = readArray(sp, KEY_DIAG);
        JSONArray next = new JSONArray();
        try {
            JSONObject o = new JSONObject();
            o.put("ts", now);
            o.put("pkg", pkg);
            o.put("title", clip(title, 60));
            o.put("text", clip(text, 160));
            o.put("amount", amount);
            o.put("outcome", outcome == null ? "" : outcome);
            next.put(o);
        } catch (Throwable ignored) {
        }
        long cutoff = now - DIAG_KEEP_MS;
        for (int i = 0; i < old.length() && next.length() < MAX_DIAG; i++) {
            Object raw = old.opt(i);
            if (raw instanceof JSONObject) {
                JSONObject o = (JSONObject) raw;
                if (o.optLong("ts", 0L) >= cutoff) next.put(o);
            }
        }
        return next;
    }

    private static String idPrefix(String pkg) {
        if (PayNotifyParser.PKG_WECHAT.equals(pkg)) return "wx";
        if (PayNotifyParser.PKG_ALIPAY.equals(pkg)) return "ali";
        return "pay";
    }

    private static String fmtAmount(double v) {
        return String.format(java.util.Locale.US, "%.2f", v);
    }

    private static String str(CharSequence cs) {
        return cs == null ? "" : cs.toString();
    }

    private static String joinLines(CharSequence[] arr) {
        if (arr == null || arr.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (CharSequence c : arr) {
            if (c == null) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(c);
        }
        return sb.toString();
    }

    private static String firstNonEmpty(String... parts) {
        for (String p : parts) {
            if (p != null && !p.trim().isEmpty()) return p;
        }
        return "";
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static JSONArray readArray(SharedPreferences sp, String key) {
        String raw = sp.getString(key, "[]");
        try {
            return new JSONArray(raw);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static JSONObject readObject(SharedPreferences sp, String key) {
        String raw = sp.getString(key, "{}");
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static JSONArray pruneArray(JSONArray arr, long cutoff) {
        JSONArray next = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && o.optLong("ts", 0L) >= cutoff) next.put(o);
        }
        return next;
    }

    /* ------------------------- 供 JS 桥调用的队列接口 ------------------------- */

    public static synchronized String getPendingJson(Context ctx) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            return readArray(sp, KEY_QUEUE).toString();
        } catch (Throwable e) {
            return "[]";
        }
    }

    public static synchronized String getDiagJson(Context ctx) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            return readArray(sp, KEY_DIAG).toString();
        } catch (Throwable e) {
            return "[]";
        }
    }

    public static synchronized String getStatusJson(Context ctx) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONObject meta = readObject(sp, KEY_META);
            JSONObject out = new JSONObject();
            out.put("enabled", isEnabled(ctx));
            out.put("connected", sConnected);
            out.put("connectedAt", sConnectedAt > 0 ? sConnectedAt : meta.optLong("connectedAt", 0L));
            out.put("liveConnectedAt", sConnectedAt);
            out.put("disconnectedAt", meta.optLong("disconnectedAt", 0L));
            out.put("rebinding", rebindActive);
            out.put("rebindAttempts", meta.optInt("rebindAttempts", 0));
            out.put("rebindFailedAt", meta.optLong("rebindFailedAt", 0L));
            out.put("lastEventAt", meta.optLong("lastEventAt", 0L));
            out.put("lastPkg", meta.optString("lastPkg", ""));
            out.put("lastOutcome", meta.optString("lastOutcome", ""));
            out.put("selfTestAt", meta.optLong("selfTestAt", 0L));
            out.put("queue", readArray(sp, KEY_QUEUE).length());
            return out.toString();
        } catch (Throwable e) {
            return "{}";
        }
    }

    public static synchronized boolean removePending(Context ctx, String id) {
        if (id == null) return false;
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONArray queue = readArray(sp, KEY_QUEUE);
            JSONArray next = new JSONArray();
            JSONObject removed = null;
            for (int i = 0; i < queue.length(); i++) {
                JSONObject o = queue.optJSONObject(i);
                if (o == null) continue;
                if (id.equals(o.optString("id"))) removed = o;
                else next.put(o);
            }
            JSONArray nextSeen = pruneArray(readArray(sp, KEY_SEEN), System.currentTimeMillis() - 24L * 3600L * 1000L);
            if (removed != null) {
                String anchor = removed.optString("anchor", "");
                if (anchor.isEmpty()) {
                    anchor = removed.optString("notifKey", "") + "|" + fmtAmount(removed.optDouble("amount", 0))
                            + "|" + removed.optString("direction", PayNotifyParser.DIR_EXPENSE);
                }
                JSONObject s = new JSONObject();
                s.put("anchor", anchor);
                s.put("ts", System.currentTimeMillis());
                nextSeen.put(s);
            }
            SharedPreferences.Editor ed = sp.edit();
            ed.putString(KEY_QUEUE, next.toString());
            ed.putString(KEY_SEEN, nextSeen.toString());
            ed.apply();
            if (removed != null) {
                try {
                    NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) nm.cancel(NOTIFY_ID_PENDING);
                } catch (Throwable ignored) {
                }
            }
            return removed != null;
        } catch (Throwable e) {
            return false;
        }
    }

    public static synchronized void clearPending(Context ctx) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONArray queue = readArray(sp, KEY_QUEUE);
            JSONArray nextSeen = pruneArray(readArray(sp, KEY_SEEN), System.currentTimeMillis() - 24L * 3600L * 1000L);
            long now = System.currentTimeMillis();
            for (int i = 0; i < queue.length(); i++) {
                JSONObject o = queue.optJSONObject(i);
                if (o == null) continue;
                try {
                    String anchor = o.optString("anchor", "");
                    if (anchor.isEmpty()) {
                        anchor = o.optString("notifKey", "") + "|" + fmtAmount(o.optDouble("amount", 0))
                                + "|" + o.optString("direction", PayNotifyParser.DIR_EXPENSE);
                    }
                    JSONObject s = new JSONObject();
                    s.put("anchor", anchor);
                    s.put("ts", now);
                    nextSeen.put(s);
                } catch (Exception ignored) {
                }
            }
            SharedPreferences.Editor ed = sp.edit();
            ed.putString(KEY_QUEUE, "[]");
            ed.putString(KEY_SEEN, nextSeen.toString());
            ed.apply();
            try {
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(NOTIFY_ID_PENDING);
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    public static boolean isEnabled(Context ctx) {
        try {
            String enabled = Settings.Secure.getString(
                    ctx.getContentResolver(), "enabled_notification_listeners");
            if (enabled == null) return false;
            String pkg = ctx.getPackageName();
            return enabled.contains(pkg + "/") || enabled.contains(pkg + "/.PayNotifyListener");
        } catch (Throwable e) {
            return false;
        }
    }
}
