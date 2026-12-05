package com.getjobs.worker.manager;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 平台登录状态中心。
 *
 * <p>每个平台现在都有独立的 {@link PlatformSession}（独立 Chrome + 独立线程），
 * 会话只负责检测自己的登录状态，检测结果统一写到这里，由这里通知 SSE 订阅者。
 * 这样拆分会话不会影响前端已有的登录状态推送。</p>
 */
@Slf4j
@Component
public class PlatformStatusHub {

    /** 平台 -> 是否已登录 */
    private final Map<String, Boolean> loginStatus = new ConcurrentHashMap<>();

    /** 登录状态监听器（SSE 推送等） */
    private final List<Consumer<LoginStatusChange>> listeners = new CopyOnWriteArrayList<>();

    public boolean isLoggedIn(String platform) {
        return loginStatus.getOrDefault(platform, false);
    }

    /**
     * 更新平台登录状态，只有真正变化时才通知监听器。
     */
    public void setLoginStatus(String platform, boolean isLoggedIn) {
        Boolean previous = loginStatus.get(platform);
        if (previous != null && previous == isLoggedIn) {
            return;
        }

        loginStatus.put(platform, isLoggedIn);
        LoginStatusChange change = new LoginStatusChange(platform, isLoggedIn, System.currentTimeMillis());
        for (Consumer<LoginStatusChange> listener : listeners) {
            try {
                listener.accept(change);
            } catch (Exception e) {
                log.error("通知登录状态监听器失败: platform={}, isLoggedIn={}", platform, isLoggedIn, e);
            }
        }
    }

    public void addLoginStatusListener(Consumer<LoginStatusChange> listener) {
        listeners.add(listener);
    }

    public void removeLoginStatusListener(Consumer<LoginStatusChange> listener) {
        listeners.remove(listener);
    }

    /**
     * 登录状态变化事件。
     */
    public record LoginStatusChange(String platform, boolean isLoggedIn, long timestamp) {
    }
}
