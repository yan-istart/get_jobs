package com.getjobs.worker.liepin;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.Locator;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 猎聘按目标页交错查询，沿用原页上的接口监听。 */
class LiepinKeywordRotationTest {
    /** 通过公开执行入口验证每个关键词先得到第一页机会。 */
    @Test
    void executorGivesEveryKeywordItsFirstPageBeforeContinuing() {
        Liepin worker = spy(new Liepin());
        LiepinConfig config = new LiepinConfig();
        config.setKeywords(List.of("A", "B"));
        worker.setConfig(config);
        worker.setPage(mock(Page.class));
        List<String> visits = new ArrayList<>();
        doAnswer(invocation -> {
            int page = invocation.getArgument(1);
            visits.add(invocation.getArgument(0) + ":" + page);
            return page < 2;
        }).when(worker).deliverKeywordPage(anyString(), anyInt());
        worker.execute();
        assertEquals(List.of("A:1", "B:1", "A:2", "B:2"), visits);
    }

    /** 每次只处理目标页；零基页码正确，关键词转义且城市薪资不丢失。 */
    @Test
    void eachTurnNavigatesToExactlyOneTargetPageWithEncodedKeyword() {
        Liepin worker = new Liepin();
        LiepinConfig config = new LiepinConfig();
        config.setCityCode("020"); config.setSalary("20$40");
        worker.setConfig(config);
        worker.setProgressCallback((message, current, total) -> {});
        Page page = mock(Page.class);
        Locator empty = mock(Locator.class);
        Locator pagination = mock(Locator.class);
        Locator next = mock(Locator.class);
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator(Locators.PAGINATION_BOX)).thenReturn(pagination);
        when(pagination.locator(Locators.NEXT_PAGE)).thenReturn(next);
        when(next.count()).thenReturn(1);
        when(next.first()).thenReturn(next);
        worker.setPage(page);
        assertTrue(worker.deliverKeywordPage("Java & AI", 1));
        assertTrue(worker.deliverKeywordPage("Python", 1));
        assertTrue(worker.deliverKeywordPage("Java & AI", 2));
        var urls = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(page, times(3)).navigate(urls.capture());
        assertEquals(List.of(
                "https://www.liepin.com/zhaopin/?city=020&dq=020&salary=20$40&currentPage=0&key=Java+%26+AI",
                "https://www.liepin.com/zhaopin/?city=020&dq=020&salary=20$40&currentPage=0&key=Python",
                "https://www.liepin.com/zhaopin/?city=020&dq=020&salary=20$40&currentPage=1&key=Java+%26+AI"), urls.getAllValues());
        verify(next, never()).click();
    }
}
