package com.getjobs.worker.job51;

import com.getjobs.application.service.Job51Service;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Locator;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 51job 轮询顺序与页内投递次数验证。 */
class Job51KeywordRotationTest {
    /** 搜索失败的关键词退出，其余关键词继续下一轮。 */
    @Test
    void executorRotatesPagesAndRemovesFailedKeyword() {
        Job51 worker = spy(new Job51(mock(Job51Service.class)));
        Job51Config config = new Job51Config();
        config.setKeywords(List.of("A", "B", "C"));
        worker.setConfig(config);
        List<String> visits = new ArrayList<>();
        doAnswer(invocation -> {
            String key = invocation.getArgument(0);
            int page = invocation.getArgument(1);
            visits.add(key + page);
            return !key.equals("B") && page < 2;
        }).when(worker).deliverKeywordPage(anyString(), anyInt());
        worker.execute();
        assertEquals(List.of("A1", "B1", "C1", "A2", "C2"), visits);
    }

    /** 单页入口不会自行跳到下一页，避免又在内部耗尽当前关键词。 */
    @Test
    void pageTurnDoesNotDeliverFollowingPages() {
        Job51 worker = spy(new Job51(mock(Job51Service.class)));
        doNothing().when(worker).deliverCurrentPage();
        Job51Config config = new Job51Config();
        config.setKeywords(List.of("A"));
        worker.setConfig(config);
        Page page = mock(Page.class);
        Locator empty = mock(Locator.class);
        when(page.locator(anyString())).thenReturn(empty);
        Locator anchor = mock(Locator.class);
        when(page.locator("a[href*='/pc/jobdetail?jobId='], a[href*='/pc/jobdetail'], a[href*='jobs.51job.com/'], a.jname[href]")).thenReturn(anchor);
        when(anchor.count()).thenReturn(1);
        when(anchor.nth(0)).thenReturn(anchor);
        when(anchor.getAttribute("href")).thenReturn("/pc/jobdetail?jobId=12345");
        worker.setPage(page);
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            assertTrue(worker.deliverKeywordPage("A", 1));
        }
        verify(page, times(1)).navigate(anyString());
        verify(worker, times(1)).deliverCurrentPage();
        verify(page, never()).locator("#jump_page");
        // 网站退回旧页时不能再次投递同样的岗位。
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            assertFalse(worker.deliverKeywordPage("A", 1));
        }
        verify(worker, times(1)).deliverCurrentPage();
    }
}
