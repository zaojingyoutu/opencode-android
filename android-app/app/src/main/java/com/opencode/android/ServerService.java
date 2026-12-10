package com.opencode.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

/**
 * 前台服务: 让内置 Linux 环境在息屏/退出 App 后继续运行。
 * - 前台服务 + START_STICKY: 防止进程被系统回收 (长任务不中断)
 * - 常驻通知栏: 可见运行状态, 可一键"停止"
 *
 * 与 ServerManager 同进程, 不重复启动逻辑; 只负责"保活 + 通知 + 唤醒锁 + 空闲看护"。
 *
 * 空闲看护 (省电核心): 后台守护线程每 60s 采样一次容器 CPU 用量,
 *   - 忙碌/有未完成消息/待批准 → 保持唤醒锁, server 继续跑 (长任务不中断);
 *   - 连续空闲 RELEASE_MINUTES 分钟 → 释放唤醒锁 (息屏后 CPU 可休眠);
 *   - 连续空闲 20 分钟 (默认, prefs 可调) → 自动停止 server + 前台服务 (彻底不常驻);
 *     用户再点开 App 时由 MainActivity.onResume / startServer 重新拉起;
 *   - 屏幕熄灭且无客户端活动时容器仍持续高 CPU 超过 FORCE_STOP_MINUTES →
 *     视为失控进程, 强制停止 (防止后台空转烧电); AI 回复推进期间除外。
 */
public class ServerService extends Service {

    private static final String TAG = "ServerService";
    public static final String ACTION_START = "com.opencode.android.action.START";
    public static final String ACTION_STOP = "com.opencode.android.action.STOP";
    /** 切换局域网访问开关 (重启 server 生效) */
    public static final String ACTION_LAN_TOGGLE = "com.opencode.android.action.LAN_TOGGLE";
    /** 通知栏"批准/拒绝"按钮: 直接回复权限请求, 不用进 App */
    public static final String ACTION_PERM_REPLY = "com.opencode.android.action.PERM_REPLY";
    private static final String CHANNEL_ID = "opencode_server";
    private static final int NOTIF_ID = 1001;
    /** 任务事件通知渠道 (回复完成/失败提醒): 用 v3 全新 ID。
     *  老渠道 opencode_task 在老版本里是 DEFAULT 级 (只进状态栏不弹横幅), 而 Android
     *  渠道一旦创建, 同 ID 删除重建在进程内不生效 (MIUI 实测 mOriginalImp 不变),
     *  只能换新 ID 保证创建即 HIGH。v3: 后台只有状态栏、不弹横幅的机器多半是渠道被
     *  系统调成静默, 再换一次 ID 让设置回到 HIGH。 */
    private static final String TASK_CHANNEL_ID = "opencode_task3";
    private static final int NOTIF_ID_TASK = 1002;
    /** 待批准提醒渠道 (AI 等用户批准工具调用): 高优先级横幅+声音, 与完成提醒分开便于分别管理 */
    private static final String PERMISSION_CHANNEL_ID = "opencode_permission3";
    private static final int NOTIF_ID_PERMISSION = 1003;

    // ---- 空闲看护参数 ----
    private static final long WATCHDOG_PERIOD_MS = 60_000;        // 采样周期
    private static final long CLIENT_ACTIVE_MS = 10 * 60_000L;    // 只用于失控强停判定 (不再挡空闲计数)
    private static final long SELF_HEAL_WINDOW_MS = 30 * 60_000L; // 进程被杀后自愈窗口
    private static final int BUSY_TICKS = 500;   // 60s 内 CPU ≥5s(≈8% 平均) 视为忙碌
    private static final int RELEASE_MINUTES = 3;   // 连续空闲 3 分钟 → 释放唤醒锁
    private static final int STOP_MINUTES_DEFAULT = 20; // 连续空闲默认 20 分钟 → 自动停止
    /** 空闲自动停止阈值 (分钟): prefs idle_stop_minutes 可调 (20/30/120/360),
     *  ≤0 表示从不自动停止 (失控强停与唤醒锁逻辑不受影响, 仍保底)。
     *  20 分钟: 无回复无 CPU 就没必要占着前台服务与常驻通知, 点开 App 会冷启动
     *  (proot+opencode 数十秒), 换来的是不用后台常驻。 */
    private int stopMinutes() {
        return prefs().getInt("idle_stop_minutes", STOP_MINUTES_DEFAULT);
    }
    private static final int FORCE_STOP_MINUTES = 90; // 息屏无客户端仍持续高 CPU → 强制停止
    private static final int ORPHAN_ABORT_MINUTES = 15; // 持续无进展无 CPU → 判定孤儿并 abort 收尾
    /** 会话事件活跃期: 收到 message/session/permission 等事件后 3 分钟内视为"有任务在跑" */
    private static final long ACTIVITY_HOLD_MS = 3 * 60_000L;

    private PowerManager.WakeLock wakeLock;
    private PowerManager pm;
    private ServerManager server;
    private DeviceBridge deviceBridge;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** 还没处理完的审批。系统在本应用前台时不弹顶部横幅，页面用这份列表自己画。 */
    private static final java.util.LinkedHashMap<String, String[]> openApprovals =
            new java.util.LinkedHashMap<>();

    private Thread watchdog;
    private volatile boolean watchdogRunning;
    private int lastPid = -1;
    private long lastTicks = -1;
    private int idleMinutes = 0;
    private int busyMinutes = 0;
    /** 连续"有未完成消息但无进展无 CPU"的分钟数, 用于识别并收尾断流孤儿 */
    private int stalledMinutes = 0;
    /** 最近一次会话相关 SSE 事件时刻 (elapsedRealtime)。2.x 的 status 接口格式变了,
     *  看门狗不能只靠 st.pending 判活: 否则息屏 3 分钟就误判空闲放锁, 容器被 Doze 冻住,
     *  模型流停摆 → 表现为"进后台就不执行"。 */
    private volatile long lastActivityMs = 0;

    // ---- 通知快看护 ----
    /** 通知快看护周期: 60s 空闲看护采样太粗, 快回复 (几秒~1 分钟) 会在两次采样之间完成,
     *  pending→completed 边沿永远看不到 → 完成通知漏发。活跃 10s 一轮, 完全空闲退避到 60s */
    private static final long NOTIFY_WATCH_PERIOD_MS = 10_000;
    /** 完全空闲 (息屏/无 pending/无待批) 或停服时的轮询间隔: 待机省电核心 */
    private static final long NOTIFY_IDLE_PERIOD_MS = 60_000;
    /** 本轮实际间隔 (notifyTick 按活跃度动态调整) */
    private volatile long notifyIntervalMs = NOTIFY_WATCH_PERIOD_MS;
    /** SSE 存活证明时间: 订阅成功/收到数据即更新; 90s 内有效才算事件流健康 */
    private volatile long sseFreshMs = 0;
    private static final long SSE_FRESH_MS = 90_000;
    /** SSE 健康时跳过 HTTP 轮询的节流: 每 6 轮仍做一次全量心跳, 防静默背离 */
    private int sseSkipTicks = 0;
    private static final int SSE_HEARTBEAT_EVERY = 6;
    /** 完成边沿唤醒看护线程; 看护线程是唯一会打 status HTTP 的线程, SSE 读循环只发信号 */
    private final Object notifyLock = new Object();
    private boolean notifyForceRequested;
    /** 收到收尾信号后稍等再查, 把单线程 server 先让给页面渲染最终内容 */
    private static final long NOTIFY_SETTLE_DELAY_MS = 1500;
    private Thread notifyWatcher;
    private volatile boolean notifyWatcherRunning;
    /** 上一轮快照状态, 用于检测"回复结束"边沿 (发完成通知) */
    private ServerManager.Status lastStatus;
    /** 已提醒过的待批准请求 (会话id+工具摘要), 同一请求只弹一次横幅, 避免每轮看护重复轰炸 */
    private String permissionNotifiedKey = "";
    /** 已提醒过的待回答问题 id, 同一问题只弹一次 */
    private String questionNotifiedKey = "";
    /** 提问通知 id 基准 (与审批 1003+hash 错开, 避免互盖) */
    private static final int NOTIF_ID_QUESTION = 3000;
    /** 连续探测 server 不响应的次数: opencode 这版权限待批会卡死事件循环, 超阈值自动重启自愈 */
    private int serverDownTicks = 0;
    /** 跨重启的完成边沿: lastStatus 是内存态, 服务/自愈重启会丢, pending 会话 id 存 prefs 补发 */
    private static final String KEY_NOTIF_PENDING_SID = "notif_pending_sid";
    private static final String KEY_NOTIF_PENDING_TIME = "notif_pending_time";
    /** 持久化边沿有效期: 太久远的完成再弹只会困扰用户, 到期清掉 */
    private static final long NOTIF_EDGE_TTL_MS = 2 * 60 * 60_000L;

    private android.content.SharedPreferences prefs() {
        return getSharedPreferences("opencode_prefs", MODE_PRIVATE);
    }
    /** 最近一次轮询是否发现待批请求，供 watchdog 在后台持锁用（避免仅凭 st.pending 漏判多目录/非最新会话的待批） */
    private volatile boolean hasPendingApproval = false;
    /** 待批请求三态快照 (供页面内僵尸审批卡自愈用):
     *  UNKNOWN=拉取失败未知; EMPTY=server 确认无待批; NONEMPTY=有待批。
     *  static 使 WebView JS 桥无需 bind service 即可读取 (读 volatile, 微秒级)。 */
    static final int PERM_UNKNOWN = -1;
    static final int PERM_EMPTY = 0;
    static final int PERM_NONEMPTY = 1;
    static volatile int lastPermState = PERM_UNKNOWN;
    /** 待回答问题三态, 含义同 lastPermState。提问卡和审批卡一样只靠实时事件出现。 */
    static volatile int lastQuestionState = PERM_UNKNOWN;

    /** perms 聚合结果 → 三态 (纯函数, 可单元测试): null=拉取失败未知数;
     *  空=server 确认无待批 (此时页面里还挂着审批卡就是僵尸)。 */
    static int permStateOf(org.json.JSONArray perms) {
        if (perms == null) return PERM_UNKNOWN;
        return perms.length() > 0 ? PERM_NONEMPTY : PERM_EMPTY;
    }

    /** 亮屏但不在本 App 前台时的空闲计数 (纯函数, 可单元测试):
     *  任务在跑 / 有未完成消息 / 待批 / 状态未知 → 清零, 否则累计。
     *  累计到 stopMinutes() 就停前台服务 (不再常驻), 用户点开 App 再冷启动。 */
    static int idleAfterVisibleTick(boolean busy, boolean pending, boolean pendingApproval,
                                    boolean statusUnknown, int idleMinutes) {
        return (busy || pending || pendingApproval || statusUnknown) ? 0 : idleMinutes + 1;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "onCreate");
        current = this;
        server = ServerManager.get(this);
        createChannel();
        pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "opencode:server");
        wakeLock.setReferenceCounted(false);
    }

    /** 页面和服务的进程内直连通道: 前后台切换时补发/撤回审批提醒, 不走 Intent */
    private static volatile ServerService current;

    /** 回到前台: 撤掉后台留下的系统通知和页内横幅, 页面自己会画审批卡和结果。
     *  openApprovals 保留: 页面若停在别的会话, replayApprovals 仍会用横幅兜底。 */
    static void onAppForeground() {
        ServerService s = current;
        if (s == null) return;
        s.clearPermissionNotifications();
        s.clearQuestionReminder();
        MainActivity.ApprovalBanner banner = MainActivity.approvalBanner;
        if (banner != null) banner.dismissAll();
        s.notifDebug("app foreground");
    }

    /** 切到后台: 已在待批的请求立刻补发系统通知 (前台不弹, 用户可能在看到审批前就切走了) */
    static void onAppBackground() {
        ServerService s = current;
        if (s != null) {
            s.notifDebug("app background, 强制对账");
            s.requestForcedNotify();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : "null";
        Log.i(TAG, "onStartCommand action=" + action);
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopAll();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_LAN_TOGGLE.equals(intent.getAction())) {
            boolean on = !server.isLanEnabled();
            server.setLanEnabled(on);
            android.widget.Toast.makeText(this,
                    on ? "局域网访问已开启, 服务重启中..." : "已切换为仅本机访问, 服务重启中...",
                    android.widget.Toast.LENGTH_SHORT).show();
            Log.i(TAG, "lan toggled: " + on + ", restarting server");
            server.stop();
            // 端口 TIME_WAIT 需短暂等待再起，否则 Address already in use
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (!server.isRunning() && !server.isStarting()) {
                    server.start((ok, msg) -> Log.i(TAG, "start result: ok=" + ok + " " + msg), null);
                }
            }, 800);
            refreshNotification();
            return START_STICKY;
        }
        if (intent != null && ACTION_PERM_REPLY.equals(intent.getAction())) {
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIF_ID, buildNotification(),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                } else {
                    startForeground(NOTIF_ID, buildNotification());
                }
            } catch (Exception e) {
                Log.e(TAG, "startForeground failed on perm reply: " + e);
            }
            handlePermissionReply(intent);
            return START_STICKY;
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, buildNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, buildNotification());
            }
            // 记录当前内容, 让看护线程的周期刷新直接跳过 (避免重发触发 MIUI 重新响铃)
            lastNotifKey = notifContentKey();
            Log.i(TAG, "startForeground ok");
        } catch (Exception e) {
            Log.e(TAG, "startForeground failed: " + e);
        }
        if (intent == null) {
            // 系统因内存回收重启服务: 仅用户近期用过时才自愈拉起, 否则不后台复活, 省电
            if (!server.recentlyUsed(SELF_HEAL_WINDOW_MS)) {
                Log.i(TAG, "sticky restart but no recent activity; stopping");
                stopAll();
                return START_NOT_STICKY;
            }
        }
        if (!server.isRunning() && !server.isStarting()) {
            Log.i(TAG, "starting server");
            server.start((ok, msg) -> Log.i(TAG, "start result: ok=" + ok + " " + msg), null);
        }
        startDeviceBridge();
        startWatchdog();
        return START_STICKY;
    }

    /** 设备桥 (agent 主动调 Android 能力) 随前台服务生命周期启停 */
    private void startDeviceBridge() {
        if (deviceBridge != null) return;
        deviceBridge = new DeviceBridge(this, server);
        deviceBridge.start();
    }

    private void stopDeviceBridge() {
        if (deviceBridge != null) {
            deviceBridge.stop();
            deviceBridge = null;
        }
    }

    private void startWatchdog() {
        if (watchdogRunning) return;
        watchdogRunning = true;
        lastPid = -1;
        lastTicks = -1;
        idleMinutes = 0;
        busyMinutes = 0;
        stalledMinutes = 0;
        watchdog = new Thread(this::watchdogLoop, "opencode-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        startNotifyWatcher();
    }

    private void stopWatchdog() {
        watchdogRunning = false;
        if (watchdog != null) watchdog.interrupt();
        stopNotifyWatcher();
    }

    private void startNotifyWatcher() {
        if (notifyWatcherRunning) return;
        notifyWatcherRunning = true;
        lastStatus = null;
        permissionNotifiedKey = "";
        questionNotifiedKey = "";
        hasPendingApproval = false;
        notifyWatcher = new Thread(this::notifyWatcherLoop, "opencode-notify");
        notifyWatcher.setDaemon(true);
        notifyWatcher.start();
        startSseSubscription();
        Log.i(TAG, "notify watcher started");
    }

    private void stopNotifyWatcher() {
        notifyWatcherRunning = false;
        synchronized (notifyLock) {
            notifyLock.notifyAll();
        }
        if (notifyWatcher != null) notifyWatcher.interrupt();
        stopSseSubscription();
    }

    /** SSE 读线程调用: 只置位并唤醒看护线程, 自己立刻回去读下一条事件。 */
    private void requestForcedNotify() {
        synchronized (notifyLock) {
            notifyForceRequested = true;
            notifyLock.notifyAll();
        }
    }

    private void notifyWatcherLoop() {
        while (notifyWatcherRunning) {
            boolean force = false;
            synchronized (notifyLock) {
                if (!notifyForceRequested) {
                    try {
                        notifyLock.wait(notifyIntervalMs);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                if (!notifyWatcherRunning) break;
                force = notifyForceRequested;
                notifyForceRequested = false;
            }
            if (force) {
                try {
                    Thread.sleep(NOTIFY_SETTLE_DELAY_MS);
                } catch (InterruptedException e) {
                    break;
                }
                if (!notifyWatcherRunning) break;
                // 等待期间重复的收尾信号并成这一次查询, 避免收尾时连扫两轮目录
                synchronized (notifyLock) {
                    notifyForceRequested = false;
                }
            }
            try {
                notifyTick(force);
            } catch (Exception e) {
                Log.w(TAG, "notifyTick error", e);
            }
        }
    }

    // ---- SSE 事件订阅: 事件到达瞬间发通知, 消除轮询窗口 ----
    // opencode 这版在权限待批时事件循环会卡死 (ServeError), 10s 轮询经常赶不上;
    // 而 Web UI 的审批弹窗正是 permission.asked 事件驱动的 — 弹窗能出现说明事件
    // 已送达, 订阅同一事件流就能在同一瞬间发出通知, 抢在 server 挂死之前
    private Thread sseThread;
    private volatile boolean sseRunning;
    private volatile java.net.HttpURLConnection sseConn;
    private volatile String lastSessionTitle = "";

    private void startSseSubscription() {
        if (sseRunning) return;
        sseRunning = true;
        sseThread = new Thread(this::sseLoop, "opencode-sse");
        sseThread.setDaemon(true);
        sseThread.start();
    }

    private void stopSseSubscription() {
        sseRunning = false;
        if (sseConn != null) try { sseConn.disconnect(); } catch (Exception ignored) {}
        if (sseThread != null) sseThread.interrupt();
    }

    private void sseLoop() {
        while (sseRunning) {
            java.net.HttpURLConnection conn = null;
            try {
                if (!server.isRunning()) {
                    // 停服期间线程挂起: 60s 心跳一次即可, 3s 空转纯属浪费电
                    Thread.sleep(60_000);
                    continue;
                }
                // 只订 /api/event。网页路由 /event 也会 200，但马上结束，
                // 会把事件流标成健康，待批轮询被跳过，横幅就出不来。
                String url = server.serverUrl() + "/api/event";
                conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                sseConn = conn;
                conn.setRequestProperty("Authorization", server.basicAuth());
                conn.setRequestProperty("Accept", "text/event-stream");
                conn.setConnectTimeout(5000);
                // 读超时 60s: 静默 server 不必每 15s 断开重连一次 (重连风暴省 4 倍);
                // 挂死检测不靠它 (isHealthy 独立 10s 探测), 半开连接靠 sseFreshMs 过期兜底
                conn.setReadTimeout(60_000);
                int code = conn.getResponseCode();
                String contentType = conn.getContentType();
                if (code != 200 || (contentType != null && contentType.contains("text/html"))) {
                    Log.w(TAG, "sse http " + code
                            + (contentType == null ? "" : " type=" + contentType));
                    Thread.sleep(5000);
                    continue;
                }
                Log.i(TAG, "sse subscribed (" + url + ")");
                // 新连接: 断线期间漏掉的 execution 结束事件不可知, 清空重来,
                // 免得漏掉 succeeded 让唤醒锁永远不放 (漏的开始事件靠 st.pending/recentActivity 兜底)
                executing.clear();
                // 断线期间漏掉的 permission.asked 不会重放: 连上先全量对一次,
                // 否则要等 6 轮心跳 (息屏约 6 分钟) 才轮询到已在待批的请求
                requestForcedNotify();
                java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(conn.getInputStream(), "UTF-8"));
                String line;
                String eventName = "";
                while (sseRunning && (line = reader.readLine()) != null) {
                    // 只有事件流自己的行才算存活。网页正文不能把轮询短路掉
                    if (line.startsWith("data:") || line.startsWith("event:") || line.startsWith(":")) {
                        sseFreshMs = android.os.SystemClock.elapsedRealtime();
                    }
                    if (line.startsWith("event:")) {
                        eventName = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        handleServerEvent(eventName, line.substring(5).trim());
                        eventName = "";
                    } else if (line.isEmpty()) {
                        eventName = "";
                    }
                }
            } catch (InterruptedException e) {
                break;
            } catch (Exception ignored) {
                // 连接断开/超时 → 下面重连
            } finally {
                if (conn != null) conn.disconnect();
            }
            if (sseRunning) {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }
    }

    /** 处理 server 事件: permission.asked 直接触发通知 (负载自带请求字段, 零 HTTP);
     *  回复收尾 (session idle / message.completed) 只唤醒看护线程做一次完成检测。
     *  message.part.updated 是页面渲染用的流式增量, 这里不解析、不打 HTTP:
     *  读循环一旦同步去扫多目录状态, 单线程 server 就没法把下一块内容写给 WebView。
     *  兼容带 directory 的包装: data 是 {directory, payload:{type,...}}，
     *  也可能直接就是 {type,...}。event 行上的类型名同样认。 */
    private void handleServerEvent(String eventName, String json) {
        try {
            if (isSessionActivity(json)) lastActivityMs = android.os.SystemClock.elapsedRealtime();
            if (json != null && json.contains("message.part.updated")) return;
            boolean pollStatus = ServerManager.sseNeedsStatusPoll(json);
            String effectiveJson = json;
            String eventDirectory = null;
            try {
                org.json.JSONObject wrapper = new org.json.JSONObject(json);
                trackExecution(wrapper.optString("type", eventName), wrapper.optJSONObject("data"));
                org.json.JSONObject payload = wrapper.optJSONObject("payload");
                if (payload != null) {
                    eventDirectory = wrapper.optString("directory", null);
                    if (eventDirectory != null && !eventDirectory.isEmpty()) {
                        try { payload.put("__directory", eventDirectory); } catch (Exception ignored) {}
                    }
                    effectiveJson = payload.toString();
                } else {
                    // 2.x 事件是 {type, location:{directory}, data:{...}}; 目录在 location 里,
                    // data 由 ssePermissionPayload 解开 (不能在这里换掉 json, kind 还靠 type)
                    org.json.JSONObject loc = wrapper.optJSONObject("location");
                    if (loc != null) eventDirectory = loc.optString("directory", null);
                }
            } catch (Exception ignore) {}

            String kind = ServerManager.sseEventKind(effectiveJson);
            if (kind.isEmpty()) kind = ServerManager.sseEventKind(eventName);
            if ("permission".equals(kind)) {
                org.json.JSONObject p = ServerManager.ssePermissionPayload(effectiveJson);
                if (p != null && ServerManager.actionablePermission(p)) {
                    if (eventDirectory != null && !p.has("__directory")) {
                        try { p.put("__directory", eventDirectory); } catch (Exception ignored) {}
                    }
                    String id = p.optString("id", "");
                    if (!permissionNotifiedKey.contains(id + ",")) {
                        // 同步置待批标志: SSE 健康时 HTTP 轮询会被短路跳过,
                        // 不在这里置位会导致 watchdog 误判空闲而放锁
                        hasPendingApproval = true;
                        lastPermState = PERM_NONEMPTY;
                        notifyPermissionFromEvent(p);
                    }
                } else {
                    // 事件总线上的记录不是待批请求。立刻拉列表，用真正的请求发横幅
                    requestForcedNotify();
                }
            } else if ("question".equals(kind)) {
                // AI 提问等用户选选项: 同审批一样阻塞, 必须弹系统通知 (后台靠它唤醒用户)
                org.json.JSONObject q = ServerManager.sseQuestionPayload(effectiveJson);
                if (q != null) {
                    if (eventDirectory != null && !q.has("__directory")) {
                        try { q.put("__directory", eventDirectory); } catch (Exception ignored) {}
                    }
                    String id = q.optString("id", "");
                    if (!questionNotifiedKey.contains(id + ",")) {
                        hasPendingApproval = true;
                        lastQuestionState = PERM_NONEMPTY;
                        notifyQuestionNeeded(q);
                    }
                }
            }
            if (pollStatus) {
                // 不在读线程上查状态。force 才能越过 SSE 健康短路, 否则完成边沿会被跳过
                requestForcedNotify();
            }
        } catch (Exception e) {
            Log.w(TAG, "handle event error", e);
        }
    }

    /** SSE 里已 started 未结束的执行 (按会话 id)。2.x 的 status() 只看最新会话,
     *  别的会话在跑的任务看不见 → 息屏 3 分钟就被误判空闲放锁, 任务冻死。
     *  断线重连会清空 (可能漏掉结束事件), 漏掉的开始事件由 st.pending/recentActivity 兜底 */
    private final java.util.Set<String> executing =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    private static boolean isExecutionStart(String type) {
        return type != null && type.startsWith("session.execution.") && type.endsWith(".started");
    }

    private void trackExecution(String type, org.json.JSONObject data) {
        if (type == null || !type.startsWith("session.execution.")) return;
        String sid = data == null ? "" : data.optString("sessionID",
                data.optString("sessionId", data.optString("id", "")));
        if (isExecutionStart(type)) executing.add(sid);
        else executing.remove(sid);
    }

    private boolean isExecuting() {
        return !executing.isEmpty();
    }

    /** 事件是否表示"会话在动" (消息增量/会话状态/审批/表单/提问)。
     *  心跳类事件不含这些关键字, 不会让看门狗永远持锁。 */
    static boolean isSessionActivity(String json) {
        return json != null && (json.contains("\"message.") || json.contains("\"session.")
                || json.contains("\"permission.") || json.contains("\"form.")
                || json.contains("\"prompt.") || json.contains("\"tool."));
    }

    /** 通知快看护: 活跃 10s 一轮, 完全空闲退避到 60s, 只做"回复结束"和"待批准"两个提醒,
     *  与 60s 空闲看护解耦。分开后快回复 (几秒~1 分钟) 也不会漏完成通知。
     *  SSE 健康时周期轮询会被短路 (HTTP 全免, 边沿由事件直接驱动), 每 6 轮一次心跳兜底。
     *  注意: 前台不发系统通知 (页面自己有卡片), 切后台由 onAppBackground 强制补一轮;
     *  去重靠边沿+permissionNotifiedKey */
    private void notifyTick() {
        notifyTick(false);
    }

    /**
     * @param force true 跳过 SSE 健康短路做完整 HTTP 检测
     *   (SSE 的 message.updated 事件触发完成边沿时用; 周期轮询用 false)
     */
    private void notifyTick(boolean force) {
        if (!server.isRunning()) {
            lastStatus = null;
            serverDownTicks = 0;
            prefs().edit().remove(KEY_NOTIF_PENDING_SID).remove(KEY_NOTIF_PENDING_TIME).apply();
            notifyIntervalMs = NOTIFY_IDLE_PERIOD_MS;
            return;
        }
        sseSkipTicks++;
        long sseAge = android.os.SystemClock.elapsedRealtime() - sseFreshMs;
        boolean sseOk = sseRunning && sseFreshMs > 0 && sseAge < SSE_FRESH_MS;
        if (!force && sseOk && sseSkipTicks < SSE_HEARTBEAT_EVERY) {
            return; // 事件流健康: 本轮 HTTP 全免 (health/status/permission/question)
        }
        sseSkipTicks = 0;
        // 挂死自愈: 连续 6 轮 (约 1 分钟) 探测不到 server 响应 → 事件循环卡死,
        // 重启 server 恢复 (opencode 这版权限待批会 ServeError 卡死)
        if (!server.isHealthy()) {
            if (++serverDownTicks >= 6) {
                Log.w(TAG, "server unresponsive " + serverDownTicks + " ticks, restarting");
                serverDownTicks = 0;
                // 重启会清空 server 内存里的待批/待问, 旧横幅已无对应请求:
                // 立即全撤, 否则"已处理还挂着" (且点按钮必回"可能已处理")
                clearPermissionReminder();
                clearQuestionReminder();
                server.stop();
                if (!server.isRunning() && !server.isStarting()) {
                    server.start((ok, msg) -> Log.i(TAG, "server restarted ok=" + ok), null);
                }
            }
            return;
        }
        serverDownTicks = 0;
        ServerManager.Status st = server.status();
        // status() 拉取失败返回哨兵 sessionUpdated=-1: perms/quests 照常用 (独立请求),
        // 但绝不能拿失败快照更新 lastStatus — 否则 pending 会被冲成 false,
        // pending→completed 边沿永久丢失 (完成通知漏发主因之一)
        final boolean statusOk = st.sessionUpdated >= 0;

        // 待批准提醒: agent 被权限请求卡住 (整个任务停摆), 比完成提醒更该被看见。
        // 以 GET /permission 为准: v1.18 里待批准的工具 part 状态是 running (不是 pending),
        // 只有 /permission 才返回真正的待批准请求 (含 id, 通知按钮直接回复用)。
        // 逐条去重、逐个通知: /permission 同时返回所有会话的待批准请求, 之前只取第一条
        // (perms[0]) + 整体 key 去重, 多个会话并存时 (如先挂着旧目录的请求再切新目录)
        // 新请求会被旧请求盖住, 横幅永远显示第一条 → 表现为"新目录的审批没通知"。
        // 现在按 id 逐条判断, 任何会话/目录的每个待批准请求都会弹横幅。
        org.json.JSONArray perms = server.listPendingPermissions();
        org.json.JSONArray quests = server.listPendingQuestions();
        // 三态快照供页面内僵尸审批卡自愈: server 确认空但页面还挂着卡 = 僵尸
        lastPermState = permStateOf(perms);
        lastQuestionState = permStateOf(quests);
        if (perms != null || quests != null) {
            // 审批与提问同为"等用户才继续"的阻塞点, 任一存在都持锁 (防 Doze 漏通知)
            hasPendingApproval = (perms != null && perms.length() > 0)
                    || (quests != null && quests.length() > 0);
            if (perms != null) {
                java.util.Set<String> alive = requestIds(perms);
                if (alive.isEmpty()) {
                    // perms==[] 即 server 亲口确认无待批, 直接撤横幅, 不再被 status() 成败卡住
                    // (之前要求 sessionUpdated>0, status 拉取失败时横幅永久残留);
                    // perms==null 才是拉取失败 (server 忙/挂), 不能撤 — 否则通知会闪一下就被清掉。
                    // 也不能因为还有提问就跳过: 审批已批完时旧的审批横幅必须撤。
                    clearPermissionReminder();
                } else {
                    prunePermissionReminders(alive);
                    for (org.json.JSONObject req : ServerManager.pendingNotifications(perms, permissionNotifiedKey)) {
                        notifyPermissionFromEvent(req);
                    }
                }
            }
            if (quests != null) {
                java.util.Set<String> alive = requestIds(quests);
                if (alive.isEmpty()) {
                    clearQuestionReminder();
                } else {
                    pruneQuestionReminders(alive);
                    for (org.json.JSONObject req : ServerManager.pendingNotifications(quests, questionNotifiedKey)) {
                        notifyQuestionNeeded(req);
                    }
                }
            }
        }

        // 回复结束边沿: 上一轮还有未完成消息, 这一轮没有了 → 用户不在看就发通知。
        // 用 pending 而非 replying: 静默长任务 (大下载/长测试超 20 分钟无输出) 的
        // replying 会因新鲜度窗口过期变 false, 用它做边沿会漏发完成通知。
        // 必须同会话才算: status() 永远取"最新更新"的会话, 切会话/后台标题生成
        // 会让 latest 切到别的已完成会话, 否则会误报 (通知说完成了, 进页面原会话还在跑)
        boolean memEdge = statusOk && lastStatus != null && lastStatus.pending && !st.pending
                && st.sessionUpdated > 0
                && !lastStatus.sessionId.isEmpty()
                && lastStatus.sessionId.equals(st.sessionId);
        // 持久化边沿: 服务/自愈重启会清空 lastStatus, 跨重启的完成靠 prefs 补发。
        // 内存边沿已触发时不再重复; 切会话/过期则清掉旧值防误报
        boolean savedEdge = false;
        if (statusOk && !memEdge && !st.pending && st.sessionUpdated > 0) {
            String savedSid = prefs().getString(KEY_NOTIF_PENDING_SID, "");
            long savedAt = prefs().getLong(KEY_NOTIF_PENDING_TIME, 0);
            if (!savedSid.isEmpty() && savedSid.equals(st.sessionId)
                    && System.currentTimeMillis() - savedAt < NOTIF_EDGE_TTL_MS) {
                savedEdge = true;
            } else if (!savedSid.isEmpty()
                    && (!savedSid.equals(st.sessionId)
                        || System.currentTimeMillis() - savedAt >= NOTIF_EDGE_TTL_MS)) {
                prefs().edit().remove(KEY_NOTIF_PENDING_SID).remove(KEY_NOTIF_PENDING_TIME).apply();
            }
        }
        if (memEdge || savedEdge) {
            notifyReplyFinished(st);
            prefs().edit().remove(KEY_NOTIF_PENDING_SID).remove(KEY_NOTIF_PENDING_TIME).apply();
        }
        if (statusOk) {
            lastStatus = st;
            if (st.sessionTitle != null && !st.sessionTitle.isEmpty()) {
                lastSessionTitle = st.sessionTitle;
            }
            if (st.pending && !st.sessionId.isEmpty()
                    && !st.sessionId.equals(prefs().getString(KEY_NOTIF_PENDING_SID, ""))) {
                prefs().edit().putString(KEY_NOTIF_PENDING_SID, st.sessionId)
                        .putLong(KEY_NOTIF_PENDING_TIME, System.currentTimeMillis()).apply();
            }
        }
        // 动态间隔 + pending 稀疏拉取: 活跃 (亮屏/有 pending/有待批) 10s,
        // 息屏空闲 60s。pending 全量间隔同步放宽 (亮屏 5 轮/息屏 30 轮):
        // 完成必 bump sessions 列表 updated → 缓存必 miss → 边沿不丢, 稀疏只降兜底频率
        boolean active = pm.isInteractive() || hasPendingApproval || (statusOk && st.pending);
        notifyIntervalMs = active ? NOTIFY_WATCH_PERIOD_MS : NOTIFY_IDLE_PERIOD_MS;
        server.setPendingFullPullTicks(pm.isInteractive() ? 5 : 30);
    }

    private void watchdogLoop() {
        while (watchdogRunning) {
            try {
                Thread.sleep(WATCHDOG_PERIOD_MS);
            } catch (InterruptedException e) {
                break;
            }
            if (!watchdogRunning) break;
            try {
                watchdogTick();
            } catch (Exception e) {
                Log.w(TAG, "watchdogTick error", e);
            }
        }
    }

    /** 空闲检测主逻辑 (后台线程) */
    private void watchdogTick() {
        if (!server.isRunning()) {
            return;
        }
        // 每轮刷新常驻通知: 密码/局域网开关/Wi-Fi IP 变更后自动同步,
        // 也保证 Web UI 设置面板里改的密码不会在通知栏残留旧值
        refreshNotification();
        int pid = server.pid();
        if (pid != lastPid) {
            lastPid = pid;
            lastTicks = -1;
        }
        long ticks = server.totalCpuTicks();
        long delta = lastTicks < 0 ? 0 : Math.max(0, ticks - lastTicks);
        lastTicks = ticks;

        boolean interactive = pm.isInteractive();
        boolean clientActive = server.clientActiveWithinMs(CLIENT_ACTIVE_MS);
        boolean busy = delta >= BUSY_TICKS;
        // 近期收到过会话事件 = 有任务在动。2.x 下 status() 的 pending 未必可靠,
        // 这条兜底保证"模型思考/流式生成"的静默 CPU 低阶段也不会被放锁冻死。
        boolean recentActivity = lastActivityMs > 0
                && android.os.SystemClock.elapsedRealtime() - lastActivityMs < ACTIVITY_HOLD_MS;
        // SSE 里 started 未结束的执行: 不管它在哪个会话, 都按"有任务在跑"处理
        boolean executing = isExecuting();

        if (interactive && MainActivity.foreground) {
            // 用户正在看: 不需要空闲判断。
            // 跳过 status() 的全量消息拉取 (大会话每次 ~1MB JSON), 省流量省电。
            // 通知边沿检测在 10s 快看护 (notifyTick) 里做, 这里不管
            idleMinutes = 0;
            busyMinutes = 0;
            releaseWakeLock();
            return;
        }

        ServerManager.Status st = server.status();
        // 后台任务被冻住的定位手段: 每 60s 记一行心跳, 带唤醒锁状态。
        // 日志断档 = 进程被系统冻住 (锁还持着也断 = ROM 强冻, 不是代码放锁)
        notifDebug("hb lock=" + (wakeLock != null && wakeLock.isHeld() ? 1 : 0)
                + " screen=" + (interactive ? 1 : 0) + " pending=" + st.pending
                + " replying=" + st.replying + " approval=" + hasPendingApproval
                + " recent=" + recentActivity + " exec=" + executing
                + " idle=" + idleMinutes);

        if (interactive) {
            // 亮屏 (不在本 App 前台): 屏幕本身保证 CPU 活跃。
            // 但有任务在跑时仍持锁: 用户随时息屏, 放锁后再抢回来可能赶不上,
            // 且部分 ROM 把"持锁"当活跃信号, 减少后台被冻的概率
            busyMinutes = 0;
            if (executing) {
                idleMinutes = 0;
                acquireWakeLock();
            } else {
                releaseWakeLock();
                // status 拉取失败 (sessionUpdated<0, server 忙/挂) 不算空闲, 别把干活的 server 停掉
                idleMinutes = idleAfterVisibleTick(busy, st.pending, hasPendingApproval,
                        st.sessionUpdated < 0, idleMinutes);
            }
        } else if (busy) {
            // 息屏且有任务在跑 (有无未完成消息由下面 hasPending 分支判, 它同样持锁)
            idleMinutes = 0;
            busyMinutes++;
            acquireWakeLock();
        } else {
            // 息屏且 CPU 不忙: 只要还有未完成消息或待批请求就继续保活。
            // 不能只看 replying: SSE 转发/模型等待阶段本地 CPU 极低测不到,
            // 且静默长任务的 replying 会过期; 放锁后 CPU 休眠 → 网络断 → 任务冻死。
            // 真孤儿 (server 重启留下的永久 pending) 由下面的 stalledMinutes 自愈收尾,
            // 不会像旧版那样永远占着唤醒锁。
            // 关键: 后台审批必须用 hasPendingApproval (全局多目录) 而非 st.pending (仅最新会话)，
            // 否则子项目/非最新会话的待批会被判 idle → 3min 后放锁 → Doze 节流通知线程 → 漏弹
            boolean hasPending = st.pending || hasPendingApproval || recentActivity || executing;
            if (hasPending) {
                if (st.replying || busy || hasPendingApproval || recentActivity || executing) {
                    stalledMinutes = 0;
                } else {
                    stalledMinutes++;
                    // 连续 15 分钟既无进展也无 CPU: 基本可断定是断流孤儿,
                    // 调 abort 把消息落定 (之后正常进入空闲流程), 不杀整个 server
                    // 待批不算孤儿，避免误 abort 正在等用户点的请求
                    if (!hasPendingApproval && stalledMinutes >= ORPHAN_ABORT_MINUTES && !st.sessionId.isEmpty()) {
                        Log.i(TAG, "orphan reply (no progress " + stalledMinutes
                                + " min), aborting session " + st.sessionId);
                        server.abortSession(st.sessionId);
                        stalledMinutes = 0;
                    }
                }
                idleMinutes = 0;
                acquireWakeLock();
            } else {
                stalledMinutes = 0;
                idleMinutes++;
                busyMinutes = 0;
                if (idleMinutes >= RELEASE_MINUTES) releaseWakeLock();
            }
        }

        // 还有未完成消息或待批时绝不参与失控强停: 息屏跑大型构建可能远超 FORCE_STOP_MINUTES。
        // 高 CPU + 无未完成消息 + 无待批 + 息屏 + 无客户端活动才是真的失控空转
        if (busyMinutes >= FORCE_STOP_MINUTES && !clientActive && !st.pending && !hasPendingApproval
                && !recentActivity && !executing) {
            // 息屏 + 无客户端活动 + 非任务高 CPU → 失控进程, 强制停止防烧电
            Log.i(TAG, "runaway busy, forcing stop (busyMinutes=" + busyMinutes +
                    ", cpuDelta=" + delta + ")");
            main.post(this::stopAll);
        } else if (stopMinutes() > 0 && idleMinutes >= stopMinutes()) {
            Log.i(TAG, "idle, stopping server (idleMinutes=" + idleMinutes + ")");
            main.post(this::stopAll);
        }
    }

    private void acquireWakeLock() {
        if (wakeLock != null && !wakeLock.isHeld()) {
            wakeLock.acquire();
            Log.i(TAG, "wake lock acquired (background active)");
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
            Log.i(TAG, "wake lock released (idle/screen on)");
        }
    }

    private void stopAll() {
        stopWatchdog();
        stopDeviceBridge();
        server.stop();
        releaseWakeLock();
        stopForeground(true);
        stopSelf();
        Log.i(TAG, "server stopped");
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "onDestroy");
        if (current == this) current = null;
        stopWatchdog();
        stopDeviceBridge();
        releaseWakeLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stop = new Intent(this, ServerService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent lan = new Intent(this, ServerService.class).setAction(ACTION_LAN_TOGGLE);
        PendingIntent lanPi = PendingIntent.getService(this, 2, lan,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        boolean lanOn = server.isLanEnabled();
        String lanInfo = "";
        if (lanOn) {
            String url = server.lanUrl();
            lanInfo = url.isEmpty()
                    ? "\n局域网已开启 (未获取到 Wi-Fi IP)"
                    : "\n局域网: " + url + " （密码在应用内查看）";
        }

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("OpenCode 正在运行")
                .setContentText("后台运行中 · " + (lanOn ? "局域网可访问" : "仅本机"))
                .setContentIntent(contentPi)
                .setOngoing(true)
                .setShowWhen(false)
                .setStyle(new Notification.BigTextStyle().bigText(
                        "内置 Linux 环境后台运行中 · 空闲自动停止" + lanInfo))
                .addAction(0, lanOn ? "关闭局域网" : "开启局域网", lanPi)
                .addAction(0, "停止", stopPi);
        return b.build();
    }

    /** 局域网开关切换后刷新常驻通知 (只在内容变化时重发, 见 refreshNotification) */
    private void refreshNotification() {
        try {
            // 只在实际内容变化时才重发: 看护线程每 60s 调一次, 若每次都 nm.notify()
            // 重发, MIUI 会在用户把"OpenCode 服务"渠道调成高优先级+声音后, 每次重发都
            // 重新响铃 (实测一直有声音)。内容没变就跳过, 彻底消除周期性响铃
            String key = notifContentKey();
            if (key.equals(lastNotifKey)) return;
            lastNotifKey = key;
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification());
        } catch (Exception e) {
            Log.w(TAG, "refresh notification failed", e);
        }
    }

    private String notifContentKey() {
        boolean lanOn = server.isLanEnabled();
        String ip = lanOn ? server.lanUrl() : "";
        return lanOn + "|" + ip;
    }

    private String lastNotifKey = "";

    /** 回复结束提醒 (息屏/App 在后台时才发), 带会话标题和结果摘要, 点按打开 App 查看 */
    private void notifyReplyFinished(ServerManager.Status st) {
        try {
            if (MainActivity.foreground) return; // 页面里看得到结果, 后台才需要提醒
            if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Log.i(TAG, "no notification permission, skip finish notice");
                return;
            }
            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            String title = st.sessionTitle.isEmpty() ? "OpenCode"
                    : st.sessionTitle;
            String text = st.lastText.isEmpty() ? "点按打开查看结果" : st.lastText;
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, TASK_CHANNEL_ID)
                    : new Notification.Builder(this);
            b.setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle((st.error ? "任务失败 · " : "回复完成 · ") + title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    // MIUI 部分版本要求通知带 ticker 才显示顶部横幅 (微信式滚动)
                    .setTicker(text)
                    .setPriority(Notification.PRIORITY_HIGH);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            Notification done = b.build();
            done.flags |= Notification.FLAG_ONLY_ALERT_ONCE;
            nm.notify(NOTIF_ID_TASK, done);
            Log.i(TAG, "finish notice posted (error=" + st.error + ", session=" + st.sessionTitle + ")");
        } catch (Exception e) {
            Log.w(TAG, "notify failed", e);
        }
    }

    /** 通知栏"批准/拒绝"按钮点击: 直接回复权限请求, 不用进 App */
    private void handlePermissionReply(Intent intent) {
        final String id = intent.getStringExtra("perm_id");
        final String reply = intent.getStringExtra("perm_reply");
        final String dir = intent.getStringExtra("perm_dir");
        final String sess = intent.getStringExtra("perm_session");
        if (id == null || reply == null) return;
        final String label = ServerManager.permReplyLabel(reply);
        new Thread(() -> {
            int code;
            try {
                code = server.replyPermissionDetailed(id, reply, dir, sess);
            } catch (Exception e) {
                Log.w(TAG, "perm reply threw: " + e);
                code = ServerManager.REPLY_UNKNOWN;
            }
            // server 挂死时回包必然超时, 此时说"可能已处理"是误导:
            // 区分"服务无响应 (稍后重试, 横幅保留)"、"请求已失效 (server 重启导致,
            // 点了也白点, 必须撤横幅否则僵尸常驻)"和"未知失败 (保留横幅可重试)"
            boolean down = false;
            try {
                down = !server.isHealthy();
            } catch (Exception ignored) {}
            final ServerManager.PermReplyAction action =
                    ServerManager.permReplyAction(code, !down);
            final String toast;
            final boolean dismiss;
            switch (action) {
                case DISMISS_DONE:
                    toast = label + "该操作";
                    dismiss = true;
                    break;
                case DISMISS_GONE:
                    toast = "该审批已失效 (服务重启导致), 请重发消息继续";
                    dismiss = true;
                    break;
                case KEEP_RETRY_DOWN:
                    toast = "服务无响应, 稍后重试";
                    dismiss = false;
                    break;
                default:
                    toast = "操作失败 (可能已处理)";
                    dismiss = false;
                    break;
            }
            // 成功/失效立即撤掉本条横幅 (不等 10s 轮询的 clear, 否则"已处理还挂着");
            // 未知失败保留横幅 (key 未动, 下轮不会重弹打扰, 用户仍可重试)
            if (dismiss) {
                try {
                    NotificationManager nm2 =
                            (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                    nm2.cancel(permissionNotifId(id));
                } catch (Exception ignored) {}
                retractApproval(id);
            } else {
                replayOne(id);
            }
            // Toast 必须在主线程 (后台线程调用在部分 ROM 会抛异常)
            main.post(() -> android.widget.Toast.makeText(this, toast,
                    android.widget.Toast.LENGTH_SHORT).show());
            Log.i(TAG, "perm reply via notif: " + id + " " + reply
                    + (dir != null ? " dir=" + dir : "") + " code=" + code
                    + " action=" + action);
        }, "opencode-perm-reply").start();
    }

    /** 发"需要批准"通知。每条待批准请求用独立通知 id，多个会话可以同时各批各的。 */
    private void postPermissionNotification(String reqId, String title, String text, String directory, String sessionId) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (directory != null && !directory.isEmpty()) open.putExtra("opencode_directory", directory);
        if (sessionId != null && !sessionId.isEmpty()) open.putExtra("opencode_session", sessionId);
        if (reqId != null && !reqId.isEmpty()) open.putExtra("opencode_perm_id", reqId);
        PendingIntent pi = PendingIntent.getActivity(this, 3, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, PERMISSION_CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("需要批准 · " + title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setTicker(text)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setPriority(Notification.PRIORITY_HIGH)
                .setLights(0xFFFF0000, 500, 2000);
        // 不和前台服务的常驻通知自动成组。成组后组摘要没有 ticker，横幅不会弹出来
        alertApart(b, "oc-approval-" + reqId);
        if (!reqId.isEmpty()) {
            // 原生按钮: 系统默认样式, 展开通知可见。
            // requestCode 按请求 id 派生: 多条待批准通知并存时, 固定 requestCode 会让
            // FLAG_UPDATE_CURRENT 以最后一次创建的 extra 为准 → 点任意一条都回复最后一个
            // 请求。派生后每条通知的按钮绑定各自的 perm_id, 各批各的。
            // directory 一并传入 PendingIntent，供回复时带上正确目录 (per-directory 实例)
            b.addAction(0, "批准", permReplyPi(reqId, "once", directory, sessionId))
             .addAction(0, "拒绝", permReplyPi(reqId, "reject", directory, sessionId));
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        // 同一请求重复 post 只静默更新, 不再响铃/震动/弹横幅:
        // 去重 key 在极端路径 (看护重启等) 被重置时, 兜底不打扰用户。
        // 先撤掉旧的: 已经被静音分组收进去的同一条，直接更新不会再弹横幅
        int notifId = permissionNotifId(reqId);
        nm.cancel(notifId);
        Notification n = b.build();
        n.flags |= Notification.FLAG_ONLY_ALERT_ONCE;
        // 部分系统把顶部横幅做成单独开关，默认关掉。显式要求这条可以悬浮
        n.extras.putBoolean("miui.enableFloat", true);
        nm.notify(notifId, n);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = nm.getNotificationChannel(PERMISSION_CHANNEL_ID);
            notifDebug("perm post req=" + reqId + " fg=" + MainActivity.foreground
                    + " notifyEnabled=" + nm.areNotificationsEnabled()
                    + " importance=" + (ch == null ? -1 : ch.getImportance())
                    + " sound=" + (ch != null && ch.getSound() != null)
                    + " dnd=" + nm.getCurrentInterruptionFilter());
        }
    }

    /** 诊断: 写 /sdcard/opencode/notif-debug.log (工具容器里能直接读), 查后台为何不弹横幅。
     *  shortcut: 临时诊断, 定位后删掉 */
    private void notifDebug(String msg) {
        try {
            java.io.FileWriter w = new java.io.FileWriter(new java.io.File(
                    android.os.Environment.getExternalStorageDirectory(), "opencode/notif-debug.log"), true);
            w.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(new java.util.Date()) + " " + msg + "\n");
            w.close();
        } catch (Exception ignored) {
        }
    }

    /** 请求 id → 通知栏 id: 基准 + 哈希, 保证同一请求稳定占位, 不同请求互不覆盖 */
    private static int permissionNotifId(String reqId) {
        return reqId == null || reqId.isEmpty()
                ? NOTIF_ID_PERMISSION
                : NOTIF_ID_PERMISSION + (reqId.hashCode() & 0x3ff);
    }

    /** 通知按钮的 requestCode。递增分配，避免不同请求的按钮互相覆盖。 */
    private static final java.util.concurrent.atomic.AtomicInteger permPiSeq =
            new java.util.concurrent.atomic.AtomicInteger(100000);

    /** 通知按钮转到本服务直接回复。requestCode 全局递增，避免不同请求的按钮串号。 */
    private PendingIntent permReplyPi(String requestId, String reply, String directory, String sessionId) {
        Intent i = new Intent(this, ServerService.class)
                .setAction(ACTION_PERM_REPLY)
                .putExtra("perm_id", requestId)
                .putExtra("perm_reply", reply);
        if (directory != null && !directory.isEmpty()) i.putExtra("perm_dir", directory);
        if (sessionId != null && !sessionId.isEmpty()) i.putExtra("perm_session", sessionId);
        int code = permPiSeq.getAndIncrement();
        return PendingIntent.getService(this, code, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** 发"需要批准"横幅通知 (SSE permission.asked 事件 / 10s 轮询 GET /permission 共用入口)。
     *  SSE 路径零 HTTP, server 即将挂死也能发出去 (轮询模式赶不上的根本原因就是挂死快过轮询);
     *  轮询路径为 /permission 返回的完整请求对象, 结构一致。
     *  去重在调用方按请求 id 逐条做 (permissionNotifiedKey), 这里只负责弹横幅 */
    private void notifyPermissionFromEvent(org.json.JSONObject req) {
        try {
            ServerManager.PermissionNotice n = ServerManager.permissionNotice(req, lastSessionTitle);
            String dir = req.optString("__directory", "");
            if (dir.isEmpty()) dir = req.optString("directory", "");
            String sess = req.optString("sessionID", "");
            if (sess.isEmpty()) sess = req.optString("sessionId", "");
            if (sess.isEmpty()) sess = req.optString("session_id", "");
            // 页内横幅先记上: 页面(可能停在别的会话/别的页面)没画审批卡时靠它兜底,
            // 页面自己画了卡则由 MainActivity 的延迟检查跳过, 不叠两套
            publishApproval(n.id, n.title, n.text, dir, sess);
            if (MainActivity.foreground) {
                // 前台不发系统通知: 页面里能看到; 也不写 permissionNotifiedKey,
                // 切后台时 onAppBackground 会补发
                notifDebug("perm fg-skip req=" + n.id);
                return;
            }
            permissionNotifiedKey += n.id + ",";
            if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                notifDebug("perm skipped req=" + n.id + " 没有通知权限");
                return;
            }
            postPermissionNotification(n.id, n.title, n.text, dir.isEmpty() ? null : dir, sess.isEmpty() ? null : sess);
            Log.i(TAG, "permission notice posted (detail=" + n.text + ", req=" + n.id
                    + (dir.isEmpty() ? "" : " dir=" + dir) + (sess.isEmpty() ? "" : " sess=" + sess) + ")");
        } catch (Exception e) {
            Log.w(TAG, "permission notify failed", e);
        }
    }

    /** 该审批是否仍待处理 (页内横幅延迟显示前复查, 避免已答完的卡又冒出来) */
    static boolean isApprovalOpen(String id) {
        if (id == null) return false;
        synchronized (openApprovals) {
            return openApprovals.containsKey(id);
        }
    }

    /** 页面在前台时系统不弹顶部横幅，把同一条审批画在页面顶部。 */
    private static void publishApproval(String id, String title, String text, String dir, String session) {
        if (id == null || id.isEmpty()) return;
        String t = title == null ? "" : title;
        String body = text == null ? "" : text;
        String d = dir == null ? "" : dir;
        String s = session == null ? "" : session;
        synchronized (openApprovals) {
            openApprovals.put(id, new String[]{t, body, d, s});
        }
        MainActivity.ApprovalBanner banner = MainActivity.approvalBanner;
        if (banner != null) banner.show(id, t, body, d, s);
    }

    static void retractApproval(String id) {
        if (id == null) return;
        synchronized (openApprovals) { openApprovals.remove(id); }
        MainActivity.ApprovalBanner banner = MainActivity.approvalBanner;
        if (banner != null) banner.dismiss(id);
    }

    /** 未处理审批的快照 {id, 标题, 正文, 目录, 会话}，供页面切到对应会话后撤横幅 */
    static String[][] openApprovalRows() {
        synchronized (openApprovals) {
            String[][] rows = new String[openApprovals.size()][];
            int i = 0;
            for (java.util.Map.Entry<String, String[]> e : openApprovals.entrySet()) {
                String[] v = e.getValue();
                rows[i++] = new String[]{e.getKey(), v[0], v[1], v[2], v[3]};
            }
            return rows;
        }
    }

    private static void retractAllApprovals() {
        synchronized (openApprovals) { openApprovals.clear(); }
        MainActivity.ApprovalBanner banner = MainActivity.approvalBanner;
        if (banner != null) banner.dismissAll();
    }

    /** 回到页面时把还没处理的审批再画出来。调用方在主线程。 */
    public static void replayApprovals() {
        MainActivity.ApprovalBanner banner = MainActivity.approvalBanner;
        if (banner == null) return;
        for (String[] r : openApprovalRows()) banner.show(r[0], r[1], r[2], r[3], r[4]);
    }

    private static void replayOne(String id) {
        MainActivity.ApprovalBanner banner = MainActivity.approvalBanner;
        if (banner == null || id == null) return;
        String[] v;
        synchronized (openApprovals) { v = openApprovals.get(id); }
        if (v != null) banner.show(id, v[0], v[1], v[2], v[3]);
    }

    /** 回到前台: 撤掉系统通知, 但保留 openApprovals — 页面若停在别的会话,
     *  由 replayApprovals 继续用页内横幅兜底 */
    private void clearPermissionNotifications() {
        if (permissionNotifiedKey.isEmpty()) return;
        permissionNotifiedKey = "";
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            for (int i = 0; i < 1024; i++) nm.cancel(NOTIF_ID_PERMISSION + i);
        } catch (Exception ignored) {
        }
    }

    /** 待批准请求已处理/用户回到 App: 撤掉提醒 (未点开过的还会留在通知栏, 正好当常驻提示) */
    private void clearPermissionReminder() {
        retractAllApprovals();
        clearPermissionNotifications();
    }

    /** 列表里所有请求 id */
    static java.util.Set<String> requestIds(org.json.JSONArray arr) {
        java.util.Set<String> ids = new java.util.HashSet<>();
        if (arr == null) return ids;
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject obj = arr.optJSONObject(i);
            if (obj != null) ids.add(obj.optString("id", ""));
        }
        return ids;
    }

    /** notified ("a,b,") 里只留仍在 alive 中的 id, 返回同样格式的串 */
    static String pruneNotified(String notified, java.util.Set<String> alive) {
        StringBuilder keep = new StringBuilder();
        if (notified == null || notified.isEmpty()) return "";
        for (String id : notified.split(",")) {
            if (!id.isEmpty() && alive.contains(id)) keep.append(id).append(',');
        }
        return keep.toString();
    }

    /** 已答复的请求即使还有别的新请求在排队, 也要撤掉自己的横幅和通知。
     *  旧逻辑只在列表全空时整体清: "批完 A 页面马上弹 B" 会让 A 的通知一直挂着,
     *  文案还是 A 的命令, 看着像多冒出一个审批。 */
    private void prunePermissionReminders(java.util.Set<String> alive) {
        // 前台不发系统通知, permissionNotifiedKey 为空; 但页内横幅的 openApprovals 仍要按
        // 待批列表对账, 否则回到前台 replayApprovals 会把已答完的卡又画出来
        java.util.List<String> known = new java.util.ArrayList<>();
        if (!permissionNotifiedKey.isEmpty()) {
            for (String id : permissionNotifiedKey.split(",")) {
                if (!id.isEmpty()) known.add(id);
            }
        }
        synchronized (openApprovals) { known.addAll(openApprovals.keySet()); }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        for (String id : known) {
            if (alive.contains(id)) continue;
            nm.cancel(permissionNotifId(id));
            retractApproval(id);
        }
        permissionNotifiedKey = pruneNotified(permissionNotifiedKey, alive);
    }

    /** 提问同上: 答完一个还有下一个时, 旧的提问通知不能留 */
    private void pruneQuestionReminders(java.util.Set<String> alive) {
        if (questionNotifiedKey.isEmpty()) return;
        String keep = pruneNotified(questionNotifiedKey, alive);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        for (String id : questionNotifiedKey.split(",")) {
            if (id.isEmpty() || keep.contains(id + ",")) continue;
            nm.cancel(questionNotifId(id));
        }
        questionNotifiedKey = keep;
    }

    /** 发"AI 提问等你选"通知。2.0 的事件是 form.created，列表是 GET /api/form。
     *  提问是多选项，通知里答不了，点开进对应会话再选。 */
    private void notifyQuestionNeeded(org.json.JSONObject req) {
        try {
            if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return;
            }
            ServerManager.PermissionNotice n = ServerManager.questionNotice(req, lastSessionTitle);
            if (MainActivity.foreground) {
                // 前台页面的表单卡本身就是答题入口, 不再叠加系统通知
                return;
            }
            questionNotifiedKey += n.id + ",";
            String dir = req.optString("__directory", "");
            if (dir.isEmpty()) dir = req.optString("directory", "");
            String sess = req.optString("sessionID", "");
            if (sess.isEmpty()) sess = req.optString("sessionId", "");
            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (!dir.isEmpty()) open.putExtra("opencode_directory", dir);
            if (!sess.isEmpty()) open.putExtra("opencode_session", sess);
            if (!n.id.isEmpty()) open.putExtra("opencode_perm_id", n.id);
            PendingIntent pi = PendingIntent.getActivity(this,
                    7 + (n.id.isEmpty() ? 0 : (n.id.hashCode() & 0x3ff)), open,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, PERMISSION_CHANNEL_ID)
                    : new Notification.Builder(this);
            b.setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle("等你选择 · " + n.title)
                    .setContentText(n.text)
                    .setStyle(new Notification.BigTextStyle().bigText(n.text + "\n点开进 App 选择"))
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setTicker(n.text)
                    .setCategory(Notification.CATEGORY_REMINDER)
                    .setPriority(Notification.PRIORITY_HIGH)
                    .setLights(0xFFFF0000, 500, 2000);
            alertApart(b, "oc-question-" + n.id);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            int notifId = questionNotifId(n.id);
            nm.cancel(notifId);
            Notification n2 = b.build();
            n2.flags |= Notification.FLAG_ONLY_ALERT_ONCE;
            n2.extras.putBoolean("miui.enableFloat", true);
            nm.notify(notifId, n2);
            Log.i(TAG, "question notice posted (detail=" + n.text + ", req=" + n.id
                    + (dir.isEmpty() ? "" : " dir=" + dir) + ")");
        } catch (Exception e) {
            Log.w(TAG, "question notify failed", e);
        }
    }

    /** 请求 id → 提问通知栏 id (与审批 1003+hash 错开) */
    private static int questionNotifId(String reqId) {
        return reqId == null || reqId.isEmpty()
                ? NOTIF_ID_QUESTION
                : NOTIF_ID_QUESTION + (reqId.hashCode() & 0x3ff);
    }

    /** 待回答问题已处理: 撤掉提醒 */
    private void clearQuestionReminder() {
        if (questionNotifiedKey.isEmpty()) return;
        questionNotifiedKey = "";
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            for (int i = 0; i < 1024; i++) nm.cancel(NOTIF_ID_QUESTION + i);
        } catch (Exception ignored) {
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "OpenCode 服务",
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(ch);
        // 清理换 ID 前遗留的老渠道 (opencode_task, DEFAULT 级): 不删的话设置里会出现
        // 两个同名"任务提醒", 且老渠道的横幅/声音行为无法升级, 留着只会误导
        nm.deleteNotificationChannel("opencode_task");
        nm.deleteNotificationChannel("opencode_task2");
        // 旧渠道没有声音，系统把它和前台通知收成一组后不再弹横幅。换新 id 才能带上声音
        nm.deleteNotificationChannel("opencode_permission");
        nm.deleteNotificationChannel("opencode_permission2");
        // 完成提醒: HIGH = 亮屏时顶部横幅 (微信式) + 声音震动, 不再只在状态栏留一条
        makeAlertChannel(nm, TASK_CHANNEL_ID, "任务提醒",
                "AI 回复完成/失败时提醒", new long[]{0, 300, 200, 300});
        // 待批准提醒: 高优先级渠道, 亮屏弹顶部横幅 (微信/短信式) + 声音震动
        makeAlertChannel(nm, PERMISSION_CHANNEL_ID, "需要批准",
                "AI 等待你批准工具调用时提醒 (顶部横幅+声音震动)",
                new long[]{0, 500, 300, 500, 300, 500});
    }

    /** 新建高优先级提醒渠道 (带声音震动)。注意必须用从未用过的 ID:
     *  同名渠道删除重建在进程内不生效 (MIUI 实测 mOriginalImp 不变), 无法升级重要性 */
    private void makeAlertChannel(NotificationManager nm, String id, String name,
            String desc, long[] vibrate) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel ch = new NotificationChannel(id, name, NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription(desc);
        ch.enableVibration(true);
        ch.setVibrationPattern(vibrate);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        ch.setSound(android.provider.Settings.System.DEFAULT_NOTIFICATION_URI,
                new android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
        nm.createNotificationChannel(ch);
    }

    /** 单独成组，避免被前台服务的常驻通知吸进自动分组后横幅消失 */
    private static void alertApart(Notification.Builder b, String group) {
        b.setGroup(group);
        if (Build.VERSION.SDK_INT >= 26) {
            b.setGroupAlertBehavior(Notification.GROUP_ALERT_ALL);
        }
    }
}