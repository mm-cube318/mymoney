package com.mmcube.mymoney;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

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
    private String lastWxClass = "";
    private long lastWxClassAt = 0L;
    private String lastAliClass = "";
    private long lastAliClassAt = 0L;
    private String lastWinDiagClass = "";
    private long lastWinDiagAt = 0L;
    private long lastAnyWinDiagAt = 0L;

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
            PayNotifyListener.recordPageDiag(getApplicationContext(), PayNotifyListener.PKG_SELF,
                    "无障碍服务已连接", "PayAccessibilityService onServiceConnected", 0, "ax-connected");
        } catch (Throwable ignored) {
        }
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
            CharSequence clsCs = event.getClassName();
            String evCls = clsCs == null ? "" : clsCs.toString();
            // 只有 WINDOW_STATE_CHANGED 的 className 才是 Activity/窗口类名；内容变化事件是 TextView 等控件类名，必须用缓存
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && evCls.length() > 0) {
                if (isWx) { lastWxClass = evCls; lastWxClassAt = now; }
                else { lastAliClass = evCls; lastAliClassAt = now; }
                // 记录微信/支付宝切换到的每个窗口类名（限频），用于确认无障碍是否在收事件、以及补齐页面类名规则
                String lc = evCls.toLowerCase(Locale.US);
                if (!lc.contains("chat") && !lc.contains("launcher")
                        && (now - lastAnyWinDiagAt > 8000L || !evCls.equals(lastWinDiagClass))) {
                    if (!evCls.equals(lastWinDiagClass) || now - lastWinDiagAt > 120000L) {
                        lastWinDiagClass = evCls;
                        lastWinDiagAt = now;
                        lastAnyWinDiagAt = now;
                        PayNotifyListener.recordPageDiag(getApplicationContext(), pkg, shortCls(evCls),
                                "window=" + evCls, 0, "ax-window");
                    }
                }
            }
            if (now - lastScanAt < SCAN_INTERVAL_MS) return;
            lastScanAt = now;

            String className;
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && evCls.length() > 0) {
                className = evCls.toLowerCase(Locale.US);
            } else if (isWx && lastWxClass.length() > 0 && now - lastWxClassAt < 60000L) {
                className = lastWxClass.toLowerCase(Locale.US);
            } else if (isAli && lastAliClass.length() > 0 && now - lastAliClassAt < 60000L) {
                className = lastAliClass.toLowerCase(Locale.US);
            } else {
                className = evCls.toLowerCase(Locale.US);
            }

            // v0.3.16：同时读事件自带文字、当前活动窗口与所有可见窗口的节点文字；微信新容器（UIPageFragmentActivity）可能在弹窗/子窗口中
            StringBuilder tb = new StringBuilder();
            try {
                java.util.List<CharSequence> evTexts = event.getText();
                if (evTexts != null) for (CharSequence cs : evTexts) if (cs != null && cs.length() > 0) tb.append(cs).append('\n');
                CharSequence cd = event.getContentDescription();
                if (cd != null && cd.length() > 0) tb.append(cd).append('\n');
            } catch (Throwable ignored) {
            }
            int nodes = 0;
            try {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root != null && belongsTo(root, pkg)) {
                    int[] v = {0};
                    String t = collectText(root, v, 150, 1200);
                    nodes += v[0];
                    if (t != null && t.length() > 0) tb.append(t).append('\n');
                }
            } catch (Throwable ignored) {
            }
            try {
                java.util.List<AccessibilityWindowInfo> wins = getWindows();
                if (wins != null) {
                    for (AccessibilityWindowInfo w : wins) {
                        if (w == null) continue;
                        AccessibilityNodeInfo r = null;
                        try { r = w.getRoot(); } catch (Throwable ignored) { }
                        if (r == null) continue;
                        // 只取目标 App（微信/支付宝）自己的窗口，排除通知栏、状态栏、导航栏等系统窗口的文字污染
                        if (!belongsTo(r, pkg)) continue;
                        int[] v = {0};
                        String t = collectText(r, v, 150, 1200);
                        nodes += v[0];
                        if (t != null && t.length() > 0) tb.append(t).append('\n');
                    }
                }
            } catch (Throwable ignored) {
            }
            String pageText = tb.toString();
            String compact = pageText.replaceAll("[\\r\\n]+", " ").replaceAll("\\s+", " ").trim();

            // 门控页面但拿不到任何文字：明确记一条 ax-empty 诊断，区分“被拒绝”与“页面本身没有可读文字”
            boolean gateEarly = isPaymentWindow(pkg, className);
            if (compact.isEmpty()) {
                if (gateEarly && !className.contains("chat")) {
                    diagEmpty(pkg, className, nodes, now);
                }
                return;
            }

            // v0.3.14：读取微信“服务通知 / 微信支付 / 微信收款助手”会话里的最新支付消息（普通好友聊天仍跳过）
            if (isWx && (className.contains("chatting") || className.contains("chat"))) {
                handleServiceChat(pkg, className, pageText, now);
                return;
            }

            boolean gate = isPaymentWindow(pkg, className);
            PayNotifyParser.Decision d = PayNotifyParser.parse(pkg, "", compact, null, null, null, null);
            if (gate && d.accepted) {
                String source = isWx ? "wechat-accessibility" : "alipay-accessibility";
                String title = shortCls(className) + "｜" + firstLine(pageText, 24);
                PayNotifyListener.offerPagePayment(getApplicationContext(), pkg, source, title, compact, now, d);
            } else if (gate) {
                // 已通过门控的钱包 / 转账 / 支付页但没解析成功：无条件限频记录页面原文（not-pay / no-amount / closed）
                diagOnce(pkg, className, pageText, compact, d, d.reason, now);
            } else if (!gate && !className.contains("chat") && looksLikePayPage(compact) && strongPayMarker(compact)) {
                // 页面类名没命中门控但文案很像支付结果：限频记录 ax-skip-window，用于补充类名规则（不影响入队）
                diagOnce(pkg, className, pageText, compact, d, "ax-skip-window", now);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean belongsTo(AccessibilityNodeInfo node, String pkg) {
        try {
            CharSequence p = node.getPackageName();
            return p != null && pkg.equals(p.toString());
        } catch (Throwable e) {
            return false;
        }
    }

    private void diagEmpty(String pkg, String className, int nodes, long now) {
        String key = pkg + "|ax-empty|" + className;
        if (key.equals(lastDiagKey) && now - lastDiagAt <= DIAG_INTERVAL_MS) return;
        lastDiagKey = key;
        lastDiagAt = now;
        PayNotifyListener.recordPageDiag(getApplicationContext(), pkg, shortCls(className) + "｜无可见文字",
                "window=" + className + " nodes=" + nodes, 0, "ax-empty");
    }

    private static final String[] SERVICE_TITLES = {
            "服务通知", "微信支付", "微信收款助手", "微信支付助手", "微信支付收款助手", "微信收款商业版", "微信支付商家助手"
    };

    private static boolean isServiceTitle(String line) {
        for (String t : SERVICE_TITLES) if (t.equals(line)) return true;
        return false;
    }

    private static boolean isChatNoise(String line) {
        if (line == null) return true;
        String t = line.trim();
        if (t.isEmpty()) return true;
        if (isServiceTitle(t)) return true;
        if (t.matches("^\\d{1,2}:\\d{2}$")) return true;
        if (t.matches("^(上午|下午|昨天|星期[一二三四五六日天]|周[一二三四五六日天]).*")) return true;
        if (t.matches("^\\d{4}年\\d{1,2}月\\d{1,2}日.*")) return true;
        if (t.matches("^\\d{1,2}月\\d{1,2}日.*")) return true;
        if (t.equals("以下为新消息") || t.equals("查看更多消息") || t.equals("消息已发出，但被对方拒收了") || t.startsWith("撤回")) return true;
        if (t.equals("微信") || t.equals("支付宝") || t.equals("返回") || t.equals("更多")) return true;
        return false;
    }

    /**
     * 微信“服务通知 / 微信支付 / 微信收款助手”会话：只取最底部最近一条能解析成收支的消息，
     * 普通好友聊天（标题不是这些服务号）直接跳过；同一消息靠 anchor 文本指纹去重。
     */
    private void handleServiceChat(String pkg, String className, String pageText, long now) {
        if (pageText == null || pageText.isEmpty()) return;
        String[] raw = pageText.split("\\n");
        java.util.ArrayList<String> lines = new java.util.ArrayList<>();
        for (String r : raw) {
            String t = r == null ? "" : r.trim();
            if (!t.isEmpty()) lines.add(t);
        }
        if (lines.isEmpty()) return;
        boolean service = false;
        int top = Math.min(lines.size(), 10);
        for (int i = 0; i < top; i++) {
            if (isServiceTitle(lines.get(i))) { service = true; break; }
        }
        if (!service) return;

        int n = lines.size();
        int from = Math.max(0, n - 28);
        for (int i = n - 1; i >= from; i--) {
            String t = lines.get(i);
            if (isChatNoise(t)) continue;
            PayNotifyParser.Decision d = PayNotifyParser.parse(pkg, "", t, null, null, null, null);
            String used = t;
            if (!d.accepted && i + 1 < n) {
                String t2 = t + " " + lines.get(i + 1);
                PayNotifyParser.Decision d2 = PayNotifyParser.parse(pkg, "", t2, null, null, null, null);
                if (d2.accepted) { d = d2; used = t2; }
            }
            if (!d.accepted && i - 1 >= 0) {
                String t2 = lines.get(i - 1) + " " + t;
                PayNotifyParser.Decision d2 = PayNotifyParser.parse(pkg, "", t2, null, null, null, null);
                if (d2.accepted) { d = d2; used = t2; }
            }
            if (d.accepted) {
                String title = "服务通知｜" + clipStr(t, 26);
                String key = "chat:" + pkg + ":" + d.direction + ":" + d.amount + ":" + used.hashCode();
                PayNotifyListener.offerPagePayment(getApplicationContext(), pkg, "wechat-accessibility", title, used, now, d, key);
                return;
            }
        }
        // 打开了服务通知但底部没有可解析的支付消息：限频记一条诊断，证明无障碍确实读到了该会话
        String key = pkg + "|ax-chat|" + pageText.hashCode();
        if (!key.equals(lastDiagKey) || now - lastDiagAt > DIAG_INTERVAL_MS) {
            lastDiagKey = key;
            lastDiagAt = now;
            String bottom = lines.get(n - 1);
            PayNotifyListener.recordPageDiag(getApplicationContext(), pkg, "服务通知（未识别到支付消息）", clipStr(bottom, 80), 0, "ax-chat");
        }
    }

    private static String clipStr(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private void diagOnce(String pkg, String className, String pageText, String compact, PayNotifyParser.Decision d, String outcome, long now) {
        String key = pkg + "|" + outcome + "|" + compact.hashCode();
        if (key.equals(lastDiagKey) && now - lastDiagAt <= DIAG_INTERVAL_MS) return;
        lastDiagKey = key;
        lastDiagAt = now;
        String title = shortCls(className) + "｜" + firstLine(pageText, 24);
        PayNotifyListener.recordPageDiag(getApplicationContext(), pkg, title, compact, d.amount, outcome);
    }

    private static String shortCls(String cls) {
        if (cls == null || cls.isEmpty()) return "?";
        int i = cls.lastIndexOf('.');
        return i >= 0 && i + 1 < cls.length() ? cls.substring(i + 1) : cls;
    }

    private static boolean strongPayMarker(String text) {
        if (text == null) return false;
        return text.contains("支付成功") || text.contains("付款成功") || text.contains("支付完成") || text.contains("付款完成")
                || text.contains("转账成功") || text.contains("收款到账") || text.contains("已收款") || text.contains("已支付")
                || text.contains("付款金额") || text.contains("交易成功") || text.contains("红包");
    }

    /** 只扫描钱包 / 支付 / 转账 / 红包 / 收款类页面；微信严格按类名，支付宝排除聊天与首页。 */
    private static boolean isPaymentWindow(String pkg, String cls) {
        if (cls == null) cls = "";
        if (PayNotifyParser.PKG_WECHAT.equals(pkg)) {
            return cls.contains("wallet") || cls.contains("remittance") || cls.contains("luckymoney")
                    || cls.contains("pay") || cls.contains("success")
                    || cls.contains("uipagefragmentactivity") || cls.contains("webview");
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
