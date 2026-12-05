package com.getjobs.worker.manager;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 统一调度所有平台的登录状态检查。
 *
 * <p>每个会话自己保证“线程忙就跳过”，这里只负责按固定频率触发，
 * 避免四个会话各自注册定时任务后互相干扰。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlatformSessionScheduler {

    private final List<PlatformSession> sessions;

    @Scheduled(fixedDelay = 3000)
    public void checkLoginStatuses() {
        for (PlatformSession session : sessions) {
            try {
                session.scheduledLoginCheck();
            } catch (Exception e) {
                log.debug("调度{}登录检查失败: {}", session.getDisplayName(), e.getMessage());
            }
        }
    }
}
