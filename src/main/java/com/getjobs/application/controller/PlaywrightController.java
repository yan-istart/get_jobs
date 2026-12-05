package com.getjobs.application.controller;

import com.getjobs.worker.manager.BossSession;
import com.getjobs.worker.manager.PlatformSession;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.WaitUntilState;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Playwright 调试控制器。
 * 每个平台都是独立会话，这里默认操作 Boss 会话来诊断浏览器环境。
 */
@RestController
@RequestMapping("/api/playwright")
public class PlaywrightController {

    private final BossSession bossSession;
    private final List<PlatformSession> sessions;

    public PlaywrightController(BossSession bossSession, List<PlatformSession> sessions) {
        this.bossSession = bossSession;
        this.sessions = sessions;
    }

    /**
     * 获取各平台会话状态信息
     */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        Map<String, Object> platforms = new LinkedHashMap<>();
        for (PlatformSession session : sessions) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("initialized", session.isInitialized());
            item.put("loggedIn", session.isLoggedIn());
            platforms.put(session.getPlatform(), item);
        }
        status.put("platforms", platforms);
        status.put("bossLoggedIn", bossSession.isLoggedIn());
        return ResponseEntity.ok(status);
    }

    /**
     * 指纹自检：确认当前浏览器有没有暴露自动化特征。
     */
    @GetMapping("/fingerprint")
    public ResponseEntity<Map<String, Object>> fingerprint() {
        try {
            Object raw = bossSession.callOnPage(() -> {
                Page page = bossSession.getPage();
                if (page == null) {
                    throw new IllegalStateException("Boss页面未初始化");
                }
                return page.evaluate("""
                        () => {
                            const uaData = navigator.userAgentData;
                            return {
                                'navigator.webdriver': String(navigator.webdriver),
                                'userAgent': navigator.userAgent,
                                'navigator.platform': navigator.platform,
                                'uaData.platform': uaData ? uaData.platform : '(缺失-异常)',
                                'uaData.brands': uaData && uaData.brands
                                    ? uaData.brands.map(b => b.brand + ' ' + b.version).join(', ')
                                    : '(缺失-异常)',
                                'cdc_残留': Object.keys(window).filter(k => k.startsWith('cdc_')).join(',') || '(无)',
                                'url': location.href
                            };
                        }""");
            });
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("fingerprint", raw);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("success", false);
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    /**
     * 诊断：对比“常驻的 Boss 标签页”和“新开的受控标签页”加载同一地址的表现。
     */
    @GetMapping("/diagnose")
    public ResponseEntity<Map<String, Object>> diagnose(
            @RequestParam(defaultValue = "https://www.zhipin.com/web/geek/jobs?query=Java&city=101020100") String url) {
        Map<String, Object> out = new LinkedHashMap<>();
        String probeJs = """
                () => ({
                  readyState: document.readyState,
                  title: document.title,
                  url: location.href,
                  bodyLength: document.body ? document.body.innerHTML.length : 0,
                  jobCards: document.querySelectorAll('li.job-card-box, li.job-card-wrapper').length,
                  listContainers: document.querySelectorAll('ul.rec-job-list, ul.job-list-box, .job-list-box').length,
                  pending: performance.getEntriesByType('resource')
                             .filter(r => r.responseEnd === 0).map(r => r.name).slice(0, 8)
                })""";
        String[] targets = {"https://www.zhipin.com", url};
        try {
            bossSession.callOnPage(() -> {
                for (String target : targets) {
                    Map<String, Object> result = new LinkedHashMap<>();
                    Page probe = null;
                    long start = System.currentTimeMillis();
                    try {
                        probe = bossSession.getContext().newPage();
                        probe.setDefaultTimeout(20_000);
                        probe.navigate(target, new Page.NavigateOptions()
                                .setTimeout(20_000)
                                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                        result.put("navigateMs", System.currentTimeMillis() - start);
                        probe.waitForTimeout(5_000);
                        result.put("currentUrl", probe.url());
                        result.put("probe", probe.evaluate(probeJs));
                    } catch (Exception e) {
                        result.put("elapsedMs", System.currentTimeMillis() - start);
                        result.put("error", e.getMessage() == null ? e.toString()
                                : e.getMessage().split("\n")[0]);
                    } finally {
                        if (probe != null) {
                            try {
                                probe.close();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    out.put(target, result);
                }
                return null;
            });
            out.put("success", true);
        } catch (Exception e) {
            out.put("success", false);
            out.put("error", e.getMessage());
        }
        return ResponseEntity.ok(out);
    }

    /**
     * 测试 Boss 导航功能
     */
    @GetMapping("/test-navigate")
    public ResponseEntity<Map<String, String>> testNavigate() {
        try {
            Map<String, Object> result = bossSession.callOnPage(() -> {
                Page page = bossSession.getPage();
                page.navigate("https://www.zhipin.com");
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("title", page.title());
                data.put("url", page.url());
                return data;
            });
            Map<String, String> response = new LinkedHashMap<>();
            response.put("success", "true");
            response.put("title", String.valueOf(result.get("title")));
            response.put("url", String.valueOf(result.get("url")));
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            Map<String, String> error = new LinkedHashMap<>();
            error.put("success", "false");
            error.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }
}
