package com.getjobs.worker.manager;

import com.getjobs.application.service.CookieService;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.WaitUntilState;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Paths;

/**
 * 51job（前程无忧）独立浏览器会话。
 */
@Slf4j
@Component
public class Job51Session extends PlatformSession {

    private static final String JOB51_URL = "https://www.51job.com";
    private static final String JOB51_LOGIN_URL = "https://login.51job.com/login.php";
    private static final String JOB51_DOMAIN = "51job.com";

    public Job51Session(CookieService cookieService, PlatformStatusHub statusHub) {
        super("51job", "51job", "job51-playwright-thread",
                Paths.get(System.getProperty("user.dir"), "browser-data", "51job"),
                JOB51_URL, JOB51_DOMAIN, cookieService, statusHub);
    }

    @Override
    protected boolean checkLogin() {
        Page page = getPage();
        if (page == null) {
            return false;
        }
        try {
            // 未登录特征：存在“登录/注册”入口
            Locator loginBtn = page.locator("span.login.loginBtnClick").first();
            if (isVisibleQuick(loginBtn)) {
                String txt = loginBtn.textContent();
                if (txt != null && txt.contains("登录")) {
                    return false;
                }
            }
            // 已登录特征：顶部显示用户名入口或个人中心链接
            Locator userAnchor = page.locator("a.uname.e_icon.at");
            if (userAnchor.count() > 0 && isVisibleQuick(userAnchor.first())) {
                return true;
            }
            Locator myJobLink = page.locator("a[href*='/pc/my/myjob']");
            if (myJobLink.count() > 0 && isVisibleQuick(myJobLink.first())) {
                return true;
            }
            return page.locator(".login-info, .user-info, .username").count() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    protected void guideLogin() {
        Page page = getPage();
        if (page == null) {
            return;
        }
        try {
            Locator loginEntry = page.locator("span.login.loginBtnClick").first();
            if (isVisibleQuick(loginEntry)) {
                loginEntry.click(new Locator.ClickOptions().setTimeout(30000));
                log.info("已点击 51job 首页的“登录/注册”入口，等待用户登录...");
                return;
            }
            Locator altLoginEntry = page.locator("text=/登录\\/注册|登录|注册/").first();
            if (isVisibleQuick(altLoginEntry)) {
                altLoginEntry.click(new Locator.ClickOptions().setTimeout(30000));
                log.info("已点击 51job 首页的登录入口（文本匹配），等待用户登录...");
            } else {
                log.info("未找到 51job 登录入口元素，保持在首页等待用户自行登录");
            }
        } catch (Exception e) {
            log.warn("尝试点击 51job 登录入口时发生异常: {}，保持在首页等待用户登录", e.getMessage());
        }
    }

    /**
     * 手动触发登录：打开登录页并尽量切到微信扫码。
     */
    @Override
    public void triggerLogin() {
        ensureReady();
        callOnPage(() -> {
            Page page = getPage();
            if (page == null) {
                return null;
            }
            if (checkLogin()) {
                log.info("检测到已登录51job，跳过登录触发");
                return null;
            }

            try {
                page.navigate(JOB51_URL, new Page.NavigateOptions()
                        .setTimeout(60000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                guideLogin();
            } catch (Exception e) {
                log.debug("在首页尝试点击登录入口失败: {}", e.getMessage());
            }

            try {
                page.navigate(JOB51_LOGIN_URL, new Page.NavigateOptions()
                        .setTimeout(60000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));

                Locator wechatScanBtn = page.locator(
                        "i.passIcon.custom-cursor-on-hover[data-sensor-id='sensor_login_wechatScan'], "
                                + "i.passIcon[data-sensor-id='sensor_login_wechatScan'], "
                                + "[data-sensor-id='sensor_login_wechatScan']"
                ).first();

                if (isVisibleQuick(wechatScanBtn)) {
                    wechatScanBtn.click(new Locator.ClickOptions().setTimeout(30000));
                    log.info("已点击51job登录页的微信扫码按钮，等待用户扫码登录...");
                } else {
                    log.warn("未找到微信扫码登录按钮，用户可在登录页自行选择扫码方式");
                }
            } catch (Exception e) {
                log.warn("打开51job登录页失败: {}", e.getMessage());
            }
            return null;
        });
    }
}
