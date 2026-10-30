package com.opencode.android;

import static org.junit.Assert.assertEquals;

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
}
