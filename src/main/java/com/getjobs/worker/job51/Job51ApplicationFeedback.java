package com.getjobs.worker.job51;

import java.util.regex.Pattern;

/**
 * 将可见的投递反馈转换为可确认结果，数量不确定时不得猜测成功。
 * @param kind 反馈类型
 * @param successCount 已明确确认的成功数量
 * @param text 原始可见反馈
 */
record Job51ApplicationFeedback(Kind kind, int successCount, String text) {
    /** 投递结果和允许的后续动作。 */
    enum Kind {
        /** 所有本次提交均确认成功，可按已知 ID 标记。 */
        CONFIRMED,
        /** 只确认成功数量，无法确定具体成功岗位，不重试整个批次。 */
        PARTIAL,
        /** 明确未执行批量投递，可逐个尝试。 */
        UNSUPPORTED,
        /** 需要企业招聘平台单独申请。 */
        EXTERNAL,
        /** 达到平台日限额，停止整个任务。 */
        LIMIT,
        /** 结果未知，不能重试可能已经提交的请求。 */
        UNKNOWN
    }

    /** 明确成功数字，不能跨越“未投递”等后续字段匹配数量。 */
    private static final Pattern SUCCESS_COUNT = Pattern.compile("(?m)^\\s*(?:简历|职位)?(?:投递成功|申请成功|成功投递|成功申请)\\s*[:：]?\\s*([+-]?\\d+)");
    /** 明确的未投递数量。 */
    private static final Pattern FAILURE_COUNT = Pattern.compile("(?:未投递|投递失败|申请失败)\\s*[:：]?\\s*([+-]?\\d+)");

    /**
     * 解析本次操作的反馈，只在单职位提交时接受无数字的明确成功提示。
     * @param text 可见反馈，可为空
     * @param requested 本次实际提交的职位数，必须为正数
     * @return 经数量边界校验的反馈
     * @throws IllegalArgumentException 提交数量非正数
     */
    static Job51ApplicationFeedback parse(String text, int requested) {
        if (requested < 1) throw new IllegalArgumentException("提交数量必须为正数");
        String message = text == null ? "" : text.strip();
        Integer successes = count(SUCCESS_COUNT, message);
        Integer failures = count(FAILURE_COUNT, message);
        boolean invalidCount = successes != null && (successes < 0 || successes > requested)
                || failures != null && (failures < 0 || failures > requested)
                || successes != null && failures != null && failures > requested - successes;
        boolean limited = message.contains("今日投递太多") || message.contains("休息一下明天再来")
                || message.contains("达到上限") || message.contains("次数过多");
        if (limited) return new Job51ApplicationFeedback(Kind.LIMIT,
                invalidCount || successes == null ? 0 : successes, message);
        if (invalidCount) return new Job51ApplicationFeedback(Kind.UNKNOWN, 0, message);
        if (successes != null && successes > 0) {
            return new Job51ApplicationFeedback(successes == requested ? Kind.CONFIRMED : Kind.PARTIAL, successes, message);
        }
        if (message.contains("不可批量投递") || message.contains("不支持批量投递")) {
            return new Job51ApplicationFeedback(Kind.UNSUPPORTED, 0, message);
        }
        if (message.contains("企业招聘平台单独申请") || message.contains("需要到企业") && message.contains("申请")) {
            return new Job51ApplicationFeedback(Kind.EXTERNAL, 0, message);
        }
        if (successes != null) return new Job51ApplicationFeedback(Kind.PARTIAL, 0, message);
        if (requested == 1 && failures == null && Pattern.compile(
                "(?m)^\\s*(?:(?:简历|职位)?(?:投递|申请)成功[!！。]*|已申请|已投递)\\s*$").matcher(message).find()) {
            return new Job51ApplicationFeedback(Kind.CONFIRMED, 1, message);
        }
        return new Job51ApplicationFeedback(Kind.UNKNOWN, 0, message);
    }

    /**
     * 从明确字段提取非负数量，溢出时按无法确认处理。
     * @param pattern 数量字段模式
     * @param text 反馈文本
     * @return 数量，缺失时为空值，数值溢出时为 -1
     */
    private static Integer count(Pattern pattern, String text) {
        var matcher = pattern.matcher(text);
        if (!matcher.find()) return null;
        try {
            return Integer.valueOf(matcher.group(1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
