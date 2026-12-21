package com.mmcube.mymoney;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 微信 / 支付宝支付通知与支付结果页文本解析（纯 Java，不依赖 Android，可在桌面 JVM 直接单测）。
 *
 * v0.3.8：
 * - 支持方向：支出（expense）与收入（income）都入待确认队列，由 direction 区分；
 * - 收入不再按“跳过”丢弃：收款到账、收款码收款、退款、他人向你转账、收到/领取红包都识别为收入；
 * - 发出转账 / 发出红包识别为支出（旧版因“转账/红包”一律当收入而漏掉）；
 * - 仅当文本完全不含支付 / 收入语义时才记为 not-pay。
 *
 * 判定顺序：
 *   1) NEGATIVE       → 交易失败 / 关闭 / 待支付，跳过（closed）
 *   2) EXPENSE_STRONG → 明确支出（expense）
 *   3) INCOME_STRONG  → 明确收入（income）
 *   4) INCOME_WEAK    → 单独的到账 / 入账 / 存入 / 转入（income）
 *   5) EXPENSE        → 弱支出词（expense）
 *   6) 其余           → 非支付通知（not-pay）
 */
public final class PayNotifyParser {

    public static final String PKG_WECHAT = "com.tencent.mm";
    public static final String PKG_ALIPAY = "com.eg.android.AlipayGphone";

    public static final String SRC_WECHAT = "wechat-notify";
    public static final String SRC_ALIPAY = "alipay-notify";

    public static final String DIR_EXPENSE = "expense";
    public static final String DIR_INCOME = "income";
    public static final String DIR_NONE = "";

    public static final String REASON_OK = "ok";
    public static final String REASON_UNSUPPORTED = "unsupported";
    public static final String REASON_EMPTY = "empty";
    public static final String REASON_CLOSED = "closed";
    public static final String REASON_INCOME = "income";
    public static final String REASON_NOT_PAY = "not-pay";
    public static final String REASON_NO_AMOUNT = "no-amount";
    public static final String REASON_BAD_AMOUNT = "bad-amount";

    public static final class Decision {
        public final boolean accepted;
        public final String reason;
        public final double amount;
        public final String direction;
        public final String source;
        public final String pkg;
        public final String title;
        public final String text;

        Decision(boolean accepted, String reason, double amount, String direction, String source, String pkg, String title, String text) {
            this.accepted = accepted;
            this.reason = reason;
            this.amount = amount;
            this.direction = direction;
            this.source = source;
            this.pkg = pkg;
            this.title = title;
            this.text = text;
        }
    }

    /* 交易失败 / 关闭 / 未完成：命中即跳过 */
    private static final Pattern NEGATIVE = Pattern.compile(
            "支付失败|付款失败|扣款失败|扣费失败|交易失败|交易关闭|已关闭|已取消|已撤销|待支付|未支付|等待付款|待付款|已过期|付款超时|支付超时");

    /* 明确的支付成功语义（不会出现在“收款到账”类文案里；扫码付款含“对方已收款”但同样命中本组） */
    private static final Pattern EXPENSE_STRONG = Pattern.compile(
            "支付成功|付款成功|支付完成|付款完成|交易成功|交易完成|成功付款|成功支付|已成功付款|已成功支付|已付款|已扣费|已扣款|扣款成功|扣费成功|付款金额|支付金额|交易状态\\s*支付成功"
                    + "|已向.{0,16}转账|已转账给|已转账|已成功转账|转账成功|转账给.{0,16}[¥￥\\d]|转账给|已发出转账|发出转账|待对方收款|已发出红包|红包已发出|红包已发送");

    /* 明确的收入 / 收款 / 退款 / 他人转入语义；不含单独的“红包”“转账”，避免把“发出红包/向他人转账”误判为收入 */
    private static final Pattern INCOME_STRONG = Pattern.compile(
            "收款到账|收款成功|已收款|成功收款|已收钱|收钱到账|微信支付收款|向你转账|向您转账|给你转账|给您转账|向你付款|向您付款|向你转了|向你转账"
                    + "|收到.{0,12}转账|收到.{0,10}红包|领取了.{0,12}红包|领到.{0,10}红包|抢到.{0,10}红包|红包已领取|红包已到账|转入零钱"
                    + "|退款成功|已退回|退回|返还|退款|你有一笔[^，。]{0,24}的收入|收入");

    /* 弱收入语义（单独的到账 / 入账 / 存入 / 转入） */
    private static final Pattern INCOME_WEAK = Pattern.compile("已到账|到账|入账|存入|转入");

    /* 弱支出语义（不含单独的“支付”，避免把标题“微信支付”“支付宝”当成支出） */
    private static final Pattern EXPENSE = Pattern.compile(
            "已支付|已付|付款|扣款|扣费|自动扣费|自动扣款|消费|支出|付款给|支付给"
                    + "|向.{0,18}转账|转账给|转账|发红包|发出红包|发.{0,4}红包|转账成功");

    /* 优先：带“金额”标签的数字，如“付款金额¥14.00”“交易金额：12.00元” */
    private static final Pattern AMT_LABELED = Pattern.compile(
            "(?:付款金额|支付金额|交易金额|扣费金额|扣款金额|订单金额|实付金额|收款金额|转账金额|红包金额|金额)\\s*[:：]?\\s*[¥￥]?\\s*(\\d{1,7}(?:,\\d{3})*(?:\\.\\d{1,2})?)\\s*元?");

    /* 其次：带币种符号的数字，如“¥0.01”“￥8.50”“RMB 12.00” */
    private static final Pattern AMT_SYMBOL = Pattern.compile(
            "(?:¥|￥|RMB|人民币)\\s*(\\d{1,7}(?:,\\d{3})*(?:\\.\\d{1,2})?)");

    /* 再次：“12.00元” */
    private static final Pattern AMT_YUAN = Pattern.compile(
            "(\\d{1,7}(?:,\\d{3})*(?:\\.\\d{1,2})?)\\s*元");

    /* “12.00元”后面紧跟支出 / 收入语境（如“0.01元的支出”） */
    private static final Pattern AFTER_HINT = Pattern.compile(
            "(?:的?支出|支出|的?收入|收入|的?退款|退款|付款|支付|消费|扣款|扣费|已付|实付|到账|收款)");

    /* “12.00元”前面紧跟支付 / 收入语境 */
    private static final Pattern BEFORE_HINT = Pattern.compile(
            "(?:付款|支付|支出|消费|扣款|扣费|实付|共|合计|总计|金额|付了|花了|收款|收入|收到|到账|转账|红包)");

    private PayNotifyParser() {
    }

    public static Decision parse(String pkg, String title, String text, String bigText,
                                 String subText, String lines, String ticker) {
        String source;
        if (PKG_WECHAT.equals(pkg)) source = SRC_WECHAT;
        else if (PKG_ALIPAY.equals(pkg)) source = SRC_ALIPAY;
        else source = "";

        String cleanTitle = clip(normalize(title), 80);
        String cleanText = clip(firstNonEmpty(normalize(text), normalize(bigText), normalize(subText), normalize(lines), normalize(ticker)), 200);

        if (source.isEmpty()) {
            return new Decision(false, REASON_UNSUPPORTED, 0, DIR_NONE, "", pkg == null ? "" : pkg, cleanTitle, cleanText);
        }

        String joined = joinNonEmpty(title, text, bigText, subText, lines, ticker);
        String compact = joined.replaceAll("\\s+", " ").trim();
        if (compact.isEmpty()) {
            return new Decision(false, REASON_EMPTY, 0, DIR_NONE, source, pkg, cleanTitle, cleanText);
        }

        if (NEGATIVE.matcher(compact).find()) {
            return new Decision(false, REASON_CLOSED, 0, DIR_NONE, source, pkg, cleanTitle, cleanText);
        }

        String direction;
        if (EXPENSE_STRONG.matcher(compact).find()) {
            direction = DIR_EXPENSE;
        } else if (INCOME_STRONG.matcher(compact).find()) {
            direction = DIR_INCOME;
        } else if (EXPENSE.matcher(compact).find()) {
            direction = DIR_EXPENSE;
        } else if (INCOME_WEAK.matcher(compact).find()) {
            direction = DIR_INCOME;
        } else {
            return new Decision(false, REASON_NOT_PAY, 0, DIR_NONE, source, pkg, cleanTitle, cleanText);
        }

        double amount = extractAmount(compact);
        if (amount <= 0) {
            return new Decision(false, REASON_NO_AMOUNT, 0, direction, source, pkg, cleanTitle, cleanText);
        }
        if (amount > 1000000d) {
            return new Decision(false, REASON_BAD_AMOUNT, amount, direction, source, pkg, cleanTitle, cleanText);
        }
        return new Decision(true, REASON_OK, amount, direction, source, pkg, cleanTitle, cleanText);
    }

    /** 从文本提取金额；解析失败返回 -1。 */
    public static double extractAmount(String compact) {
        if (compact == null || compact.isEmpty()) return -1;
        double v;
        v = firstGroup(AMT_LABELED, compact);
        if (v > 0) return v;
        v = firstGroup(AMT_SYMBOL, compact);
        if (v > 0) return v;
        return bestYuan(compact);
    }

    private static double firstGroup(Pattern p, String s) {
        Matcher m = p.matcher(s);
        while (m.find()) {
            double v = toNumber(m.group(1));
            if (v > 0) return v;
        }
        return -1;
    }

    private static double bestYuan(String s) {
        Matcher m = AMT_YUAN.matcher(s);
        double first = -1;
        while (m.find()) {
            double v = toNumber(m.group(1));
            if (v <= 0) continue;
            if (first < 0) first = v;
            int beforeFrom = Math.max(0, m.start() - 10);
            int afterTo = Math.min(s.length(), m.end() + 10);
            String before = s.substring(beforeFrom, m.start());
            String after = s.substring(m.end(), afterTo);
            if (AFTER_HINT.matcher(after).find() || BEFORE_HINT.matcher(before).find()) return v;
        }
        return first;
    }

    private static double toNumber(String raw) {
        if (raw == null) return -1;
        try {
            return Double.parseDouble(raw.replace(",", ""));
        } catch (Exception e) {
            return -1;
        }
    }

    private static String joinNonEmpty(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            String n = normalize(p);
            if (n == null) continue;
            n = n.trim();
            if (n.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(n);
        }
        return sb.toString();
    }

    private static String firstNonEmpty(String... parts) {
        for (String p : parts) {
            if (p != null && !p.trim().isEmpty()) return p;
        }
        return "";
    }

    /** 全角数字/标点、不可见空白归一化，方便正则匹配。 */
    static String normalize(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\u00A0' || c == '\u3000' || c == '\u200B' || c == '\uFEFF') c = ' ';
            else if (c == '，') c = ',';
            else if (c == '．') c = '.';
            else if (c >= '０' && c <= '９') c = (char) ('0' + (c - '０'));
            sb.append(c);
        }
        return sb.toString();
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }
}
