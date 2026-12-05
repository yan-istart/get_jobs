package com.getjobs.worker.utils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;

/** 每轮给每个活跃查询一次处理机会，避免第一个关键词耗尽额度。 */
public final class KeywordRoundRobin {
    /** 纯调度函数，不持有任务或浏览器状态。 */
    private KeywordRoundRobin() {}

    /**
     * 清理空关键词并保留配置顺序，重复关键词只分配一次机会。
     * @param keywords 配置关键词，可为空
     * @return 去空白、去重后的关键词
     */
    public static List<String> keywords(List<String> keywords) {
        if (keywords == null) return List.of();
        return keywords.stream().filter(Objects::nonNull).map(String::strip)
                .filter(keyword -> !keyword.isEmpty()).distinct().toList();
    }

    /**
     * 每轮依次处理每个查询的一页，已结束的查询不再调度。
     * @param queries 查询集合，按首次出现顺序轮询
     * @param maxPages 每个查询最多处理的页数，必须为正数
     * @param shouldStop 取消或平台限额条件，每次处理前都检查
     * @param deliverPage 单页操作，参数页码从 1 开始；返回 true 表示可继续下一页
     * @param <T> 查询类型，其相等性标识独立的搜索序列
     * @throws IllegalArgumentException 最大页数非正数
     */
    public static <T> void run(Collection<T> queries, int maxPages, BooleanSupplier shouldStop,
                               BiPredicate<T, Integer> deliverPage) {
        if (maxPages < 1) throw new IllegalArgumentException("最大页数必须为正数");
        List<T> active = new ArrayList<>(new LinkedHashSet<>(queries));
        for (int page = 1; page <= maxPages && !active.isEmpty(); page++) {
            var iterator = active.iterator();
            while (iterator.hasNext()) {
                if (shouldStop.getAsBoolean()) return;
                T query = iterator.next();
                if (!deliverPage.test(query, page)) iterator.remove();
            }
        }
    }
}
