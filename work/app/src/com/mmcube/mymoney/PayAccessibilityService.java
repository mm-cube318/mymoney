package com.mmcube.mymoney;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.Locale;

/**
 * 无障碍兜底（v0.3.8）：读取微信 / 支付宝“支付成功 / 收款到账 / 转账 / 红包”结果页上的文字，
 * 用于覆盖通知监听收不到的场景（微信内扫码付款、收款码转账、红包、外部 App 调起支付完成后回到结果页）。
 *
 * 只在页面类名符合钱包 / 支付 / 转账 / 红包 / 收款特征时才取文字，普通聊天、朋友圈、首页窗口会被跳过，
 * 降低把聊天内容误识别成支付的概率。所有识别结果与通知监听共用同一个待确认队列。
 */
public class PayAccessibilityService extends AccessibilityService {

    private static volatile boolean sConnected = false;
    private static volatile long sConnectedAt = 0L;

    private static final long SCAN_INTERVAL_MS = 600L;
    private static final long DIAG_INTERVAL_MS = 30L * 1000L;
    private long lastScanAt = 0L;
    private String lastDiagKey = "";
    private long lastDiagAt = 0L;

    public static boolean isConnected() {
        return sConnected;
    }

    public static long connectedAt() {
        return sConnectedAt;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sConnected = true;
        sConnectedAt = System.currentTimeMillis();
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
                info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
                info.notificationTimeout = 300;
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
                setServiceInfo(info);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        sConnected = false;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        sConnected = false;
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        try {
            int type = event.getEventType();
            if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return;
            CharSequence pkgCs = event.getPackageName();
            final String pkg = pkgCs == null ? "" : pkgCs.toString();
            boolean isWx = PayNotifyParser.PKG_WECHAT.equals(pkg);
            boolean isAli = PayNotifyParser.PKG_ALIPAY.equals(pkg);
            if (!isWx && !isAli) return;

            long now = System.currentTimeMillis();
            if (now - lastScanAt < SCAN_INTERVAL_MS) return;
            lastScanAt = now;

            CharSequence clsCs = event.getClassName();
            String className = clsCs == null ? "" : clsCs.toString().toLowerCase(Locale.US);
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return;
            if (className.isEmpty()) {
                CharSequence rc = root.getClassName();
                className = rc == null ? "" : rc.toString().toLowerCase(Locale.US);
            }
            if (!isPaymentWindow(pkg, className)) return;

            String pageText = collectText(root, new int[]{0}, 70, 800);
            if (pageText == null || pageText.trim().isEmpty()) return;
            String compact = pageText.replaceAll("[\\r\\n]+", " ").replaceAll("\\s+", " ").trim();

            PayNotifyParser.Decision d = PayNotifyParser.parse(pkg, "", compact, null, null, null, null);
            if (d.accepted) {
                String source = isWx ? "wechat-accessibility" : "alipay-accessibility";
                String title = firstLine(pageText, 30);
                PayNotifyListener.offerPagePayment(getApplicationContext(), pkg, source, title, compact, now, d);
            } else if (looksLikePayPage(compact)) {
                // 命中了支付页特征但没识别成功（缺金额 / 文案未覆盖）：限频记录诊断，便于对照页面原文
                String key = pkg + "|" + d.reason + "|" + compact.hashCode();
                if (!key.equals(lastDiagKey) || now - lastDiagAt > DIAG_INTERVAL_MS) {
                    lastDiagKey = key;
                    lastDiagAt = now;
                    PayNotifyListener.recordPageDiag(getApplicationContext(), pkg, firstLine(pageText, 30), compact, d.amount, d.reason);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 只扫描钱包 / 支付 / 转账 / 红包 / 收款类页面；微信严格按类名，支付宝排除聊天与首页。 */
    private static boolean isPaymentWindow(String pkg, String cls) {
        if (cls == null) cls = "";
        if (PayNotifyParser.PKG_WECHAT.equals(pkg)) {
            return cls.contains("wallet") || cls.contains("remittance") || cls.contains("luckymoney")
                    || cls.contains("pay") || cls.contains("success");
        }
        if (cls.contains("chat") || cls.contains("session") || cls.contains("message") || cls.contains("launcher")
                || cls.contains("home") || cls.contains("search") || cls.contains("launcheractivity")) {
            return false;
        }
        return cls.contains("pay") || cls.contains("payee") || cls.contains("qrpay") || cls.contains("trade")
                || cls.contains("transfer") || cls.contains("remit") || cls.contains("receipt") || cls.contains("hongbao")
                || cls.contains("envelope") || cls.contains("msp") || cls.contains("success") || cls.contains("nebulax")
                || cls.contains("h5") || cls.contains("web");
    }

    private static boolean looksLikePayPage(String text) {
        if (text == null) return false;
        return text.contains("支付成功") || text.contains("付款成功") || text.contains("支付完成") || text.contains("付款完成")
                || text.contains("交易成功") || text.contains("收款") || text.contains("到账")
                || text.contains("已支付") || text.contains("已付款") || text.contains("转账") || text.contains("红包");
    }

    private static String firstLine(String text, int max) {
        if (text == null) return "";
        String t = text.trim();
        int nl = t.indexOf('\n');
        if (nl > 0) t = t.substring(0, nl).trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static String collectText(AccessibilityNodeInfo node, int[] visited, int maxNodes, int maxChars) {
        if (node == null) return "";
        StringBuilder sb = new StringBuilder();
        collect(node, sb, visited, maxNodes, maxChars);
        return sb.toString();
    }

    private static void collect(AccessibilityNodeInfo node, StringBuilder sb, int[] visited, int maxNodes, int maxChars) {
        if (node == null || visited[0] >= maxNodes || sb.length() >= maxChars) return;
        visited[0]++;
        try {
            CharSequence t = node.getText();
            if (t != null && t.length() > 0) appendPart(sb, t.toString());
            CharSequence d = node.getContentDescription();
            if (d != null && d.length() > 0) appendPart(sb, d.toString());
        } catch (Throwable ignored) {
        }
        try {
            int n = node.getChildCount();
            for (int i = 0; i < n; i++) {
                if (visited[0] >= maxNodes || sb.length() >= maxChars) break;
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) collect(child, sb, visited, maxNodes, maxChars);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void appendPart(StringBuilder sb, String s) {
        String v = s.trim();
        if (v.isEmpty()) return;
        if (sb.length() > 0) sb.append('\n');
        sb.append(v);
    }
}
