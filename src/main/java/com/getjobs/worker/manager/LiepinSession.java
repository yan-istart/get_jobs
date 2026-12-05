package com.getjobs.worker.manager;

import com.getjobs.application.service.CookieService;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.WaitUntilState;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Paths;

/**
 * 猎聘独立浏览器会话。
 *
 * <p>猎聘与 Boss / 51job / 智联各自使用独立的 Playwright 实例、持久化 profile、Page
 * 和单线程 executor，因此可以同时投递，互不排队。</p>
 */
@Slf4j
@Component
public class LiepinSession extends PlatformSession {

    private static final String LIEPIN_URL = "https://www.liepin.com";
    private static final String LIEPIN_LOGIN_URL = "https://www.liepin.com/login";
    private static final String LIEPIN_DOMAIN = "liepin.com";

    public LiepinSession(CookieService cookieService, PlatformStatusHub statusHub) {
        super("liepin", "猎聘", "liepin-playwright-thread",
                Paths.get(System.getProperty("user.dir"), "browser-data", "liepin"),
                LIEPIN_URL, LIEPIN_DOMAIN, cookieService, statusHub);
    }

    @Override
    protected boolean checkLogin() {
        Page page = getPage();
        if (page == null) {
            return false;
        }

        String pageUrl = currentUrl();
        if (pageUrl == null || !pageUrl.contains(LIEPIN_DOMAIN)) {
            // 页面还没到猎聘（about:blank、导航失败等），不能仅凭“没有登录入口”就判为已登录
            return false;
        }

        try {
            Locator loginEntry = page.locator(
                    "#header-quick-menu-login, a[href*='login'], a[data-key='login'], "
                            + "button[data-key='login'], text=/登录|注册/").first();
            if (isVisibleQuick(loginEntry)) {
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
    }

    @Override
    protected void guideLogin() {
        Page page = getPage();
        if (page == null) {
            return;
        }

        String currentUrl = currentUrl();
        try {
            if (currentUrl == null || !currentUrl.contains("/login")) {
                page.navigate(LIEPIN_LOGIN_URL, new Page.NavigateOptions()
                        .setTimeout(60000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                sleepQuietly(800);
            }

            Locator qrSwitch = page.locator(".switch-type-mask-img-box").first();
            if (isVisibleQuick(qrSwitch)) {
                qrSwitch.click();
                log.info("已切换到猎聘二维码登录页面，等待用户扫码...");
                return;
            }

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
            } else {
                log.info("猎聘登录页面已打开，等待用户扫码...");
            }
        } catch (Exception e) {
            log.warn("猎聘登录引导失败: {}", e.getMessage());
        }
    }
}
