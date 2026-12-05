package com.getjobs.worker.service;

import com.getjobs.worker.dto.JobProgressMessage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/** 平台隔离、停止等待、失败恢复和有界状态快照的行为验证。 */
class DeliveryTaskTest {
    /** 同平台重复启动被拒绝，另一个平台可同时完成。 */
    @Test
    void duplicateStartIsRejectedWhileAnotherPlatformRunsIndependently() throws Exception {
        DeliveryTask boss = new DeliveryTask("boss");
        DeliveryTask liepin = new DeliveryTask("liepin");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            assertTrue(boss.start(progress -> {
                entered.countDown();
                awaitRelease(release);
            }, progress -> {}));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertFalse(boss.start(progress -> fail("重复请求不能执行"), progress -> {}));
            assertTrue(liepin.start(progress -> progress.accept(JobProgressMessage.success("liepin", "已完成")), progress -> {}));
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertEquals("completed", liepin.snapshot().get("state")));
            assertTrue(boss.isRunning());
            assertFalse(liepin.isRunning());
        } finally {
            release.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(() -> !boss.isRunning());
        }
    }

    /** 停止请求不释放平台，只有工作操作退出后才能再次启动。 */
    @Test
    void stopKeepsPlatformOccupiedUntilWorkerActuallyExits() throws Exception {
        DeliveryTask task = new DeliveryTask("boss");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> worker = CompletableFuture.runAsync(() -> task.execute(progress -> {
            entered.countDown();
            awaitRelease(release);
        }, progress -> {}));
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            task.stop();
            task.stop();
            assertEquals("stopping", task.snapshot().get("state"));
            assertTrue(task.isRunning());
            assertTrue(task.shouldStop());
            assertFalse(task.start(progress -> fail("停止中不能重启"), progress -> {}));
        } finally {
            release.countDown();
            worker.get(5, TimeUnit.SECONDS);
        }
        assertEquals("stopped", task.snapshot().get("state"));
        assertFalse(task.isRunning());
        assertTrue((long) task.snapshot().get("finishedAt") > 0);
        task.execute(progress -> assertFalse(task.shouldStop()), progress -> {});
        assertEquals("completed", task.snapshot().get("state"));
    }

    /** 运行失败可见，下一次启动清除旧错误。 */
    @Test
    void executionFailureIsVisibleAndNextRunCanRecover() {
        DeliveryTask task = new DeliveryTask("zhilian");
        task.execute(progress -> { throw new IllegalStateException("浏览器关闭"); }, progress -> {});
        assertEquals("failed", task.snapshot().get("state"));
        assertEquals("投递失败: 浏览器关闭", task.snapshot().get("message"));
        assertFalse(task.isRunning());
        task.execute(progress -> progress.accept(JobProgressMessage.success("zhilian", "投递完成")), progress -> {});
        assertEquals("completed", task.snapshot().get("state"));
        assertEquals("投递完成", task.snapshot().get("message"));
    }

    /** 已报告的执行错误不能被后续成功消息或停止请求掩盖。 */
    @Test
    void reportedErrorWinsOverSuccessAndStop() {
        DeliveryTask task = new DeliveryTask("51job");
        task.execute(progress -> {
            progress.accept(JobProgressMessage.error("51job", "配置无效"));
            task.stop();
            progress.accept(JobProgressMessage.success("51job", "流程退出"));
        }, progress -> {});
        assertEquals("failed", task.snapshot().get("state"));
        assertEquals("配置无效", task.snapshot().get("message"));
        assertFalse(task.isRunning());
    }

    /** 订阅者断线不会终止任务，日志有界，进度在终态仍可恢复。 */
    @Test
    void observerFailureDoesNotBreakDeliveryAndHistoryIsBounded() {
        DeliveryTask task = new DeliveryTask("liepin");
        task.execute(progress -> {
            for (int i = 1; i <= 150; i++) {
                progress.accept(JobProgressMessage.progress("liepin", "处理 " + i, i, 200));
            }
            progress.accept(JobProgressMessage.success("liepin", "执行完成"));
        }, progress -> { throw new IllegalStateException("SSE断开"); });
        var snapshot = task.snapshot();
        assertEquals("completed", snapshot.get("state"));
        assertEquals(150, snapshot.get("current"));
        assertEquals(200, snapshot.get("total"));
        List<?> logs = (List<?>) snapshot.get("logs");
        assertEquals(100, logs.size());
        assertEquals("处理 52", ((JobProgressMessage) logs.getFirst()).getMessage());
        task.execute(progress -> {}, progress -> {});
        assertNull(task.snapshot().get("current"));
        assertNull(task.snapshot().get("total"));
        assertEquals(100, logs.size(), "历史快照不能随新任务变化");
    }

    /**
     * 有界等待测试拥有的工作屏障。
     * @param release 测试退出屏障
     */
    private static void awaitRelease(CountDownLatch release) {
        try {
            assertTrue(release.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
