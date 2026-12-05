package com.getjobs.worker.job51;

import com.getjobs.application.service.Job51Service;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实 Chrome 验证只点击列表行按钮；所有网络请求拦截，不真实投递。 */
@EnabledIfEnvironmentVariable(named = "JOB51_DOM_TEST", matches = "true")
class Job51ListDeliveryDomTest {
    private static Playwright playwright;
    private static Browser browser;

    /** 使用已安装的 Chrome，不复用或修改用户浏览器会话。 */
    @BeforeAll
    static void launch() {
        var env = new java.util.HashMap<>(System.getenv());
        env.put("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1");
        playwright = Playwright.create(new Playwright.CreateOptions().setEnv(env));
        var options = new BrowserType.LaunchOptions().setHeadless(true);
        String chrome = System.getenv("BOSS_TEST_CHROME");
        if (chrome != null) options.setExecutablePath(Path.of(chrome));
        browser = playwright.chromium().launch(options);
    }

    /** 释放本测试拥有的浏览器进程。 */
    @AfterAll
    static void shutdown() {
        if (browser != null) browser.close();
        if (playwright != null) playwright.close();
    }

    /** 即使没有复选框，也直接提交各行；不得进入任何详情或批量提交。 */
    @Test
    void clicksListButtonsWithoutCheckboxesBatchOrDetailNavigation() {
        Result result = runFixture("success", false, false);
        assertEquals(2, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=101", "/fixture/apply?jobId=102"), result.actions());
        verify(result.service()).markDelivered(101L);
        verify(result.service()).markDelivered(102L);
        assertEquals(0, result.detailRequests());
        assertEquals(1, result.pageCount());
    }

    /** 实际主列表标题为 span，岗位 ID 来自 sensorsdata，不能识别成公司或推荐职位。 */
    @Test
    void actualSearchDomUsesSensorIdsAndIgnoresCompanyAndRecommendedLinks() {
        Result result = runFixture("actualDom", false, false);
        assertEquals(2, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=101", "/fixture/apply?jobId=102"), result.actions());
        verify(result.service()).markDelivered(101L);
        verify(result.service()).markDelivered(102L);
        verify(result.service(), never()).markDelivered(999L);
        assertEquals(0, result.detailRequests());
        assertEquals(1, result.pageCount());
    }

    /** 主列表异步加载时先等待元数据行，不能从推荐区域提前结束搜索。 */
    @Test
    void waitsForActualSearchRowsBeforeInspectingCandidates() {
        Result result = runFixture("actualDomDelayed", false, false);
        assertEquals(2, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=101", "/fixture/apply?jobId=102"), result.actions());
        assertEquals(0, result.detailRequests());
    }

    /** 有会报批量限制的复选框时，也不触发复选框或批量按钮。 */
    @Test
    void rejectingCheckboxesAndBatchToolbarAreNeverUsed() {
        Result result = runFixture("success", true, false);
        assertEquals(2, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=101", "/fixture/apply?jobId=102"), result.actions());
        assertEquals(0, result.detailRequests());
        assertEquals(1, result.pageCount());
    }

    /** 第二行没有新反馈时，不能沿用第一行残留的成功提示。 */
    @Test
    void staleSuccessFromPreviousRowDoesNotConfirmNextRow() {
        Result result = runFixture("stale", false, false);
        assertEquals(1, result.delivered());
        assertEquals(2, result.actions().size());
        verify(result.service()).markDelivered(101L);
        verify(result.service(), never()).markDelivered(102L);
        assertTrue(result.progress().stream().anyMatch(message -> message.contains("未确认投递结果")));
        assertEquals(0, result.detailRequests());
    }

    /** 新的企业申请提示不能被旧的带数字成功通知覆盖。 */
    @Test
    void previousNumberedSuccessDoesNotOverrideCurrentExternalNotice() {
        Result result = runFixture("stackedExternal", false, false);
        assertEquals(1, result.delivered());
        assertEquals(2, result.actions().size());
        verify(result.service()).markDelivered(101L);
        verify(result.service(), never()).markDelivered(102L);
        assertTrue(result.progress().stream().anyMatch(message -> message.contains("企业招聘平台")));
        assertEquals(0, result.detailRequests());
    }

    /** 显示已投递的行跳过，仍能处理其他行。 */
    @Test
    void alreadyAppliedRowIsSkipped() {
        Result result = runFixture("applied", false, false);
        assertEquals(1, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=102"), result.actions());
        verify(result.service(), never()).markDelivered(101L);
        assertEquals(0, result.detailRequests());
    }

    /** 缺少按钮的行不能误点邻行或工具栏里的按钮。 */
    @Test
    void missingRowButtonDoesNotClickAnotherRowsControl() {
        Result result = runFixture("missing", false, false);
        assertEquals(1, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=102"), result.actions());
        verify(result.service()).markDelivered(102L);
        assertEquals(0, result.detailRequests());
    }

    /** 列表按钮禁用时不强制派发点击。 */
    @Test
    void disabledRowButtonIsSkipped() {
        Result result = runFixture("disabled", false, false);
        assertEquals(1, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=102"), result.actions());
        assertEquals(0, result.detailRequests());
    }

    /** 平台日限额结束本页剩余行，不尝试详情页或批量投递。 */
    @Test
    void dailyLimitStopsFollowingRows() {
        Result result = runFixture("limit", false, false);
        assertEquals(0, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=101"), result.actions());
        verify(result.service(), never()).markDelivered(anyLong());
        assertEquals(0, result.detailRequests());
    }

    /** 第一行成功后收到取消请求，不点击第二行。 */
    @Test
    void cancellationAfterSuccessStopsFollowingRows() {
        Result result = runFixture("success", false, true);
        assertEquals(1, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=101"), result.actions());
        assertEquals(1, result.pageCount());
    }

    /** 企业单独申请提示只记为跳过，不打开详情或外部站点。 */
    @Test
    void externalApplicationNoticeIsSkippedInPlace() {
        Result result = runFixture("external", false, false);
        assertEquals(1, result.delivered());
        verify(result.service(), never()).markDelivered(101L);
        verify(result.service()).markDelivered(102L);
        assertTrue(result.progress().stream().anyMatch(message -> message.contains("企业招聘平台")));
        assertEquals(0, result.detailRequests());
    }

    /** 没有关闭图标的结果弹窗通过“我知道了”关闭，再投递下一行。 */
    @Test
    void acknowledgmentPopupIsClosedBeforeNextApplication() {
        Result result = runFixture("modalAck", false, false);
        assertEquals(2, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=101", "/fixture/apply?jobId=102"), result.actions());
        assertNull(result.failure());
    }

    /** 成功弹窗无关闭按钮时，点击遮罩空白并等待遮罩退场再继续。 */
    @Test
    void successPopupClosesByClickingOutside() {
        Result result = runFixture("modalBlank", false, false);
        assertEquals(2, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=101", "/fixture/apply?jobId=102"), result.actions());
        assertNull(result.failure());
    }

    /** 取消后仍通过空白处关闭已经出现的成功弹窗。 */
    @Test
    void cancellationStillClosesPopupByClickingOutside() {
        Result result = runFixture("modalBlank", false, true);
        assertEquals(1, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=101"), result.actions());
    }

    /** 结果通知回调异常也必须关闭弹窗，不能让下一行被遮罩挡住。 */
    @Test
    void resultPopupIsClosedEvenWhenProgressReportingFails() {
        Result result = runFixture("modalIconAfterError", false, false);
        assertEquals(2, result.delivered());
        assertEquals(2, result.actions().size());
    }

    /** 先更新行状态、稍后弹窗的情况，也要等待关闭与遮罩退场。 */
    @Test
    void delayedPopupIsClosedBeforeNextRowIsClicked() {
        Result result = runFixture("modalDelayed", false, false);
        assertEquals(2, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=101", "/fixture/apply?jobId=102"), result.actions());
    }

    /** 取消之后仍清理已经出现的结果弹窗。 */
    @Test
    void cancellationStillClosesResultPopup() {
        Result result = runFixture("modalAck", false, true);
        assertEquals(1, result.delivered());
        assertEquals(List.of("/fixture/apply?jobId=101"), result.actions());
    }

    /** 无安全关闭入口时停止任务，不能误点“发送”作为关闭动作。 */
    @Test
    void unclosablePopupStopsTaskWithoutClickingSendOrNextRow() {
        Result result = runFixture("modalUnclosable", false, false);
        assertNotNull(result.failure());
        assertTrue(result.failure().getMessage().contains("弹窗"));
        assertEquals(List.of("/fixture/apply?jobId=101"), result.actions());
        verify(result.service(), never()).markDelivered(102L);
    }

    /**
     * 汇总可观察的结果。
     * @param delivered 成功数
     * @param actions 夹具收到的提交请求
     * @param detailRequests 非搜索页面请求数
     * @param pageCount 剩余标签页数
     * @param progress 进度说明
     * @param service 数据写回替身
     * @param failure 仅用于断言无法关闭弹窗时的预期失败
     */
    private record Result(int delivered, List<String> actions, int detailRequests, int pageCount,
                          List<String> progress, Job51Service service, RuntimeException failure) {}

    /**
     * 创建独立上下文和两条职位，所有提交均由本地夹具截获。
     * @param scenario 反馈或按钮状态
     * @param includeCheckboxes 是否包含会报批量限制的旧入口
     * @param cancelAfterFirst 是否在首次确认后取消
     * @return 实际执行结果
     */
    private Result runFixture(String scenario, boolean includeCheckboxes, boolean cancelAfterFirst) {
        try (BrowserContext context = browser.newContext()) {
            List<String> actions = new ArrayList<>();
            List<String> details = new ArrayList<>();
            StringBuilder rows = new StringBuilder("<div id='notice' role='alert'></div>");
            for (int id : new int[]{101, 102}) {
                String outcome = scenario.equals("limit") ? "达到上限" : scenario.equals("external") && id == 101
                        ? "需要到企业招聘平台单独申请" : "申请成功";
                String update = scenario.equals("stale") && id == 102 ? "" : "document.querySelector('#notice').textContent='" + outcome + "';";
                if (scenario.equals("stackedExternal")) {
                    outcome = id == 101 ? "投递成功1个" : "需要到企业招聘平台单独申请";
                    update = "document.body.insertAdjacentHTML('beforeend','<div role=alert>" + outcome + "</div>');";
                }
                if (scenario.startsWith("modal")) {
                    String close = scenario.equals("modalBlank") ? "" : scenario.equals("modalAck")
                            ? "<button onclick='closeTestPopup()'>我知道了</button>"
                            : scenario.equals("modalUnclosable")
                            ? "<button onclick=\"fetch('/fixture/send-resume',{method:'POST'})\">发送</button>"
                            : "<button class='el-dialog__headerbtn' aria-label='Close' onclick='closeTestPopup()'>×</button>";
                    String blankClose = scenario.equals("modalBlank") ? " onclick='closeTestPopup()'" : "";
                    String popupClass = scenario.equals("modalBlank") ? "van-popup" : "el-dialog";
                    String popup = "<div id='test-overlay' class='van-overlay'" + blankClose + " style='position:fixed;inset:0;background:rgba(0,0,0,.2);z-index:1000'></div>"
                            + "<div id='test-popup' class='" + popupClass + "' role='dialog' style='position:fixed;left:35%;top:25%;width:300px;background:white;padding:20px;z-index:1001'>"
                            + "<div class='el-dialog__body successContent'>投递成功！</div>" + close + "</div>";
                    String render = "document.body.insertAdjacentHTML('beforeend'," + org.json.JSONObject.quote(popup) + ");";
                    update = scenario.equals("modalDelayed")
                            ? "document.querySelector('#apply-" + id + "').textContent='已投递';setTimeout(()=>{" + render + "},150);"
                            : render;
                }
                String click = "fetch('/fixture/apply?jobId=" + id + "',{method:'POST'}).then(()=>{" + update + "})";
                if (scenario.startsWith("modal") && id == 102) click = "if(!window.__allowNext){fetch('/fixture/too-early',{method:'POST'});return;}" + click;
                rows.append("<div class='joblist-item'><div class='title'><a class='jname' href='/pc/jobdetail?jobId=")
                        .append(id).append("'>测试岗位 ").append(id).append("</a>")
                        .append("<a href='/pc/jobdetail?jobId=").append(id).append("'>详情</a></div>");
                if (includeCheckboxes) rows.append("<div class='ick' onclick=\"fetch('/fixture/checkbox',{method:'POST'});document.querySelector('#notice').textContent='该职位类型不可批量投递'\"></div>");
                if (!(scenario.equals("missing") && id == 101)) {
                    rows.append("<button id='apply-" + id + "' ").append(scenario.equals("disabled") && id == 101 ? "disabled " : "")
                            .append("onclick=\"").append(click.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")).append("\">")
                            .append(scenario.equals("applied") && id == 101 ? "已投递" : "投递").append("</button>");
                }
                rows.append("</div>");
            }
            rows.append("<div class='tabs_in'><button class='p_but'>全选</button><button class='p_but' onclick=\"fetch('/fixture/batch',{method:'POST'})\">批量投递</button></div>");
            if (scenario.startsWith("modal")) {
                rows.append("<script>window.__allowNext=false;function closeTestPopup(){setTimeout(()=>document.querySelector('#test-popup')?.remove(),100);setTimeout(()=>{document.querySelector('#test-overlay')?.remove();window.__allowNext=true;},250)}document.addEventListener('keydown',e=>{if(e.key==='Escape'){e.stopImmediatePropagation();e.preventDefault();}},true)</script>");
            }
            String body = rows.toString();
            if (scenario.startsWith("actualDom")) {
                try (var resource = getClass().getResourceAsStream("/fixtures/51job/search-list.html")) {
                    if (resource == null) throw new IllegalStateException("缺少实际列表结构夹具");
                    body = new String(resource.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                } catch (java.io.IOException e) { throw new IllegalStateException(e); }
            }
            if (scenario.equals("actualDomDelayed")) {
                body = "<p>正在加载搜索结果</p><script>setTimeout(()=>{document.body.innerHTML="
                        + org.json.JSONObject.quote(body).replace("</", "<\\/") + ";},500)</script>";
            }
            String fixtureHtml = body;
            context.route("**/*", route -> {
                var uri = java.net.URI.create(route.request().url());
                if (uri.getPath().startsWith("/fixture/")) {
                    actions.add(uri.getPath() + (uri.getQuery() == null ? "" : "?" + uri.getQuery()));
                    route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody("{}"));
                } else if (uri.getPath().equals("/pc/search")) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody(fixtureHtml));
                } else {
                    details.add(uri.toString());
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html").setBody("不应进入详情页面"));
                }
            });
            Page listing = context.newPage();
            if (scenario.startsWith("modal")) listing.setDefaultTimeout(600);
            Job51Service service = mock(Job51Service.class);
            Job51 worker = new Job51(service);
            Job51Config config = new Job51Config();
            config.setKeywords(List.of("测试"));
            worker.setConfig(config);
            worker.setPage(listing);
            List<String> progress = new ArrayList<>();
            AtomicBoolean stopped = new AtomicBoolean();
            worker.setShouldStopCallback(stopped::get);
            AtomicBoolean notificationFailed = new AtomicBoolean();
            worker.setProgressCallback((message, current, total) -> {
                progress.add(message);
                if (scenario.equals("modalIconAfterError") && message.contains("确认投递成功") && notificationFailed.compareAndSet(false, true)) {
                    throw new IllegalStateException("模拟通知回调异常");
                }
                if (cancelAfterFirst && message.contains("确认投递成功")) stopped.set(true);
            });
            int count = -1;
            RuntimeException failure = null;
            try (var ignored = mockStatic(PlaywrightUtil.class)) {
                try { count = worker.execute(); }
                catch (RuntimeException e) {
                    if (!scenario.equals("modalUnclosable")) throw e;
                    failure = e;
                }
            }
            assertFalse(listing.isClosed());
            assertEquals("undefined", listing.evaluate("() => typeof window.__getJobs51ApplyFeedback"));
            if (scenario.startsWith("modal") && !scenario.equals("modalUnclosable")) {
                assertEquals(0, listing.locator("#test-popup, #test-overlay").count(), "结束或取消后必须关闭弹窗和遮罩");
            }
            return new Result(count, actions, details.size(), context.pages().size(), progress, service, failure);
        }
    }
}
