package com.getjobs.worker.service;

import com.getjobs.application.service.ConfigService;
import com.getjobs.worker.dto.JobProgressMessage;
import com.getjobs.worker.job51.Job51;
import com.getjobs.worker.job51.Job51Config;
import com.getjobs.worker.manager.Job51Session;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.function.Consumer;

/**
 * 51job任务服务
 * 管理51job平台的投递任务执行和状态
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class Job51JobService implements JobPlatformService {
    private static final String PLATFORM = "51job";

    private final Job51Session job51Session;
    private final ObjectProvider<Job51> job51Provider;
    private final ConfigService configService;

    /** 本平台唯一的任务状态所有者。 */
    private final DeliveryTask task = new DeliveryTask(PLATFORM);

    /** {@inheritDoc} */
    @Override
    public boolean startDelivery(Consumer<JobProgressMessage> progressCallback) {
        return task.start(this::runDelivery, progressCallback);
    }

    /** {@inheritDoc} */
    @Override
    public void executeDelivery(Consumer<JobProgressMessage> progressCallback) {
        task.execute(this::runDelivery, progressCallback);
    }

    /**
     * 使用本平台会话执行投递，由任务状态机管理生命周期。
     * @param progressCallback 任务状态机提供的进度入口
     */
    private void runDelivery(Consumer<JobProgressMessage> progressCallback) {
        try {
            // 浏览器可能已被手动关闭 / 崩溃，先确保可用，必要时重新拉起
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "检查浏览器状态..."));
            job51Session.ensureReady();

            // 获取51job页面实例
            Page page = job51Session.getPage();
            if (page == null) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "51job页面未初始化"));
                return;
            }

            // 检查是否已登录
            if (!job51Session.isLoggedIn()) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先登录51job"));
                return;
            }

            // 初始化期间也可以接收停止请求
            if (shouldStop()) return;

            // 暂停后台登录监控，避免与投递流程并发访问同一Page
            job51Session.pauseMonitoring();

            // 加载配置（统一从 job51_config 专表读取）
            Job51Config config = configService.getJob51Config();
            if (config == null || config.getKeywords() == null || config.getKeywords().isEmpty()
                    || config.getKeywords().stream().allMatch(keyword -> keyword == null || keyword.isBlank())) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先配置搜索关键词并保存"));
                return;
            }
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "配置加载成功"));

            progressCallback.accept(JobProgressMessage.info(PLATFORM, "开始投递任务..."));

            // 创建Job51实例并执行投递
            Job51.ProgressCallback job51Callback = (message, current, total) -> {
                // 拦截特定警告：当前页未采集到任何 jobId => 视为达到投递上限，自动停止并告警
                if (message != null && message.contains("当前页未采集到任何 jobId")) {
                    progressCallback.accept(JobProgressMessage.warning(PLATFORM, "检测到当前页无岗位ID，疑似达到上限或页面变化，任务已停止"));
                    // 设置停止标志，Job51 将在下一次 shouldStop() 检查时退出
                    stopDelivery();
                    return;
                }
                if (current != null && total != null) {
                    progressCallback.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                } else {
                    progressCallback.accept(JobProgressMessage.info(PLATFORM, message));
                }
            };

            Job51 job51 = job51Provider.getObject();
            job51.setPage(page);
            job51.setConfig(config);
            job51.setProgressCallback(job51Callback);
            job51.setShouldStopCallback(this::shouldStop);
            job51.prepare();

            // 必须跑在 Playwright 专用线程上，否则会和后台登录监控并发操作同一条连接
            int deliveredCount = job51Session.callOnPage(job51::execute);

            progressCallback.accept(JobProgressMessage.success(PLATFORM,
                String.format("投递任务完成，共投递%d个职位", deliveredCount)));
        } catch (Exception e) {
            log.error("51job投递任务执行失败", e);
            progressCallback.accept(JobProgressMessage.error(PLATFORM, "投递失败: " + e.getMessage()));
        } finally {
            // 恢复后台登录监控
            try {
                job51Session.resumeMonitoring();
            } catch (Exception ignored) {}
        }
    }

    /** {@inheritDoc} */
    @Override
    public void stopDelivery() {
        task.stop();
    }

    @Override
    public Map<String, Object> getStatus() {
        Map<String, Object> status = task.snapshot();
        status.put("isLoggedIn", job51Session.isLoggedIn());
        return status;
    }

    @Override
    public String getPlatformName() {
        return PLATFORM;
    }

    @Override
    public boolean isRunning() {
        return task.isRunning();
    }

    /**
     * 检查是否应该停止
     */
    public boolean shouldStop() {
        return task.shouldStop();
    }

    
}
