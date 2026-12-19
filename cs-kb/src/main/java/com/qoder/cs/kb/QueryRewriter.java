package com.qoder.cs.kb;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 检索查询预处理（零额外 LLM 调用）：
 * 语言识别 + 追问改写 + 英文业务词中英扩展 + 对话实体抽取 + 多查询生成。
 * 纯函数、无状态，便于单测与在 FAQ/LLM 两条链路复用。
 */
public final class QueryRewriter {

    private QueryRewriter() {
    }

    public record Entities(List<String> orderIds, List<String> txnIds, List<String> amounts) {
        public boolean isEmpty() {
            return orderIds.isEmpty() && txnIds.isEmpty() && amounts.isEmpty();
        }
    }

    private static final Pattern ORDER_ID = Pattern.compile("(?i)(?<![a-z0-9])O\\d{1,20}(?![a-z0-9])");
    private static final Pattern TXN_ID = Pattern.compile("(?i)(?<![a-z0-9])(?:PAY|TXN|PP|T)\\d{3,}(?![a-z0-9])");
    private static final Pattern AMOUNT = Pattern.compile(
            "(?:¥|￥)\\s?\\d+(?:\\.\\d{1,2})?|(?<![\\d.])\\d+(?:\\.\\d{1,2})?\\s*(?:元|块)");
    private static final Pattern CJK = Pattern.compile("[\\u4e00-\\u9fff]");
    private static final Pattern FOLLOW_UP = Pattern.compile(
            "那|这|它|他|她|其|刚才|刚刚|上面|前面|之前|那个|这个|还是|同样|一样|呢|还有|然后|where|what about|how about|and then|that one|it\\b",
            Pattern.CASE_INSENSITIVE);

    /** 英文业务词 → 中文检索扩展词（知识库为中文，跨语言检索靠扩展召回）。 */
    private static final String[][] BILINGUAL = {
            {"refund", "退款"}, {"withdraw", "提现"}, {"withdrawal", "提现"},
            {"wallet", "钱包 余额"}, {"balance", "余额"}, {"ledger", "流水 账单"},
            {"transaction", "流水 交易"}, {"bill", "账单 流水"}, {"invoice", "发票"},
            {"payment", "支付 付款"}, {"pay", "支付"}, {"pricing", "计价 价格"},
            {"price", "计价 价格 费用"}, {"fee", "费用"}, {"fare", "计价 车费"},
            {"taxi", "打车 行程"}, {"ride", "打车 行程 订单"}, {"order", "订单"},
            {"driver", "司机"}, {"cancel", "取消"}, {"failed", "失败"}, {"failure", "失败"},
            {"timeout", "超时"}, {"arrive", "到账 到达"}, {"ticket", "工单"},
            {"account", "账号"}, {"login", "登录"}, {"image", "图片"}, {"picture", "图片"},
            {"photo", "图片"}, {"screenshot", "截图 图片"}, {"receipt", "凭证 发票"}
    };

    /** zh / en / mixed：无汉字按英文字母记为 en；含汉字时英文词占比不低于汉字一半（且 ≥4 字母）记 mixed，否则 zh。 */
    public static String detectLanguage(String text) {
        if (text == null || text.isBlank()) {
            return "zh";
        }
        int han = 0;
        int latin = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) {
                han++;
            } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                latin++;
            }
        }
        if (han > 0) {
            return latin >= 4 && latin * 2 >= han ? "mixed" : "zh";
        }
        return latin > 0 ? "en" : "zh";
    }

    public static String languageName(String text) {
        return switch (detectLanguage(text)) {
            case "en" -> "English";
            case "mixed" -> "中英混合";
            default -> "简体中文";
        };
    }

    public static boolean isFollowUp(String current) {
        if (current == null || current.isBlank()) {
            return false;
        }
        String t = current.trim();
        return t.length() <= 3 || FOLLOW_UP.matcher(t).find();
    }

    public static Entities extractEntities(String text) {
        List<String> orders = matchAll(ORDER_ID, text);
        List<String> txns = matchAll(TXN_ID, text);
        List<String> amounts = matchAll(AMOUNT, text);
        return new Entities(orders, txns, amounts);
    }

    private static List<String> matchAll(Pattern p, String text) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        Matcher m = p.matcher(text);
        while (m.find()) {
            String v = m.group();
            if (!out.contains(v)) {
                out.add(v);
            }
        }
        return out;
    }

    /** 英文业务词扩展：在英文查询后拼接对应中文检索词；中文查询原样返回。 */
    public static String expandBilingual(String query) {
        if (query == null || query.isBlank() || !"en".equals(detectLanguage(query))) {
            return query;
        }
        String lower = query.toLowerCase(Locale.ROOT);
        LinkedHashSet<String> add = new LinkedHashSet<>();
        for (String[] pair : BILINGUAL) {
            if (Pattern.compile("(?<![a-z])" + Pattern.quote(pair[0]) + "(?![a-z])").matcher(lower).find()) {
                for (String w : pair[1].split(" ")) {
                    add.add(w);
                }
            }
        }
        if (add.isEmpty()) {
            return query;
        }
        return query.trim() + " " + String.join(" ", add);
    }

    /** 去掉查询中的订单号/支付单号/金额，便于语义检索不被实体串干扰。 */
    public static String stripEntities(String query) {
        if (query == null) {
            return "";
        }
        String s = ORDER_ID.matcher(query).replaceAll(" ");
        s = TXN_ID.matcher(s).replaceAll(" ");
        s = AMOUNT.matcher(s).replaceAll(" ");
        return s.replaceAll("\\s+", " ").trim();
    }

    /**
     * 生成多路检索查询（去重、最多 limit 条）：
     * 原始查询 → 追问结合上一轮 → 英文扩展 → 去实体语义查询。
     */
    public static List<String> buildQueries(String current, String prevUser, int limit) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (current == null || current.isBlank()) {
            return List.of();
        }
        String cur = current.trim();
        out.add(cur);
        String combined = cur;
        if (prevUser != null && !prevUser.isBlank() && !prevUser.trim().equals(cur) && isFollowUp(cur)) {
            combined = cur + " " + abbreviate(prevUser.trim(), 60);
            out.add(combined);
        }
        String en = expandBilingual(combined);
        if (!en.equals(combined)) {
            out.add(en);
        }
        String stripped = stripEntities(cur);
        if (!stripped.isBlank() && !stripped.equals(cur) && stripped.length() >= 2) {
            out.add(stripped);
        }
        int max = Math.max(1, limit);
        List<String> list = new ArrayList<>(out);
        return list.size() > max ? new ArrayList<>(list.subList(0, max)) : list;
    }

    /** 简单直答候选：无个人数据/订单实体、无附件、短句，可走语义缓存与小模型路由。 */
    public static boolean isSimpleQuestion(String text) {
        if (text == null) {
            return false;
        }
        String t = text.trim();
        if (t.isEmpty() || t.length() > 40) {
            return false;
        }
        if (!extractEntities(t).isEmpty()) {
            return false;
        }
        for (String personal : new String[]{"我的", "我", "余额", "订单", "流水", "提现", "账单",
                "my ", "me ", "order o", "wallet", "balance", "ledger", "withdraw"}) {
            if (t.toLowerCase(Locale.ROOT).contains(personal)) {
                return false;
            }
        }
        return true;
    }

    private static String abbreviate(String s, int max) {
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
