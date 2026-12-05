package com.getjobs.worker.service;

import com.getjobs.worker.dto.JobProgressMessage;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** 每个平台独立的任务状态机，原子占用直到执行线程实际退出。 */
@Slf4j
public final class DeliveryTask {
    /** 对外使用的平台标识。 */
    private final String platform;
    /** 最多保存本次运行的最近 100 条进度。 */
    private final ArrayDeque<JobProgressMessage> logs = new ArrayDeque<>();
    /** 仅由同步方法写入的生命周期状态。 */
    private String state = "idle";
    /** 停止请求在实际退出前一直有效。 */
    private boolean stopRequested;
    /** 本次运行是否报告错误。 */
    private boolean failed;
    /** 首次报告的错误，避免被后续普通进度覆盖。 */
    private String failureMessage;
    /** 本次启动时间，毫秒；未启动为零。 */
    private long startedAt;
    /** 本次实际结束时间，毫秒；未结束为零。 */
    private long finishedAt;
    /** 最近一次带数量的执行器进度，可为空。 */
    private Integer current;
    /** 执行器提供的总量，可为空或零（未知）。 */
    private Integer total;
    /** 最近进度或生命周期说明。 */
    private String message = "尚未开始投递";

    /**
     * 建立一个平台的任务状态。
     * @param platform 平台标识
     */
    public DeliveryTask(String platform) {
        this.platform = platform;
    }

    /**
     * 原子占用后启动独立线程，重复启动不排队。
     * @param operation 同步执行的投递操作
     * @param observer 兼容已有进度订阅者，订阅异常不终止投递
     * @return 是否接受本次启动
     */
    public synchronized boolean start(Consumer<Consumer<JobProgressMessage>> operation,
                                      Consumer<JobProgressMessage> observer) {
        if (!reserve()) return false;
        try {
            Thread worker = new Thread(() -> run(operation, observer), "delivery-" + platform);
            worker.setDaemon(true);
            worker.start();
            return true;
        } catch (RuntimeException e) {
            record(JobProgressMessage.error(platform, "启动失败: " + e.getMessage()));
            finish();
            throw e;
        }
    }

    /**
     * 为已有同步调用保留执行契约，同样拒绝重复运行。
     * @param operation 同步投递操作
     * @param observer 进度订阅者
     */
    public void execute(Consumer<Consumer<JobProgressMessage>> operation,
                        Consumer<JobProgressMessage> observer) {
        if (!reserve()) return;
        run(operation, observer);
    }

    /**
     * 在任何浏览器初始化之前占用平台并重置上次运行快照。
     * @return 是否成功占用
     */
    private synchronized boolean reserve() {
        if (isRunning()) return false;
        state = "starting";
        stopRequested = false;
        failed = false;
        failureMessage = null;
        startedAt = System.currentTimeMillis();
        finishedAt = 0;
        current = null;
        total = null;
        logs.clear();
        record(JobProgressMessage.info(platform, "正在启动投递任务"));
        return true;
    }

    /**
     * 执行操作并保证终态在实际返回之后发布。
     * @param operation 投递操作
     * @param observer 外部进度订阅者
     */
    private void run(Consumer<Consumer<JobProgressMessage>> operation,
                     Consumer<JobProgressMessage> observer) {
        try {
            synchronized (this) {
                if (stopRequested) return;
                state = "running";
            }
            operation.accept(progress -> {
                record(progress);
                try {
                    observer.accept(progress);
                } catch (RuntimeException e) {
                    log.debug("{}进度订阅者不可用", platform, e);
                }
            });
        } catch (Exception e) {
            record(JobProgressMessage.error(platform, "投递失败: " + e.getMessage()));
            log.error("{}任务执行失败", platform, e);
        } finally {
            finish();
        }
    }

    /**
     * 保存一条进度；进度数量只在执行器上报时更新。
     * @param progress 执行器进度
     */
    private synchronized void record(JobProgressMessage progress) {
        message = progress.getMessage();
        if (progress.getCurrent() != null) current = progress.getCurrent();
        if (progress.getTotal() != null) total = progress.getTotal();
        if ("error".equals(progress.getType())) {
            if (!failed) failureMessage = progress.getMessage();
            failed = true;
        }
        if (logs.size() == 100) logs.removeFirst();
        logs.addLast(progress);
    }

    /** 发布实际结束的状态；停止请求不能掩盖执行错误。 */
    private synchronized void finish() {
        state = failed ? "failed" : stopRequested ? "stopped" : "completed";
        finishedAt = System.currentTimeMillis();
        if (failed) message = failureMessage;
        if (stopRequested && !failed) {
            record(JobProgressMessage.info(platform, "投递任务已停止"));
        }
    }

    /** 请求合作式停止，后台未退出前继续占用平台。 */
    public synchronized void stop() {
        if (!isRunning() || stopRequested) return;
        stopRequested = true;
        state = "stopping";
        record(JobProgressMessage.info(platform, "正在停止，等待当前操作退出"));
    }

    /**
     * 查询执行器是否应该退出。
     * @return 是否收到停止请求
     */
    public synchronized boolean shouldStop() {
        return stopRequested;
    }

    /**
     * 查询任务是否仍占用平台，包括启动和停止等待。
     * @return 是否仍有任务未退出
     */
    public synchronized boolean isRunning() {
        return List.of("starting", "running", "stopping").contains(state);
    }

    /**
     * 取得一致的内存快照，不访问浏览器或数据库。
     * @return 生命周期、进度和有界日志快照
     */
    public synchronized Map<String, Object> snapshot() {
        Map<String, Object> status = new HashMap<>();
        status.put("platform", platform);
        status.put("isRunning", isRunning());
        status.put("state", state);
        status.put("message", message);
        status.put("current", current);
        status.put("total", total);
        status.put("startedAt", startedAt);
        status.put("finishedAt", finishedAt);
        status.put("runningForMillis", startedAt == 0 ? 0 :
                (finishedAt == 0 ? System.currentTimeMillis() : finishedAt) - startedAt);
        status.put("logs", List.copyOf(logs));
        return status;
    }
}
