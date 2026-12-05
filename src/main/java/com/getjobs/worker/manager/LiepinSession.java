package com.getjobs.worker.manager;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.getjobs.application.entity.CookieEntity;
import com.getjobs.application.service.CookieService;
import com.getjobs.worker.utils.PlaywrightRuntime;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.Cookie;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.WaitUntilState;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 猎聘独立浏览器会话。
 *
 * <p>Boss 等平台共用一个 {@link PlaywrightManager}（一个 Chrome + 一条 Playwright 线程），
 * 猎聘如果继续留在里面，就只能排队串行执行。本类让猎聘拥有独立的 Playwright 实例、
 * 持久化 profile、Page 和单线程 executor，从而可以和 Boss 同时投递。</p>
 *
 * <p>注意：Playwright Java 的对象只能在创建它的线程上操作，所以这里所有页面动作都必须走
 * {@link #callOnPage(Callable)}；定时登录检查用 {@link #tryRunOnPage(Runnable)}，线程忙时直接跳过。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LiepinSession {

    private static final String PLATFORM = "liepin";
    private static final String THREAD_NAME = "liepin-playwright-thread";
    private static final int DEFAULT_TIMEOUT = 30000;
    private static final double LOCATOR_PROBE_TIMEOUT = 5000;
    private static final double LOAD_STATE_TIMEOUT = 10_000;

    private static final String LIEPIN_URL = "https://www.liepin.com";
    private static final String LIEPIN_LOGIN_URL = "https://www.liepin.com/login";
    private static final String LIEPIN_DOMAIN = "liepin.com";

    private static final Path USER_DATA_DIR = Paths.get(
            System.getProperty("user.dir"), "browser-data", "liepin");

    private final CookieService cookieService;
    private final PlaywrightManager playwrightManager;

    private Playwright playwright;
    private BrowserContext context;
    private Page page;
    private volatile boolean browserClosed = false;
    private volatile boolean monitoringPaused = false;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, THREAD_NAME);
        thread.setDaemon(true);
        return thread;
    });

    /** 排队中 + 执行中的任务数，用于"忙就跳过"的定时监控。 */
    private final AtomicInteger queueDepth = new AtomicInteger();

    private boolean onSessionThread() {
        return THREAD_NAME.equals(Thread.currentThread().getName());
    }

    /**
     * 在猎聘专用线程上执行并等待结果。已经在该线程上时就地执行，避免自己等自己。
     */
    public <T> T callOnPage(Callable<T> task) {
        if (onSessionThread()) {
            try {
                return task.call();
            } catch (Exception e) {
                throw toRuntime(e);
            }
        }
        queueDepth.incrementAndGet();
        try {
            return executor.submit(() -> {
                try {
                    return task.call();
                } finally {
                    queueDepth.decrementAndGet();
                }
            }).get();
        } catch (ExecutionException e) {
            throw toRuntime(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("等待猎聘浏览器任务被中断", e);
        }
    }

    /**
     * 给定时监控用：猎聘线程正忙（例如正在投递）时直接跳过这一轮。
     */
    public boolean tryRunOnPage(Runnable task) {
        if (queueDepth.get() > 0) {
            return false;
        }
        queueDepth.incrementAndGet();
        executor.execute(() -> {
            try {
                task.run();
            } catch (Exception e) {
                log.debug("猎聘浏览器后台任务异常: {}", e.getMessage());
            } finally {
                queueDepth.decrementAndGet();
            }
        });
        return true;
    }

    public boolean isInitialized() {
        return playwright != null && context != null && page != null && !browserClosed;
    }

    public Page getPage() {
        return page;
    }

    /**
     * 确保猎聘浏览器可用：未初始化或已经被关掉时重新拉起。
     */
    public void ensureReady() {
        if (isInitialized()) {
            return;
        }
        callOnPage(() -> {
            initInternal();
            return null;
        });
    }

    private void initInternal() {
        if (isInitialized()) {
            return;
        }
        log.info("========================================");
        log.info("  初始化猎聘独立浏览器会话");
        log.info("========================================");

        // 旧对象已经失效，先清理，避免 isInitialized() 短路
        closeQuietly();
        playwright = null;
        context = null;
        page = null;
        browserClosed = false;

        try {
            playwright = PlaywrightRuntime.createPlaywright();
            log.info("✓ 猎聘 Playwright 引擎已启动 (driver: {})", describeDriver());

            Files.createDirectories(USER_DATA_DIR);
            PlaywrightRuntime.sanitizeProfileExitState(USER_DATA_DIR);

            context = PlaywrightRuntime.launchPersistentContext(playwright, USER_DATA_DIR);
            context.onClose(closed -> {
                browserClosed = true;
                log.warn("检测到猎聘浏览器已关闭，下次操作会自动重新初始化");
            });
            log.info("✓ 猎聘 Chrome 已启动（持久化上下文: {}）", USER_DATA_DIR);

            List<Page> startupPages = new ArrayList<>(context.pages());
            page = context.newPage();
            page.setDefaultTimeout(DEFAULT_TIMEOUT);
            for (Page startup : startupPages) {
                try {
                    startup.close();
                } catch (Exception e) {
                    log.debug("关闭猎聘启动空白页失败（忽略）: {}", e.getMessage());
                }
            }

            loadCookiesFromDatabase();
            navigateToHome();
            setupLoginMonitoring();

            // 初始化登录状态并通知（有 SSE 连接会立即推送）
            syncLoginStatus();
            log.info("✓ 猎聘独立浏览器会话初始化完成");
            log.info("========================================");
        } catch (Exception e) {
            log.error("✗ 猎聘独立浏览器会话初始化失败", e);
            closeQuietly();
            throw new RuntimeException("猎聘浏览器初始化失败", e);
        }
    }

    private void loadCookiesFromDatabase() {
        try {
            CookieEntity cookieEntity = cookieService.getCookieByPlatform(PLATFORM);
            if (cookieEntity == null || cookieEntity.getCookieValue() == null
                    || cookieEntity.getCookieValue().isBlank()) {
                log.info("数据库未找到猎聘Cookie或值为空，跳过Cookie注入");
                return;
            }
            List<Cookie> cookies = PlaywrightRuntime.filterCookiesByDomain(
                    PlaywrightRuntime.parseCookies(cookieEntity.getCookieValue()), LIEPIN_DOMAIN);
            if (cookies.isEmpty()) {
                log.warn("解析猎聘Cookie失败，未能加载任何Cookie");
                return;
            }
            context.addCookies(cookies);
            log.info("已从数据库加载猎聘Cookie并注入独立上下文，共 {} 条", cookies.size());
        } catch (Exception e) {
            log.warn("从数据库加载猎聘Cookie失败: {}", e.getMessage());
        }
    }

    private void navigateToHome() {
        int maxRetries = 3;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                page.navigate(LIEPIN_URL, new Page.NavigateOptions()
                        .setTimeout(60000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                break;
            } catch (Exception e) {
                boolean pageAccessible = false;
                try {
                    String url = page.url();
                    pageAccessible = url != null && url.contains(LIEPIN_DOMAIN);
                } catch (Exception ignored) {
                }
                if (pageAccessible) {
                    break;
                }
                if (attempt < maxRetries) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                } else {
                    log.warn("猎聘页面导航失败: {}", e.getMessage());
                }
            }
        }

        try {
            page.waitForLoadState(LoadState.NETWORKIDLE,
                    new Page.WaitForLoadStateOptions().setTimeout(LOAD_STATE_TIMEOUT));
        } catch (Exception e) {
            log.debug("等待猎聘页面网络空闲失败: {}", e.getMessage());
        }
    }

    private void setupLoginMonitoring() {
        page.onFrameNavigated(frame -> {
            if (frame == page.mainFrame() && !monitoringPaused) {
                // 事件回调在 driver 线程触发，不能直接操作页面，转交给会话线程
                tryRunOnPage(this::syncLoginStatus);
            }
        });
        log.info("猎聘平台登录状态监控已启用（独立会话）");
    }

    /**
     * 定时检查登录状态（每3秒）。线程正忙时跳过，避免打断投递中的导航。
     */
    @Scheduled(fixedDelay = 3000)
    public void scheduledLoginCheck() {
        if (!isInitialized() || monitoringPaused) {
            return;
        }
        tryRunOnPage(this::syncLoginStatus);
    }

    /**
     * 同步登录状态到 PlaywrightManager，由它统一推送 SSE。
     */
    private void syncLoginStatus() {
        if (page == null) {
            return;
        }
        try {
            boolean loggedIn = checkIfLoggedIn();
            Boolean previous = playwrightManager.isLoggedIn(PLATFORM) ? Boolean.TRUE : Boolean.FALSE;
            playwrightManager.setLoginStatus(PLATFORM, loggedIn);
            if (loggedIn && !Boolean.TRUE.equals(previous)) {
                log.info("猎聘平台登录成功（独立会话）");
                saveCookiesToDatabase("login success");
            }
        } catch (Exception e) {
            log.debug("检查猎聘登录状态异常: {}", e.getMessage());
        }
    }

    /**
     * 猎聘登录检测：能看到"登录/注册"即未登录；能看到用户信息/头像即已登录。
     * 未登录时会引导到登录页并尽量切到二维码。
     */
    private boolean checkIfLoggedIn() {
        try {
            String pageUrl;
            try {
                pageUrl = page.url();
            } catch (Exception e) {
                return false;
            }
            if (pageUrl == null || !pageUrl.contains(LIEPIN_DOMAIN)) {
                // 页面还没到猎聘（about:blank、导航失败等），不能仅凭"没有登录入口"就判为已登录
                return false;
            }
            try {
                Locator loginEntry = page.locator(
                        "#header-quick-menu-login, a[href*='login'], a[data-key='login'], "
                                + "button[data-key='login'], text=/登录|注册/").first();
                if (isVisibleQuick(loginEntry)) {
                    log.info("检测到未登录猎聘，保持在登录页或首页等待扫码登录");
                    String currentUrl = null;
                    try {
                        currentUrl = page.url();
                    } catch (Exception ignored) {
                    }
                    try {
                        if (currentUrl == null || !currentUrl.contains("/login")) {
                            page.navigate(LIEPIN_LOGIN_URL);
                            try {
                                Thread.sleep(800);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        Locator qrSwitch = page.locator(".switch-type-mask-img-box").first();
                        if (isVisibleQuick(qrSwitch)) {
                            qrSwitch.click();
                            log.info("已切换到猎聘二维码登录页面，等待用户扫码...");
                        } else {
                            Locator qrImg = page.locator("img[src*='qrcode-btn']").first();
                            if (qrImg.count() > 0 && isVisibleQuick(qrImg)) {
                                try {
                                    qrImg.click();
                                } catch (Exception ignored) {
                                    try {
                                        Locator parentBtn = qrImg.locator(
                                                "xpath=ancestor::button[1] | xpath=ancestor::*[contains(@class,'btn')][1]").first();
                                        if (parentBtn.count() > 0 && isVisibleQuick(parentBtn)) {
                                            parentBtn.click();
                                        }
                                    } catch (Exception ignored2) {
                                    }
                                }
                                log.info("已通过二维码按钮切换到扫码登录状态");
                            }
                        }
                    } catch (Exception e) {
                        log.debug("猎聘登录页引导/二维码切换失败: {}", e.getMessage());
                    }
                    return false;
                }
            } catch (Exception ignored) {
            }

            try {
                if (page.locator("#header-quick-menu-user-info").count() > 0) {
                    return true;
                }
            } catch (Exception ignored) {
            }

            try {
                if (page.locator("img.header-quick-menu-user-photo, .header-quick-menu-user-photo").count() > 0) {
                    return true;
                }
            } catch (Exception ignored) {
            }

            try {
                boolean loginEntryExists = page.locator("#header-quick-menu-login, a[href*='login']").count() > 0;
                if (!loginEntryExists) {
                    log.info("猎聘登录检测：未发现登录入口，兜底判定为已登录");
                    return true;
                }
            } catch (Exception ignored) {
            }
            return false;
        } catch (Exception e) {
            log.debug("猎聘登录检测异常: {}", e.getMessage());
            return false;
        }
    }

    private boolean isVisibleQuick(Locator locator) {
        try {
            return locator.isVisible(new Locator.IsVisibleOptions().setTimeout(LOCATOR_PROBE_TIMEOUT));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 主动保存猎聘 Cookie 到数据库（调试/退出前使用）。
     */
    public void saveCookiesToDb(String remark) {
        ensureReady();
        callOnPage(() -> {
            saveCookiesToDatabase(remark);
            return null;
        });
    }

    private void saveCookiesToDatabase(String remark) {
        try {
            if (context == null) {
                log.warn("猎聘上下文不存在，无法保存Cookie");
                return;
            }
            List<Cookie> cookies = PlaywrightRuntime.filterCookiesByDomain(
                    context.cookies(), LIEPIN_DOMAIN);
            String cookieJson = new ObjectMapper().writeValueAsString(cookies);
            boolean result = cookieService.saveOrUpdateCookie(PLATFORM, cookieJson, remark);
            if (result) {
                log.info("保存猎聘Cookie成功，共 {} 条，remark={}", cookies.size(), remark);
            }
        } catch (Exception e) {
            log.warn("保存猎聘Cookie失败: {}", e.getMessage());
        }
    }

    /**
     * 清理猎聘独立上下文中的 Cookie（不会影响 Boss 的共享上下文）。
     */
    public void clearCookies() {
        if (!isInitialized()) {
            return;
        }
        callOnPage(() -> {
            try {
                context.clearCookies();
                log.info("已清理猎聘独立上下文中的Cookie");
            } catch (Exception e) {
                log.error("清理猎聘上下文Cookie失败: {}", e.getMessage(), e);
                throw new RuntimeException("清理猎聘上下文Cookie失败", e);
            }
            return null;
        });
    }

    public boolean isLoggedIn() {
        return playwrightManager.isLoggedIn(PLATFORM);
    }

    public void setLoggedIn(boolean loggedIn) {
        playwrightManager.setLoginStatus(PLATFORM, loggedIn);
    }

    public void pauseMonitoring() {
        monitoringPaused = true;
        log.debug("猎聘登录监控已暂停（独立会话）");
    }

    public void resumeMonitoring() {
        monitoringPaused = false;
        log.debug("猎聘登录监控已恢复（独立会话）");
    }

    @PreDestroy
    public void destroy() {
        log.info("开始关闭猎聘独立浏览器会话...");
        try {
            callOnPage(() -> {
                closeInternal();
                return null;
            });
        } catch (Exception e) {
            log.warn("关闭猎聘独立会话时发生异常: {}", e.getMessage());
        } finally {
            executor.shutdownNow();
        }
    }

    private void closeQuietly() {
        try {
            closeInternal();
        } catch (Exception e) {
            log.debug("清理猎聘浏览器失败（忽略）: {}", e.getMessage());
        }
    }

    private void closeInternal() {
        boolean hadAnything = page != null || context != null || playwright != null;
        try {
            if (page != null) {
                page.close();
            }
        } catch (Exception ignored) {
        }
        try {
            if (context != null) {
                context.close();
            }
        } catch (Exception ignored) {
        }
        try {
            if (playwright != null) {
                playwright.close();
            }
        } catch (Exception ignored) {
        }
        page = null;
        context = null;
        playwright = null;
        browserClosed = true;
        if (hadAnything) {
            log.info("猎聘独立浏览器已关闭");
        }
    }

    private String describeDriver() {
        String cliDir = System.getProperty("playwright.cli.dir");
        if (cliDir == null || cliDir.isBlank()) {
            return "官方 driver-bundle（没找到 patchright，反检测能力下降）";
        }
        return "patchright @ " + cliDir;
    }

    private static RuntimeException toRuntime(Throwable throwable) {
        if (throwable instanceof RuntimeException runtimeException) {
            return runtimeException;
        }
        return new RuntimeException(throwable);
    }
}
