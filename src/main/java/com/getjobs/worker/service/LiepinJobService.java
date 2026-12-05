package com.getjobs.worker.service;

import com.getjobs.application.service.ConfigService;
import com.getjobs.worker.dto.JobProgressMessage;
import com.getjobs.worker.liepin.Liepin;
import com.getjobs.worker.liepin.LiepinConfig;
import com.getjobs.worker.manager.LiepinSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.function.Consumer;

/**
 * 猎聘任务服务
 * 负责猎聘平台的自动投递任务管理。
 *
 * <p>猎聘现在跑在 {@link LiepinSession} 自己的 Chrome 和单线程上，
 * 其他平台也各自拥有独立会话，因此可以同时投递、互不阻塞。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LiepinJobService implements JobPlatformService {

    private static final String PLATFORM = "liepin";

    private final LiepinSession liepinSession;
    private final ConfigService configService;
    private final ObjectProvider<Liepin> liepinProvider;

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
            // 独立浏览器可能已被手动关闭 / 崩溃，先确保可用，必要时重新拉起
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "检查猎聘浏览器状态..."));
            liepinSession.ensureReady();

            if (liepinSession.getPage() == null) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "猎聘页面未初始化"));
                return;
            }

            if (!liepinSession.isLoggedIn()) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先登录猎聘"));
                return;
            }

            if (shouldStop()) return;

            // 暂停后台登录监控，避免并发访问同一页面
            liepinSession.pauseMonitoring();

            // 加载配置（统一通过 ConfigService 从专表读取）
            LiepinConfig config = configService.getLiepinConfig();
            if (config == null || config.getKeywords() == null || config.getKeywords().isEmpty()
                    || config.getKeywords().stream().allMatch(keyword -> keyword == null || keyword.isBlank())) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先配置搜索关键词并保存"));
                return;
            }
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "配置加载成功"));

            progressCallback.accept(JobProgressMessage.info(PLATFORM, "开始投递任务..."));

            // 创建并执行 Bean；所有页面操作都必须在猎聘会话线程上执行
            Liepin.ProgressCallback cb = (message, current, total) -> {
                if (current != null && total != null) {
                    progressCallback.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                } else {
                    progressCallback.accept(JobProgressMessage.info(PLATFORM, message));
                }
            };

            int deliveredCount = liepinSession.callOnPage(() -> {
                Liepin liepin = liepinProvider.getObject();
                liepin.setPage(liepinSession.getPage());
                liepin.setConfig(config);
                liepin.setProgressCallback(cb);
                liepin.setShouldStopCallback(this::shouldStop);
                return liepin.execute();
            });

            progressCallback.accept(JobProgressMessage.success(PLATFORM,
                String.format("投递任务完成，共发起%d个聊天", deliveredCount)));
        } catch (Exception e) {
            log.error("猎聘投递任务执行失败", e);
            progressCallback.accept(JobProgressMessage.error(PLATFORM, "投递失败: " + e.getMessage()));
        } finally {
            try {
                liepinSession.resumeMonitoring();
            } catch (Exception ignored) {
            }
        }
    }

    /** {@inheritDoc} */
    @Override
    public void stopDelivery() {
        task.stop();
    }

    /**
     * 获取任务状态
     */
    @Override
    public Map<String, Object> getStatus() {
        Map<String, Object> status = task.snapshot();
        status.put("isLoggedIn", liepinSession.isLoggedIn());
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

    public boolean shouldStop() {
        return task.shouldStop();
    }
}
