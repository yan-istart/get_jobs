package com.getjobs.worker.zhilian;

import com.getjobs.application.service.ZhilianService;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Locator;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 智联每关键词保留一张搜索页，并在下一轮点击一次下一页。 */
class ZhilianKeywordRotationTest {
    /** 两关键词轮换两页，不关闭平台原始页。 */
    @Test
    void executorRotatesIndependentQueryTabs() {
        ZhiLian worker = spy(new ZhiLian(mock(ZhilianService.class)));
        ZhilianConfig config = new ZhilianConfig();
        config.setKeywords(List.of("A", "B"));
        worker.setConfig(config);
        Page original = mock(Page.class);
        BrowserContext context = mock(BrowserContext.class);
        when(original.context()).thenReturn(context);
        when(context.newPage()).thenAnswer(invocation -> mock(Page.class));
        worker.setPage(original);
        List<String> visits = new ArrayList<>();
        doAnswer(invocation -> {
            int page = invocation.getArgument(1);
            visits.add(invocation.getArgument(0) + ":" + page);
            return page < 2;
        }).when(worker).deliverKeywordPage(anyString(), anyInt());
        worker.execute();
        assertEquals(List.of("A:1", "B:1", "A:2", "B:2"), visits);
        verify(context, times(2)).newPage();
        verify(original, never()).close();
    }

    /** 第二轮仅前进一页并交还调度器，不重新发起首页搜索。 */
    @Test
    void resumedTurnAdvancesExactlyOnePageWithoutResettingKeyword() {
        ZhiLian worker = new ZhiLian(mock(ZhilianService.class));
        Page page = mock(Page.class);
        Locator empty = mock(Locator.class);
        Locator next = mock(Locator.class);
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator("a.soupager__btn:has-text(\"下一页\")")).thenReturn(next);
        when(next.count()).thenReturn(1);
        when(next.first()).thenReturn(next);
        worker.setPage(page);
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            assertTrue(worker.deliverKeywordPage("A", 2));
        }
        verify(next, times(1)).click();
        verify(page, never()).navigate(anyString());
        verify(page, times(1)).locator("div.joblist-box__item");
    }
}
