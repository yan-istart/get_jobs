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
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 平台独立浏览器会话基类。
 *
 * <p>每个平台（Boss / 51job / 智联 / 猎聘）都拥有自己的 Playwright 实例、
 * 持久化 Chrome profile、Page 和单线程 executor，互不共享连接，因此可以真正并行投递。</p>
 *
 * <p>Playwright Java 的对象只能在创建它的线程上操作，所有页面动作都必须走
 * {@link #callOnPage(Callable)}；定时登录检查用 {@link #tryRunOnPage(Runnable)}，线程忙时直接跳过。</p>
 */
@Slf4j
public abstract class PlatformSession {

    private static final int DEFAULT_TIMEOUT = 30000;
    protected static final double LOCATOR_PROBE_TIMEOUT = 5000;
    private static final double LOAD_STATE_TIMEOUT = 10_000;

    private final String platform;
    private final String displayName;
    private final String threadName;
    private final Path userDataDir;
    private final String homeUrl;
    private final String domainSuffix;
    private final CookieService cookieService;
    private final PlatformStatusHub statusHub;

    private final ExecutorService executor;
    private final AtomicInteger queueDepth = new AtomicInteger();

    private Playwright playwright;
    private BrowserContext context;
    private Page page;
    private volatile boolean browserClosed = false;
    private volatile boolean monitoringPaused = false;
    private volatile boolean loginGuided = false;
    private volatile boolean destroyed = false;

    protected PlatformSession(String platform,
                              String displayName,
                              String threadName,
                              Path userDataDir,
                              String homeUrl,
                              String domainSuffix,
                              CookieService cookieService,
                              PlatformStatusHub statusHub) {
        this.platform = platform;
        this.displayName = displayName;
        this.threadName = threadName;
        this.userDataDir = userDataDir;
        this.homeUrl = homeUrl;
        this.domainSuffix = domainSuffix;
        this.cookieService = cookieService;
        this.statusHub = statusHub;
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, threadName);
            thread.setDaemon(true);
            return thread;
        });
    }

    // ------------------------------------------------------------------
    // 线程调度
    // ------------------------------------------------------------------

    private boolean onSessionThread() {
        return threadName.equals(Thread.currentThread().getName());
    }

    /**
     * 在本平台专用线程上执行并等待结果。已经在该线程上时就地执行，避免自己等自己。
     */
    public <T> T callOnPage(Callable<T> task) {
        if (onSessionThread()) {
            try {
                return task.call();
            } catch (Exception e) {
                throw toRuntime(e);
            }
        }
        if (destroyed) {
            throw new IllegalStateException(displayName + "浏览器会话已关闭");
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
            throw new RuntimeException("等待" + displayName + "浏览器任务被中断", e);
        }
    }

    /**
     * 给定时监控用：本平台线程正忙（例如正在投递）时直接跳过这一轮。
     */
    public boolean tryRunOnPage(Runnable task) {
        if (destroyed || queueDepth.get() > 0) {
            return false;
        }
        queueDepth.incrementAndGet();
        try {
            executor.execute(() -> {
                try {
                    task.run();
                } catch (Exception e) {
                    log.debug("{}浏览器后台任务异常: {}", displayName, e.getMessage());
                } finally {
                    queueDepth.decrementAndGet();
                }
            });
            return true;
        } catch (Exception e) {
            queueDepth.decrementAndGet();
            log.debug("{}浏览器后台任务提交失败: {}", displayName, e.getMessage());
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    public boolean isInitialized() {
        return playwright != null && context != null && page != null && !browserClosed;
    }

    public Page getPage() {
        return page;
    }

    /**
     * 调试用：获取当前会话的 BrowserContext。页面操作仍然必须走 {@link #callOnPage(Callable)}。
     */
    public BrowserContext getContext() {
        return context;
    }

    public String getPlatform() {
        return platform;
    }

    public String getDisplayName() {
        return displayName;
    }

    /**
     * 确保本平台浏览器可用：未初始化或已经被关掉时重新拉起。
     */
    public synchronized void ensureReady() {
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
        log.info("  初始化{}独立浏览器会话", displayName);
        log.info("========================================");

        // 旧对象已经失效，先清理，避免 isInitialized() 短路
        closeQuietly();
        playwright = null;
        context = null;
        page = null;
        browserClosed = false;

        try {
            playwright = PlaywrightRuntime.createPlaywright();
            log.info("✓ {} Playwright 引擎已启动 (driver: {})", displayName, describeDriver());

            Files.createDirectories(userDataDir);
            PlaywrightRuntime.sanitizeProfileExitState(userDataDir);

            context = PlaywrightRuntime.launchPersistentContext(playwright, userDataDir);
            context.onClose(closed -> {
                browserClosed = true;
                log.warn("检测到{}浏览器已关闭，下次操作会自动重新初始化", displayName);
            });
            log.info("✓ {} Chrome 已启动（持久化上下文: {}）", displayName, userDataDir);

            List<Page> startupPages = new ArrayList<>(context.pages());
            page = context.newPage();
            page.setDefaultTimeout(DEFAULT_TIMEOUT);
            for (Page startup : startupPages) {
                try {
                    startup.close();
                } catch (Exception e) {
                    log.debug("关闭{}启动空白页失败（忽略）: {}", displayName, e.getMessage());
                }
            }

            loadCookiesFromDatabase();
            navigateHome();
            setupNavigationMonitoring();

            // 初始化登录状态并通知（有 SSE 连接会立即推送）；首次未登录时引导到登录页
            syncLoginStatus(true);
            log.info("✓ {}独立浏览器会话初始化完成", displayName);
            log.info("========================================");
        } catch (Exception e) {
            log.error("✗ {}独立浏览器会话初始化失败", displayName, e);
            closeQuietly();
            throw new RuntimeException(displayName + "浏览器初始化失败", e);
        }
    }

    private void loadCookiesFromDatabase() {
        try {
            CookieEntity cookieEntity = cookieService.getCookieByPlatform(platform);
            if (cookieEntity == null || cookieEntity.getCookieValue() == null
                    || cookieEntity.getCookieValue().isBlank()) {
                log.info("数据库未找到{}Cookie或值为空，跳过Cookie注入", displayName);
                return;
            }
            List<Cookie> cookies = PlaywrightRuntime.filterCookiesByDomain(
                    PlaywrightRuntime.parseCookies(cookieEntity.getCookieValue()), domainSuffix);
            if (cookies.isEmpty()) {
                log.warn("解析{}Cookie失败，未能加载任何Cookie", displayName);
                return;
            }
            context.addCookies(cookies);
            log.info("已从数据库加载{}Cookie并注入独立上下文，共 {} 条", displayName, cookies.size());
        } catch (Exception e) {
            log.warn("从数据库加载{}Cookie失败: {}", displayName, e.getMessage());
        }
    }

    private void navigateHome() {
        int maxRetries = 3;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                page.navigate(homeUrl, new Page.NavigateOptions()
                        .setTimeout(60000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                break;
            } catch (Exception e) {
                boolean pageAccessible = false;
                try {
                    String url = page.url();
                    pageAccessible = url != null && url.contains(domainSuffix);
                } catch (Exception ignored) {
                }
                if (pageAccessible) {
                    break;
                }
                if (attempt < maxRetries) {
                    sleepQuietly(2000);
                } else {
                    log.warn("{}页面导航失败: {}", displayName, e.getMessage());
                }
            }
        }

        try {
            page.waitForLoadState(LoadState.NETWORKIDLE,
                    new Page.WaitForLoadStateOptions().setTimeout(LOAD_STATE_TIMEOUT));
        } catch (Exception e) {
            log.debug("等待{}页面网络空闲失败: {}", displayName, e.getMessage());
        }
    }

    private void setupNavigationMonitoring() {
        page.onFrameNavigated(frame -> {
            if (frame == page.mainFrame() && !monitoringPaused) {
                // 事件回调在 driver 线程触发，不能直接操作页面，转交给会话线程
                tryRunOnPage(() -> syncLoginStatus(false));
            }
        });
        log.info("{}平台登录状态监控已启用（独立会话）", displayName);
    }

    /**
     * 定时检查登录状态（由 {@link PlatformSessionScheduler} 每 3 秒统一调度）。
     * 线程正忙时跳过，避免打断投递中的导航。
     */
    void scheduledLoginCheck() {
        if (!isInitialized() || monitoringPaused) {
            return;
        }
        tryRunOnPage(() -> syncLoginStatus(false));
    }

    /**
     * 同步登录状态到 {@link PlatformStatusHub}，由它统一推送 SSE。
     *
     * @param allowGuide 首次初始化时允许自动打开登录页；定时检查不允许，避免反复抢导航
     */
    private void syncLoginStatus(boolean allowGuide) {
        if (page == null) {
            return;
        }
        boolean loggedIn;
        try {
            loggedIn = checkLogin();
        } catch (Exception e) {
            log.debug("检查{}登录状态异常: {}", displayName, e.getMessage());
            return;
        }

        boolean previous = statusHub.isLoggedIn(platform);
        statusHub.setLoginStatus(platform, loggedIn);

        if (loggedIn) {
            loginGuided = false;
            if (!previous) {
                log.info("{}平台登录成功（独立会话）", displayName);
                saveCookiesToDatabase("login success");
            }
            return;
        }

        if (allowGuide && !loginGuided) {
            loginGuided = true;
            try {
                log.info("检测到{}未登录，打开登录页等待扫码...", displayName);
                guideLogin();
            } catch (Exception e) {
                log.warn("{}登录引导失败: {}", displayName, e.getMessage());
            }
        }
    }

    /**
     * 纯登录检测，不要在这里做导航或点击等副作用。
     */
    protected abstract boolean checkLogin();

    /**
     * 未登录时把页面引导到登录入口（首次初始化或手动触发时调用）。
     */
    protected abstract void guideLogin();

    /**
     * 手动触发登录流程（前端登录接口使用）。
     */
    public void triggerLogin() {
        ensureReady();
        callOnPage(() -> {
            loginGuided = true;
            guideLogin();
            return null;
        });
    }

    // ------------------------------------------------------------------
    // Cookie / 登录状态
    // ------------------------------------------------------------------

    public void saveCookiesToDb(String remark) {
        ensureReady();
        callOnPage(() -> {
            saveCookiesToDatabase(remark);
            return null;
        });
    }

    protected void saveCookiesToDatabase(String remark) {
        try {
            if (context == null) {
                log.warn("{}上下文不存在，无法保存Cookie", displayName);
                return;
            }
            List<Cookie> cookies = PlaywrightRuntime.filterCookiesByDomain(
                    context.cookies(), domainSuffix);
            String cookieJson = new ObjectMapper().writeValueAsString(cookies);
            boolean result = cookieService.saveOrUpdateCookie(platform, cookieJson, remark);
            if (result) {
                log.info("保存{}Cookie成功，共 {} 条，remark={}", displayName, cookies.size(), remark);
            }
        } catch (Exception e) {
            log.warn("保存{}Cookie失败: {}", displayName, e.getMessage());
        }
    }

    /**
     * 清理本平台独立上下文里的 Cookie，不影响其他平台。
     */
    public void clearCookies() {
        if (!isInitialized()) {
            return;
        }
        callOnPage(() -> {
            try {
                context.clearCookies();
                log.info("已清理{}独立上下文中的Cookie", displayName);
            } catch (Exception e) {
                log.error("清理{}上下文Cookie失败: {}", displayName, e.getMessage(), e);
                throw new RuntimeException("清理" + displayName + "上下文Cookie失败", e);
            }
            return null;
        });
    }

    /**
     * 退出登录：清理上下文 Cookie 并回到首页，避免页面还保留登录态 DOM 导致状态被重新判定为已登录。
     */
    public void logout() {
        clearCookies();
        setLoggedIn(false);
        if (!isInitialized()) {
            return;
        }
        callOnPage(() -> {
            navigateHome();
            syncLoginStatus(false);
            return null;
        });
    }

    public boolean isLoggedIn() {
        return statusHub.isLoggedIn(platform);
    }

    public void setLoggedIn(boolean loggedIn) {
        statusHub.setLoginStatus(platform, loggedIn);
    }

    public void pauseMonitoring() {
        monitoringPaused = true;
        log.debug("{}登录监控已暂停（独立会话）", displayName);
    }

    public void resumeMonitoring() {
        monitoringPaused = false;
        log.debug("{}登录监控已恢复（独立会话）", displayName);
    }

    // ------------------------------------------------------------------
    // 工具方法
    // ------------------------------------------------------------------

    protected String currentUrl() {
        try {
            return page == null ? null : page.url();
        } catch (Exception e) {
            return null;
        }
    }

    protected boolean isVisibleQuick(Locator locator) {
        try {
            return locator.isVisible(new Locator.IsVisibleOptions().setTimeout(LOCATOR_PROBE_TIMEOUT));
        } catch (Exception e) {
            return false;
        }
    }

    protected void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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

    // ------------------------------------------------------------------
    // 关闭
    // ------------------------------------------------------------------

    @PreDestroy
    public void destroy() {
        log.info("开始关闭{}独立浏览器会话...", displayName);
        try {
            if (!destroyed) {
                callOnPage(() -> {
                    closeInternal();
                    return null;
                });
            }
        } catch (Exception e) {
            log.warn("关闭{}独立会话时发生异常: {}", displayName, e.getMessage());
        } finally {
            destroyed = true;
            executor.shutdownNow();
        }
    }

    private void closeQuietly() {
        try {
            closeInternal();
        } catch (Exception e) {
            log.debug("清理{}浏览器失败（忽略）: {}", displayName, e.getMessage());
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
            log.info("{}独立浏览器已关闭", displayName);
        }
    }
}
