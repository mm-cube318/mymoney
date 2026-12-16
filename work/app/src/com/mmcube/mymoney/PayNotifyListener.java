package com.mmcube.mymoney;

import android.app.Notification;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 只监听微信 / 支付宝的支付通知，解析金额后放入本机待确认队列。
 * 不读取聊天内容（仅 Notification extras 的 title / text / bigText），不联网。
 */
public class PayNotifyListener extends NotificationListenerService {

    private static final String PREFS = "mymoney_pay_queue";
    private static final String KEY_QUEUE = "queue";
    private static final String KEY_SEEN = "seen";
    private static final int MAX_QUEUE = 50;

    private static final String PKG_WECHAT = "com.tencent.mm";
    private static final String PKG_ALIPAY = "com.eg.android.AlipayGphone";

    private static final Pattern AMOUNT_CURRENCY = Pattern.compile("(?:¥|￥|RMB|人民币)\\s*(\\d{1,7}(?:\\.\\d{1,2})?)");
    private static final Pattern AMOUNT_YUAN = Pattern.compile("(\\d{1,7}(?:\\.\\d{1,2})?)\\s*元");
    private static final Pattern PAY_WORD = Pattern.compile("(支付成功|付款成功|已支付|已付款|扣款成功|成功付款|成功支付|消费|支出|已付)");
    private static final String[] SKIP_WORDS = {
            "收款", "退款", "收入", "到账", "转账", "失败", "未支付", "待支付", "取消", "关闭",
            "红包", "提现", "充值", "收款码", "已收钱", "待确认收款", "交易提醒"
    };

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            if (sbn == null || sbn.getNotification() == null) return;
            String pkg = sbn.getPackageName();
            String source;
            if (PKG_WECHAT.equals(pkg)) source = "wechat-notify";
            else if (PKG_ALIPAY.equals(pkg)) source = "alipay-notify";
            else return;

            Notification notification = sbn.getNotification();
            Bundle extras = notification.extras;
            if (extras == null) return;
            String title = charSeq(extras.getCharSequence(Notification.EXTRA_TITLE));
            String text = charSeq(extras.getCharSequence(Notification.EXTRA_TEXT));
            String bigText = charSeq(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
            String subText = charSeq(extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
            if (TextUtils.isEmpty(title) && TextUtils.isEmpty(text) && TextUtils.isEmpty(bigText)) return;

            String content = (title + " " + text + " " + bigText + " " + subText).trim();
            String compact = content.replace('\n', ' ').replace('\r', ' ');

            // 过滤收款、退款、收入、到账、转账、失败等
            for (String skip : SKIP_WORDS) {
                if (compact.contains(skip)) return;
            }
            // 必须有支付类关键词，避免普通聊天消息被处理
            if (!PAY_WORD.matcher(compact).find()) return;

            // 正则取金额：优先带币种符号，其次“xx元”；失败静默丢弃
            Double amount = null;
            Matcher m1 = AMOUNT_CURRENCY.matcher(compact);
            if (m1.find()) amount = parseAmount(m1.group(1));
            if (amount == null) {
                Matcher m2 = AMOUNT_YUAN.matcher(compact);
                if (m2.find()) amount = parseAmount(m2.group(1));
            }
            if (amount == null || amount <= 0 || amount > 1000000) return;

            String notifKey = sbn.getKey() == null ? (pkg + ":" + notification.when) : sbn.getKey();
            Context ctx = getApplicationContext();
            synchronized (PayNotifyListener.class) {
                SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                JSONArray queue = readArray(sp, KEY_QUEUE);
                // 同通知 key 更新不重复入队
                for (int i = 0; i < queue.length(); i++) {
                    JSONObject o = queue.optJSONObject(i);
                    if (o != null && notifKey.equals(o.optString("notifKey"))) {
                        // 同 key 视为同一通知更新，不重复新增（保留首次解析结果）
                        return;
                    }
                }
                // 同 key 之前已被忽略/确认过，短时间内也不重复
                JSONArray seen = readArray(sp, KEY_SEEN);
                for (int i = 0; i < seen.length(); i++) {
                    JSONObject o = seen.optJSONObject(i);
                    if (o != null && notifKey.equals(o.optString("notifKey"))) {
                        long seenAt = o.optLong("ts", 0L);
                        if (System.currentTimeMillis() - seenAt < 24L * 3600L * 1000L) return;
                    }
                }

                JSONObject item = new JSONObject();
                item.put("id", pkg.substring(pkg.lastIndexOf('.') + 1) + "_" + System.currentTimeMillis());
                item.put("pkg", pkg);
                item.put("source", source);
                item.put("amount", amount);
                item.put("title", clip(title, 60));
                item.put("text", clip(compact, 120));
                item.put("ts", notification.when > 0 ? notification.when : System.currentTimeMillis());
                item.put("notifKey", notifKey);

                JSONArray next = new JSONArray();
                next.put(item);
                for (int i = 0; i < queue.length() && next.length() < MAX_QUEUE; i++) next.put(queue.get(i));
                sp.edit().putString(KEY_QUEUE, next.toString()).apply();
            }
        } catch (Throwable ignored) {
            // 解析失败静默丢弃
        }
    }

    private static String charSeq(CharSequence cs) {
        return cs == null ? "" : cs.toString();
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static Double parseAmount(String raw) {
        try {
            return Double.valueOf(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONArray readArray(SharedPreferences sp, String key) {
        String raw = sp.getString(key, "[]");
        try {
            return new JSONArray(raw);
        } catch (Exception e) {
            return new JSONArray();
        }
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

    public static synchronized boolean removePending(Context ctx, String id) {
        if (id == null) return false;
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONArray queue = readArray(sp, KEY_QUEUE);
            JSONArray next = new JSONArray();
            JSONArray seen = readArray(sp, KEY_SEEN);
            JSONObject removed = null;
            for (int i = 0; i < queue.length(); i++) {
                JSONObject o = queue.optJSONObject(i);
                if (o == null) continue;
                if (id.equals(o.optString("id"))) removed = o;
                else next.put(o);
            }
            JSONArray nextSeen = new JSONArray();
            long cutoff = System.currentTimeMillis() - 24L * 3600L * 1000L;
            for (int i = 0; i < seen.length(); i++) {
                JSONObject o = seen.optJSONObject(i);
                if (o != null && o.optLong("ts", 0L) >= cutoff) nextSeen.put(o);
            }
            if (removed != null) {
                JSONObject s = new JSONObject();
                s.put("notifKey", removed.optString("notifKey"));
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
            JSONArray seen = readArray(sp, KEY_SEEN);
            JSONArray nextSeen = new JSONArray();
            long cutoff = System.currentTimeMillis() - 24L * 3600L * 1000L;
            for (int i = 0; i < seen.length(); i++) {
                JSONObject o = seen.optJSONObject(i);
                if (o != null && o.optLong("ts", 0L) >= cutoff) nextSeen.put(o);
            }
            long now = System.currentTimeMillis();
            for (int i = 0; i < queue.length(); i++) {
                JSONObject o = queue.optJSONObject(i);
                if (o == null) continue;
                try {
                    JSONObject s = new JSONObject();
                    s.put("notifKey", o.optString("notifKey"));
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
            return enabled.contains(ctx.getPackageName());
        } catch (Throwable e) {
            return false;
        }
    }
}
