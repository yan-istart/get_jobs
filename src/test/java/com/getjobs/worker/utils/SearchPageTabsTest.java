package com.getjobs.worker.utils;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 任务拥有的搜索页必须复用并释放，不能关闭原始登录页。 */
class SearchPageTabsTest {
    /** 同一查询复用页面，两个查询有独立页面，退出时只关闭搜索页。 */
    @Test
    void queryPagesAreIndependentReusedAndOwnedPagesAreClosed() {
        Page original = mock(Page.class);
        Page first = mock(Page.class);
        Page second = mock(Page.class);
        BrowserContext context = mock(BrowserContext.class);
        when(original.context()).thenReturn(context);
        when(context.newPage()).thenReturn(first, second);
        try (SearchPageTabs<String> tabs = new SearchPageTabs<>(original)) {
            assertSame(first, tabs.get("A"));
            assertSame(second, tabs.get("B"));
            assertSame(first, tabs.get("A"));
        }
        verify(context, times(2)).newPage();
        verify(first).close();
        verify(second).close();
        verify(original, never()).close();
    }

    /** 单页关闭失败不阻止其他页释放，已经关闭的页不重复关闭。 */
    @Test
    void oneCloseFailureDoesNotLeakOtherOwnedPages() {
        Page original = mock(Page.class);
        Page failed = mock(Page.class);
        Page live = mock(Page.class);
        Page closed = mock(Page.class);
        BrowserContext context = mock(BrowserContext.class);
        when(original.context()).thenReturn(context);
        when(context.newPage()).thenReturn(failed, live, closed);
        doThrow(new IllegalStateException("浏览器断开")).when(failed).close();
        when(closed.isClosed()).thenReturn(true);
        try (SearchPageTabs<String> tabs = new SearchPageTabs<>(original)) {
            tabs.get("A"); tabs.get("B"); tabs.get("C");
        }
        verify(live).close();
        verify(closed, never()).close();
        verify(original, never()).close();
    }
}
