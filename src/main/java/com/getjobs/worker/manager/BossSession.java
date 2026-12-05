package com.getjobs.worker.manager;

import com.getjobs.application.service.CookieService;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.Cookie;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Paths;
import java.util.Set;

/**
 * Boss直聘独立浏览器会话。
 */
@Slf4j
@Component
public class BossSession extends PlatformSession {

    private static final String BOSS_URL = "https://www.zhipin.com";
    private static final String BOSS_LOGIN_URL = BOSS_URL + "/web/user/?ka=header-login";
    private static final String BOSS_DOMAIN = "zhipin.com";

    /** Boss 登录态 Cookie：出现任意一个即视为已登录 */
    private static final Set<String> LOGIN_COOKIES = Set.of("bst", "wt2", "zp_at", "geek_zp_token");

    public BossSession(CookieService cookieService, PlatformStatusHub statusHub) {
        super("boss", "Boss直聘", "boss-playwright-thread",
                Paths.get(System.getProperty("user.dir"), "browser-data", "boss"),
                "https://www.zhipin.com/web/geek/jobs", BOSS_DOMAIN,
                cookieService, statusHub);
    }

    @Override
    protected boolean checkLogin() {
        // 最可靠的信号是登录态 Cookie：不受页面渲染、跳转、加载速度影响。
        try {
            for (Cookie cookie : getContext().cookies(BOSS_URL)) {
                if (LOGIN_COOKIES.contains(cookie.name)
                        && cookie.value != null && !cookie.value.isBlank()) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }

        Page page = getPage();
        if (page == null) {
            return false;
        }

        try {
            Locator userLabel = page.locator("li.nav-figure span.label-text").first();
            if (isVisibleQuick(userLabel)) {
                return true;
            }
        } catch (Exception ignored) {
        }

        try {
            Locator navFigure = page.locator("li.nav-figure").first();
            if (isVisibleQuick(navFigure)) {
                return true;
            }
        } catch (Exception ignored) {
        }

        try {
            Locator loginAnchor = page.locator("li.nav-sign a, .btns").first();
            if (isVisibleQuick(loginAnchor)) {
                String text = loginAnchor.textContent(new Locator.TextContentOptions()
                        .setTimeout(LOCATOR_PROBE_TIMEOUT));
                if (text != null && text.contains("登录")) {
                    return false;
                }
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
        if (currentUrl == null || !currentUrl.contains("/web/user/")) {
            page.navigate(BOSS_LOGIN_URL);
            sleepQuietly(800);
        }

        // 尝试切换到二维码登录（点击“APP扫码登录”按钮），优先使用新版选择器
        try {
            Locator qrSwitch = page.locator(".btn-sign-switch.ewm-switch").first();
            if (isVisibleQuick(qrSwitch)) {
                qrSwitch.click();
            } else {
                Locator tip = page.getByText("APP扫码登录").first();
                if (isVisibleQuick(tip)) {
                    tip.click();
                    log.info("已点击包含文本的二维码登录切换提示（APP扫码登录）");
                } else {
                    Locator legacy = page.locator("li.sign-switch-tip").first();
                    if (isVisibleQuick(legacy)) {
                        legacy.click();
                        log.info("已通过旧版选择器切换二维码登录（li.sign-switch-tip）");
                    } else {
                        log.info("未找到二维码登录切换按钮，保持当前登录页");
                    }
                }
            }
        } catch (Exception e) {
            log.debug("切换Boss二维码登录失败: {}", e.getMessage());
        }
    }
}
