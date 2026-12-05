package com.getjobs.worker.service;

import com.getjobs.application.service.ConfigService;
import com.getjobs.worker.dto.JobProgressMessage;
import com.getjobs.worker.manager.ZhilianSession;
import com.getjobs.worker.zhilian.ZhiLian;
import com.getjobs.worker.zhilian.ZhilianConfig;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.function.Consumer;

/**
 * 智联招聘任务服务
 * 管理智联招聘平台的投递任务执行和状态
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ZhilianJobService implements JobPlatformService {
    private static final String PLATFORM = "zhilian";

    private final ZhilianSession zhilianSession;
    private final ObjectProvider<ZhiLian> zhilianProvider;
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
            zhilianSession.ensureReady();

            // 获取智联招聘页面实例
            Page page = zhilianSession.getPage();
            if (page == null) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "智联招聘页面未初始化"));
                return;
            }

            // 检查是否已登录
            if (!zhilianSession.isLoggedIn()) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先登录智联招聘"));
                return;
            }

            // 初始化期间也可以接收停止请求
            if (shouldStop()) return;

            // 暂停后台登录监控，避免与投递流程并发访问同一Page
            zhilianSession.pauseMonitoring();

            // 加载配置（统一从 zhilian_config 专表读取）
            ZhilianConfig config = configService.getZhilianConfig();
            if (config == null || config.getKeywords() == null || config.getKeywords().isEmpty()
                    || config.getKeywords().stream().allMatch(keyword -> keyword == null || keyword.isBlank())) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先配置搜索关键词并保存"));
                return;
            }
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "配置加载成功"));

            progressCallback.accept(JobProgressMessage.info(PLATFORM, "开始投递任务..."));

            // 创建ZhiLian实例并执行投递
            ZhiLian.ProgressCallback zhilianCallback = (message, current, total) -> {
                if (current != null && total != null) {
                    progressCallback.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                } else {
                    progressCallback.accept(JobProgressMessage.info(PLATFORM, message));
                }
            };

            ZhiLian zhilian = zhilianProvider.getObject();
            zhilian.setPage(page);
            zhilian.setConfig(config);
            zhilian.setProgressCallback(zhilianCallback);
            zhilian.setShouldStopCallback(this::shouldStop);
            zhilian.prepare();

            // 必须跑在 Playwright 专用线程上，否则会和后台登录监控并发操作同一条连接
            int deliveredCount = zhilianSession.callOnPage(zhilian::execute);

            progressCallback.accept(JobProgressMessage.success(PLATFORM,
                String.format("投递任务完成，共投递%d个职位", deliveredCount)));
        } catch (Exception e) {
            log.error("智联招聘投递任务执行失败", e);
            progressCallback.accept(JobProgressMessage.error(PLATFORM, "投递失败: " + e.getMessage()));
        } finally {
            // 恢复后台登录监控
            try {
                zhilianSession.resumeMonitoring();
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
        status.put("isLoggedIn", zhilianSession.isLoggedIn());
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
