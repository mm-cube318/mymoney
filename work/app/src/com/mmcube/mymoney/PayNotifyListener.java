package com.mmcube.mymoney;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 只监听微信 / 支付宝的支付通知，解析金额后放入本机待确认队列。
 * 不读取聊天内容（仅 Notification extras 的 title / text / bigText / subText / textLines / ticker），不联网。
 *
 * v0.3.6 起：
 * - 解析逻辑移到 PayNotifyParser（纯 Java，可单测），修复支付宝“交易提醒”标题被误过滤、金额格式覆盖不足；
 * - 不再用通知 key 在 24 小时内一票否决：微信常复用同一条通知更新付款凭证（已支付¥0.20 → [2条]已支付¥0.30），
 *   现在按「通知 key + 金额」识别同一笔，同 key 不同金额视为新交易；
 * - 仅对 12 秒内同包同金额的重复推送（分组摘要 + 子通知）去重；
 * - 记录最近 30 条微信 / 支付宝通知的原始标题正文与处理结果（监听诊断），以及监听连接状态，便于排查机型差异。
 */
public class PayNotifyListener extends NotificationListenerService {

    private static final String PREFS = "mymoney_pay_queue";
    private static final String KEY_QUEUE = "queue";
    private static final String KEY_SEEN = "seen";
    private static final String KEY_DIAG = "diag";
    private static final String KEY_META = "meta";
    private static final int MAX_QUEUE = 50;
    private static final int MAX_DIAG = 30;
    /** 短时间同包同金额去重窗口（分组摘要 + 子通知、重复推送） */
    private static final long BURST_DEDUP_MS = 12L * 1000L;
    /** 用户忽略/确认后，同「通知 key + 金额」在这段时间内不再入队（不是 24 小时） */
    private static final long SEEN_KEEP_MS = 20L * 60L * 1000L;
    /** 诊断记录保留 24 小时 */
    private static final long DIAG_KEEP_MS = 24L * 3600L * 1000L;

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        try {
            SharedPreferences sp = getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONObject meta = readObject(sp, KEY_META);
            meta.put("connected", true);
            meta.put("connectedAt", System.currentTimeMillis());
            sp.edit().putString(KEY_META, meta.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onListenerDisconnected() {
        try {
            SharedPreferences sp = getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONObject meta = readObject(sp, KEY_META);
            meta.put("connected", false);
            meta.put("disconnectedAt", System.currentTimeMillis());
            sp.edit().putString(KEY_META, meta.toString()).apply();
        } catch (Throwable ignored) {
        }
        try {
            requestRebind(new ComponentName(getApplicationContext(), PayNotifyListener.class));
        } catch (Throwable ignored) {
        }
    }

    /** 同一毫秒内可能连续处理多条通知，ID 加进程内自增序号保证唯一 */
    private static int idSeq = 0;

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (!PayNotifyParser.PKG_WECHAT.equals(pkg) && !PayNotifyParser.PKG_ALIPAY.equals(pkg)) return;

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

        String outcome;
        double amount = 0;
        boolean enqueued = false;
        long now = System.currentTimeMillis();
        try {
            PayNotifyParser.Decision d = PayNotifyParser.parse(pkg, title, text, big, sub, lines, ticker);
            amount = d.amount;
            outcome = d.reason;
            String notifKey = sbn.getKey() == null ? (pkg + ":" + now) : sbn.getKey();

            synchronized (PayNotifyListener.class) {
                SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                JSONArray nextQueue = null;
                if (d.accepted) {
                    JSONArray queue = readArray(sp, KEY_QUEUE);
                    JSONArray seen = pruneArray(readArray(sp, KEY_SEEN), now - 24L * 3600L * 1000L);
                    String anchor = notifKey + "|" + fmtAmount(d.amount);

                    // 1) 同一通知（同 key 同金额）已在待确认队列
                    for (int i = 0; i < queue.length(); i++) {
                        JSONObject o = queue.optJSONObject(i);
                        if (o != null && anchor.equals(o.optString("anchor"))) {
                            outcome = "already-queued";
                            break;
                        }
                    }
                    // 2) 刚被忽略 / 确认过（同 key 同金额，20 分钟内）；同 key 不同金额视为新一笔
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
                    // 3) 12 秒内同包同金额（分组摘要 + 子通知、重复推送）只记一笔
                    if (d.reason.equals(outcome)) {
                        for (int i = 0; i < queue.length(); i++) {
                            JSONObject o = queue.optJSONObject(i);
                            if (o == null) continue;
                            long recv = o.optLong("receivedAt", o.optLong("ts", 0L));
                            if (pkg.equals(o.optString("pkg"))
                                    && Math.abs(o.optDouble("amount", 0) - d.amount) < 0.005
                                    && now - recv < BURST_DEDUP_MS) {
                                outcome = "dup";
                                break;
                            }
                        }
                    }

                    if (d.reason.equals(outcome)) {
                        JSONObject item = new JSONObject();
                        item.put("id", idPrefix(pkg) + "_" + now + "_" + (++idSeq));
                        item.put("pkg", pkg);
                        item.put("source", d.source);
                        item.put("amount", d.amount);
                        item.put("title", clip(d.title, 60));
                        item.put("text", clip(d.text, 160));
                        item.put("ts", sbn.getPostTime() > 0 ? sbn.getPostTime() : now);
                        item.put("receivedAt", now);
                        item.put("notifKey", notifKey);
                        item.put("anchor", anchor);
                        nextQueue = new JSONArray();
                        nextQueue.put(item);
                        for (int i = 0; i < queue.length() && nextQueue.length() < MAX_QUEUE; i++) {
                            nextQueue.put(queue.get(i));
                        }
                        outcome = "queued";
                        enqueued = true;
                    }
                }

                JSONArray diag = appendDiag(sp, pkg, title, text, big, sub, amount, outcome, now);
                SharedPreferences.Editor ed = sp.edit();
                if (enqueued && nextQueue != null) ed.putString(KEY_QUEUE, nextQueue.toString());
                ed.putString(KEY_DIAG, diag.toString());
                JSONObject meta = readObject(sp, KEY_META);
                meta.put("lastEventAt", now);
                meta.put("lastPkg", pkg);
                meta.put("lastOutcome", outcome);
                if (d.accepted) meta.put("connected", true);
                ed.putString(KEY_META, meta.toString());
                ed.apply();
            }
        } catch (Throwable e) {
            // 任何异常都记录到诊断，而不是静默丢失
            try {
                synchronized (PayNotifyListener.class) {
                    SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                    JSONArray diag = appendDiag(sp, pkg, title, text, big, sub, 0, "error", now);
                    sp.edit().putString(KEY_DIAG, diag.toString()).apply();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static JSONArray appendDiag(SharedPreferences sp, String pkg, String title, String text,
                                        String big, String sub, double amount, String outcome, long now) {
        JSONArray old = readArray(sp, KEY_DIAG);
        JSONArray next = new JSONArray();
        try {
            JSONObject o = new JSONObject();
            o.put("ts", now);
            o.put("pkg", pkg);
            o.put("title", clip(title, 60));
            o.put("text", clip(firstNonEmpty(text, big, sub), 160));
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
            out.put("connected", meta.optBoolean("connected", false));
            out.put("connectedAt", meta.optLong("connectedAt", 0L));
            out.put("lastEventAt", meta.optLong("lastEventAt", 0L));
            out.put("lastPkg", meta.optString("lastPkg", ""));
            out.put("lastOutcome", meta.optString("lastOutcome", ""));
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
                    anchor = removed.optString("notifKey", "") + "|" + fmtAmount(removed.optDouble("amount", 0));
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
                        anchor = o.optString("notifKey", "") + "|" + fmtAmount(o.optDouble("amount", 0));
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
        } catch (Throwable ignored) {
        }
    }

    public static boolean isEnabled(Context ctx) {
        try {
            String enabled = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(), "enabled_notification_listeners");
            if (enabled == null) return false;
            String pkg = ctx.getPackageName();
            return enabled.contains(pkg + "/") || enabled.contains(pkg + "/.PayNotifyListener");
        } catch (Throwable e) {
            return false;
        }
    }
}
