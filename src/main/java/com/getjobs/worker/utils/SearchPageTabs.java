package com.getjobs.worker.utils;

import com.microsoft.playwright.Page;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 持有本次任务创建的搜索标签页，只能在平台的 Playwright 线程访问。
 * @param <K> 独立搜索序列的标识
 */
@Slf4j
public final class SearchPageTabs<K> implements AutoCloseable {
    /** 原始登录页，只用于创建同一上下文内的搜索页，不由本对象关闭。 */
    private final Page original;
    /** 本次任务拥有的查询标签页。 */
    private final Map<K, Page> pages = new LinkedHashMap<>();

    /**
     * 绑定本平台已有会话。
     * @param original 原始平台页
     */
    public SearchPageTabs(Page original) {
        this.original = original;
    }

    /**
     * 按需创建并复用查询的页面，保留列表位置和分页条件。
     * @param query 查询标识
     * @return 本次任务拥有的搜索页
     */
    public Page get(K query) {
        return pages.computeIfAbsent(query, ignored -> original.context().newPage());
    }

    /** 释放本次创建的全部标签页，单个关闭失败不阻止其余页释放。 */
    @Override
    public void close() {
        for (Page owned : pages.values()) {
            try {
                if (!owned.isClosed()) owned.close();
            } catch (RuntimeException e) {
                log.warn("关闭本次任务的搜索标签页失败: {}", e.getMessage());
            }
        }
        pages.clear();
    }
}
