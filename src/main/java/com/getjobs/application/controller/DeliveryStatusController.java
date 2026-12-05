package com.getjobs.application.controller;

import com.getjobs.worker.service.JobPlatformService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** 四个平台的任务快照查询与 SSE 推送，不触发浏览器操作。 */
@RestController
@RequestMapping("/api/delivery")
@CrossOrigin(origins = "*")
@RequiredArgsConstructor
public class DeliveryStatusController {
    /** 各平台的公开服务入口。 */
    private final List<JobPlatformService> services;
    /** 当前订阅者，连接失败时立即移除。 */
    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();

    /**
     * 查询四个平台的一致任务快照，每个平台分别加锁。
     * @return 按平台名称排序的快照
     */
    @GetMapping("/status")
    public List<Map<String, Object>> status() {
        return services.stream().sorted(java.util.Comparator.comparing(JobPlatformService::getPlatformName))
                .map(JobPlatformService::getStatus).toList();
    }

    /**
     * 连接后立即恢复完整快照，后续按秒推送。
     * @return 平台状态事件流
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        SseEmitter emitter = new SseEmitter(0L);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> emitters.remove(emitter));
        emitter.onError(error -> emitters.remove(emitter));
        emitters.add(emitter);
        send(emitter, status());
        return emitter;
    }

    /** 每秒推送快照，同时维持 SSE 连接心跳。 */
    @Scheduled(fixedDelay = 1000)
    public void publish() {
        if (emitters.isEmpty()) return;
        List<Map<String, Object>> snapshot = status();
        for (SseEmitter emitter : emitters) send(emitter, snapshot);
    }

    /**
     * 向一个订阅者发送快照，断线不影响任务执行。
     * @param emitter 订阅连接
     * @param snapshot 当前全部平台快照
     */
    private void send(SseEmitter emitter, List<Map<String, Object>> snapshot) {
        try {
            emitter.send(SseEmitter.event().name("status").data(snapshot));
        } catch (Exception e) {
            emitters.remove(emitter);
            emitter.completeWithError(e);
        }
    }
}
