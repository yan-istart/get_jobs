package com.getjobs.worker.service;

import com.getjobs.application.service.ConfigService;
import com.getjobs.worker.boss.Boss;
import com.getjobs.worker.boss.BossConfig;
import com.getjobs.worker.dto.JobProgressMessage;
import com.getjobs.worker.manager.BossSession;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.function.Consumer;

/**
 * Boss直聘任务服务
 * 管理Boss平台的投递任务执行和状态
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BossJobService implements JobPlatformService {
    private static final String PLATFORM = "boss";

    private final BossSession bossSession;
    private final ConfigService configService;
    private final ObjectProvider<Boss> bossProvider;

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
            // 浏览器可能已经被关掉（手动关窗口 / Chrome 崩溃），这时各字段仍非空，
            // 但每个操作都会抛 TargetClosedError。先确保浏览器可用，必要时重新拉起。
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "检查浏览器状态..."));
            bossSession.ensureReady();

            // 获取Boss页面实例
            Page page = bossSession.getPage();
            if (page == null) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "Boss页面未初始化"));
                return;
            }

            // 检查是否已登录
            if (!bossSession.isLoggedIn()) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先登录Boss直聘"));
                return;
            }

            // 初始化期间也可以接收停止请求
            if (shouldStop()) return;

            // 暂停后台登录监控，避免与投递流程并发访问同一Page
            bossSession.pauseMonitoring();

            // 加载配置（统一从 boss_config 专表读取）
            BossConfig config = configService.getBossConfig();
            if (config == null || config.getKeywords() == null || config.getKeywords().isEmpty()
                    || config.getKeywords().stream().allMatch(keyword -> keyword == null || keyword.isBlank())) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先配置搜索关键词并保存"));
                return;
            }
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "配置加载成功"));

            progressCallback.accept(JobProgressMessage.info(PLATFORM, "开始投递任务..."));

            // 创建Boss实例并执行投递
            Boss.ProgressCallback bossCallback = (message, current, total) -> {
                if (current != null && total != null) {
                    progressCallback.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                } else {
                    progressCallback.accept(JobProgressMessage.info(PLATFORM, message));
                }
            };

            Boss boss = bossProvider.getObject();
            boss.setPage(page);
            boss.setConfig(config);
            boss.setProgressCallback(bossCallback);
            boss.setShouldStopCallback(this::shouldStop);
            boss.prepare();

            // 整个投递流程必须跑在 Playwright 专用线程上。
            // 原来跑在 ForkJoinPool 上，会和 scheduling-1 的登录监控同时操作同一条
            // Playwright 连接，导航被打断报 net::ERR_ABORTED，整个任务直接挂掉。
            int deliveredCount = bossSession.callOnPage(boss::execute);

            progressCallback.accept(JobProgressMessage.success(PLATFORM,
                String.format("投递任务完成，共发起%d个聊天", deliveredCount)));
        } catch (Exception e) {
            log.error("Boss投递任务执行失败", e);
            progressCallback.accept(JobProgressMessage.error(PLATFORM, "投递失败: " + e.getMessage()));
        } finally {
            // 恢复后台登录监控
            try {
                bossSession.resumeMonitoring();
            } catch (Exception ignored) {}
        }
    }

    /**
     * 查询本次任务已运行的毫秒数。
     * @return 运行耗时，未启动时为零
     */
    public long runningForMillis() {
        return ((Number) task.snapshot().get("runningForMillis")).longValue();
    }

    /** {@inheritDoc} */
    @Override
    public void stopDelivery() {
        task.stop();
    }

    @Override
    public Map<String, Object> getStatus() {
        Map<String, Object> status = task.snapshot();
        status.put("isLoggedIn", bossSession.isLoggedIn());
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
     * 供Boss.java调用
     */
    public boolean shouldStop() {
        return task.shouldStop();
    }

    
}
