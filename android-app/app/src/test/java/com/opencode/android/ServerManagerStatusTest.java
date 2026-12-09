package com.opencode.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * ServerManager.parseStatus 纯解析逻辑的单元测试。
 * 这些分支全是实测踩坑修出来的 (limit=1 升序、孤儿消息、长命令 tool part),
 * 没有测试时每次改动都靠真机回归, 代价太高。
 */
public class ServerManagerStatusTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final long MIN = 60_000L;

    private static String session(String id, String title, long updated) throws Exception {
        return new JSONObject()
                .put("id", id)
                .put("title", title)
                .put("time", new JSONObject().put("updated", updated))
                .toString();
    }

    private static String msg(String role, long created, boolean completed,
            boolean error, String partsJson) throws Exception {
        JSONObject time = new JSONObject().put("created", created);
        if (completed) time.put("completed", created + 1000);
        JSONObject info = new JSONObject()
                .put("role", role)
                .put("time", time);
        if (error) info.put("error", new JSONObject().put("name", "TestError"));
        return new JSONObject().put("info", info).put("parts", new JSONArray(partsJson)).toString();
    }

    private static ServerManager.Status parse(String sessionsJson, String msgsJson)
            throws Exception {
        return ServerManager.parseStatus(new JSONArray(sessionsJson),
                new JSONArray(msgsJson), NOW);
    }

    // ---- 会话选择 ----

    @Test
    public void emptySessions_unavailable() throws Exception {
        ServerManager.Status s = parse("[]", "[]");
        assertEquals(-1, s.sessionUpdated);
        assertFalse(s.pending);
        assertFalse(s.replying);
    }

    @Test
    public void picksLatestUpdatedSession() throws Exception {
        String sessions = "[" + session("ses_old", "old", NOW - MIN)
                + "," + session("ses_new", "new", NOW) + "]";
        String msgs = "[" + msg("user", NOW - MIN, true, false, "[]") + "]";
        ServerManager.Status s = parse(sessions, msgs);
        assertEquals("ses_new", s.sessionId);
        assertEquals("new", s.sessionTitle);
    }

    // ---- 消息选择 (limit=1 升序回归) ----

    @Test
    public void ascendingMessages_lastElementIsLatest() throws Exception {
        // 回归: 该端点升序返回, 取第一条 (已完成的 user 消息) 曾导致 replying 恒 false
        String textPart = "[{\"type\":\"text\",\"time\":{\"start\":" + (NOW - MIN)
                + ",\"end\":" + (NOW - MIN + 1000) + "},\"text\":\"生成中\"}]";
        String msgs = "["
                + msg("user", NOW - 5 * MIN, true, false, "[]") + ","
                + msg("assistant", NOW - MIN, false, false, textPart) + "]";
        String sessions = "[" + session("ses_1", "t", NOW) + "]";
        ServerManager.Status s = parse(sessions, msgs);
        assertTrue(s.pending);
        assertTrue(s.replying);
        assertEquals("生成中", s.lastText);
    }

    // ---- pending / replying / error ----

    @Test
    public void completedMessage_notPending() throws Exception {
        String msgs = "[" + msg("assistant", NOW - MIN, true, false, "[]") + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertFalse(s.pending);
        assertFalse(s.replying);
        assertFalse(s.error);
    }

    // ---- 已完成的回复也要带出正文和完成时刻 ----
    // 回归: 这两样之前在 completed 分支被硬编码成空串/0, 导致
    //   1) 「已完成但页面没渲染 → reload」的唯一正解永远走不到 (内容探针拿到空串)
    //   2) 回前台门槛只看 session.time.updated, 而它完成时不推进 (实测落后数分钟),
    //      后台刚跑完的回复被判成"页面已是最新"而直接跳过对齐。

    @Test
    public void completedMessage_keepsLastTextAndCompletedTime() throws Exception {
        String parts = "[{\"type\":\"text\",\"text\":\"后台跑完的结果\"}]";
        String msgs = "[" + msg("assistant", NOW - MIN, true, false, parts) + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertEquals("后台跑完的结果", s.lastText);
        assertEquals(NOW - MIN + 1000, s.lastCompletedMs);
    }

    @Test
    public void completedMessage_completedTimeAheadOfSessionUpdated() throws Exception {
        // 真机形态: session.updated 落后于消息完成时刻数分钟, 两者不能混为一谈
        long staleSessionUpdate = NOW - 5 * MIN;
        String parts = "[{\"type\":\"text\",\"text\":\"x\"}]";
        String msgs = "[" + msg("assistant", NOW - MIN, true, false, parts) + "]";
        ServerManager.Status s = parse(
                "[" + session("ses_1", "t", staleSessionUpdate) + "]", msgs);
        assertEquals(staleSessionUpdate, s.sessionUpdated);
        assertTrue(s.lastCompletedMs > s.sessionUpdated);
    }

    @Test
    public void erroredMessage_keepsLastTextAndCompletedTime() throws Exception {
        String parts = "[{\"type\":\"text\",\"text\":\"跑了一半\"}]";
        String msgs = "[" + msg("assistant", NOW - MIN, false, true, parts) + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertTrue(s.error);
        assertEquals("跑了一半", s.lastText);
    }

    @Test
    public void pendingMessage_hasNoCompletedTime() throws Exception {
        String parts = "[{\"type\":\"text\",\"time\":{\"start\":" + (NOW - 30_000)
                + "},\"text\":\"生成中\"}]";
        String msgs = "[" + msg("assistant", NOW - 30_000, false, false, parts) + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertTrue(s.pending);
        assertEquals(0L, s.lastCompletedMs);
    }

    @Test
    public void erroredMessage_errorFlag() throws Exception {
        String msgs = "[" + msg("assistant", NOW - MIN, false, true, "[]") + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertFalse(s.pending);
        assertTrue(s.error);
    }

    @Test
    public void freshPendingText_replying() throws Exception {
        String textPart = "[{\"type\":\"text\",\"time\":{\"start\":" + (NOW - 30_000)
                + ",\"end\":" + (NOW - 20_000) + "},\"text\":\"部分输出\"}]";
        String msgs = "[" + msg("assistant", NOW - 30_000, false, false, textPart) + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertTrue(s.pending);
        assertTrue(s.replying);
    }

    @Test
    public void stalePendingNoTool_notReplying() throws Exception {
        // 纯文本生成停滞超过新鲜度窗口 (孤儿) → pending 但不在回复
        String textPart = "[{\"type\":\"text\",\"time\":{\"start\":" + (NOW - 30 * MIN)
                + ",\"end\":" + (NOW - 30 * MIN + 1000) + "},\"text\":\"停住了\"}]";
        String msgs = "[" + msg("assistant", NOW - 30 * MIN, false, false, textPart) + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertTrue(s.pending);
        assertFalse(s.replying);
    }

    @Test
    public void runningTool_alwaysReplying_evenWhenStale() throws Exception {
        // 关键回归: 长命令 (构建/下载) 期间无任何时间戳更新, 未结束的 tool part
        // 必须视为回复中, 否则看护线程放锁冻死任务 (实测"会话自己断开"的根源)
        String toolPart = "[{\"type\":\"tool\",\"tool\":\"bash\","
                + "\"state\":{\"status\":\"running\","
                + "\"time\":{\"start\":" + (NOW - 40 * MIN) + "}}}]";
        String msgs = "[" + msg("assistant", NOW - 40 * MIN, false, false, toolPart) + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertTrue(s.pending);
        assertTrue(s.replying);
    }

    @Test
    public void toolTimeWindowOpen_countsAsRunning() throws Exception {
        // status 字段缺失时, 时间窗开了没关也算运行中
        String toolPart = "[{\"type\":\"tool\",\"tool\":\"bash\","
                + "\"state\":{\"time\":{\"start\":" + (NOW - 40 * MIN) + "}}}]";
        String msgs = "[" + msg("assistant", NOW - 40 * MIN, false, false, toolPart) + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertTrue(s.replying);
    }

    // ---- 2.2.2 扁平消息 (无 info/parts 包装) ----

    @Test
    public void v2Tail_idleLatest_completedWithText() throws Exception {
        // 实测 desc 尾包: idle → assistant(completed) → user
        String sessions = "[{\"id\":\"ses_1\",\"title\":\"t\",\"time\":{\"updated\":" + NOW
                + "},\"location\":{\"directory\":\"/workspace/app\"}}]";
        String msgs = "["
                + "{\"id\":\"msg_idle\",\"type\":\"idle\",\"outcome\":\"succeeded\","
                + "\"time\":{\"created\":" + (NOW - 1000) + "}},"
                + "{\"id\":\"msg_a\",\"type\":\"assistant\",\"time\":{\"created\":" + (NOW - MIN)
                + ",\"streamed\":" + (NOW - 3000) + ",\"completed\":" + (NOW - 2000) + "},"
                + "\"content\":[{\"type\":\"text\",\"text\":\"done.\"}]},"
                + "{\"id\":\"msg_u\",\"type\":\"user\",\"time\":{\"created\":" + (NOW - 2 * MIN)
                + "},\"text\":\"hi\"}]";
        ServerManager.Status s = parse(sessions, msgs);
        assertFalse(s.pending);
        assertFalse(s.replying);
        assertFalse(s.error);
        assertEquals("done.", s.lastText);
        assertEquals(NOW - 1000, s.lastCompletedMs);
    }

    @Test
    public void v2RunningTool_pendingAndReplying_evenWhenStale() throws Exception {
        // 权限待批/长命令期间 tool state 是 running, 没有 completed, 也无 state.time
        String sessions = "[{\"id\":\"ses_1\",\"title\":\"t\",\"time\":{\"updated\":" + NOW + "}}]";
        String msgs = "[{\"id\":\"msg_a\",\"type\":\"assistant\",\"time\":{\"created\":"
                + (NOW - 40 * MIN) + ",\"streamed\":" + (NOW - 39 * MIN) + "},"
                + "\"content\":[{\"type\":\"tool\",\"name\":\"shell\",\"executed\":false,"
                + "\"state\":{\"status\":\"running\",\"input\":{}},"
                + "\"time\":{\"created\":" + (NOW - 39 * MIN) + "}}]}]";
        ServerManager.Status s = parse(sessions, msgs);
        assertTrue(s.pending);
        assertTrue(s.replying);
    }

    @Test
    public void v2Interrupted_idleNotPendingNoError() throws Exception {
        String sessions = "[{\"id\":\"ses_1\",\"title\":\"t\",\"time\":{\"updated\":" + NOW + "}}]";
        String msgs = "[{\"id\":\"msg_idle\",\"type\":\"idle\",\"outcome\":\"interrupted\","
                + "\"time\":{\"created\":" + NOW + "}}]";
        ServerManager.Status s = parse(sessions, msgs);
        assertFalse(s.pending);
        assertFalse(s.error);
        assertEquals(NOW, s.lastCompletedMs);
    }

    @Test
    public void v2FailedIdle_errorFlag() throws Exception {
        String sessions = "[{\"id\":\"ses_1\",\"title\":\"t\",\"time\":{\"updated\":" + NOW + "}}]";
        String msgs = "[{\"id\":\"msg_idle\",\"type\":\"idle\",\"outcome\":\"failed\","
                + "\"time\":{\"created\":" + NOW + "}}]";
        assertTrue(parse(sessions, msgs).error);
    }

    // ---- 会话列表 (2.x 是 {data:[...]}) ----

    @Test
    public void parseSessionList_v2Envelope_fillsDirectory() throws Exception {
        org.json.JSONArray arr = ServerManager.parseSessionList(
                "{\"data\":[{\"id\":\"ses_1\",\"title\":\"t\",\"time\":{\"updated\":1},"
                        + "\"location\":{\"directory\":\"/workspace/app\"}}]}");
        assertEquals(1, arr.length());
        assertEquals("ses_1", arr.getJSONObject(0).optString("id"));
        assertEquals("/workspace/app", arr.getJSONObject(0).optString("directory"));
    }

    @Test
    public void parseSessionList_legacyArray() throws Exception {
        org.json.JSONArray arr = ServerManager.parseSessionList(
                "[{\"id\":\"ses_1\",\"title\":\"t\",\"directory\":\"/workspace\"}]");
        assertEquals(1, arr.length());
        assertEquals("/workspace", arr.getJSONObject(0).optString("directory"));
    }

    // ---- 待批准工具 (等待用户权限) ----

    @Test
    public void pendingTool_waitingApproval() throws Exception {
        // state.status == "pending" 是权限未批, agent 被卡住等用户批准 (与 running 区分)
        String toolPart = "[{\"type\":\"tool\",\"tool\":\"bash\","
                + "\"state\":{\"status\":\"pending\",\"raw\":\"rm -rf build\",\"input\":{}}}]";
        String msgs = "[" + msg("assistant", NOW - MIN, false, false, toolPart) + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertTrue(s.waitingApproval);
        assertEquals("bash rm -rf build", s.permissionText);
    }

    @Test
    public void runningTool_notWaitingApproval() throws Exception {
        // 已批准的 running 不算待批准, 否则会把正在跑的长命令误报成"等你批准"
        String toolPart = "[{\"type\":\"tool\",\"tool\":\"bash\","
                + "\"state\":{\"status\":\"running\",\"input\":{},\"time\":{\"start\":" + (NOW - MIN) + "}}}]";
        String msgs = "[" + msg("assistant", NOW - MIN, false, false, toolPart) + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertFalse(s.waitingApproval);
    }

    @Test
    public void pendingTool_summaryFallsBackToToolName() throws Exception {
        String toolPart = "[{\"type\":\"tool\",\"tool\":\"webfetch\","
                + "\"state\":{\"status\":\"pending\",\"input\":{},\"raw\":\"\"}}]";
        String msgs = "[" + msg("assistant", NOW - MIN, false, false, toolPart) + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertTrue(s.waitingApproval);
        assertEquals("webfetch", s.permissionText);
    }

    @Test
    public void pendingTool_summaryTruncatedTo50() throws Exception {
        StringBuilder cmd = new StringBuilder("echo ");
        for (int i = 0; i < 60; i++) cmd.append("字");
        String toolPart = "[{\"type\":\"tool\",\"tool\":\"bash\","
                + "\"state\":{\"status\":\"pending\",\"raw\":\"" + cmd + "\"}}]";
        String msgs = "[" + msg("assistant", NOW - MIN, false, false, toolPart) + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertTrue(s.waitingApproval);
        // 65 字输入截断到 50 + 省略号, 前缀 "bash "
        assertEquals("bash " + "echo " + "字".repeat(45) + "…", s.permissionText);
    }

    // ---- 通知摘要 ----

    @Test
    public void lastText_takesLastTextPart_andFoldsWhitespace() throws Exception {
        String parts = "[{\"type\":\"text\",\"text\":\"第一段\\n  多行\"},"
                + "{\"type\":\"text\",\"text\":\"最终  结果   文本\"}]";
        String msgs = "[" + msg("assistant", NOW - MIN, false, false, parts) + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "标题", NOW) + "]", msgs);
        assertEquals("最终 结果 文本", s.lastText);
        assertEquals("标题", s.sessionTitle);
    }

    @Test
    public void lastText_truncatedTo100() throws Exception {
        StringBuilder long_ = new StringBuilder();
        for (int i = 0; i < 200; i++) long_.append("字");
        String parts = "[{\"type\":\"text\",\"text\":\"" + long_ + "\"}]";
        String msgs = "[" + msg("assistant", NOW - MIN, false, false, parts) + "]";
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", msgs);
        assertEquals(101, s.lastText.length()); // 100 + 省略号
        assertTrue(s.lastText.endsWith("…"));
    }

    @Test
    public void noMessages_safeDefaults() throws Exception {
        ServerManager.Status s = parse("[" + session("ses_1", "t", NOW) + "]", "[]");
        assertEquals("ses_1", s.sessionId);
        assertFalse(s.pending);
        assertEquals("", s.lastText);
    }

    // ---- 消息拉取裁剪 (OOM 闪退回归) ----
    // status() 曾拉全量 /message (含截图 base64, 几十 MB), 在 readText 里 OOM。
    // parseStatus 只读最后一条, 必须带 limit 只取尾部。

    @Test
    public void messageUrl_takesTailWithLimit() throws Exception {
        String url = ServerManager.messageUrl("http://127.0.0.1:18888", "ses_1", "/workspace");
        assertTrue(url.contains("/api/session/ses_1/message"));
        assertTrue(url.contains("limit=" + ServerManager.MESSAGE_TAIL_LIMIT));
        assertTrue(url.contains("order=desc"));
    }

    @Test
    public void messageUrl_noDirectory() throws Exception {
        assertEquals("http://127.0.0.1:18888/api/session/ses_1/message?limit="
                + ServerManager.MESSAGE_TAIL_LIMIT + "&order=desc",
                ServerManager.messageUrl("http://127.0.0.1:18888", "ses_1", ""));
    }

    @Test
    public void focusDirectories_addsWorkspaceBesideCached() {
        java.util.List<String> dirs = ServerManager.focusDirectories("/workspace/app");
        assertEquals(2, dirs.size());
        assertEquals("/workspace/app", dirs.get(0));
        assertEquals("/workspace", dirs.get(1));
    }

    @Test
    public void focusDirectories_workspaceOnlyOnce() {
        java.util.List<String> dirs = ServerManager.focusDirectories("/workspace");
        assertEquals(1, dirs.size());
        assertEquals("/workspace", dirs.get(0));
        assertEquals(java.util.Collections.singletonList("/workspace"),
                ServerManager.focusDirectories(""));
    }

    @Test
    public void probeText_stripsNotificationEllipsis() {
        assertEquals("hello", ServerManager.probeText("hello"));
        assertEquals("0123456789", ServerManager.probeText("0123456789…"));
        assertEquals("", ServerManager.probeText(null));
    }

    @Test
    public void messageUrl_tailLimitPositive() {
        assertTrue(ServerManager.MESSAGE_TAIL_LIMIT >= 1);
        assertTrue(ServerManager.MAX_RESPONSE_BYTES >= 1024 * 1024);
    }

    // ---- 审批横幅动作决策 (僵尸审批回归) ----
    // server 重启会清空内存里的待批请求, 旧横幅的按钮点什么都 404。
    // 必须撤横幅 (DISMISS_GONE), 否则"点了没反应、一直挡着"。

    @Test
    public void permReplyAction_successDismisses() {
        assertEquals(ServerManager.PermReplyAction.DISMISS_DONE,
                ServerManager.permReplyAction(200, true));
        assertEquals(ServerManager.PermReplyAction.DISMISS_DONE,
                ServerManager.permReplyAction(200, false));
        assertEquals(ServerManager.PermReplyAction.DISMISS_DONE,
                ServerManager.permReplyAction(204, true));
    }

    @Test
    public void permReplyAction_goneDismissesEvenWhenHealthy() {
        assertEquals(ServerManager.PermReplyAction.DISMISS_GONE,
                ServerManager.permReplyAction(404, true));
        assertEquals(ServerManager.PermReplyAction.DISMISS_GONE,
                ServerManager.permReplyAction(404, false));
    }

    @Test
    public void permReplyAction_unknownKeepsBanner() {
        assertEquals(ServerManager.PermReplyAction.KEEP_RETRY_MAYBE,
                ServerManager.permReplyAction(-1, true));
        assertEquals(ServerManager.PermReplyAction.KEEP_RETRY_DOWN,
                ServerManager.permReplyAction(-1, false));
        assertEquals(ServerManager.PermReplyAction.KEEP_RETRY_MAYBE,
                ServerManager.permReplyAction(500, true));
    }
}
