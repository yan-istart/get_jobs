package com.getjobs.worker.boss;

import com.getjobs.application.service.BossService;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实 Chrome 中验证滚动列表轮换，所有网络请求均拦截，不连接招聘网站。 */
@EnabledIfEnvironmentVariable(named = "BOSS_CHAT_DOM_TEST", matches = "true")
class BossKeywordRotationDomTest {
    /** Alpha 处理 15 个后切到 Beta，再回 Alpha 的第 16 个，取消后释放搜索页。 */
    @Test
    void actualBrowserRotatesBatchesAndReleasesOwnedTabsOnCancellation() {
        var environment = new java.util.HashMap<>(System.getenv());
        environment.put("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1");
        var launch = new BrowserType.LaunchOptions().setHeadless(true);
        String chrome = System.getenv("BOSS_TEST_CHROME");
        if (chrome != null) launch.setExecutablePath(Path.of(chrome));
        try (Playwright playwright = Playwright.create(new Playwright.CreateOptions().setEnv(environment));
             Browser browser = playwright.chromium().launch(launch);
             BrowserContext context = browser.newContext()) {
            StringBuilder html = new StringBuilder("<ul class='rec-job-list'>");
            for (int i = 0; i < 45; i++) {
                html.append("<li class='job-card-box' style='height:30px' onclick=\"fetch('/wapi/zpgeek/job/detail.json?id=")
                        .append(i).append("')\">岗位 ").append(i).append("</li>");
            }
            html.append("</ul>");
            List<String> methods = new ArrayList<>();
            context.route("**/*", route -> {
                methods.add(route.request().method());
                boolean detail = route.request().url().contains("/wapi/zpgeek/job/detail.json");
                route.fulfill(new Route.FulfillOptions().setContentType(detail ? "application/json" : "text/html; charset=utf-8")
                        .setBody(detail ? "{\"zpData\":{\"jobInfo\":{\"jobName\":\"fixture-job\"}}}" : html.toString()));
            });
            var original = context.newPage();
            Boss boss = new Boss(mock(BossService.class), null, null);
            BossConfig config = new BossConfig();
            config.setCityCode(List.of("101020100"));
            config.setKeywords(List.of("Alpha", "Beta"));
            config.setDebugger(true);
            boss.setConfig(config);
            boss.setPage(original);
            AtomicBoolean stop = new AtomicBoolean();
            AtomicInteger processed = new AtomicInteger();
            List<String> turns = new ArrayList<>();
            boss.setShouldStopCallback(stop::get);
            boss.setProgressCallback((message, current, total) -> {
                if (message.startsWith("轮询投递")) turns.add(message);
                if (message.contains("正在投递：") && processed.incrementAndGet() == 45) stop.set(true);
            });
            // 替换等待与本地原始日志写入，保留真实页面、网络事件与完整轮询执行。
            try (var ignoredWait = mockStatic(PlaywrightUtil.class);
                 var ignoredFiles = mockConstruction(java.io.FileWriter.class)) {
                assertEquals(0, boss.execute(), "调试模式不发送简历");
            }
            assertEquals(45, processed.get());
            assertEquals(3, turns.size());
            assertTrue(turns.get(0).contains("【Alpha】第 1 批"));
            assertTrue(turns.get(1).contains("【Beta】第 1 批"));
            assertTrue(turns.get(2).contains("【Alpha】第 2 批"));
            assertEquals(List.of(original), context.pages());
            assertFalse(original.isClosed());
            assertFalse(methods.isEmpty());
            assertTrue(methods.stream().allMatch("GET"::equals), "不应发送任何提交请求");
        }
    }
}
