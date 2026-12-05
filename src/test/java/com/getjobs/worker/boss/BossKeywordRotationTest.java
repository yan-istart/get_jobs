package com.getjobs.worker.boss;

import com.getjobs.application.service.BossService;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Locator;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Boss 滚动列表按小批处理，不能先遍历整个关键词。 */
class BossKeywordRotationTest {
    /** 已加载 300 个岗位时每批也只处理 15 个，后续批次接着下标继续。 */
    @Test
    void loadedListIsLimitedToFifteenCardsPerTurnWithoutRestartingSearch() {
        Boss boss = new Boss(mock(BossService.class), null, null);
        BossConfig config = new BossConfig();
        config.setDebugger(true);
        boss.setConfig(config);
        boss.setShouldStopCallback(() -> false);
        Page page = mock(Page.class);
        Locator cards = mock(Locator.class);
        when(page.locator(anyString())).thenReturn(cards);
        when(page.url()).thenReturn("https://www.zhipin.com/web/geek/jobs");
        when(cards.count()).thenReturn(300);
        when(cards.nth(anyInt())).thenReturn(cards);
        boss.setPage(page);
        List<String> jobs = new ArrayList<>();
        boss.setProgressCallback((message, current, total) -> { if (message.contains("正在投递：")) jobs.add(message); });
        try (var ignored = mockStatic(PlaywrightUtil.class)) {
            assertTrue(boss.deliverKeywordPage("101020100", "A", 1));
            assertEquals(15, jobs.size());
            verify(cards, never()).nth(15);
            clearInvocations(cards);
            assertTrue(boss.deliverKeywordPage("101020100", "A", 2));
            assertEquals(30, jobs.size());
            verify(cards).nth(15);
            verify(cards).nth(29);
            verify(cards, never()).nth(0);
            verify(cards, never()).nth(30);
            verify(page, times(1)).navigate(anyString(), any(Page.NavigateOptions.class));
        }
    }

    /** 关键词与城市的调度交错执行，并在执行完成后关闭本次搜索页。 */
    @Test
    void executorRotatesKeywordsAndCitiesBeforeTheNextBatch() {
        Boss boss = spy(new Boss(mock(BossService.class), null, null));
        BossConfig config = new BossConfig();
        config.setCityCode(List.of("city1", "city2"));
        config.setKeywords(List.of("A", "B"));
        boss.setConfig(config);
        Page original = mock(Page.class);
        BrowserContext context = mock(BrowserContext.class);
        when(original.context()).thenReturn(context);
        when(context.newPage()).thenAnswer(invocation -> mock(Page.class));
        boss.setPage(original);
        List<String> visits = new ArrayList<>();
        doAnswer(invocation -> {
            int batch = invocation.getArgument(2);
            visits.add(invocation.getArgument(0) + ":" + invocation.getArgument(1) + batch);
            return batch < 2;
        }).when(boss).deliverKeywordPage(anyString(), anyString(), anyInt());
        boss.execute();
        assertEquals(List.of("city1:A1", "city1:B1", "city2:A1", "city2:B1",
                "city1:A2", "city1:B2", "city2:A2", "city2:B2"), visits);
        verify(original, never()).close();
        verify(context, times(4)).newPage();
    }
    /** 某城市已无结果后，同一关键词也不能因还有多个城市而连续抢占机会。 */
    @Test
    void exhaustedCityDoesNotLetOtherKeywordTakeTwoConsecutiveTurns() {
        Boss boss = spy(new Boss(mock(BossService.class), null, null));
        BossConfig config = new BossConfig();
        config.setCityCode(List.of("city1", "city2"));
        config.setKeywords(List.of("A", "B"));
        boss.setConfig(config);
        Page original = mock(Page.class);
        BrowserContext context = mock(BrowserContext.class);
        when(original.context()).thenReturn(context);
        when(context.newPage()).thenAnswer(invocation -> mock(Page.class));
        boss.setPage(original);
        List<String> visits = new ArrayList<>();
        doAnswer(invocation -> {
            String city = invocation.getArgument(0);
            String key = invocation.getArgument(1);
            int batch = invocation.getArgument(2);
            visits.add(key + ":" + city + ":" + batch);
            return batch < 2 && !(key.equals("B") && city.equals("city1"));
        }).when(boss).deliverKeywordPage(anyString(), anyString(), anyInt());
        boss.execute();
        assertEquals(List.of("A:city1:1", "B:city1:1", "A:city2:1", "B:city2:1",
                "A:city1:2", "B:city2:2", "A:city2:2"), visits);
    }

}
