package com.opencode.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 亮屏不在前台时的空闲计数: 决定"20 分钟没在回复就退出不常驻"会不会误停正在干活的 server。
 * 只有真正无事可做才累计, 任何"可能还有任务"的信号都必须清零。
 */
public class ServerServiceIdleTest {

    @Test
    public void idleOnlyCountsWhenNothingIsGoingOn() {
        assertEquals(1, ServerService.idleAfterVisibleTick(false, false, false, false, 0));
        assertEquals(19, ServerService.idleAfterVisibleTick(false, false, false, false, 18));
    }

    @Test
    public void busyPendingApprovalOrUnknownStatusResets() {
        assertEquals(0, ServerService.idleAfterVisibleTick(true, false, false, false, 19));
        assertEquals(0, ServerService.idleAfterVisibleTick(false, true, false, false, 19));
        assertEquals(0, ServerService.idleAfterVisibleTick(false, false, true, false, 19));
        assertEquals(0, ServerService.idleAfterVisibleTick(false, false, false, true, 19));
    }

    @Test
    public void sessionEventsCountAsActivity() {
        // 2.2.2 事件帧里的会话活动必须被认出来: 否则息屏后看门狗误判空闲放锁, 容器被冻住
        assertTrue(ServerService.isSessionActivity(
                "{\"type\":\"message.part.updated\",\"location\":{},\"data\":{}}"));
        assertTrue(ServerService.isSessionActivity("{\"type\":\"session.idle\"}"));
        assertTrue(ServerService.isSessionActivity("{\"type\":\"permission.asked\"}"));
        assertTrue(ServerService.isSessionActivity("{\"type\":\"form.created\"}"));
        // 心跳/无关事件不能常驻持锁, 否则空闲自动停止永远不触发
        assertFalse(ServerService.isSessionActivity("{\"type\":\"server-heartbeat\"}"));
        assertFalse(ServerService.isSessionActivity("{}"));
        assertFalse(ServerService.isSessionActivity(null));
    }

    @Test
    public void answeredRequestDropsItsNotificationEvenWhenAnotherIsPending() throws Exception {
        // 批完 A 页面马上弹 B: 列表只剩 B, 已通知过的 A 必须被摘掉 (旧逻辑只在列表全空时才清)
        java.util.Set<String> alive = ServerService.requestIds(new org.json.JSONArray(
                "[{\"id\":\"per_b\"}]"));
        assertEquals("per_b,", ServerService.pruneNotified("per_a,per_b,", alive));
        assertEquals("", ServerService.pruneNotified("per_a,", alive));
        assertEquals("per_b,", ServerService.pruneNotified("per_b,", alive));
        assertEquals("", ServerService.pruneNotified("", alive));
    }
}
