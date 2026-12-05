package com.getjobs.worker.manager;

import com.getjobs.application.service.CookieService;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.WaitUntilState;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Paths;

/**
 * 智联招聘独立浏览器会话。
 */
@Slf4j
@Component
public class ZhilianSession extends PlatformSession {

    private static final String ZHILIAN_URL = "https://www.zhaopin.com";
    private static final String ZHILIAN_LOGIN_URL = "https://passport.zhaopin.com/login";
    private static final String ZHILIAN_DOMAIN = "zhaopin.com";

    public ZhilianSession(CookieService cookieService, PlatformStatusHub statusHub) {
        super("zhilian", "智联招聘", "zhilian-playwright-thread",
                Paths.get(System.getProperty("user.dir"), "browser-data", "zhilian"),
                ZHILIAN_URL, ZHILIAN_DOMAIN, cookieService, statusHub);
    }

    @Override
    protected boolean checkLogin() {
        Page page = getPage();
        if (page == null) {
            return false;
        }

        String url = currentUrl();
        if (url == null || !url.contains(ZHILIAN_DOMAIN)) {
            // 页面还没到智联（about:blank、导航失败等），不能判为已登录
            return false;
        }
        // 登录页上一定没有“我的智联”之类的登录态特征，直接判未登录
        if (url.contains("passport.zhaopin.com")) {
            return false;
        }

        boolean loginButtonExists = false;
        try {
            Locator loginButton = page.locator("a.home-header__c-no-login").first();
            if (loginButton.count() > 0) {
                loginButtonExists = true;
                String buttonText = loginButton.textContent();
                if (buttonText != null && buttonText.contains("登录")) {
                    loginButtonExists = true;
                }
            }
        } catch (Exception e) {
            log.debug("智联招聘：检查登录按钮时异常: {}", e.getMessage());
        }

        if (loginButtonExists) {
            return false;
        }

        if (url.contains("i.zhaopin.com")) {
            return true;
        }

        // 没有登录入口，通常说明已经登录
        return true;
    }

    @Override
    protected void guideLogin() {
        Page page = getPage();
        if (page == null) {
            return;
        }

        String currentUrl = currentUrl();
        try {
            if (currentUrl == null || !currentUrl.contains("passport.zhaopin.com/login")) {
                page.navigate(ZHILIAN_LOGIN_URL, new Page.NavigateOptions()
                        .setTimeout(60000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                try {
                    page.waitForLoadState(LoadState.DOMCONTENTLOADED,
                            new Page.WaitForLoadStateOptions().setTimeout(10_000));
                } catch (Exception ignored) {
                }
                try {
                    page.waitForSelector(
                            "div.zppp-panel-normal-bar__img, div.passport-login, #J_loginWrap, "
                                    + "div[class*='qrcode'], img[src*='qrcode']",
                            new Page.WaitForSelectorOptions().setTimeout(30000));
                } catch (Exception e) {
                    log.debug("智联招聘：登录页关键元素等待失败: {}", e.getMessage());
                }
            }

            Locator qrToggle = page.locator("div.zppp-panel-normal-bar__img").first();
            if (qrToggle.count() > 0 && isVisibleQuick(qrToggle)) {
                qrToggle.click(new Locator.ClickOptions().setTimeout(30000));
                log.info("已切换到智联二维码登录页面，等待用户扫码...");
            } else {
                log.info("智联招聘登录页面已打开，等待用户扫码...");
            }
        } catch (Exception e) {
            log.warn("智联招聘登录引导失败: {}", e.getMessage());
        }
    }
}
