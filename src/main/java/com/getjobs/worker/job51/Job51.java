package com.getjobs.worker.job51;

import com.getjobs.application.service.Job51Service;
import com.getjobs.worker.utils.JobUtils;
import com.getjobs.worker.utils.KeywordRoundRobin;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.WaitForSelectorState;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * @author loks666
 * 项目链接: <a href="https://github.com/loks666/get_jobs">https://github.com/loks666/get_jobs</a>
 * 前程无忧自动投递简历 - Playwright版本
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Job51 {

    // 显式setter，避免对 Lombok 的依赖导致编译问题
    @Setter
    private Page page;

    @Setter
    private Job51Config config;

    @Setter
    private ProgressCallback progressCallback;

    @Setter
    private Supplier<Boolean> shouldStopCallback;

    /** 仅累计平台明确确认的成功数，勾选和点击不计成功。 */
    private int deliveredCount;
    private final Job51Service job51Service;
    private boolean networkHooked = false;
    private boolean reachedDailyLimit = false;
    /** 每个关键词已处理的页内容，用于发现跳页被网站退回到旧页。 */
    private final java.util.Map<String, java.util.Set<List<Long>>> seenSearchPages = new java.util.HashMap<>();
    private final java.util.Set<String> processedRequestIds = new java.util.HashSet<>();
    @Getter
    private int currentPageNum = 0;
    // 当前页从JSON拦截到的jobId列表
    private final java.util.List<Long> currentPageJobIds = new java.util.ArrayList<>();

    private static final int DEFAULT_MAX_PAGE = 50;
    private static final String BASE_URL = "https://we.51job.com/pc/search?";
    /** 实际搜索主列表：标题是 span，岗位身份在 sensorsdata 中。 */
    private static final String SEARCH_ROW_SELECTOR = ".joblist-item-job[sensorsdata]";
    /** 用于提取列表职位身份，不会打开这些链接。 */
    private static final String JOB_LINK_SELECTOR = "a[href*='/pc/jobdetail?jobId='], a[href*='/pc/jobdetail'], a[href*='jobs.51job.com/'], a.jname[href]";
    /** 列表项上的直接投递文案。 */
    private static final java.util.regex.Pattern APPLY_LABEL = java.util.regex.Pattern.compile("^\\s*(?:投递|立即投递|投递简历|申请|申请职位|立即申请)\\s*$");
    /** 列表项已经提交的明确状态。 */
    private static final java.util.regex.Pattern APPLIED_LABEL = java.util.regex.Pattern.compile("^\\s*(?:已投递|已申请)\\s*$");
    /** 会阻挡下一个列表操作的弹窗，排除短暂的 Toast。 */
    private static final String MODAL_SELECTOR = ".el-dialog:visible, .el-message-box:visible, .van-popup:not(.van-toast):visible, .van-dialog:visible, [role='dialog']:visible";
    /** 只在这些遮罩本身命中时点击，避免误触遮罩下的职位。 */
    private static final String OVERLAY_SELECTOR = ".el-dialog__wrapper:visible, .v-modal:visible, .el-overlay:visible, .van-overlay:visible";
    /** 安全的关闭文案，不包含可能继续提交的按钮。 */
    private static final java.util.regex.Pattern CLOSE_LABEL = java.util.regex.Pattern.compile("^\\s*(?:我知道了|知道了|关闭|取消|返回列表)\\s*$");
    /** 页面反馈区域，供可见反馈读取与变化监听共同使用。 */
    private static final String FEEDBACK_SELECTOR = ".el-dialog__body, .el-message, .el-message-box, .van-toast, [role='alert'], [role='status'], .successContent, .el-notification__content, .van-dialog__message, .toast";


    /**
     * 进度回调接口
     */
    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    /**
     * 准备工作：加载配置、初始化数据
     */
    public void prepare() {
        deliveredCount = 0;
        seenSearchPages.clear();
        reachedDailyLimit = false;
        synchronized (currentPageJobIds) { currentPageJobIds.clear(); }
    }

    /**
     * 执行投递任务
     * @return 投递数量
     */
    public int execute() {
        long startTime = System.currentTimeMillis();

        try {
            // 检查配置是否有效
            if (config == null) {
                log.error("[51job] 配置为空，无法执行投递任务");
                sendProgress("配置为空，无法执行投递任务", null, null);
                return 0;
            }
            
            if (config.getKeywords() == null || config.getKeywords().isEmpty()) {
                log.warn("[51job] 关键词列表为空，无法执行投递任务");
                sendProgress("关键词列表为空，请先配置搜索关键词", null, null);
                return 0;
            }
            
            KeywordRoundRobin.run(KeywordRoundRobin.keywords(config.getKeywords()), DEFAULT_MAX_PAGE,
                    () -> shouldStop() || reachedDailyLimit, this::deliverKeywordPage);

            long duration = System.currentTimeMillis() - startTime;
            String message = String.format("51job投递完成，共投递%d个简历，用时%s",
                deliveredCount, formatDuration(duration));
            sendProgress(message, null, null);

        } catch (Exception e) {
            log.error("51job投递过程出现异常", e);
            throw new IllegalStateException("投递出现异常: " + e.getMessage(), e);
        }

        return deliveredCount;
    }

    /**
     * 只投递一个关键词的一页，处理后交还轮询调度器。
     * @param keyword 搜索关键词
     * @param pageNum 本关键词的目标页，从 1 开始
     * @return 是否可以在下一轮尝试下一页
     */
    boolean deliverKeywordPage(String keyword, int pageNum) {
        try {
            // 收敛日志：不输出关键词级日志，仅保留页级摘要

            // 在跳转前监听 51job 搜索接口，抓取 JSON 并保存到数据库 + 打印诊断日志
            if (!networkHooked) {
                try {
                    page.onResponse(r -> {
                        try {
                            String url = r.url();
                            if (url != null && url.contains("/api/job/search-pc") && "GET".equalsIgnoreCase(r.request().method())) {
                                int status = 0;
                                try { status = r.status(); } catch (Throwable ignored) {}
                                String text = null;
                                try { text = r.text(); } catch (Throwable ignored) {}
                                int len = text == null ? 0 : text.length();
                                // 基于 URL 的 requestId 做去重，避免重复解析
                                String requestId = null;
                                try {
                                    java.net.URI u = new java.net.URI(url);
                                    String q = u.getQuery();
                                    if (q != null) {
                                        for (String part : q.split("&")) {
                                            int i = part.indexOf('=');
                                            if (i > 0 && "requestId".equals(part.substring(0, i))) {
                                                requestId = java.net.URLDecoder.decode(part.substring(i + 1), java.nio.charset.StandardCharsets.UTF_8);
                                                break;
                                            }
                                        }
                                    }
                                } catch (Exception ignored) {}
                                if (requestId != null && !requestId.isBlank() && processedRequestIds.contains(requestId)) {
                                    return;
                                }
                                if (text != null) {
                                    // 根据 Content-Type 粗判是否为 JSON
                                    boolean isJson = false;
                                    try {
                                        java.util.Map<String, String> headers = r.headers();
                                        if (headers != null) {
                                            String ct = headers.getOrDefault("content-type", headers.get("Content-Type"));
                                            if (ct != null && ct.toLowerCase().contains("json")) isJson = true;
                                        }
                                    } catch (Throwable ignored) {}
                                    if (isJson) {
                                        // 解析并保存到数据库
                                        job51Service.parseAndPersistJob51SearchJson(text);
                                        // 📋 提取当前页的jobId列表并缓存
                                        List<Long> jobIds = extractJobIdsFromJson(text);
                                        if (jobIds != null && !jobIds.isEmpty()) {
                                            synchronized (currentPageJobIds) {
                                                currentPageJobIds.clear();
                                                currentPageJobIds.addAll(jobIds);
                                            }
                                        }
                                        if (requestId != null && !requestId.isBlank()) processedRequestIds.add(requestId);
                                    } // 非JSON静默跳过
                                }
                            }
                        } catch (Throwable e) {
                            // 静默错误
                        }
                    });
                    networkHooked = true;
                } catch (Throwable e) {
                    // 静默错误
                }
            }

            // 每次恢复关键词时清空上一关键词的页数据。
            synchronized (currentPageJobIds) { currentPageJobIds.clear(); }
            page.navigate(buildSearchUrl(keyword));
            PlaywrightUtil.sleep(1);

            // 检查是否需要登录
            if (checkNeedLogin()) {
                sendProgress("需要重新登录，跳过关键词: " + keyword, null, null);
                return false;
            }

            // 点击排序选项（选择第一个排序方式）
            try {
                Locator sortOptions = page.locator("div.ss");
                if (sortOptions.count() > 0) {
                    sortOptions.first().click();
                    PlaywrightUtil.sleep(1);
                }
            } catch (Exception e) { /* 静默 */ }

            if (shouldStop() || reachedDailyLimit) return false;
            sendProgress(String.format("轮询投递【%s】第 %d 页", keyword, pageNum), pageNum, DEFAULT_MAX_PAGE);
            currentPageNum = pageNum;
            if (pageNum > 1) {
                synchronized (currentPageJobIds) { currentPageJobIds.clear(); }
                if (!jumpToPage(pageNum)) return false;
            }
            PlaywrightUtil.sleep(2);
            awaitSearchRows();
            if (shouldStop()) return false;
            if (checkAccessVerification()) {
                sendProgress("出现访问验证，停止投递", null, null);
                return false;
            }
            if (detectNoJobs51job()) {
                sendProgress("关键词【" + keyword + "】没有更多职位，退出轮询", null, null);
                return false;
            }
            List<Long> ids = collectJobIdsOnPage();
            if (ids.isEmpty()) {
                synchronized (currentPageJobIds) { ids = new ArrayList<>(currentPageJobIds); }
            }
            List<Long> fingerprint = ids.stream().distinct().sorted().toList();
            if (!fingerprint.isEmpty() && !seenSearchPages.computeIfAbsent(keyword,
                    ignored -> new java.util.HashSet<>()).add(fingerprint)) {
                sendProgress("关键词【" + keyword + "】返回已处理页面，退出轮询", null, null);
                return false;
            }
            deliverCurrentPage();
            PlaywrightUtil.sleep(3);
            return !shouldStop() && !reachedDailyLimit;
        } catch (BlockingFeedbackException e) {
            throw e;
        } catch (Exception e) {
            log.warn("关键词【{}】第 {} 页失败，退出该关键词轮询: {}", keyword, pageNum, e.getMessage());
            sendProgress("关键词【" + keyword + "】搜索失败，继续其他关键词", null, null);
            return false;
        }
    }

    /** 等待主搜索结果或明确空态，不能把先出现的推荐链接当成搜索结果。 */
    private void awaitSearchRows() {
        page.waitForCondition(() -> shouldStop() || page.locator(SEARCH_ROW_SELECTOR).count() > 0
                        || page.locator(".joblist-item a.jname[href], .joblist-item a[href*='/pc/jobdetail']").count() > 0
                        || detectNoJobs51job() || checkAccessVerification(),
                new Page.WaitForConditionOptions().setTimeout(15000));
    }

    /**
     * 列表项身份，不保存或打开详情页面。
     * @param href 旧版列表的稳定岗位链接；主列表使用元数据 ID，此字段为空
     * @param jobId 当前列表项的岗位 ID，可为空
     * @param label 用户可见的岗位说明
     */
    private record SubmissionJob(String href, Long jobId, String label) {}

    /** 只点击当前列表项的投递按钮，每项仅提交一次，完成本页后交还轮询。 */
    void deliverCurrentPage() {
        for (SubmissionJob job : listingCandidates()) {
            if (shouldStop() || reachedDailyLimit) return;
            boolean attemptedClick = false;
            try {
                dismissFeedback(page, false);
                Locator row = findListingRow(job);
                if (row == null) {
                    sendProgress("未找到该列表项的投递入口，已跳过：" + job.label(), null, null);
                    continue;
                }
                if (visible(row.getByText(APPLIED_LABEL)) != null) {
                    sendProgress("职位已投递，跳过重复投递：" + job.label(), null, null);
                    continue;
                }
                row.hover();
                Locator apply = visible(listingApplyControls(row));
                if (apply == null || !apply.isEnabled() || "true".equals(apply.getAttribute("aria-disabled"))) {
                    sendProgress("列表投递按钮不可用，已跳过：" + job.label(), null, null);
                    continue;
                }
                if (shouldStop()) return;
                startFeedbackWatch();
                sendProgress("正在列表投递：" + job.label(), null, null);
                if (shouldStop()) return;
                attemptedClick = true;
                apply.click();
                recordFeedback(awaitRowFeedback(job), job);
            } catch (BlockingFeedbackException e) {
                throw e;
            } catch (RuntimeException e) {
                sendProgress("列表投递未确认成功，未重试：" + job.label(), null, null);
                log.warn("列表项投递未能确认结果: {}", e.getMessage());
            } finally {
                stopFeedbackWatch();
                if (attemptedClick) dismissFeedback(page, true);
                if (!shouldStop() && !reachedDailyLimit) PlaywrightUtil.sleep(1);
            }
        }
    }

    /**
     * 读取当前页职位身份，同岗位的标题和详情链接只产生一个候选。
     * @return 当前页按展示顺序排列的岗位
     */
    private List<SubmissionJob> listingCandidates() {
        java.util.Map<String, SubmissionJob> jobs = new java.util.LinkedHashMap<>();
        Locator searchRows = page.locator(SEARCH_ROW_SELECTOR);
        if (searchRows.count() > 0) {
            for (int i = 0; i < searchRows.count(); i++) {
                SubmissionJob job = sensorCandidate(searchRows.nth(i));
                if (job != null) jobs.putIfAbsent("id:" + job.jobId(), job);
            }
            return new ArrayList<>(jobs.values());
        }
        Locator links = page.locator(JOB_LINK_SELECTOR);
        for (int i = 0; i < links.count(); i++) {
            Locator link = links.nth(i);
            String href = link.getAttribute("href");
            if (href == null || !isJobLink(link, href)) continue;
            Long id = parseJobIdFromHref(href);
            String label = link.textContent();
            if (label == null || label.isBlank()) label = "第 " + (jobs.size() + 1) + " 个职位";
            jobs.putIfAbsent(id == null ? href : "id:" + id, new SubmissionJob(href, id, label.strip()));
        }
        return new ArrayList<>(jobs.values());
    }

    /**
     * 从实际主列表的元数据提取岗位身份，不使用公司链接或全页位置猜测。
     * @param row 搜索结果行
     * @return 具有有效岗位 ID 的候选，元数据无效时为空
     */
    private SubmissionJob sensorCandidate(Locator row) {
        try {
            String raw = row.getAttribute("sensorsdata");
            if (raw == null || raw.isBlank()) return null;
            org.json.JSONObject data = new org.json.JSONObject(raw);
            String id = data.optString("jobId", "");
            if (!id.matches("[1-9]\\d*")) return null;
            Long jobId = Long.valueOf(id);
            String title = data.optString("jobTitle", "");
            if (title.isBlank()) {
                Locator name = row.locator(".jname");
                if (name.count() > 0) title = name.first().innerText();
            }
            return new SubmissionJob(null, jobId, title.isBlank() ? "职位 " + jobId : title.strip());
        } catch (org.json.JSONException | NumberFormatException e) {
            log.debug("搜索结果行缺少有效岗位元数据，已跳过");
            return null;
        }
    }

    /**
     * 根据元数据 ID 精确恢复搜索结果行，兼容 JSON 字符串和数字 ID。
     * @param job 当前岗位
     * @return 对应主列表行，找不到时为空
     */
    private Locator sensorRow(SubmissionJob job) {
        String compact = "translate(@sensorsdata, ' \t\r\n', '')";
        String stringId = "\"jobId\":\"" + job.jobId() + "\"";
        String numberId = "\"jobId\":" + job.jobId();
        String predicate = "contains(" + compact + "," + xpathLiteral(stringId) + ") or contains(" + compact
                + "," + xpathLiteral(numberId + ",") + ") or contains(" + compact + "," + xpathLiteral(numberId + "}") + ")";
        Locator row = page.locator("xpath=//*[contains(concat(' ',normalize-space(@class),' '),' joblist-item-job ') and @sensorsdata and ("
                + predicate + ")]").first();
        if (row.count() == 0) return null;
        SubmissionJob current = sensorCandidate(row);
        return current != null && job.jobId().equals(current.jobId()) ? row : null;
    }

    /**
     * 区分职位链接与同域名的公司链接，避免把公司编号当成职位编号。
     * @param link 列表中的链接
     * @param href 链接地址
     * @return 是否可用作职位身份
     */
    private boolean isJobLink(Locator link, String href) {
        return href.contains("/pc/jobdetail") || href.matches(".*jobs\\.51job\\.com/.*/\\d+\\.html(?:[?#].*)?")
                || String.valueOf(link.getAttribute("class")).matches(".*(?:^|\\s)jname(?:\\s|$).*");
    }

    /**
     * 从稳定链接向上寻找本职位的列表项，禁止扩大到包含其他职位的容器。
     * @param job 待提交岗位
     * @return 具有行内投递按钮或已投递状态的列表项，找不到时为空
     */
    private Locator findListingRow(SubmissionJob job) {
        if (job.href() == null) return sensorRow(job);
        Locator anchor = page.locator("xpath=//a[@href=" + xpathLiteral(job.href()) + "]").first();
        if (anchor.count() == 0) return null;
        Locator row = anchor.locator("xpath=..");
        for (int depth = 0; depth < 8 && row.count() > 0; depth++) {
            Object tag = row.evaluate("el => el.tagName");
            if ("BODY".equals(tag) || "HTML".equals(tag) || !rowBelongsTo(row, job)) return null;
            if (listingApplyControls(row).count() > 0 || row.getByText(APPLIED_LABEL).count() > 0) return row;
            row = row.locator("xpath=..");
        }
        return null;
    }

    /**
     * 检查列表项内的职位链接是否都指向当前岗位。
     * @param row 待检查的容器
     * @param job 当前岗位身份
     * @return 是否只包含当前岗位
     */
    private boolean rowBelongsTo(Locator row, SubmissionJob job) {
        Locator links = row.locator(JOB_LINK_SELECTOR);
        boolean found = false;
        for (int i = 0; i < links.count(); i++) {
            Locator link = links.nth(i);
            String href = link.getAttribute("href");
            if (href == null || !isJobLink(link, href)) continue;
            Long id = parseJobIdFromHref(href);
            if (job.jobId() != null && id != null ? !job.jobId().equals(id) : !job.href().equals(href)) return false;
            found = true;
        }
        return found;
    }

    /**
     * 只匹配行内投递控件，不匹配岗位标题和会导航的详情链接。
     * @param row 当前职位列表项
     * @return 文案符合投递动作的行内控件
     */
    private Locator listingApplyControls(Locator row) {
        Locator direct = row.locator("button.btn.apply");
        if (direct.count() > 0) return direct.filter(new Locator.FilterOptions().setHasText(APPLY_LABEL));
        return row.locator("button, [role='button'], a:not([href]), a[href=''], a[href='#'], a[href^='javascript:'], "
                        + "[onclick]:not(a), [class*='apply']:not(a), [class*='deliver']:not(a), [class*='btn']:not(a), [class*='button']:not(a)")
                .filter(new Locator.FilterOptions().setHasText(APPLY_LABEL));
    }

    /**
     * 将链接转义为 XPath 字符串，不把 DOM 中的引号解释成选择器代码。
     * @param value 原始链接
     * @return XPath 字符串字面量
     */
    private String xpathLiteral(String value) {
        if (!value.contains("'")) return "'" + value + "'";
        if (!value.contains("\"")) return "\"" + value + "\"";
        return "concat('" + value.replace("'", "',\"'\",'") + "')";
    }

    /**
     * 等待当前行状态变化或本次点击的新反馈，不能借用上一行成功消息。
     * @param job 本次实际点击的列表项
     * @return 本次可确认的结果
     */
    private Job51ApplicationFeedback awaitRowFeedback(SubmissionJob job) {
        try {
            page.waitForCondition(() -> shouldStop()
                            || currentRowFeedback(job).kind() != Job51ApplicationFeedback.Kind.UNKNOWN,
                    new Page.WaitForConditionOptions().setTimeout(8000));
        } catch (com.microsoft.playwright.TimeoutError e) {
            log.info("等待当前列表项反馈超时，不自动重复提交");
        }
        return currentRowFeedback(job);
    }

    /**
     * 只接受当前行已投递状态，或点击后新产生的通知；日限额始终有效。
     * @param job 本次列表项
     * @return 当前点击的反馈
     */
    private Job51ApplicationFeedback currentRowFeedback(SubmissionJob job) {
        Job51ApplicationFeedback feedback = readFeedback(page, 1);
        if (feedback.kind() == Job51ApplicationFeedback.Kind.LIMIT) return feedback;
        Locator row = findListingRow(job);
        if (row != null && visible(row.getByText(APPLIED_LABEL)) != null) {
            return Job51ApplicationFeedback.parse("已投递", 1);
        }
        Object freshText = page.evaluate("() => window.__getJobs51ApplyFeedback?.revision > 0 ? window.__getJobs51ApplyFeedback.text : null");
        if (freshText instanceof String text) return Job51ApplicationFeedback.parse(text, 1);
        return Job51ApplicationFeedback.parse("", 1);
    }

    /** 监听本次点击后通知区域的变化，只读取新产生的反馈文本。 */
    private void startFeedbackWatch() {
        page.evaluate("""
                selector => {
                    window.__getJobs51ApplyFeedback?.observer.disconnect();
                    const state = { revision: 0, text: '' };
                    const feedback = /不可批量投递|不支持批量投递|单独申请|投递成功|申请成功|今日投递太多|明天再来|达到上限|次数过多|已申请|已投递/;
                    const addNearest = (node, notices) => {
                        const element = node.nodeType === Node.ELEMENT_NODE ? node : node.parentElement;
                        const nearest = element?.closest(selector);
                        if (nearest && feedback.test(nearest.textContent || '')) notices.add(nearest);
                    };
                    state.observer = new MutationObserver(records => {
                        const notices = new Set();
                        for (const record of records) {
                            if (record.type === 'characterData') addNearest(record.target, notices);
                            for (const node of record.addedNodes) {
                                if (!feedback.test(node.textContent || '')) continue;
                                addNearest(node, notices);
                                if (node.nodeType === Node.ELEMENT_NODE) {
                                    for (const item of node.querySelectorAll(selector)) {
                                        if (feedback.test(item.textContent || '')) notices.add(item);
                                    }
                                }
                            }
                        }
                        if (notices.size > 0) {
                            state.revision++;
                            state.text = [...notices].map(item => item.innerText || item.textContent || '').join('\\n');
                        }
                    });
                    state.observer.observe(document.body, { subtree: true, childList: true, characterData: true });
                    window.__getJobs51ApplyFeedback = state;
                }
                """, FEEDBACK_SELECTOR);
    }

    /** 清理本次点击的反馈监听，取消和异常路径也必须释放。 */
    private void stopFeedbackWatch() {
        try {
            page.evaluate("() => { window.__getJobs51ApplyFeedback?.observer.disconnect(); delete window.__getJobs51ApplyFeedback; }");
        } catch (RuntimeException e) {
            log.debug("释放列表投递反馈监听失败: {}", e.getMessage());
        }
    }

    /**
     * 仅检查可见的通知、弹窗和明确反馈文案。
     * @param target 目标页面
     * @param requested 本次提交数量
     * @return 当前可见反馈
     */
    private Job51ApplicationFeedback readFeedback(Page target, int requested) {
        StringBuilder text = new StringBuilder();
        Locator notifications = target.locator(FEEDBACK_SELECTOR);
        for (int i = 0; i < notifications.count(); i++) {
            if (notifications.nth(i).isVisible()) text.append(notifications.nth(i).innerText()).append('\n');
        }
        Locator markers = target.getByText(java.util.regex.Pattern.compile(
                "不可批量投递|不支持批量投递|企业招聘平台单独申请|投递成功|申请成功|今日投递太多|休息一下明天再来|达到上限|次数过多|^\\s*(?:已申请|已投递)\\s*$"));
        for (int i = 0; i < markers.count(); i++) {
            Locator marker = markers.nth(i);
            if (marker.isVisible()) text.append(marker.innerText()).append('\n');
        }
        return Job51ApplicationFeedback.parse(text.toString(), requested);
    }

    /**
     * 查找第一个可见控件，不强制点击隐藏按钮。
     * @param controls 候选控件
     * @return 可见控件或空值
     */
    private Locator visible(Locator controls) {
        for (int i = 0; i < controls.count(); i++) if (controls.nth(i).isVisible()) return controls.nth(i);
        return null;
    }

    /**
     * 只累计当前列表项明确确认的成功，不把点击当作成功。
     * @param feedback 本次点击的反馈
     * @param submitted 本次实际点击的岗位
     */
    private void recordFeedback(Job51ApplicationFeedback feedback, SubmissionJob submitted) {
        deliveredCount += feedback.successCount();
        if (feedback.kind() == Job51ApplicationFeedback.Kind.CONFIRMED) {
            if (submitted.jobId() != null) {
                try { job51Service.markDelivered(submitted.jobId()); }
                catch (RuntimeException e) { log.warn("列表投递已成功，但岗位状态写回失败: {}", e.getMessage()); }
            }
            sendProgress("确认投递成功 " + feedback.successCount() + " 个职位", null, null);
        } else if (feedback.kind() == Job51ApplicationFeedback.Kind.PARTIAL) {
            sendProgress("本次列表投递未确认成功，未自动重试", null, null);
        } else if (feedback.kind() == Job51ApplicationFeedback.Kind.LIMIT) {
            reachedDailyLimit = true;
            sendProgress("达到日投递上限，停止投递", null, null);
        } else if (feedback.kind() == Job51ApplicationFeedback.Kind.EXTERNAL) {
            sendProgress("需要到企业招聘平台单独申请，已跳过", null, null);
        } else if (feedback.kind() == Job51ApplicationFeedback.Kind.UNSUPPORTED) {
            sendProgress("平台拒绝本次列表投递，已跳过该职位", null, null);
        } else {
            sendProgress("未确认投递结果，未计入成功且未自动重试", null, null);
        }
    }

    /**
     * 清理反馈与遮罩；异常和取消后也必须执行，避免下一行被遮挡。
     * @param target 反馈所在页面
     * @param awaitPopup 是否短暂等待行状态更新后延迟出现的弹窗
     * @throws BlockingFeedbackException 弹窗或遮罩无法安全关闭时停止当前平台任务
     */
    private void dismissFeedback(Page target, boolean awaitPopup) {
        try {
            if (awaitPopup && target.locator(MODAL_SELECTOR).count() == 0) {
                try {
                    target.waitForCondition(() -> target.locator(MODAL_SELECTOR).count() > 0,
                            new Page.WaitForConditionOptions().setTimeout(500));
                } catch (com.microsoft.playwright.TimeoutError ignored) {
                    // 行内状态或 Toast 也可以确认成功，不一定出现弹窗。
                }
            }
            for (int attempt = 0; attempt < 5; attempt++) {
                Locator dialogs = target.locator(MODAL_SELECTOR);
                int count = dialogs.count();
                if (count == 0) break;
                Locator dialog = dialogs.last();
                Locator close = visible(dialog.locator("button.el-dialog__headerbtn, button.el-message-box__headerbtn, .van-popup__close-icon, button[aria-label='Close'], button[aria-label='关闭']"));
                if (close == null) close = visible(dialog.locator("button, [role='button']")
                        .filter(new Locator.FilterOptions().setHasText(CLOSE_LABEL)));
                if (close != null) {
                    close.click(new Locator.ClickOptions().setTimeout(2000));
                } else if (!clickFeedbackBlank(target)) {
                    target.keyboard().press("Escape");
                }
                target.waitForCondition(() -> target.locator(MODAL_SELECTOR).count() < count,
                        new Page.WaitForConditionOptions().setTimeout(3000));
            }
            target.waitForCondition(() -> target.locator(MODAL_SELECTOR).count() == 0
                            && target.locator(OVERLAY_SELECTOR).count() == 0,
                    new Page.WaitForConditionOptions().setTimeout(3000));
        } catch (RuntimeException e) {
            throw new BlockingFeedbackException("投递结果弹窗或遮罩未关闭，已停止 51job 投递，请先关闭弹窗", e);
        }
    }

    /**
     * 点击弹窗外的遮罩空白，只选择浏览器命中测试确认属于遮罩本身的位置。
     * @param target 反馈所在页面
     * @return 是否找到并点击了安全的空白位置
     */
    private boolean clickFeedbackBlank(Page target) {
        Locator overlays = target.locator(OVERLAY_SELECTOR);
        for (int i = overlays.count() - 1; i >= 0; i--) {
            Object point = overlays.nth(i).evaluate("""
                    el => {
                        const r = el.getBoundingClientRect();
                        const left = Math.max(0, r.left), right = Math.min(innerWidth, r.right);
                        const top = Math.max(0, r.top), bottom = Math.min(innerHeight, r.bottom);
                        if (right - left < 16 || bottom - top < 16) return null;
                        for (const [x, y] of [[left + 8, top + 8], [right - 8, top + 8],
                                [left + 8, bottom - 8], [right - 8, bottom - 8]]) {
                            if (document.elementFromPoint(x, y) === el) return {x, y};
                        }
                        return null;
                    }
                    """);
            if (point instanceof java.util.Map<?, ?> coordinates
                    && coordinates.get("x") instanceof Number x && coordinates.get("y") instanceof Number y) {
                target.mouse().click(x.doubleValue(), y.doubleValue());
                return true;
            }
        }
        return false;
    }

    /** 阻挡弹窗必须终止整个任务，不能被关键词级错误恢复吞掉。 */
    private static final class BlockingFeedbackException extends IllegalStateException {
        /**
         * 保留无法继续安全操作的原因，交由任务状态展示。
         * @param message 用户可见的停止原因
         * @param cause 浏览器关闭或等待失败的原因
         */
        private BlockingFeedbackException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * 跳转到指定页码
     */
    private boolean jumpToPage(int pageNum) {
        for (int retry = 0; retry < 3; retry++) {
            try {
                if (shouldStop()) {
                    return false;
                }

                // 跳页前先尝试关闭可能遮挡操作的弹框
                closeAnyModalOverlays();

                Locator pageInput = page.locator("#jump_page");
                if (pageInput.count() == 0) {
                    log.warn("未找到页码输入框");
                    return false;
                }

                PlaywrightUtil.sleep(1);
                pageInput.click();
                pageInput.fill("");
                pageInput.fill(String.valueOf(pageNum));

                // 点击跳转按钮
                Locator jumpButton = page.locator("#app > div > div.post > div > div > div.j_result > div > div:nth-child(2) > div > div.bottom-page > div > div > span.jumpPage");
                if (jumpButton.count() > 0) {
                    jumpButton.click();
                }

                // 滚动到页面顶部
                page.evaluate("window.scrollTo(0, 0)");
                PlaywrightUtil.sleep(2);

                log.info("成功跳转到第{}页", pageNum);
                return true;
            } catch (Exception e) {
                log.warn("跳转到第{}页失败，重试第{}次: {}", pageNum, retry + 1, e.getMessage());
                PlaywrightUtil.sleep(1);

                // 检查是否出现异常，如果出现则刷新页面
                if (checkAccessVerification()) {
                    return false;
                }
                page.reload();
                PlaywrightUtil.sleep(2);
            }
        }
        return false;
    }

    /**
     * 统一关闭可能出现的弹框覆盖层（ElementUI/VanPopup 等）。
     */
    private void closeAnyModalOverlays() {
        try {
            boolean closedOnce = false;
            for (int t = 0; t < 3; t++) {
                boolean closedThisRound = false;
                Locator headerClose = page.locator("button.el-dialog__headerbtn, button[aria-label='Close']");
                if (headerClose.count() > 0 && headerClose.first().isVisible()) {
                    try {
                        headerClose.first().click(new Locator.ClickOptions().setForce(true).setTimeout(2000));
                        closedThisRound = true;
                    } catch (Exception ignored) {}
                }
                // 直接点击关闭图标或其父按钮
                Locator iconClose = page.locator("i.el-dialog__close.el-icon.el-icon-close");
                if (iconClose.count() > 0 && iconClose.first().isVisible()) {
                    try {
                        iconClose.first().evaluate("el => el.parentElement && el.parentElement.click()");
                        closedThisRound = true;
                    } catch (Exception ignored) {}
                }
                Locator okBtn = page.locator(".el-dialog__footer button:has-text('确定'), .el-message-box__btns button:has-text('确定')");
                if (okBtn.count() > 0 && okBtn.first().isVisible()) {
                    okBtn.first().click();
                    closedThisRound = true;
                }
                // JS 一次性点击所有可能的关闭按钮，作为强兜底
                if (!closedThisRound) {
                    try {
                        page.evaluate("document.querySelectorAll('button.el-dialog__headerbtn, button[aria-label=\\'Close\\']').forEach(b=>b.click())");
                    } catch (Exception ignored) {}
                }
                Locator popupClose = page.locator(".van-popup__close-icon, .van-icon-cross");
                if (popupClose.count() > 0 && popupClose.first().isVisible()) {
                    popupClose.first().click();
                    closedThisRound = true;
                }
                if (!closedThisRound) break;
                closedOnce = true;
                PlaywrightUtil.sleep(1);
            }
            if (closedOnce) {
                // 等待弹层移除
                try { page.waitForSelector(".el-dialog__wrapper, .van-popup", new Page.WaitForSelectorOptions().setState(WaitForSelectorState.DETACHED).setTimeout(2000)); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            log.debug("关闭弹框覆盖层失败: {}", e.getMessage());
        }
    }

    /**
     * 检查是否需要登录
     */
    private boolean checkNeedLogin() {
        try {
            Locator loginElement = page.locator("//a[contains(@class, 'uname')]");
            if (loginElement.count() > 0) {
                String text = loginElement.textContent();
                return text != null && text.contains("登录");
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 检查是否出现访问验证
     */
    private boolean checkAccessVerification() {
        try {
            Locator wafTitle = page.locator("//p[@class='waf-nc-title']");
            Locator wafScript = page.locator("script[name^='aliyunwaf_']");
            Locator verifyText = page.locator("text=访问验证, text=请按住滑块");
            if ((wafTitle.count() > 0 && wafTitle.first().isVisible()) || wafScript.count() > 0 || verifyText.count() > 0) {
                log.error("出现访问验证，需要手动处理");
                return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 检测 51job 页面是否显示“无职位/没有符合条件的职位”等提示。
     */
    private boolean detectNoJobs51job() {
        try {
            String[] kws = new String[]{
                    "暂无职位", "没有符合条件的职位", "暂无符合条件职位", "暂无符合职位", "暂无相关职位"
            };
            for (String kw : kws) {
                Locator t = page.locator("text=" + kw);
                if (t.count() > 0 && t.first().isVisible()) {
                    return true;
                }
            }
            // 常见空态容器（若存在则进一步通过文本确认）
            Locator empty = page.locator(".el-empty, .empty, .no-result, .no_res");
            if (empty.count() > 0) {
                java.util.List<String> texts = new java.util.ArrayList<>();
                try { texts = empty.allInnerTexts(); } catch (Exception ignored) {}
                for (String t : texts) {
                    if (t == null) continue;
                    String tt = t.replace('\n', ' ').trim();
                    for (String kw : kws) {
                        if (tt.contains(kw)) return true;
                    }
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 构建搜索URL
     */
    private String buildSearchUrl(String keyword) {
        StringBuilder url = new StringBuilder(BASE_URL);
        url.append(JobUtils.appendListParam("jobArea", config.getJobArea()));
        url.append(JobUtils.appendListParam("salary", config.getSalary()));
        url.append("&keyword=").append(java.net.URLEncoder.encode(keyword, java.nio.charset.StandardCharsets.UTF_8));
        return url.toString();
    }

    /**
     * 采集当前页岗位 ID，不修改停止或日限额状态。
     * @return 从链接与数据属性解析的去重 ID 列表
     */
    private List<Long> collectJobIdsOnPage() {
        if (page.locator(SEARCH_ROW_SELECTOR).count() > 0) {
            return listingCandidates().stream().map(SubmissionJob::jobId).distinct().toList();
        }
        List<Long> ids = new ArrayList<>();
        try {
            // 1) 解析常见 jobdetail 链接形态
            Locator anchors = page.locator(
                    "a[href*='/pc/jobdetail?jobId='], " +
                    "a[href*='/pc/jobdetail'], " +
                    "a[href*='jobs.51job.com/'], " +
                    "a.jname[href]"
            );
            int count = anchors.count();
            for (int i = 0; i < count; i++) {
                try {
                    String href = anchors.nth(i).getAttribute("href");
                    Long id = parseJobIdFromHref(href);
                    if (id != null) ids.add(id);
                } catch (Exception ignored) {}
            }

            // 2) 解析卡片上的数据属性（部分页面存在）
            try {
                Locator cards = page.locator("[data-jobid], [data-analysis-jobid], [data-job-id]");
                int c = cards.count();
                for (int i = 0; i < c; i++) {
                    try {
                        String v = null;
                        Locator card = cards.nth(i);
                        v = v == null ? card.getAttribute("data-jobid") : v;
                        v = v == null ? card.getAttribute("data-analysis-jobid") : v;
                        v = v == null ? card.getAttribute("data-job-id") : v;
                        if (v != null) {
                            try {
                                Long id = Long.parseLong(v.replaceAll("[^0-9]", ""));
                                if (id != null) ids.add(id);
                            } catch (Exception ignored) {}
                        }
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}

            // 去重
            java.util.Set<Long> uniq = new java.util.LinkedHashSet<>(ids);
            ids = new java.util.ArrayList<>(uniq);

            // 记录采集到的数量与部分样例，便于诊断
            try {
                if (!ids.isEmpty()) {
                    String sample = ids.stream().limit(5).map(String::valueOf).collect(java.util.stream.Collectors.joining(", "));
                    log.info("[51job] 当前页采集到 {} 个 jobId, 示例: {}", ids.size(), sample);
                } else {
                    log.debug("当前页 DOM 中未提取到岗位 ID，交由接口缓存和页面状态判断");
                }
            } catch (Exception ignored) {}
        } catch (Exception e) {
            log.debug("采集当前页 jobId 失败: {}", e.getMessage());
        }
        return ids;
    }

    private Long parseJobIdFromHref(String href) {
        if (href == null || href.isEmpty()) return null;
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("[?&]jobId=(\\d+)").matcher(href);
            if (m.find()) {
                return Long.parseLong(m.group(1));
            }
            java.util.regex.Matcher m2 = java.util.regex.Pattern.compile("/(\\d+)\\.html").matcher(href);
            if (m2.find()) {
                return Long.parseLong(m2.group(1));
            }
            // 兜底：从路径段中找较长数字片段
            java.util.regex.Matcher m3 = java.util.regex.Pattern.compile("(\\d{5,})").matcher(href);
            if (m3.find()) {
                return Long.parseLong(m3.group(1));
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * 格式化时长
     */
    private String formatDuration(long millis) {
        long seconds = millis / 1000;
        long minutes = seconds / 60;
        long hours = minutes / 60;

        if (hours > 0) {
            return String.format("%d小时%d分钟", hours, minutes % 60);
        } else if (minutes > 0) {
            return String.format("%d分钟%d秒", minutes, seconds % 60);
        } else {
            return String.format("%d秒", seconds);
        }
    }

    /**
     * 发送进度消息
     */
    private void sendProgress(String message, Integer current, Integer total) {
        if (progressCallback != null) {
            progressCallback.accept(message, current, total);
        }
    }

    /**
     * 检查是否应该停止
     */
    private boolean shouldStop() {
        return shouldStopCallback != null && shouldStopCallback.get();
    }

    /**
     * 从JSON文本中提取jobId列表
     */
    private List<Long> extractJobIdsFromJson(String json) {
        List<Long> jobIds = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) {
            return jobIds;
        }
        
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(json);
            
            // 兼容多种列表命名
            com.fasterxml.jackson.databind.JsonNode list = root.path("data").path("items");
            if (!list.isArray()) list = root.path("data").path("jobList");
            if (!list.isArray()) list = root.path("data").path("list");
            if (!list.isArray()) list = root.path("data").path("jobs");
            if (!list.isArray()) list = root.path("resultbody").path("job").path("items");
            if (!list.isArray()) list = root.path("job").path("items");
            if (!list.isArray()) list = root.path("resultbody").path("items");
            
            if (!list.isArray()) {
                return jobIds;
            }
            
            // 提取每个jobId
            for (com.fasterxml.jackson.databind.JsonNode item : list) {
                com.fasterxml.jackson.databind.JsonNode jobIdNode = item.path("jobId");
                if (!jobIdNode.isMissingNode() && !jobIdNode.isNull()) {
                    try {
                        Long jobId = jobIdNode.asLong();
                        if (jobId != null && jobId > 0) {
                            jobIds.add(jobId);
                        }
                    } catch (Exception e) {
                        // 忽略单个解析失败
                    }
                }
            }
            
        } catch (Exception e) {
            log.warn("[51job] 解析JSON提取jobId失败: {}", e.getMessage());
        }
        
        return jobIds;
    }
}
