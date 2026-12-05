package com.getjobs.application.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.getjobs.application.service.ConfigService;
import com.getjobs.application.service.CookieService;
import com.getjobs.worker.boss.Boss;
import com.getjobs.worker.manager.BossSession;
import com.getjobs.worker.service.BossJobService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 使用真实任务状态机和 Spring 请求/序列化管线验证 API，浏览器边界为替身。 */
class DeliveryStatusControllerTest {
    /** 启动后立即可查，重复启动被拒绝，停止等待及错误终态通过状态流恢复。 */
    @Test
    void lifecycleIsVisibleThroughStatusAndReconnectSnapshot() throws Exception {
        BossSession session = mock(BossSession.class);
        when(session.isLoggedIn()).thenReturn(true);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(session).ensureReady();
        @SuppressWarnings("unchecked")
        ObjectProvider<Boss> provider = mock(ObjectProvider.class);
        BossJobService service = new BossJobService(session, mock(ConfigService.class), provider);
        DeliveryStatusController statusController = new DeliveryStatusController(List.of(service));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(statusController,
                new BossController(service, session, mock(CookieService.class))).build();
        try {
            mvc.perform(post("/api/boss/start")).andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            mvc.perform(get("/api/boss/status")).andExpect(jsonPath("$.isRunning").value(true));
            mvc.perform(post("/api/boss/start")).andExpect(status().isConflict());
            mvc.perform(post("/api/boss/stop")).andExpect(jsonPath("$.success").value(true));
            mvc.perform(get("/api/delivery/status")).andExpect(jsonPath("$[0].state").value("stopping"))
                    .andExpect(jsonPath("$[0].isRunning").value(true));
        } finally {
            release.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(() -> !service.isRunning());
        }
        mvc.perform(get("/api/delivery/status")).andExpect(jsonPath("$[0].state").value("failed"))
                .andExpect(jsonPath("$[0].isRunning").value(false))
                .andExpect(jsonPath("$[0].message").value("Boss页面未初始化"));
        var stream = mvc.perform(get("/api/delivery/stream")).andExpect(request().asyncStarted()).andReturn();
        String content = stream.getResponse().getContentAsString();
        assertTrue(content.startsWith("event:status\n"));
        var snapshot = new ObjectMapper().readTree(content.split("data:", 2)[1].trim());
        assertEquals("failed", snapshot.get(0).get("state").asText());
        assertFalse(snapshot.get(0).get("isRunning").asBoolean());
        statusController.publish();
        assertEquals(2, stream.getResponse().getContentAsString().split("event:status", -1).length - 1);
        stream.getRequest().getAsyncContext().complete();
    }
}
