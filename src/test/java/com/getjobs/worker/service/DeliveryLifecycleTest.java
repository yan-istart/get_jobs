package com.getjobs.worker.service;

import com.getjobs.application.service.ConfigService;
import com.getjobs.worker.manager.PlatformSession;
import com.getjobs.worker.manager.LiepinSession;
import com.getjobs.worker.manager.Job51Session;
import com.getjobs.worker.manager.ZhilianSession;
import com.microsoft.playwright.Page;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import java.util.stream.Stream;
import com.getjobs.worker.manager.BossSession;
import org.springframework.beans.factory.ObjectProvider;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 投递初始化也必须占用平台，避免页面重复启动。 */
class DeliveryLifecycleTest {
    /** 浏览器初始化尚未返回时，状态接口已经报告任务运行中。 */
    @ParameterizedTest(name = "{0}")
    @MethodSource("platforms")
    void browserInitializationReservesPlatformUntilWorkerExits(String name, JobPlatformService service, PlatformSession session) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(session).ensureReady();
        CompletableFuture<Void> worker = CompletableFuture.runAsync(() -> service.executeDelivery(message -> {}));
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(service.isRunning(), "初始化浏览器期间必须保持平台占用");
            assertEquals(true, service.getStatus().get("isRunning"));
        } finally {
            release.countDown();
            worker.get(5, TimeUnit.SECONDS);
        }
        assertFalse(service.isRunning());
    }
    /** 无关键词时报告失败，禁止获取或执行实际投递器。 */
    @ParameterizedTest(name = "{0}")
    @MethodSource("platforms")
    void missingConfigurationIsVisibleAsFailure(String name, JobPlatformService service, PlatformSession session) {
        when(session.isLoggedIn()).thenReturn(true);
        when(session.getPage()).thenReturn(mock(Page.class));
        service.executeDelivery(message -> {});
        assertEquals("failed", service.getStatus().get("state"));
        assertEquals("请先配置搜索关键词并保存", service.getStatus().get("message"));
        assertFalse(service.isRunning());
    }

    /**
     * 使用真实平台服务，仅替换浏览器与配置边界。
     * @return 四平台相互独立的服务夹具
     */
    @SuppressWarnings("unchecked")
    static Stream<Arguments> platforms() {
        ConfigService config = mock(ConfigService.class);
        BossSession boss = mock(BossSession.class);
        LiepinSession liepin = mock(LiepinSession.class);
        Job51Session job51 = mock(Job51Session.class);
        ZhilianSession zhilian = mock(ZhilianSession.class);
        return Stream.of(
                Arguments.of("boss", new BossJobService(boss, config, mock(ObjectProvider.class)), boss),
                Arguments.of("liepin", new LiepinJobService(liepin, config, mock(ObjectProvider.class)), liepin),
                Arguments.of("51job", new Job51JobService(job51, mock(ObjectProvider.class), config), job51),
                Arguments.of("zhilian", new ZhilianJobService(zhilian, mock(ObjectProvider.class), config), zhilian));
    }

}
