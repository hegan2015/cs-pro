package com.qoder.cs.core.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 回复质量自检（规则级、零额外 LLM）：
 * 标记无依据回答（UNGROUNDED）、忽略工具错误（TOOL_ERROR_IGNORED）、
 * 疑似虚构资金结果（SUSPECTED_FABRICATION）、空回复（EMPTY）、低置信（LOW_CONFIDENCE）。
 * 仅用于审计/坐席提示，不拦截主回复。
 */
public final class ReplyQuality {

    public static final String UNGROUNDED = "UNGROUNDED";
    public static final String TOOL_ERROR_IGNORED = "TOOL_ERROR_IGNORED";
    public static final String SUSPECTED_FABRICATION = "SUSPECTED_FABRICATION";
    public static final String EMPTY = "EMPTY";
    public static final String LOW_CONFIDENCE = "LOW_CONFIDENCE";

    private ReplyQuality() {
    }

    private static final Pattern FABRICATION = Pattern.compile(
            "(已|已经|成功)(为您|帮你|给您|帮您)?(退款|退回|转账|打款|提现|修改|取消|处理)(成功|完成|了|到账)?");
    private static final String[] ERROR_ACK = {
            "失败", "错误", "异常", "无法", "暂不可用", "不能", "未", "超时", "无权限",
            "不存在", "抱歉", "不支持", "查不到", "没有找到", "未能", "不可"
    };
    private static final String[] SMALL_TALK = {
            "您好", "你好", "请问有什么", "人工客服", "建议提交工单", "转人工", "谢谢"
    };

    public static String evaluate(String answer, String kbRefs, String toolTrace, boolean lowConfidence) {
        List<String> flags = new ArrayList<>();
        if (answer == null || answer.isBlank()) {
            flags.add(EMPTY);
        } else {
            boolean hasGrounding = notBlank(kbRefs) || notBlank(toolTrace);
            if (lowConfidence) {
                flags.add(LOW_CONFIDENCE);
            }
            if (!hasGrounding && answer.length() > 20 && !isSmallTalk(answer)) {
                flags.add(UNGROUNDED);
            }
            if (notBlank(toolTrace) && hasToolError(toolTrace) && !acknowledgesError(answer)) {
                flags.add(TOOL_ERROR_IGNORED);
            }
            if (FABRICATION.matcher(answer).find() && !notBlank(toolTrace)) {
                flags.add(SUSPECTED_FABRICATION);
            }
        }
        return flags.isEmpty() ? null : String.join(",", flags);
    }

    private static boolean hasToolError(String trace) {
        for (String line : trace.split("\n")) {
            if (line.contains(" => {") && line.contains("\"error\"")) {
                return true;
            }
        }
        return false;
    }

    private static boolean acknowledgesError(String answer) {
        for (String w : ERROR_ACK) {
            if (answer.contains(w)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSmallTalk(String answer) {
        for (String w : SMALL_TALK) {
            if (answer.contains(w)) {
                return true;
            }
        }
        return false;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
