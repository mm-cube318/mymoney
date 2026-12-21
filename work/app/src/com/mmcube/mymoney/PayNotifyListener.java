package com.mmcube.mymoney;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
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
 * 只监听微信 / 支付宝的通知，解析金额与方向后放入本机待确认队列。
 * 不读取聊天内容（仅 Notification extras 的 title / text / bigText / subText / textLines / ticker），不联网。
 *
 * v0.3.8：
 * - 连接状态改为进程内实时值（sConnected），进程被系统回收后自动归 false，不再被 SharedPreferences 旧值误导；
 * - 授权仍在但未被绑定时自动按 0/1/2/4/8 秒退避调用 requestRebind（vivo/OriginOS 清理后台后保留授权但不重绑）；
 * - 收入、转账、红包按 direction 一并入队，由前端确认记账类型；
 * - 支持本应用“测试通知”自检，用于区分“绑定未通”与“通知未发”。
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
    /** 无障碍页面事件重复上报的去重窗口（同一支付页会多次触发内容变化） */
    private static final long AX_DEDUP_MS = 90L * 1000L;
    /** 用户忽略/确认后，同「通知 key + 金额 + 方向」在这段时间内不再入队（不是 24 小时） */
    private static final long SEEN_KEEP_MS = 20L * 60L * 1000L;
    /** 诊断记录保留 24 小时 */
    private static final long DIAG_KEEP_MS = 24L * 3600L * 1000L;
    /** 本应用自身包名与自检通知标记 */
    public static final String PKG_SELF = "com.mmcube.mymoney";
    public static final String TEST_MARK = "MYMONEY_SELFTEST";
    /** 自动重绑的时间点（毫秒，相对首次请求） */
    private static final long[] REBIND_DELAYS = {0L, 1000L, 3000L, 7000L, 15000L};

    /* ---- 进程内实时状态：进程重启即归零，不会像 SharedPreferences 那样残留 ---- */
    private static volatile boolean sConnected = false;
    private static volatile long sConnectedAt = 0L;
    private static boolean rebindActive = false;
    private static int rebindAttempts = 0;
    private static Handler rebindHandler;
    private static Runnable rebindTask;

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
        try {
            requestRebind(new ComponentName(ctx, PayNotifyListener.class));
        } catch (Throwable ignored) {
        }
        // 退避重绑：部分机型（vivo/OriginOS）断开后不主动重绑，连续请求可恢复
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

    /** 当前进程是否真的连着系统通知监听（进程重启后自动为 false） */
    public static boolean isLiveConnected() {
        return sConnected;
    }

    /** 是否正处于自动重绑窗口内 */
    public static boolean isRebinding() {
        return rebindActive;
    }

    public static boolean isAccessibilityConnected() {
        try {
            return PayAccessibilityService.isConnected();
        } catch (Throwable e) {
            return false;
        }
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

    /** 同一毫秒内可能连续处理多条通知，ID 加进程内自增序号保证唯一 */
    private static int idSeq = 0;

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
            // 自检通知：只记录“收到”，不进队列
            String body = firstNonEmpty(text, big, sub, lines, ticker);
            if ((title + " " + body).contains(TEST_MARK) || (title + " " + body).contains("自检测试")) {
                try {
                    synchronized (PayNotifyListener.class) {
                        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                        JSONArray diag = appendDiag(sp, pkg, title, body, amountOrZero(0), "test-ok", now);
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

        String outcome;
        double amount = 0;
        String direction = "";
        try {
            PayNotifyParser.Decision d = PayNotifyParser.parse(pkg, title, text, big, sub, lines, ticker);
            amount = d.amount;
            direction = d.direction;
            outcome = d.reason;
            String notifKey = sbn.getKey() == null ? (pkg + ":" + now) : sbn.getKey();
            long postTs = sbn.getPostTime() > 0 ? sbn.getPostTime() : now;
            outcome = handleParsed(ctx, pkg, d.source, "notify", title, firstNonEmpty(text, big, sub, lines, ticker),
                    notifKey, postTs, now, d, true);
        } catch (Throwable e) {
            // 任何异常都记录到诊断，而不是静默丢失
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

    /**
     * 无障碍服务抓到支付结果页后调用：与通知监听共用队列、去重与诊断。
     * @return 处理结果（queued / dup / already-queued / ignored-recent / not-pay / ...）
     */
    public static String offerPagePayment(Context ctx, String pkg, String source, String title, String text, long postTs, PayNotifyParser.Decision d) {
        // notifKey 里带上页面文本指纹：同一支付页反复触发内容变化时 anchor 一致可去重，不同商户/文案则视为新交易
        String pageKey = "ax:" + pkg + ":" + (d == null ? "" : d.direction) + ":" + (d == null ? 0d : d.amount)
                + ":" + (text == null ? 0 : text.hashCode());
        return offerPagePayment(ctx, pkg, source, title, text, postTs, d, pageKey);
    }

    /** 自定义去重 key 的无障碍入队（服务通知会话用 chat:<pkg>:<dir>:<amount>:<textHash>）。 */
    public static String offerPagePayment(Context ctx, String pkg, String source, String title, String text, long postTs, PayNotifyParser.Decision d, String pageKey) {
        try {
            long now = System.currentTimeMillis();
            return handleParsed(ctx.getApplicationContext(), pkg, source, "accessibility", title, text,
                    pageKey, postTs, now, d, false);
        } catch (Throwable e) {
            return "error";
        }
    }

    /** 记录无障碍页面的非支付 / 未识别诊断（便于排查页面文案）。 */
    public static void recordPageDiag(Context ctx, String pkg, String title, String text, double amount, String outcome) {
        try {
            synchronized (PayNotifyListener.class) {
                SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                JSONArray diag = appendDiag(sp, pkg, title, text, amount, outcome, System.currentTimeMillis());
                sp.edit().putString(KEY_DIAG, diag.toString()).apply();
            }
        } catch (Throwable ignored) {
        }
    }

    private static synchronized String handleParsed(Context ctx, String pkg, String source, String channel,
                                                    String title, String text, String notifKey, long postTs, long now,
                                                    PayNotifyParser.Decision d, boolean withBurst) {
        try {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String outcome = d.reason;
        boolean enqueued = false;
        JSONArray nextQueue = null;
        if (d.accepted) {
            JSONArray queue = readArray(sp, KEY_QUEUE);
            JSONArray seen = pruneArray(readArray(sp, KEY_SEEN), now - 24L * 3600L * 1000L);
            String anchor = "accessibility".equals(channel)
                    ? notifKey + "|" + fmtAmount(d.amount) + "|" + d.direction
                    : notifKey + "|" + fmtAmount(d.amount) + "|" + d.direction;

            // 1) 同一通知（同 key 同金额同方向）已在待确认队列
            for (int i = 0; i < queue.length(); i++) {
                JSONObject o = queue.optJSONObject(i);
                if (o != null && anchor.equals(o.optString("anchor"))) {
                    outcome = "already-queued";
                    break;
                }
            }
            // 2) 刚被忽略 / 确认过（同 anchor，20 分钟内）；同 key 不同金额 / 不同方向视为新一笔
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
            // 3) 短时间同包同金额同方向只记一笔（通知分组摘要 + 子通知、无障碍页面多次内容变化、通知与无障碍重复）
            if (d.reason.equals(outcome) && withBurst) {
                for (int i = 0; i < queue.length(); i++) {
                    JSONObject o = queue.optJSONObject(i);
                    if (o == null) continue;
                    long recv = o.optLong("receivedAt", o.optLong("ts", 0L));
                    String odir = o.optString("direction", PayNotifyParser.DIR_EXPENSE);
                    String och = o.optString("channel", "notify");
                    long window = ("accessibility".equals(channel) || "accessibility".equals(och)) ? AX_DEDUP_MS : BURST_DEDUP_MS;
                    if (pkg.equals(o.optString("pkg"))
                            && Math.abs(o.optDouble("amount", 0) - d.amount) < 0.005
                            && odir.equals(d.direction)
                            && now - recv >= 0 && now - recv < window) {
                        outcome = "dup";
                        break;
                    }
                }
            }

            if (d.reason.equals(outcome)) {
                JSONObject item = new JSONObject();
                try {
                    item.put("id", idPrefix(pkg, channel) + "_" + now + "_" + (++idSeq));
                    item.put("pkg", pkg);
                    item.put("source", source);
                    item.put("channel", channel);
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
        return outcome;
        } catch (Throwable e) {
            return "error";
        }
    }

    private static double amountOrZero(double v) {
        return v;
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

    private static String idPrefix(String pkg, String channel) {
        String p;
        if (PayNotifyParser.PKG_WECHAT.equals(pkg)) p = "wx";
        else if (PayNotifyParser.PKG_ALIPAY.equals(pkg)) p = "ali";
        else p = "pay";
        return "accessibility".equals(channel) ? p + "a" : p;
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
            // 实时状态：只认当前进程里收到过的 onListenerConnected，避免旧标记误报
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
            out.put("axEnabled", isAccessibilityEnabled(ctx));
            out.put("axConnected", PayAccessibilityService.isConnected());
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

    /** 无障碍服务是否已在系统设置中启用（v0.3.8） */
    public static boolean isAccessibilityEnabled(Context ctx) {
        try {
            String enabled = Settings.Secure.getString(
                    ctx.getContentResolver(), "enabled_accessibility_services");
            if (enabled == null || enabled.isEmpty()) return false;
            String pkg = ctx.getPackageName();
            if (!enabled.contains(pkg + "/")) return false;
            return enabled.contains("PayAccessibilityService") || enabled.contains(pkg + "/.");
        } catch (Throwable e) {
            return false;
        }
    }
}
