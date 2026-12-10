package com.opencode.android;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

/**
 * 内嵌 opencode server 管理器 (proot 容器模式)。
 *
 * 原理: 在 Android 上跑一个完整的 Alpine Linux (arm64) 容器:
 *   - proot (termux 编译, bionic 链接) 以系统调用拦截方式伪 chroot,
 *     放在 nativeLibraryDir (libproot.so), 极端 ROM 也允许执行;
 *   - Alpine rootfs 打包在 APK assets/opencode/rootfs.tar (纯 tar, 首次启动解压到
 *     files/opencode/rootfs (容器内二进制由 proot 的 loader 直接 mmap 加载, 只需读权限);
 *   - 启动命令:
 *       libproot.so -0 -r <rootfs> -b <projects>:/workspace -b <home>:/root \
 *                   -b <resolv.conf>:/etc/resolv.conf -b /dev -b /proc -b /sys \
 *                   -w /workspace --kill-on-exit /bin/sh -c \
 *                   "opencode serve --port 18888 --hostname 127.0.0.1"
 *   - 用户在 Web UI 终端里可 apk add nodejs python3 git gcc 等任意工具。
 * APP 退出时进程继续由前台服务 (ServerService) 保持运行; 用户从通知栏点"停止"
 * 或调用 stop() 才会杀掉 proot 进程 (--kill-on-exit 会带走全部子进程)。
 */
public class ServerManager {

    private static final String TAG = "OpenCodeServer";
    // 端口由构建注入 (BuildConfig.SERVER_PORT, 默认 18888; 并存包用 -Pport=xxxx 换端口)
    private static final int PORT = BuildConfig.SERVER_PORT;
    /** 未完成回复的"新鲜度"窗口: 超过此时长毫无进展的未完成消息视为疑似中断残留, 不再算回复中。
     *  取 20 分钟: 长时间静默的工具调用 (大文件下载/长测试) part 时间戳可以很久不更新,
     *  窗口太小会把活任务误判成孤儿 → 看护线程放锁 → CPU 休眠 → 任务被冻死 */
    private static final long REPLY_FRESH_MS = 20 * 60_000L;
    private static final String ASSET_VERSION = "opencode/version.txt";
    /** 基础系统 (minirootfs + git + libs + 证书), 26MB, xz 后 7.5MB */
    private static final String ASSET_BASE = "opencode/base.tar.xz";
    /** opencode 独立二进制, 241MB, xz 后 84MB, 升级时可原位覆盖保留用户安装的工具 */
    private static final String ASSET_BIN = "opencode/opencode-bin.xz";
    /** rootfs 内二进制路径 (相对 rootfs 根) */
    private static final String BIN_REL_PATH = "usr/local/bin/opencode";
    /** rootfs 内两个版本标记文件名 */
    private static final String MARKER_BASE = ".opencode-base-version";
    private static final String MARKER_BIN = ".opencode-bin-version";
    /** 旧版整包指纹标记 (rootfs.tar 方案), 迁移到新方案时触发一次全量重装 */
    private static final String MARKER_LEGACY = ".opencode-version";
    /** prefs 里记录的"我们自动管理的默认模型", autoFixModel 只替换它 (用户手动选的模型不碰) */
    private static final String PREF_AUTO_MODEL = "auto_model";
    private static final String[] ASSET_PROOT_LIBS = {
            "opencode/proot/libtalloc.so.2",
            "opencode/proot/libandroid-shmem.so",
    };

    private static volatile ServerManager instance;

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicBoolean starting = new AtomicBoolean(false);

    private volatile Process process;
    private volatile boolean stopRequested = false;
    private File logFile;

    // 客户端(Web UI)最近活动时间戳: 供 ServerService 空闲看护判断"用户是否在用"
    private volatile long lastActivityElapsed = 0;
    private volatile long lastWriteWall = 0;

    public static synchronized ServerManager get(Context ctx) {
        if (instance == null) {
            instance = new ServerManager(ctx.getApplicationContext());
        }
        return instance;
    }

    private ServerManager(Context ctx) {
        this.ctx = ctx;
    }

    /** 只支持 arm64 (覆盖绝大多数现代手机/平板) */
    public boolean isSupported() {
        if (Build.SUPPORTED_ABIS == null || Build.SUPPORTED_ABIS.length == 0) return false;
        String abi = Build.SUPPORTED_ABIS[0];
        return abi.equals("arm64-v8a") || abi.equals("aarch64");
    }

    /** APK 内是否包含内置运行环境 (nativeLibraryDir 有 proot) */
    public boolean hasEmbeddedBinary() {
        return prootFile().exists();
    }

    public boolean isRunning() {
        Process p = process;
        return p != null && p.isAlive();
    }

    public boolean isStarting() {
        return starting.get();
    }

    /** 记录一次客户端活动 (打开/操作/页面加载), 供空闲看护用; 写入 prefs 做了节流 */
    public void noteClientActivity() {
        lastActivityElapsed = SystemClock.elapsedRealtime();
        long wall = System.currentTimeMillis();
        if (wall - lastWriteWall < 60_000) return;
        lastWriteWall = wall;
        prefs().edit().putLong("last_activity_wall", wall).apply();
    }

    /** 距上次客户端活动是否在窗口 ms 内 (内存时间戳, 进程被杀后失效) */
    public boolean clientActiveWithinMs(long ms) {
        return lastActivityElapsed != 0
                && SystemClock.elapsedRealtime() - lastActivityElapsed < ms;
    }

    /** 距上次客户端活动是否在窗口 ms 内 (持久化时间戳, 跨进程重启可用) */
    public boolean recentlyUsed(long windowMs) {
        long last = prefs().getLong("last_activity_wall", 0);
        return last != 0 && System.currentTimeMillis() - last < windowMs;
    }

    private android.content.SharedPreferences prefs() {
        return ctx.getSharedPreferences("opencode_prefs", Context.MODE_PRIVATE);
    }

    /** proot 进程 pid, 未运行返回 0 */
    public int pid() {
        Process p = process;
        return p != null ? pidOf(p) : 0;
    }

    /**
     * server 侧状态快照。
     */
    public static final class Status {
        /** 最新会话的更新时间戳 (ms 墙上时间); server 不可用为 -1 */
        public final long sessionUpdated;
        /** 是否有进行中的回复 (思考/生成中) = pending 且最近仍有进展 */
        public final boolean replying;
        /** 是否存在未完成消息 (无 completed 且无 error), 不论新鲜度。
         *  后台被冻结/中断的回复进展时间戳会变旧 (replying=false) 但仍是 pending,
         *  恢复前台的对齐逻辑必须看它, 否则页面会永远卡在"思考中" */
        public final boolean pending;
        /** 最新一条消息是否以错误收场 (供完成通知区分成功/失败) */
        public final boolean error;
        /** 最新会话 id, 用于 abort 孤儿回复; 空串表示未知 */
        public final String sessionId;
        /** 最新会话标题 (完成通知展示用); 无为空串 */
        public final String sessionTitle;
        /** 最新回复的文本摘要 (最后一条 text part, 折叠空白后截 100 字, 通知展示用) */
        public final String lastText;
        /** 是否有待用户批准的工具调用 (state.status == "pending" = 权限未批, agent 被卡住)。
         *  这是最该提醒用户的情形: 整个任务停摆, 只差用户点一下批准 */
        public final boolean waitingApproval;
        /** 待批准工具的摘要 (工具名+输入, 通知展示用); 无为空串 */
        public final String permissionText;
        /** 最后一条消息的 time.completed (ms 墙上时间); 无完成消息为 0。
         *
         *  为什么需要它: 实测 session.time.updated 在消息完成时**不会**推进 (真机实测
         *  落后完成时刻约 4 分钟), 所以「离开前台期间有没有新结果」不能只看
         *  sessionUpdated, 否则后台刚跑完的回复会被误判成"页面已是最新"而跳过对齐,
         *  表现就是回前台正文永远停在后台断掉的那一帧。completed 是真正推进的字段。 */
        public final long lastCompletedMs;

        Status(long sessionUpdated, String sessionId, String sessionTitle,
                boolean pending, boolean replying, boolean error, String lastText,
                boolean waitingApproval, String permissionText) {
            this(sessionUpdated, sessionId, sessionTitle, pending, replying, error,
                    lastText, waitingApproval, permissionText, 0L);
        }

        Status(long sessionUpdated, String sessionId, String sessionTitle,
                boolean pending, boolean replying, boolean error, String lastText,
                boolean waitingApproval, String permissionText, long lastCompletedMs) {
            this.sessionUpdated = sessionUpdated;
            this.sessionId = sessionId;
            this.sessionTitle = sessionTitle;
            this.pending = pending;
            this.replying = replying;
            this.error = error;
            this.lastText = lastText;
            this.waitingApproval = waitingApproval;
            this.permissionText = permissionText;
            this.lastCompletedMs = lastCompletedMs;
        }
    }

    // ---- status() 增量拉取缓存 ----
    // 大会话全量消息实测 ~1MB, 看护线程每 60s 拉一次太浪费。session.time.updated
    // 在回复完成/新消息落定时才会变 (实测推进中不变), 所以 updated+sessionId 都没变
    // 时直接复用上次结果; pending 期间隔若干轮强制全量一次兜底 (轮数 service 按亮熄屏动态调)。
    private final Object statusLock = new Object();
    private long cachedUpdated = Long.MIN_VALUE;
    private String cachedSid = null;
    /** 上次看到的最新会话所在目录。回前台只查这个目录和 /workspace, 不再扫全部子项目 */
    private String cachedDirectory = "";
    private Status cachedStatus;
    private int pendingTicks;
    /** pending 期间每隔几轮强制全量拉取一次 (防缓存与真实状态长期背离), 默认 5 轮 */
    private static final int PENDING_FULL_PULL_TICKS = 5;
    /** 实际生效间隔 (service 动态设置: 亮屏 5 / 息屏 30, 完成靠 updated 边沿捕获不丢) */
    private volatile int pendingFullPullTicks = PENDING_FULL_PULL_TICKS;

    /** service 按亮熄屏动态调整 pending 全量间隔 (前台 5 轮, 息屏 30 轮) */
    public void setPendingFullPullTicks(int n) {
        if (n > 0) pendingFullPullTicks = n;
    }

    /** 查询 server 侧状态, <b>必须在子线程调用</b> (主线程会抛 NetworkOnMainThreadException)。 */
    public Status status() {
        return status(false);
    }

    /**
     * @param forceFull true 跳过缓存强制全量拉取 (恢复前台对齐等要求最新值的场景)
     */
    public Status status(boolean forceFull) {
        try {
            return finishStatus(listSessionsAll(), forceFull);
        } catch (Exception e) {
            return new Status(-1, "", "", false, false, false, "", false, "");
        }
    }

    /** 回前台对齐用: 只查上次会话所在目录和 /workspace。
     *  还不知道目录时退回全量。通知看护仍用 status() 扫全部子项目。 */
    public Status statusFocused() {
        String dir;
        synchronized (statusLock) {
            dir = cachedDirectory;
        }
        if (dir == null || dir.isEmpty()) return status(true);
        try {
            return finishStatus(listSessionsIn(focusDirectories(dir)), true);
        } catch (Exception e) {
            return new Status(-1, "", "", false, false, false, "", false, "");
        }
    }

    /** 回前台要查的目录: 已知的会话目录, 再加上 /workspace。空目录只查 /workspace。 */
    static java.util.List<String> focusDirectories(String cached) {
        java.util.ArrayList<String> dirs = new java.util.ArrayList<>();
        if (cached != null && !cached.isEmpty() && !"/workspace".equals(cached)) {
            dirs.add(cached);
        }
        dirs.add("/workspace");
        return dirs;
    }

    private Status finishStatus(org.json.JSONArray sessions, boolean forceFull) throws Exception {
        long updated;
        String sid;
        String sidDirectory = "";
        int li = latestSessionIndex(sessions);
        updated = -1;
        sid = "";
        if (li >= 0) {
            org.json.JSONObject latest = sessions.optJSONObject(li);
            org.json.JSONObject t = latest.optJSONObject("time");
            updated = t != null ? t.optLong("updated", -1) : -1;
            sid = latest.optString("id", "");
            sidDirectory = latest.optString("directory", "");
        }
        // 缓存命中检查（仅加锁比对，不持锁做网络）
        synchronized (statusLock) {
            if (!forceFull && cachedStatus != null && updated == cachedUpdated
                    && sid.equals(cachedSid)
                    && (!cachedStatus.pending || ++pendingTicks < pendingFullPullTicks)) {
                return cachedStatus;
            }
        }
        org.json.JSONArray msgs;
        try {
            if (sid.isEmpty()) {
                msgs = new org.json.JSONArray();
            } else {
                msgs = new org.json.JSONArray(httpGet(messageUrl(serverUrl(), sid, sidDirectory)));
            }
        } catch (Exception e) {
            return new Status(-1, "", "", false, false, false, "", false, "");
        }
        Status s = parseStatus(sessions, msgs, System.currentTimeMillis());
        synchronized (statusLock) {
            pendingTicks = 0;
            cachedUpdated = updated;
            cachedSid = sid;
            if (sidDirectory != null && !sidDirectory.isEmpty()) cachedDirectory = sidDirectory;
            cachedStatus = s;
        }
        return s;
    }

    /** 最新会话尾部消息条数。parseStatus 只消费最后一条, 全量历史 (含截图 base64,
     *  动辄几十 MB) 会在 readText 里 OOM 闪退。server 的 limit=N 返回最新的 N 条
     *  (顺序与全量一致, 已实测), 取 5 条留余量, 体积从几十 MB 降到几百 KB。 */
    static final int MESSAGE_TAIL_LIMIT = 5;

    /** 最新会话尾部消息 URL (纯函数, 可单元测试)。2.x 路径带 /api; 目录走请求头,
     *  order=desc 保证拿到的是最新 N 条 (2.x 默认页序不保证)。 */
    static String messageUrl(String base, String sid, String directory)
            throws java.io.UnsupportedEncodingException {
        return base + "/api/session/" + sid + "/message?limit=" + MESSAGE_TAIL_LIMIT
                + "&order=desc";
    }

    /** 会话列表的条数上限: 只需要"最近在动的那条", 50 条足够, 别拉全库。 */
    static final int SESSION_LIST_LIMIT = 50;

    /** 所有目录的会话列表 (2.x 的 /api/session 是全局投影, 一次请求就够;
     *  1.x 的 /session 是按 directory 隔离的 — 那个版本已不再支持)。 */
    private org.json.JSONArray listSessionsAll() throws Exception {
        return parseSessionList(httpGet(serverUrl() + "/api/session?order=desc&limit="
                + SESSION_LIST_LIMIT));
    }

    /** 会话列表响应 → 数组 (2.x 是 {location, data:[...]})。
     *  把 location.directory 复制到 directory, 供按目录过滤和取消息用。 */
    static org.json.JSONArray parseSessionList(String body) throws org.json.JSONException {
        String trimmed = body == null ? "" : body.trim();
        org.json.JSONArray out = new org.json.JSONArray();
        if (!trimmed.startsWith("{")) {
            return new org.json.JSONArray(trimmed);
        }
        org.json.JSONArray data = new org.json.JSONObject(trimmed).optJSONArray("data");
        if (data == null) return out;
        for (int i = 0; i < data.length(); i++) {
            org.json.JSONObject obj = data.optJSONObject(i);
            if (obj == null) continue;
            String dir = locationDirectory(obj.opt("location"));
            if (!dir.isEmpty() && !obj.has("directory")) obj.put("directory", dir);
            out.put(obj);
        }
        return out;
    }

    /** 只保留指定目录的会话; 目录信息缺失的旧数据不丢 (无法判断, 宁可包括)。
     *  全局列表只拉一次, 过滤在内存里做。 */
    private org.json.JSONArray listSessionsIn(java.util.List<String> dirs) throws Exception {
        org.json.JSONArray all = listSessionsAll();
        if (dirs == null || dirs.isEmpty()) return all;
        org.json.JSONArray out = new org.json.JSONArray();
        for (int i = 0; i < all.length(); i++) {
            org.json.JSONObject obj = all.optJSONObject(i);
            if (obj == null) continue;
            String dir = obj.optString("directory", "");
            if (dir.isEmpty() || dirs.contains(dir)) out.put(obj);
        }
        return out;
    }

    /** 枚举需要轮询的容器内工作区目录。
     *  容器内 /workspace 映射自宿主 projectsDir() (通常是 /sdcard/opencode)，
     *  子项目对应一级子目录。返回包含 "/workspace" 本体及每个子目录的
     *  容器路径。按需一轮枚举约 5~10 个目录，对 10s 轮询开销可控。 */
    private java.util.List<String> workspaceDirectories() {
        java.util.List<String> dirs = new java.util.ArrayList<>();
        dirs.add("/workspace");
        File proj = projectsDir();
        File[] children = proj.listFiles();
        if (children != null) {
            for (File c : children) {
                if (!c.isDirectory()) continue;
                String name = c.getName();
                if (name.startsWith(".") || name.equals("README.md")) continue;
                dirs.add("/workspace/" + name);
                if (dirs.size() >= 30) break;
            }
        }
        // 公共目录也算工作区: 在 Download/Documents 里干活时, 通知看护和审批横幅
        // 同样要能看到对应会话, 否则那边完全没有提醒。
        dirs.addAll(publicProjectDirectories());
        return dirs;
    }

    /** sessions 里 time.updated 最大的下标, 空数组/全无效返回 -1 */
    private static int latestSessionIndex(org.json.JSONArray sessions) {
        int best = -1;
        long updated = -1;
        for (int i = 0; i < sessions.length(); i++) {
            org.json.JSONObject s = sessions.optJSONObject(i);
            if (s == null) continue;
            org.json.JSONObject t = s.optJSONObject("time");
            long up = t != null ? t.optLong("updated", -1) : -1;
            if (up > updated) {
                updated = up;
                best = i;
            }
        }
        return best;
    }

    /**
     * 纯解析逻辑 (不碰网络/Android API, 可单元测试)。
     * 回复中判定: 最新一条消息没有 time.completed、没有 error, 且最近仍有进展。
     * 两个坑都是实测踩出来的:
     * 1) 必须叠加"最近有进展": server 被杀/回复被打断会永久留下没有 completed 的孤儿消息
     *    (实测 191 条 assistant 里 3 条如此, 最老的 14 小时前), 只看 completed 会让看护线程
     *    永远认为"在回复", 唤醒锁再也放不掉, 比不优化还耗电。
     * 2) 进展时间不能用会话的 time.updated: 实测它基本等于上一条消息的 completed 时刻;
     *    真正的流式进展在 part 上 (text part 的 time.start/end, tool part 的 state.time.start/end)。
     */
    static Status parseStatus(org.json.JSONArray sessions, org.json.JSONArray msgs, long nowMs) {
        int li = latestSessionIndex(sessions);
        if (li < 0) return new Status(-1, "", "", false, false, false, "", false, "");
        org.json.JSONObject latest = sessions.optJSONObject(li);
        org.json.JSONObject st = latest.optJSONObject("time");
        long updated = st != null ? st.optLong("updated", -1) : -1;
        String sid = latest.optString("id", "");
        String title = latest.optString("title", "");
        if (sid.isEmpty()) return new Status(updated, "", title, false, false, false, "", false, "");
        org.json.JSONObject msg = latestMessage(msgs);
        org.json.JSONObject info = msg != null ? msg.optJSONObject("info") : null;
        // 2.x 消息是扁平的 {id, type, time, content}, 没有 info/parts 包装
        org.json.JSONObject meta = info != null ? info : msg;
        if (meta == null) return new Status(updated, sid, title, false, false, false, "", false, "");
        org.json.JSONArray parts = info != null ? msg.optJSONArray("parts") : msg.optJSONArray("content");
        org.json.JSONObject time = meta.optJSONObject("time");
        long completed = time != null ? time.optLong("completed", 0L) : 0L;
        String lastText = lastTextOf(parts);
        String type = meta.optString("type", "");
        // 2.x 一轮结束会追加一条 idle 消息; 非 assistant 的消息不代表正在生成
        if (info == null && !"assistant".equals(type)) {
            long done = "idle".equals(type) && time != null ? time.optLong("created", 0L) : 0L;
            boolean error = "idle".equals(type) && "failed".equals(meta.optString("outcome", ""));
            String text = "idle".equals(type) ? latestText(msgs) : "";
            return new Status(updated, sid, title, false, false, error, text, false, "", done);
        }
        if (time != null && time.has("completed"))
            return new Status(updated, sid, title, false, false, false,
                    lastText, false, "", completed);
        if (!meta.isNull("error"))
            return new Status(updated, sid, title, false, false, true,
                    lastText, false, "", completed);
        long progress = Math.max(time != null ? time.optLong("created", -1) : -1,
                time != null ? time.optLong("streamed", -1) : -1);
        progress = Math.max(progress, latestPartTs(parts));
        // 关键: 长命令 (构建/安装/测试/下载) 执行期间不会产生任何时间戳更新,
        // tool part 的 time.start 只在启动时写一次。只用"20 分钟内有进展"判断,
        // 超过 20 分钟的单条命令会被误判为不在回复 → 看护线程放锁 → 任务冻死
        // (实测就是"会话自己断开"的根源)。所以只要存在未结束的 tool part
        // (running/pending) 就必须视为回复中, 新鲜度仅兜底纯文本生成阶段。
        boolean fresh = progress > 0 && nowMs - progress < REPLY_FRESH_MS;
        boolean replying = hasRunningTool(parts) || fresh;
        // 待批准工具调用 (status==pending): agent 等用户批准, 需要醒目的息屏/横幅提醒
        return new Status(updated, sid, title, true, replying, false, lastText,
                hasPendingTool(parts), pendingToolSummary(parts));
    }

    /** 尾部消息里时间最新的一条 (1.x 用 info.time.created, 2.x 用顶层 time.created)。
     *  2.x 的 desc 顺序与 limit 截断都不影响这里。 */
    private static org.json.JSONObject latestMessage(org.json.JSONArray msgs) {
        org.json.JSONObject best = null;
        long bestTs = Long.MIN_VALUE;
        for (int i = 0; i < msgs.length(); i++) {
            org.json.JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            org.json.JSONObject info = m.optJSONObject("info");
            org.json.JSONObject t = (info != null ? info : m).optJSONObject("time");
            long ts = t != null ? t.optLong("created", Long.MIN_VALUE) : Long.MIN_VALUE;
            if (ts > bestTs) {
                bestTs = ts;
                best = m;
            }
        }
        return best;
    }

    /** 尾部最新一条 assistant 正文。2.x 一轮结束后最后一条是 idle 占位 (无正文),
     *  必须往前找到本轮 assistant, 否则回前台内容探针拿到空串, 白掉一整页对齐。
     *  只认 assistant, 不跨回到上一轮的旧正文。 */
    private static String latestText(org.json.JSONArray msgs) {
        String text = "";
        long bestTs = Long.MIN_VALUE;
        for (int i = 0; i < msgs.length(); i++) {
            org.json.JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            org.json.JSONObject info = m.optJSONObject("info");
            org.json.JSONObject meta = info != null ? info : m;
            String role = info != null ? meta.optString("role", "") : meta.optString("type", "");
            if (!"assistant".equals(role)) continue;
            org.json.JSONObject t = meta.optJSONObject("time");
            long ts = t != null ? t.optLong("created", Long.MIN_VALUE) : Long.MIN_VALUE;
            if (ts >= bestTs) {
                bestTs = ts;
                text = lastTextOf(info != null
                        ? m.optJSONArray("parts") : m.optJSONArray("content"));
            }
        }
        return text;
    }

    /** 是否存在待用户批准的工具调用 (state.status == "pending" = 权限未批, 区别于已批准的 running) */
    private static boolean hasPendingTool(org.json.JSONArray parts) {
        if (parts == null) return false;
        for (int i = 0; i < parts.length(); i++) {
            org.json.JSONObject p = parts.optJSONObject(i);
            if (p == null || !"tool".equals(p.optString("type", ""))) continue;
            org.json.JSONObject state = p.optJSONObject("state");
            if (state != null && "pending".equals(state.optString("status", ""))) return true;
        }
        return false;
    }

    /** 待批准工具摘要: "工具名 输入前 50 字" (通知展示用); 无返回空串。
     *  用最后一条待批准的 tool part; 输入只取 raw (字符串原始输入, 如 bash 命令),
     *  不回退到 input JSON 对象 (机器格式, 塞进通知可读性差) */
    private static String pendingToolSummary(org.json.JSONArray parts) {
        if (parts == null) return "";
        for (int i = parts.length() - 1; i >= 0; i--) {
            org.json.JSONObject p = parts.optJSONObject(i);
            if (p == null || !"tool".equals(p.optString("type", ""))) continue;
            org.json.JSONObject state = p.optJSONObject("state");
            if (state == null || !"pending".equals(state.optString("status", ""))) continue;
            String tool = p.optString("tool", "");
            String input = state.optString("raw", "").replaceAll("\\s+", " ").trim();
            if (input.length() > 50) input = input.substring(0, 50) + "…";
            return input.isEmpty() ? tool : tool + " " + input;
        }
        return "";
    }

    /** 通知摘要里的省略号不能拿去对页面, 页面正文没有这个字符, 对不上会误判掉队并刷新。 */
    static String probeText(String lastText) {
        if (lastText == null || lastText.isEmpty()) return "";
        if (lastText.endsWith("…")) return lastText.substring(0, lastText.length() - 1);
        return lastText;
    }

    /** 最后一条 text part 的文本摘要 (通知展示用): 折叠空白, 截断 100 字 */
    private static String lastTextOf(org.json.JSONArray parts) {
        if (parts == null) return "";
        for (int i = parts.length() - 1; i >= 0; i--) {
            org.json.JSONObject p = parts.optJSONObject(i);
            if (p == null || !"text".equals(p.optString("type", ""))) continue;
            String text = p.optString("text", "").replaceAll("\\s+", " ").trim();
            if (text.isEmpty()) continue;
            return text.length() > 100 ? text.substring(0, 100) + "…" : text;
        }
        return "";
    }

    /** parts 里是否存在未结束的 tool part (state.status 为 running/streaming/pending, 或时间窗开了没关)。
     *  2.x 的 tool part 没有 state.time, 用 part 自己的 time.created/completed 判定。 */
    private static boolean hasRunningTool(org.json.JSONArray parts) {
        if (parts == null) return false;
        for (int i = 0; i < parts.length(); i++) {
            org.json.JSONObject p = parts.optJSONObject(i);
            if (p == null) continue;
            org.json.JSONObject state = p.optJSONObject("state");
            if (state != null) {
                String s = state.optString("status", "");
                if ("running".equals(s) || "streaming".equals(s) || "pending".equals(s)) return true;
                org.json.JSONObject t = state.optJSONObject("time");
                long start = t != null ? t.optLong("start", -1) : -1;
                long end = t != null && t.has("end") ? t.optLong("end", -1) : -1;
                if (start > 0 && end <= 0) return true;
            }
            org.json.JSONObject pt = p.optJSONObject("time");
            if (pt != null && pt.has("created") && !pt.has("completed")) return true;
        }
        return false;
    }

    /** parts 里最后一次进展时间: text part 取 time.start/end, tool part 取 state.time.start/end,
     *  2.x 取 part 自己的 time.created/completed/ran */
    private static long latestPartTs(org.json.JSONArray parts) {
        long max = -1;
        if (parts == null) return max;
        for (int i = 0; i < parts.length(); i++) {
            org.json.JSONObject p = parts.optJSONObject(i);
            if (p == null) continue;
            max = Math.max(max, tsOf(p.optJSONObject("time")));
            org.json.JSONObject state = p.optJSONObject("state");
            if (state != null) max = Math.max(max, tsOf(state.optJSONObject("time")));
        }
        return max;
    }

    private static long tsOf(org.json.JSONObject time) {
        if (time == null) return -1;
        return Math.max(Math.max(time.optLong("start", -1), time.optLong("end", -1)),
                Math.max(Math.max(time.optLong("created", -1), time.optLong("completed", -1)),
                        time.optLong("ran", -1)));
    }

    /** 中止会话当前回复 (孤儿消息收尾用), <b>子线程调用</b>; 尽力而为, 失败只记日志 */
    public void abortSession(String sid) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(
                    serverUrl() + "/api/session/" + sid + "/interrupt").openConnection();
            try {
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(3000);
                conn.setRequestProperty("Authorization", basicAuth());
                conn.setDoOutput(true);
                conn.getOutputStream().close();
                int code = conn.getResponseCode();
                Log.i(TAG, "interrupt " + sid + ": http " + code);
            } finally {
                conn.disconnect();
            }
        } catch (Exception e) {
            Log.w(TAG, "interrupt failed: " + e);
        }
    }

    // ---- 通知/权限/SSE 纯逻辑 (不碰 Android API/网络, 可单元测试) ----

    /** 一条权限请求的通知文案 (标题 + 正文): 从请求 JSON 提取详情,
     *  详情顺序 metadata.command → patterns[0], 都没有则退回权限类型/占位 */
    public static final class PermissionNotice {
        public final String id;
        public final String title;
        public final String text;

        PermissionNotice(String id, String title, String text) {
            this.id = id;
            this.title = title;
            this.text = text;
        }
    }

    /** 权限请求 → 通知文案; sessionTitle 为空时用 "OpenCode" 兜底。
     *  详情为空时正文是 "AI 请求" + 权限类型 (无类型则 "批准操作") */
    public static PermissionNotice permissionNotice(org.json.JSONObject req, String sessionTitle) {
        if (req == null) return new PermissionNotice("", "OpenCode", "AI 请求批准操作");
        normalizePermissionRequest(req);
        String reqId = req.optString("id", "");
        String permType = req.optString("permission", "");
        String detail = "";
        org.json.JSONObject meta = req.optJSONObject("metadata");
        if (meta != null) detail = meta.optString("command", "");
        if (detail.isEmpty()) {
            org.json.JSONArray pats = req.optJSONArray("patterns");
            if (pats != null && pats.length() > 0) detail = pats.optString(0);
        }
        String title = (sessionTitle == null || sessionTitle.isEmpty())
                ? "OpenCode" : sessionTitle;
        String text = detail.isEmpty()
                ? "AI 请求" + (permType.isEmpty() ? "批准操作" : " " + permType)
                : "AI 请求: " + detail;
        return new PermissionNotice(reqId, title, text);
    }

    /** 通知按钮的回复文案: reject → "已拒绝", 其余 (once/always) → "已批准" */
    public static String permReplyLabel(String reply) {
        return "reject".equals(reply) ? "已拒绝" : "已批准";
    }

    /** 权限回复接口 URL: /api/session/<sessionID>/permission/<id>/reply */
    public static String permissionReplyUrl(String baseUrl, String sessionId, String requestId) {
        return baseUrl + "/api/session/" + urlPath(sessionId)
                + "/permission/" + urlPath(requestId) + "/reply";
    }

    /** 待批列表: /api/permission/request，按目录过滤时带 location[directory] */
    public static String permissionListUrl(String baseUrl, String directory) {
        return scopedGetUrl(baseUrl, "/api/permission/request", directory);
    }

    static String scopedGetUrl(String baseUrl, String path, String directory) {
        if (directory == null || directory.isEmpty()) return baseUrl + path;
        try {
            return baseUrl + path + "?location%5Bdirectory%5D="
                    + java.net.URLEncoder.encode(directory, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return baseUrl + path;
        }
    }

    private static String urlPath(String value) {
        if (value == null) return "";
        try {
            return java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            return value;
        }
    }

    /** 权限回复请求体 JSON: {"decision":"once"}。取值仍是 once / always / reject */
    public static String permissionReplyBody(String reply) {
        return "{\"decision\":\"" + reply + "\"}";
    }

    /**
     * 待批列表正文 → 请求数组。兼容裸数组，以及 {data:[...]} / {location, data}。
     * 顺手把 requestID、action、resources 补成通知和回复用的 id、permission、patterns。
     */
    public static org.json.JSONArray parsePermissionList(String body) throws org.json.JSONException {
        org.json.JSONArray out = new org.json.JSONArray();
        if (body == null) return out;
        String trimmed = body.trim();
        if (trimmed.isEmpty()) return out;
        if (trimmed.charAt(0) == '[') {
            org.json.JSONArray arr = new org.json.JSONArray(trimmed);
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                normalizePermissionRequest(obj);
                out.put(obj);
            }
            return out;
        }
        org.json.JSONObject wrapped = new org.json.JSONObject(trimmed);
        org.json.JSONArray data = wrapped.optJSONArray("data");
        if (data == null) {
            if (wrapped.has("id") || wrapped.has("requestID")) {
                normalizePermissionRequest(wrapped);
                out.put(wrapped);
            }
            return out;
        }
        String loc = locationDirectory(wrapped.opt("location"));
        for (int i = 0; i < data.length(); i++) {
            org.json.JSONObject obj = data.optJSONObject(i);
            if (obj == null) continue;
            normalizePermissionRequest(obj);
            if (!loc.isEmpty() && !obj.has("__directory")) {
                obj.put("__directory", loc);
            }
            out.put(obj);
        }
        return out;
    }

    private static String locationDirectory(Object location) {
        if (location instanceof String) return (String) location;
        if (location instanceof org.json.JSONObject) {
            return ((org.json.JSONObject) location).optString("directory", "");
        }
        return "";
    }

    /** 把 2.0 请求字段补成横幅和回复已经在用的名字。原地修改。 */
    static void normalizePermissionRequest(org.json.JSONObject obj) {
        if (obj == null) return;
        try {
            if (obj.optString("id", "").isEmpty()) {
                String id = obj.optString("requestID", "");
                if (id.isEmpty()) id = obj.optString("formID", "");
                if (!id.isEmpty()) obj.put("id", id);
            }
            if (obj.optString("permission", "").isEmpty()) {
                String action = obj.optString("action", "");
                if (!action.isEmpty()) obj.put("permission", action);
            }
            if (obj.optJSONArray("patterns") == null) {
                org.json.JSONArray resources = obj.optJSONArray("resources");
                if (resources != null) obj.put("patterns", resources);
            }
            if (obj.optString("sessionID", "").isEmpty()) {
                String session = obj.optString("sessionId", "");
                if (session.isEmpty()) session = obj.optString("session_id", "");
                if (!session.isEmpty()) obj.put("sessionID", session);
            }
        } catch (org.json.JSONException ignored) {
        }
    }

    /** 从待批准请求列表里挑出"尚未通知过"的请求 (按 id 逐条去重)。
     *  @param perms   GET /permission 返回的待批准请求列表 (可为 null)
     *  @param notified 已通知过的请求 id, 逗号拼接 (与 ServerService.permissionNotifiedKey 同格式);
     *                  null 视为空
     *  @return 需要新发通知的请求列表 (保持原顺序)。调用方把每个 id + "," 追加回 notified */
    public static java.util.List<org.json.JSONObject> pendingNotifications(
            org.json.JSONArray perms, String notified) {
        java.util.List<org.json.JSONObject> out = new java.util.ArrayList<>();
        if (perms == null) return out;
        String known = notified == null ? "" : notified;
        for (int i = 0; i < perms.length(); i++) {
            org.json.JSONObject req = perms.optJSONObject(i);
            if (req == null) continue;
            normalizePermissionRequest(req);
            String id = req.optString("id", "");
            if (id.isEmpty() || known.contains(id + ",")) continue;
            out.add(req);
        }
        return out;
    }

    /** SSE 事件分类: "permission" / "question" / "message" / ""。提问在 2.0 里是 form.created */
    public static String sseEventKind(String json) {
        if (json == null) return "";
        if (json.contains("permission.asked")) return "permission";
        if (json.contains("question.asked") || json.contains("form.created")) return "question";
        if (json.contains("message.updated") || json.contains("message.part.updated")) return "message";
        return "";
    }

    /**
     * 这条 SSE 是否值得再打 HTTP 做完成检测。
     * 流式 part 增量 (含工具 part 的 status=completed) 只服务于页面渲染, 返回 false。
     * 仅会话进入 idle, 或 message.updated 带上数字时间戳的 completed, 才返回 true。
     */
    public static boolean sseNeedsStatusPoll(String json) {
        if (json == null || json.isEmpty()) return false;
        if (json.contains("message.part.updated")) return false;
        if (json.contains("session.idle")) return true;
        // 2.x 没有 session.idle: 一轮开始/结束时是 session.execution.*。
        // started 让看护线程先记下"正在回复"的基线, 完成/失败/中断才能形成边沿
        if (json.contains("session.execution.started")
                || json.contains("session.execution.succeeded")
                || json.contains("session.execution.failed")
                || json.contains("session.execution.interrupted")) return true;
        // 2.x: 从通知/网页批完或表单答完, 立刻对一次列表, 让横幅和系统通知及时撤掉
        if (json.contains("permission.replied") || json.contains("form.replied")
                || json.contains("form.cancelled")) return true;
        if (json.contains("\"type\":\"idle\"") || json.contains("\"type\": \"idle\"")) return true;
        if (!json.contains("message.updated")) return false;
        int from = 0;
        while (from < json.length()) {
            int key = json.indexOf("\"completed\"", from);
            if (key < 0) return false;
            int colon = json.indexOf(':', key + 11);
            if (colon < 0) return false;
            int j = colon + 1;
            while (j < json.length()) {
                char c = json.charAt(j);
                if (c != ' ' && c != '\n' && c != '\r' && c != '\t') break;
                j++;
            }
            if (j < json.length()) {
                char c = json.charAt(j);
                if (c >= '0' && c <= '9') return true;
            }
            from = colon + 1;
        }
        return false;
    }

    /** SSE permission 事件 → 带 id 的请求对象; 无 id 返回 null。
     *  1.x: 请求在 properties 里; 2.x: 整个事件是 {id:evt_*, type, location, data},
     *  请求在 data 里 (form.created 再包一层 form)。外层 id 是事件总线记录, 不能当请求 id。 */
    public static org.json.JSONObject ssePermissionPayload(String json)
            throws org.json.JSONException {
        org.json.JSONObject req = new org.json.JSONObject(json);
        org.json.JSONObject p = req.optJSONObject("properties");
        if (p == null) {
            org.json.JSONObject data = req.optJSONObject("data");
            if (data != null) {
                org.json.JSONObject form = data.optJSONObject("form");
                p = form != null ? form : data;
            }
        }
        if (p != null) normalizePermissionRequest(p);
        if (p == null || p.optString("id", "").isEmpty()) {
            p = req;
            normalizePermissionRequest(p);
        }
        return p.optString("id", "").isEmpty() ? null : p;
    }

    /** 事件总线自己的记录（evt_）不是能回复的审批。这种记录去拉待批列表，不要拿来弹横幅。 */
    public static boolean actionablePermission(org.json.JSONObject req) {
        if (req == null) return false;
        normalizePermissionRequest(req);
        String id = req.optString("id", "");
        return !id.isEmpty() && !id.startsWith("evt_");
    }

    /** SSE question 事件 → 请求对象 (结构与 permission 同形); 无 id 返回 null */
    public static org.json.JSONObject sseQuestionPayload(String json)
            throws org.json.JSONException {
        return ssePermissionPayload(json);
    }

    /** 待回答问题 → 通知文案; 2.x 取 form.title, 1.x 取首个问题的 header/question */
    public static PermissionNotice questionNotice(org.json.JSONObject req, String sessionTitle) {
        if (req == null) return new PermissionNotice("", "OpenCode", "AI 请你做个选择");
        String reqId = req.optString("id", "");
        String title = (sessionTitle == null || sessionTitle.isEmpty()) ? "OpenCode" : sessionTitle;
        String formTitle = req.optString("title", "");
        String header = "";
        String question = "";
        int optCount = 0;
        try {
            org.json.JSONArray qs = req.optJSONArray("questions");
            if (qs != null && qs.length() > 0) {
                org.json.JSONObject q0 = qs.optJSONObject(0);
                if (q0 != null) {
                    header = q0.optString("header", "");
                    question = q0.optString("question", "");
                    org.json.JSONArray opts = q0.optJSONArray("options");
                    if (opts != null) optCount = opts.length();
                    if (qs.length() > 1) header = header + " (等" + qs.length() + "问)";
                }
            }
        } catch (Exception ignored) {}
        String detail = !formTitle.isEmpty() ? formTitle
                : (!header.isEmpty() ? header : question);
        if (detail.length() > 60) detail = detail.substring(0, 60) + "…";
        String text = detail.isEmpty() ? "AI 请你做个选择"
                : "AI 提问: " + detail + (optCount > 0 ? " (" + optCount + "选)" : "");
        return new PermissionNotice(reqId, title, text);
    }

    /** 查询待批准的权限请求 (GET /api/permission/request),
     *  <b>子线程调用</b>; 失败返回 null。
     *  聚合多目录: 不带范围的列表可能不含子项目，漏了横幅就没了 */
    public org.json.JSONArray listPendingPermissions() {
        return listScoped("/api/permission/request", "permissions");
    }

    /** 查询待回答的问题 (GET /api/form), 多目录聚合; 失败返回 null。
     *  <b>子线程调用</b>。提问与审批同为"等用户才继续"的阻塞点 */
    public org.json.JSONArray listPendingQuestions() {
        return listScoped("/api/form", "questions");
    }

    /** 按工作区目录拉一份列表，空了再试一次不带目录的。任一请求成功才返回数组，全失败返回 null */
    private org.json.JSONArray listScoped(String path, String label) {
        java.util.Set<String> seen = new java.util.HashSet<>();
        org.json.JSONArray merged = new org.json.JSONArray();
        boolean anySuccess = false;
        for (String dir : workspaceDirectories()) {
            try {
                String body = httpGet(scopedGetUrl(serverUrl(), path, dir), dir);
                anySuccess = true;
                appendListed(merged, seen, parsePermissionList(body), dir);
            } catch (Exception ignored) {
            }
        }
        if (merged.length() == 0) {
            try {
                String body = httpGet(scopedGetUrl(serverUrl(), path, null), null);
                anySuccess = true;
                appendListed(merged, seen, parsePermissionList(body), null);
            } catch (Exception e) {
                if (!anySuccess) {
                    Log.w(TAG, "list pending " + label + " failed: " + e);
                    return null;
                }
            }
        }
        return merged;
    }

    private static void appendListed(org.json.JSONArray merged, java.util.Set<String> seen,
            org.json.JSONArray arr, String dir) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            String id = obj.optString("id", "");
            if (id.isEmpty() || !seen.add(id)) continue;
            try {
                if (dir != null && !dir.isEmpty() && !obj.has("__directory")) {
                    obj.put("__directory", dir);
                }
            } catch (Exception ignored) {
            }
            merged.put(obj);
        }
    }

    /** 回复结果: 成功 / 请求已不在 (server 重启等导致僵尸审批) / 未知失败 (服务挂/超时) */
    static final int REPLY_OK = 200;
    static final int REPLY_GONE = 404;
    static final int REPLY_UNKNOWN = -1;

    /** 回复权限请求。2.0 的地址要 sessionID，没有就按请求 id 到待批列表里找。
     *  200/204 成功; 404=请求已失效; 抛异常=未知失败。
     *  通知里带的 session 对不上时，再用待批列表里的 session 试一次。 */
    public int replyPermissionDetailed(String requestId, String reply, String directory, String sessionId) {
        String sid = sessionId;
        if (sid == null || sid.isEmpty()) sid = sessionIdForRequest(requestId);
        int code = replyPermissionWithDirectory(requestId, reply, directory, sid);
        if (code == REPLY_GONE && sessionId != null && !sessionId.isEmpty()) {
            String looked = sessionIdForRequest(requestId);
            if (looked != null && !looked.equals(sessionId)) {
                code = replyPermissionWithDirectory(requestId, reply, directory, looked);
            }
        }
        return code;
    }

    private String sessionIdForRequest(String requestId) {
        if (requestId == null || requestId.isEmpty()) return null;
        org.json.JSONArray pending = listPendingPermissions();
        if (pending == null) return null;
        for (int i = 0; i < pending.length(); i++) {
            org.json.JSONObject obj = pending.optJSONObject(i);
            if (obj == null || !requestId.equals(obj.optString("id", ""))) continue;
            String sid = obj.optString("sessionID", "");
            if (!sid.isEmpty()) return sid;
        }
        return null;
    }

    /** 审批横幅动作决策 (纯函数, 可单元测试):
     *  OK=撤横幅+成功提示; GONE=请求已失效, 撤横幅+失效提示 (僵尸审批不许久留);
     *  UNKNOWN=服务可能挂了, 保留横幅 (稍后重试), 提示按 server 健康度区分。 */
    enum PermReplyAction { DISMISS_DONE, DISMISS_GONE, KEEP_RETRY_DOWN, KEEP_RETRY_MAYBE }

    static PermReplyAction permReplyAction(int code, boolean serverHealthy) {
        if (code == REPLY_OK || code == 204) return PermReplyAction.DISMISS_DONE;
        if (code == REPLY_GONE) return PermReplyAction.DISMISS_GONE;
        return serverHealthy ? PermReplyAction.KEEP_RETRY_MAYBE : PermReplyAction.KEEP_RETRY_DOWN;
    }

    private int replyPermissionWithDirectory(String requestId, String reply, String directory, String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            Log.w(TAG, "permission reply missing session: " + requestId);
            return REPLY_UNKNOWN;
        }
        try {
            String url = permissionReplyUrl(serverUrl(), sessionId, requestId);
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            try {
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(3000);
                conn.setRequestProperty("Authorization", basicAuth());
                if (directory != null && !directory.isEmpty()) {
                    conn.setRequestProperty("x-opencode-directory", directory);
                }
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setDoOutput(true);
                byte[] body = permissionReplyBody(reply).getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(body.length);
                conn.getOutputStream().write(body);
                int code = conn.getResponseCode();
                Log.i(TAG, "permission reply " + requestId + " " + reply
                        + " sess=" + sessionId
                        + (directory != null ? " dir=" + directory : "") + ": http " + code);
                if (code == 204) return REPLY_OK;
                return code;
            } finally {
                conn.disconnect();
            }
        } catch (Exception e) {
            Log.w(TAG, "permission reply failed: " + e);
            return REPLY_UNKNOWN;
        }
    }

    /** 2 秒内容器进程树 CPU 是否明显在跑。
     *  用于区分"活着的慢任务" (CPU 在烧, 不能 abort) 和"冻结的孤儿回复" (CPU 为零, abort 落定) */
    public boolean cpuActiveQuickCheck() {
        long t1 = totalCpuTicks();
        try {
            Thread.sleep(2000);
        } catch (InterruptedException e) {
            return false;
        }
        long t2 = totalCpuTicks();
        // 100 tick = 1s CPU (100Hz jiffies), 2s 墙钟内 ≈ 50% 单核
        return t2 - t1 >= 100;
    }

    /** GET 指定 URL 返回响应体字符串, 失败抛异常 (自带 Basic 认证) */
    private String httpGet(String url) throws IOException {
        return httpGet(url, null);
    }

    private String httpGet(String url, String directory) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestProperty("Authorization", basicAuth());
            if (directory != null && !directory.isEmpty()) {
                conn.setRequestProperty("x-opencode-directory", directory);
            }
            int code = conn.getResponseCode();
            try (java.io.InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
                String body = in == null ? "" : readText(in);
                if (code != 200) throw new IOException("http " + code);
                return body;
            }
        } finally {
            conn.disconnect();
        }
    }

    /**
     * 返回 proot 进程树的累计 CPU 时钟数 (jiffies)。
     * 遍历 /proc 按 ppid 构建进程树求和 (proot 环境下 /proc/<pid>/children 不可读,
     * 只有该文件时只能统计到 proot 自身, 会漏掉容器内真正耗 CPU 的子进程)。
     */
    public long totalCpuTicks() {
        int pid = pid();
        if (pid <= 0) return 0;
        // 第一遍: 收集所有 pid 的 ppid 与 CPU 累计值
        java.util.HashMap<Integer, java.util.List<Integer>> byParent = new java.util.HashMap<>();
        java.util.HashMap<Integer, Long> ticks = new java.util.HashMap<>();
        File proc = new File("/proc");
        String[] entries = proc.list();
        if (entries == null) return 0;
        for (String e : entries) {
            int p;
            try {
                p = Integer.parseInt(e);
            } catch (NumberFormatException nfe) {
                continue;
            }
            String[] f = statFields(p);
            if (f == null) continue;
            int ppid = Integer.parseInt(f[1]);
            java.util.List<Integer> kids = byParent.get(ppid);
            if (kids == null) {
                kids = new java.util.ArrayList<>();
                byParent.put(ppid, kids);
            }
            kids.add(p);
            ticks.put(p, Long.parseLong(f[11]) + Long.parseLong(f[12]));
        }
        // 第二遍: 从 proot pid 出发沿父链收集所有后代并求和
        long total = 0;
        java.util.ArrayDeque<Integer> stack = new java.util.ArrayDeque<>();
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        stack.push(pid);
        while (!stack.isEmpty()) {
            int p = stack.pop();
            if (!seen.add(p)) continue;
            Long t = ticks.get(p);
            if (t != null) total += t;
            java.util.List<Integer> kids = byParent.get(p);
            if (kids != null) {
                for (int k : kids) stack.push(k);
            }
        }
        return total;
    }

    /** 读 /proc/<pid>/stat 切分字段 (跳过 comm 因可能含空格/括号), 失败返回 null */
    private static String[] statFields(int pid) {
        try {
            String stat = readProc(new File("/proc", pid + "/stat"));
            if (stat == null) return null;
            int close = stat.lastIndexOf(')');
            if (close < 0) return null;
            String[] f = stat.substring(close + 1).trim().split("\\s+");
            // f[0]=state(字段3), f[1]=ppid(字段4), f[11]=utime(字段14), f[12]=stime(字段15)
            return f.length >= 13 ? f : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String readProc(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[1024];
            int n = in.read(buf);
            if (n <= 0) return null;
            return new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    public String serverUrl() {
        return "http://127.0.0.1:" + PORT;
    }

    /** 探测 server 是否响应 (2 秒超时), <b>子线程调用</b>。
     *  用于检测挂死: 权限待批等场景会卡死事件循环 (ServeError),
     *  此时所有接口超时, 通知检测永久失效, 需要靠它触发自动重启。
     *  v2 没有 /api/health, 探活打到不存在的路径会被当成挂死并重启。 */
    public boolean isHealthy() {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(
                    serverUrl() + "/api/info").openConnection();
            try {
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(2000);
                conn.setReadTimeout(2000);
                conn.setRequestProperty("Authorization", basicAuth());
                return conn.getResponseCode() == 200;
            } finally {
                conn.disconnect();
            }
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 局域网访问: 电脑/平板浏览器直接打开手机上的 opencode Web UI (大屏玩法)。
    // 安全: HTTP Basic 认证 (用户名 opencode, 密码首启随机生成并持久化),
    // 关闭时只绑 127.0.0.1。注意 Basic auth 明文传输, 公共 Wi-Fi 建议关闭。
    // ------------------------------------------------------------------

    private static final String LAN_USER = "opencode";

    public static String lanUsername() {
        return LAN_USER;
    }

    /** 局域网访问是否开启 (默认关: 仅本机, 用户在通知栏或设置面板手动开启) */
    public boolean isLanEnabled() {
        return ctx.getSharedPreferences("opencode_prefs", Context.MODE_PRIVATE)
                .getBoolean("lan_enabled", false);
    }

    public void setLanEnabled(boolean on) {
        ctx.getSharedPreferences("opencode_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("lan_enabled", on).apply();
    }

    /** Basic 认证密码 (首次生成并持久化) */
    public String lanPassword() {
        android.content.SharedPreferences p =
                ctx.getSharedPreferences("opencode_prefs", Context.MODE_PRIVATE);
        String pw = p.getString("lan_password", null);
        if (pw == null) {
            pw = genPassword();
            p.edit().putString("lan_password", pw).apply();
        }
        return pw;
    }

    /** 使用自定义密码 (调用方需重启 server 生效) */
    public void setLanPassword(String pw) {
        ctx.getSharedPreferences("opencode_prefs", Context.MODE_PRIVATE)
                .edit().putString("lan_password", pw).apply();
    }

    private static String genPassword() {
        // 去掉易混淆字符 (i/l/o/0/1) 的 12 位随机串
        final String cs = "abcdefghjkmnpqrstuvwxyzACDEFGHJKLMNPQRSTUVWXYZ23456789";
        java.security.SecureRandom r = new java.security.SecureRandom();
        StringBuilder sb = new StringBuilder(12);
        for (int i = 0; i < 12; i++) sb.append(cs.charAt(r.nextInt(cs.length())));
        return sb.toString();
    }

    /** Basic 认证头值 */
    public String basicAuth() {
        String cred = LAN_USER + ":" + lanPassword();
        return "Basic " + android.util.Base64.encodeToString(
                cred.getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
    }

    /**
     * v2 网页不沿用这次 Basic 认证，会停在配对页。
     * 用已保存的密码换一次性连接码，再由本机兑换成会话 cookie。
     * 不要把一次性地址交给 WebView：它可能读走响应，cookie 进不了页面。
     * 失败返回 null。子线程调用。
     */
    public String browserSessionCookie() {
        String code = pairingCode();
        if (code == null) return null;
        HttpURLConnection conn = null;
        try {
            String url = serverUrl() + "/auth/connect/"
                    + java.net.URLEncoder.encode(code, "UTF-8");
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4000);
            conn.setRequestProperty("Accept", "text/html");
            conn.setRequestProperty("Authorization", basicAuth());
            int status = conn.getResponseCode();
            String cookie = sessionCookie(conn);
            if (cookie == null) Log.w(TAG, "connect status " + status + " no session cookie");
            return cookie;
        } catch (Exception e) {
            Log.w(TAG, "connect failed: " + e.getMessage());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String sessionCookie(HttpURLConnection conn) {
        Map<String, List<String>> headers = conn.getHeaderFields();
        if (headers == null) return null;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() == null || !entry.getKey().equalsIgnoreCase("Set-Cookie")) continue;
            List<String> values = entry.getValue();
            if (values == null) continue;
            for (String value : values) {
                if (value != null && value.contains("opencode_session")) return value;
            }
        }
        return null;
    }

    /** 用已保存的密码换一次性连接码。失败返回 null。子线程调用。 */
    private String pairingCode() {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(serverUrl() + "/api/pair").openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4000);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(0);
            conn.setRequestProperty("Authorization", basicAuth());
            conn.setRequestProperty("Accept", "application/json");
            conn.getOutputStream().close();
            if (conn.getResponseCode() != 200) {
                Log.w(TAG, "pair status " + conn.getResponseCode());
                return null;
            }
            String body;
            try (InputStream in = conn.getInputStream()) {
                body = readLimited(in, 4096);
            }
            org.json.JSONObject o = new org.json.JSONObject(body);
            String code = o.optString("code", "");
            org.json.JSONObject data = o.optJSONObject("data");
            if (code.isEmpty() && data != null) code = data.optString("code", "");
            if (code.isEmpty()) {
                Log.w(TAG, "pair missing code, keys=" + o.names());
                return null;
            }
            return code;
        } catch (Exception e) {
            Log.w(TAG, "pair failed: " + e.getMessage());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readLimited(InputStream in, int max) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int total = 0;
        int n;
        while (total < max && (n = in.read(buf, 0, Math.min(buf.length, max - total))) != -1) {
            bos.write(buf, 0, n);
            total += n;
        }
        return bos.toString(StandardCharsets.UTF_8.name());
    }

    /** 局域网访问地址 (取站点内 IPv4), 未开启/取不到 IP 返回空串 */
    public String lanUrl() {
        if (!isLanEnabled()) return "";
        String ip = siteLocalIpv4();
        return ip.isEmpty() ? "" : "http://" + ip + ":" + PORT;
    }

    private static String siteLocalIpv4() {
        try {
            for (java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces(); en.hasMoreElements(); ) {
                java.net.NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (java.net.InetAddress a : java.util.Collections.list(ni.getInetAddresses())) {
                    if (a.isSiteLocalAddress() && a.getHostAddress().indexOf(':') < 0) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    public interface Callback {
        void onResult(boolean ok, String message);
    }

    /** 启动阶段进度回调 (运行在后台线程, 需要自行切主线程) */
    public interface Progress {
        void onProgress(String stage);
    }

    /** 异步启动 server, 结果回到主线程 */
    public void start(final Callback cb) {
        start(cb, null);
    }

    /** 异步启动 server, 结果回到主线程; progress 可选, 报告启动阶段 */
    public void start(final Callback cb, final Progress progress) {
        if (isRunning()) {
            cb.onResult(true, "server 已在运行");
            return;
        }
        if (!starting.compareAndSet(false, true)) {
            cb.onResult(false, "server 正在启动中");
            return;
        }
        stopRequested = false;
        new Thread(() -> {
            String err = null;
            try {
                if (progress != null) {
                    progress.onProgress("正在准备运行环境...");
                }
                File bin = ensureRuntime(progress);
                if (progress != null) {
                    progress.onProgress("正在启动 OpenCode 服务...");
                }
                startProcess(bin);
                if (stopRequested) {
                    Process pp = process;
                    process = null;
                    if (pp != null) pp.destroy();
                }
            } catch (Exception e) {
                err = e.getMessage() != null ? e.getMessage() : e.toString();
                Log.e(TAG, "start failed", e);
            }
            starting.set(false);
            final String msg = err;
            main.post(() -> cb.onResult(msg == null, msg == null ? "已启动" : "启动失败: " + msg));
        }).start();
    }

    /** 停止子进程 (不阻塞等待) */
    public void stop() {
        stopRequested = true;
        Process p = process;
        process = null;
        if (p != null) {
            p.destroy();
            Log.i(TAG, "server process stopped");
        }
    }

    /** 返回日志文件尾部, 用于失败排查 */
    public String getLogTail(int maxBytes) {
        File f = logFile;
        if (f == null || !f.exists()) return "(无日志)";
        try (FileInputStream in = new FileInputStream(f)) {
            long skip = Math.max(0, f.length() - maxBytes);
            in.skip(skip);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "(日志读取失败)";
        }
    }

    /** 数据根目录 (files/opencode, 存放 rootfs/库/日志) */
    private File dataRoot() {
        return new File(ctx.getFilesDir(), "opencode");
    }

    /** proot 位置: nativeLibraryDir/libproot.so (app_lib_file, SELinux 允许执行) */
    private File prootFile() {
        return new File(ctx.getApplicationInfo().nativeLibraryDir, "libproot.so");
    }

    /**
     * 确保 proot 依赖库 + rootfs 就位 (增量升级), 返回 proot 二进制路径。
     *
     * 基础系统 (base.tar) 与 opencode 二进制 (opencode-bin) 分开管理:
     *   - 只有二进制版本变化 → 原位覆盖 usr/local/bin/opencode,
     *     用户在容器里 apk add 的工具全部保留;
     *   - 基础系统版本变化 (极少, 主动升 alpine/git/libs) → 整删重装;
     *   - 检测到旧版 (.opencode-version 整包指纹) → 迁移, 一次性全量重装。
     */
    private File ensureRuntime(Progress progress) throws IOException {
        File root = dataRoot();
        File prootDir = new File(root, "proot");
        File rootfs = new File(root, "rootfs");

        // proot 依赖的 termux 共享库 (libtalloc/libandroid-shmem) → files/opencode/proot
        // proot 是 bionic 链接的, 启动时通过 LD_LIBRARY_PATH 找到它们
        prootDir.mkdirs();
        for (String asset : ASSET_PROOT_LIBS) {
            File f = new File(prootDir, asset.substring(asset.lastIndexOf('/') + 1));
            if (!f.exists()) {
                extractAsset(asset, f);
                setReadable(f);
            }
        }

        String[] marks = parseVersionFile(readText(ctx.getAssets().open(ASSET_VERSION)));
        File binPath = new File(rootfs, BIN_REL_PATH);
        boolean binExists = binPath.exists();
        boolean baseUpToDate = binExists && marks[0].equals(readMarker(rootfs, MARKER_BASE));
        boolean binUpToDate = binExists && marks[1].equals(readMarker(rootfs, MARKER_BIN));
        boolean hasLegacy = new File(rootfs, MARKER_LEGACY).exists();
        EnsureAction action = decideEnsure(binExists, baseUpToDate, binUpToDate, hasLegacy);

        if (action == EnsureAction.FULL_EXTRACT) {
            if (progress != null) {
                progress.onProgress("正在解压内置运行环境 (首次约需 1 分钟)...");
            }
            if (rootfs.exists()) deleteRecursive(rootfs);
            rootfs.mkdirs();
            long totalSize = -1;
            try {
                totalSize = ctx.getAssets().openFd(ASSET_BASE).getLength();
            } catch (Exception ignored) {
            }
            extractTarGz(xzIn(countedStream(ctx.getAssets().open(ASSET_BASE), progress, totalSize)), rootfs);
            writeMarker(rootfs, MARKER_BASE, marks[0]);
            Log.i(TAG, "base extracted, version=" + marks[0]);
        }

        if (action == EnsureAction.FULL_EXTRACT || action == EnsureAction.BIN_ONLY) {
            if (action == EnsureAction.BIN_ONLY && progress != null) {
                progress.onProgress("正在更新内置 opencode...");
            }
            installBin(xzIn(ctx.getAssets().open(ASSET_BIN)), binPath);
            writeMarker(rootfs, MARKER_BIN, marks[1]);
            Log.i(TAG, "opencode bin installed, version=" + marks[1]);
        }

        // 清理旧版整包指纹标记 (迁移完成)
        new File(rootfs, MARKER_LEGACY).delete();
        return prootFile();
    }

    /** 升级决策 (纯逻辑, 可单元测试) */
    enum EnsureAction {
        /** 基础系统缺失/变更或旧版迁移: 整删重装 */
        FULL_EXTRACT,
        /** 仅二进制变化: 原位覆盖, 保留用户安装的工具 */
        BIN_ONLY,
        /** 无需任何动作 */
        NOTHING
    }

    static EnsureAction decideEnsure(boolean binExists, boolean baseUpToDate,
            boolean binUpToDate, boolean hasLegacy) {
        if (!binExists || !baseUpToDate || hasLegacy) return EnsureAction.FULL_EXTRACT;
        if (!binUpToDate) return EnsureAction.BIN_ONLY;
        return EnsureAction.NOTHING;
    }

    /** 解析 version.txt (base=xxx / bin=xxx / opencode=tag 三行), 缺项返回 null 串 */
    static String[] parseVersionFile(String content) {
        String base = null, bin = null;
        if (content != null) {
            for (String line : content.split("\n")) {
                String t = line.trim();
                if (t.startsWith("base=")) base = t.substring(5).trim();
                else if (t.startsWith("bin=")) bin = t.substring(4).trim();
            }
        }
        return new String[]{base != null ? base : "", bin != null ? bin : ""};
    }

    private String readMarker(File rootfs, String name) {
        File f = new File(rootfs, name);
        if (!f.exists()) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            return readText(in).trim();
        } catch (IOException e) {
            return "";
        }
    }

    private static void writeMarker(File rootfs, String name, String value) throws IOException {
        File f = new File(rootfs, name);
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(value.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 原子写入 opencode 二进制: 先写临时文件再 rename, 避免半截损坏 */
    private static void installBin(InputStream in, File binPath) throws IOException {
        File dir = binPath.getParentFile();
        if (dir != null) dir.mkdirs();
        File tmp = new File(dir, ".opencode-bin.tmp");
        try (InputStream src = in; OutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = src.read(buf)) > 0) out.write(buf, 0, n);
        }
        tmp.setExecutable(true, false);
        setReadable(tmp);
        binPath.delete();
        if (!tmp.renameTo(binPath)) {
            // rename 失败 (跨挂载点等): 退化为直接拷贝
            try (InputStream src = new FileInputStream(tmp);
                 OutputStream out = new FileOutputStream(binPath)) {
                byte[] buf = new byte[128 * 1024];
                int n;
                while ((n = src.read(buf)) > 0) out.write(buf, 0, n);
            }
            binPath.setExecutable(true, false);
            setReadable(binPath);
            tmp.delete();
        }
    }

    /** assets 里的 rootfs 是 xz 压缩 (二进制 241MB→84MB); 流式解码, 不落中间文件。
     *  限 64MB 字典/内存, 远高于实际 8MB, 也挡住畸形资产把堆吃满 */
    private static InputStream xzIn(InputStream in) throws IOException {
        return new org.tukaani.xz.XZInputStream(in, 64 * 1024);
    }

    /** 包装输入流按字节计数上报进度 (每 8MB 一次); 总大小取不到时只报 MB 数 */
    private static InputStream countedStream(final InputStream raw, final Progress prog,
            long totalSize) {
        final long total = totalSize > 0 ? totalSize : -1;
        return new InputStream() {
            private long count, lastReport;
            @Override
            public int read() throws IOException {
                int b = raw.read();
                if (b >= 0) onBytes(1);
                return b;
            }
            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = raw.read(b, off, len);
                if (n > 0) onBytes(n);
                return n;
            }
            private void onBytes(int n) {
                count += n;
                if (prog == null || count - lastReport < 8 * 1024 * 1024L) return;
                lastReport = count;
                long mb = count >> 20;
                if (total > 0) {
                    prog.onProgress("正在解压内置运行环境... " + (count * 100 / total) + "% (" + mb + "MB)");
                } else {
                    prog.onProgress("正在解压内置运行环境... " + mb + "MB");
                }
            }
            @Override
            public int available() throws IOException { return raw.available(); }
            @Override
            public void close() throws IOException { raw.close(); }
        };
    }

    private void extractAsset(String asset, File dest) throws IOException {
        if (dest.getParentFile() != null) dest.getParentFile().mkdirs();
        try (InputStream in = ctx.getAssets().open(asset);
             OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static void setReadable(File f) throws IOException {
        f.setReadable(true, false);
        f.setWritable(true, false);
    }

    private static boolean deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        return f.delete();
    }

    /** 写默认 opencode.jsonc 配置文件 (指定免费模型, 用户可在 Web UI 中改) */
    private void writeDefaultConfig(File cfgDir) throws IOException {
        File configFile = new File(cfgDir, "opencode/opencode.jsonc");
        configFile.getParentFile().mkdirs();
        if (configFile.exists()) {
            Log.i(TAG, "config already exists, skipping default config");
            return;
        }
        // 默认使用 opencode 内置免费模型 (models.dev 提供, 无需 API Key)
        // 模型名外置在 assets/opencode/default_config.jsonc, 免费模型下架换名时
        // 只需改该资产重新打包, 不用动代码。
        // 注意: 免费模型会随 Zen 目录调整下架 (deepseek-v4-flash-free 已下架, 实测报
        // ProviderModelNotFoundError), 若再次失效请按 server 日志提示换新模型名
        String config;
        try (InputStream in = ctx.getAssets().open("opencode/default_config.jsonc")) {
            config = readText(in);
        } catch (IOException e) {
            config = "{\n  \"model\": \"opencode/hy3-free\"\n}\n";
        }
        try (OutputStream out = new FileOutputStream(configFile)) {
            out.write(config.getBytes(StandardCharsets.UTF_8));
        }
        // 记录我们写入的默认模型 (仅当是 opencode 内置免费模型时), 供 autoFixModel 判断
        // 该模型是否仍"由我们自动管理" — 用户手动选过模型后配置会变, 不能再自动替换
        String model = readModelFromConfig(config);
        if (model.startsWith("opencode/")) {
            prefs().edit().putString(PREF_AUTO_MODEL, model).apply();
        }
        Log.i(TAG, "default config written: " + configFile.getAbsolutePath());
    }

    /** 从配置文本里提取 model 字段 (JSONC 容忍注释); 无返回空串 */
    private static String readModelFromConfig(String content) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"model\"\\s*:\\s*\"([^\"]+)\"").matcher(content);
        return m.find() ? m.group(1) : "";
    }

    // ------------------------------------------------------------------
    // 启动时自动修复失效模型: 免费模型会被 models.dev 下架 (hy3-free 已下架),
    // 配置写死的模型一旦失效 agent 就报错。每次启动探测可用模型, 无效则替换为
    // 可用的免费模型, 避免用户一脸茫然。
    // ------------------------------------------------------------------

    /** 配置文件的绝对路径 (HOME 下 .config/opencode/opencode.jsonc) */
    File configFile() {
        return new File(new File(ctx.getFilesDir(), "home"), ".config/opencode/opencode.jsonc");
    }

    /** 写设备桥接入文件 (供容器内 agent curl 使用):
     *   - /root/.device-bridge.auth  :  Basic 凭证 "user:pass" (0600), agent 读取拼到 curl
     *   - /root/.config/opencode/AGENTS.md : 全局规则, 告诉 agent 有哪些设备能力可用 */
    private void writeBridgeHints(File home) {
        try {
            // 认证文件: 与 opencode server 同一随机密码, 只写本机
            File auth = new File(home, ".device-bridge.auth");
            String cred = LAN_USER + ":" + lanPassword();
            if (!auth.exists() || !cred.equals(readSmall(auth))) {
                try (OutputStream out = new FileOutputStream(auth)) {
                    out.write(cred.getBytes(StandardCharsets.UTF_8));
                }
            }
            String bridgeUrl = "http://127.0.0.1:" + (BuildConfig.SERVER_PORT + 2);

            // 全局 agent 说明 (opencode 读 ~/.config/opencode/AGENTS.md 作为全局规则)
            File cfgDir = new File(new File(home, ".config"), "opencode");
            File rules = new File(cfgDir, "AGENTS.md");
            if (!rules.exists()) {
                cfgDir.mkdirs();
                String text =
                        "# 手机设备能力 (Device Bridge)\n\n"
                        + "你可以通过 curl 调用本机设备桥驱动 Android 真机:\n\n"
                        + "- 地址: " + bridgeUrl + "\n"
                        + "- 认证: 读取 /root/.device-bridge.auth (格式 user:pass), 用 `curl -u \"$(cat /root/.device-bridge.auth)\"` 访问\n"
                        + "- 所有接口返回 JSON: {\"ok\":true,...} 或 {\"ok\":false,\"error\":...}\n\n"
                        + "可用接口:\n"
                        + "- GET " + bridgeUrl + "/device        设备信息 (型号/电量/网络/屏幕)\n"
                        + "- POST " + bridgeUrl + "/toast       弹一条短暂提示  body {\"text\":\"...\"}\n"
                        + "- POST " + bridgeUrl + "/notify      发一条系统通知  body {\"title\":\"..\",\"text\":\"..\"}\n"
                        + "- POST " + bridgeUrl + "/open        打开链接     body {\"url\":\"https://...\"} (仅 http/https)\n"
                        + "- POST " + bridgeUrl + "/share       拉起系统分享  body {\"title\":\"..\",\"text\":\"..\"}\n"
                        + "- POST " + bridgeUrl + "/clipboard   剪贴板       body {\"action\":\"read\"|\"write\",\"text\":\"..\"}\n"
                        + "- POST " + bridgeUrl + "/speak       文字转语音朗读 body {\"text\":\"...\"}\n\n"
                        + "示例:\n"
                        + "```sh\n"
                        + "curl -u \"$(cat /root/.device-bridge.auth)\" " + bridgeUrl + "/device\n"
                        + "curl -u \"$(cat /root/.device-bridge.auth)\" -X POST -H 'Content-Type: application/json' \\\n"
                        + "     -d '{\"text\":\"任务已完成\"}' " + bridgeUrl + "/notify\n"
                        + "```\n\n"
                        + "约束: 这是本机 Android 能力, 仅在你需要弹通知/打开链接/分享/读设备时用, 不要滥用;\n"
                        + "剪贴板读取在 Android 10+ 需 App 前台, 后台读不到是系统限制。\n";
                try (OutputStream out = new FileOutputStream(rules)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                }
                Log.i(TAG, "bridge hints written: " + auth + " / " + rules);
            }
        } catch (Exception e) {
            Log.w(TAG, "writeBridgeHints failed: " + e);
        }
    }

    private static String readSmall(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(512, f.length())];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            return "";
        }
    }

    /** 查询 server 可用模型列表 (GET /provider), 返回 model id 集合 (provider/model 形式);
     *  失败返回 null */
    public java.util.Set<String> listAvailableModels() {
        try {
            org.json.JSONObject prov = new org.json.JSONObject(httpGet(serverUrl() + "/provider"));
            org.json.JSONArray all = prov.optJSONArray("all");
            java.util.Set<String> ids = new java.util.HashSet<>();
            if (all != null) {
                for (int i = 0; i < all.length(); i++) {
                    org.json.JSONObject p = all.optJSONObject(i);
                    org.json.JSONObject models = p != null ? p.optJSONObject("models") : null;
                    if (models == null) continue;
                    java.util.Iterator<String> it = models.keys();
                    while (it.hasNext()) ids.add(it.next());
                }
            }
            return ids;
        } catch (Exception e) {
            Log.w(TAG, "list available models failed: " + e);
            return null;
        }
    }

    /** 从可用模型里挑一个免费模型 (优先 opencode 内置, 无需 API key); 无返回空串 */
    public static String pickFreeModel(java.util.Set<String> available) {
        if (available == null) return "";
        String fallback = "";
        for (String id : available) {
            if (id.startsWith("opencode/") && id.contains("free")) return id;
        }
        for (String id : available) {
            if (id.contains("free")) { fallback = id; break; }
        }
        return fallback;
    }

    /** 读取配置里的 model 字段 (JSONC 容忍注释); 无返回空串 */
    private String configuredModel(File configFile) {
        try {
            return readModelFromConfig(readText(new FileInputStream(configFile)));
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * 检测配置里的模型是否还可用; 不可用则替换为可用的免费模型并写回配置 (保留其余字段)。
     * 只替换"我们自动管理的默认模型" (写入默认配置时记录的, 或 opencode 内置免费模型),
     * 用户手动选过的模型 (配置与自动记录不一致 / 非 opencode 内置) 一律不碰。
     * @return true 表示改动了配置 (调用方应重启 server 使新模型生效)
     */
    public boolean autoFixModel() {
        try {
            File configFile = configFile();
            if (!configFile.exists()) return false;
            String current = configuredModel(configFile);
            if (current.isEmpty()) return false;
            java.util.Set<String> available = listAvailableModels();
            if (available == null || available.isEmpty()) return false;
            // 当前模型还在 server 列表里 → 有效, 不动
            if (available.contains(current)) return false;

            // 只处理"由我们自动管理"的模型:
            //  - 首次默认写入时记录了 PREF_AUTO_MODEL → 配置必须还是它 (用户没改过)
            //  - 老用户首次升级没有记录 → 只接管 opencode 内置免费模型, 自定义 provider 不动
            String autoModel = prefs().getString(PREF_AUTO_MODEL, "");
            boolean managed = autoModel.isEmpty()
                    ? current.startsWith("opencode/")
                    : current.equals(autoModel);
            if (!managed) {
                Log.i(TAG, "model invalid but user-selected (" + current + "), not touching");
                return false;
            }

            String picked = pickFreeModel(available);
            if (picked.isEmpty()) {
                Log.w(TAG, "model invalid (" + current + ") but no free model found");
                return false;
            }
            String content = readText(new FileInputStream(configFile));
            String updated = content.replaceFirst(
                    "\"model\"\\s*:\\s*\"[^\"]*\"", "\"model\": \"" + picked + "\"");
            if (updated.equals(content)) return false;
            try (OutputStream out = new FileOutputStream(configFile)) {
                out.write(updated.getBytes(StandardCharsets.UTF_8));
            }
            // 更新自动管理标记, 下次仍只认这个模型
            prefs().edit().putString(PREF_AUTO_MODEL, picked).apply();
            Log.i(TAG, "model auto-fixed: " + current + " -> " + picked);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "autoFixModel failed: " + e);
            return false;
        }
    }

    /** 写 resolv.conf, 通过 proot -b 绑定到容器 /etc/resolv.conf (musl 的 getaddrinfo 从这里读) */
    private void writeResolvConf() {
        File f = new File(dataRoot(), "resolv.conf");
        // musl 的 getaddrinfo 只读 resolv.conf 里的前 3 个 nameserver (MAXNS=3)。
        // 系统 DNS 常常把不可用的 IPv6 地址排在最前, 导致解析完全失败;
        // 因此优先放可靠公共 DNS, 再补系统 IPv4 DNS, 最多 3 个。
        java.util.List<String> servers = new java.util.ArrayList<>();
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                android.net.Network[] nets = cm.getAllNetworks();
                for (android.net.Network n : nets) {
                    android.net.LinkProperties lp = cm.getLinkProperties(n);
                    if (lp != null) {
                        for (java.net.InetAddress dns : lp.getDnsServers()) {
                            String h = dns.getHostAddress();
                            // 只要 IPv4 (musl 前 3 个里混入不可达 IPv6 会直接解析失败)
                            if (h != null && !dns.isLoopbackAddress() && h.indexOf('%') < 0
                                    && h.indexOf(':') < 0) {
                                servers.add(h);
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        StringBuilder sb = new StringBuilder();
        for (String s : new String[]{"223.5.5.5", "114.114.114.114", "8.8.8.8"}) {
            if (countNameservers(sb) >= 3) break;
            sb.append("nameserver ").append(s).append('\n');
        }
        for (String s : servers) {
            if (countNameservers(sb) >= 3) break;
            String line = "nameserver " + s + "\n";
            if (sb.indexOf(line) < 0) {
                sb.append(line);
            }
        }
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            Log.i(TAG, "resolv.conf written:\n" + sb);
        } catch (IOException e) {
            Log.w(TAG, "cannot write resolv.conf", e);
        }
    }

    private static int countNameservers(StringBuilder sb) {
        int n = 0;
        for (int i = 0; i < sb.length(); i++) {
            if (sb.charAt(i) == '\n') n++;
        }
        return n;
    }

    /** 清理上次残留的 proot 进程 (通过 pid 文件; 同 uid 可直接 kill) */
    private static void killStaleServer(File root) {
        File pidFile = new File(root, "server.pid");
        if (!pidFile.exists()) return;
        String s = "";
        try (FileInputStream in = new FileInputStream(pidFile)) {
            byte[] buf = new byte[32];
            int n = in.read(buf);
            if (n > 0) s = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
        } catch (IOException ignored) {
        }
        if (s.isEmpty()) return;
        try {
            int pid = Integer.parseInt(s);
            if (pid > 1) {
                android.os.Process.killProcess(pid);
                Log.i(TAG, "killed stale proot pid=" + pid);
            }
        } catch (Exception ignored) {
        }
        pidFile.delete();
    }

    private static void writePidFile(File root, int pid) {
        try (OutputStream out = new FileOutputStream(new File(root, "server.pid"))) {
            out.write(String.valueOf(pid).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot write pid file", e);
        }
    }

    private static int pidOf(Process p) {
        try {
            java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            return f.getInt(p);
        } catch (Exception ignored) {}
        try {
            java.lang.reflect.Method m = p.getClass().getMethod("pid");
            Object v = m.invoke(p);
            if (v instanceof Number) return ((Number) v).intValue();
        } catch (Exception ignored) {}
        try {
            java.lang.reflect.Field f2 = p.getClass().getDeclaredField("mPid");
            f2.setAccessible(true);
            return f2.getInt(p);
        } catch (Exception ignored) {}
        return -1;
    }

    /** 项目目录: 固定 /sdcard/opencode (卸载不丢, 文件管理器可见);
     *  未授予"所有文件访问"权限或创建失败时回退 app 专属外部目录 (卸载会删)。
     *
     *  注意: 这只是 opencode 的**默认**项目根。整个共享存储另行挂到容器内 /sdcard
     *  (见 externalRootDir), 公共目录都可以直接当项目用, 不必往这里搬。 */
    private File projectsDir() {
        // externalRootDir() 可能为 null (取不到共享存储), 此时 new File(null, "opencode")
        // 会变成相对路径 "opencode", 必须显式跳过, 否则工作目录落在进程 CWD 上。
        File sd = externalRootDir();
        if (sd != null) {
            File pub = new File(sd, "opencode");
            // mkdirs() 在无权限时会抛 SecurityException 而不是返回 false, 必须兜住,
            // 否则回退路径 (app 专属目录) 根本走不到, 异常直接冒到轮询/启动线程上。
            try {
                if ((pub.exists() || pub.mkdirs()) && pub.isDirectory()) {
                    seedReadme(pub);
                    return pub;
                }
            } catch (SecurityException ignored) {
            }
        }
        File appExternal = ctx.getExternalFilesDir(null);
        if (appExternal != null) appExternal.mkdirs();
        return new File(appExternal != null ? appExternal : dataRoot(), "Projects");
    }

    /** 容器内 /workspace 对应的宿主目录; JS 桥"新建项目文件夹"用 */
    public File hostProjectsDir() {
        File d = projectsDir();
        d.mkdirs();
        return d;
    }

    /** 共享存储根 (通常是 /sdcard, 实体上 /storage/emulated/0)。
     *  以容器内 /sdcard 挂进容器, agent 可以 cd 到 Download/Documents/DCIM 等任意公共目录。
     *  返回 null 表示不可用 (取不到路径, 或未授权导致列不出来), 此时不挂载。 */
    private File externalRootDir() {
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root == null) return null;
            String[] probe = root.list();
            // 未授予"所有文件访问"时 scoped storage 会让 list() 返回 null;
            // 这种情况下挂了也读不到, 不如不挂, 免得 agent 看到一堆读不了的空目录
            return probe != null ? root : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 除 /workspace 外, 也轮询这些公共目录下的会话, 否则在公共目录里干活时
     *  完成通知/审批横幅全都收不到 (通知看护只扫 workspaceDirectories 的结果)。
     *  取常见几个而不是全量枚举: 10s 一轮轮询, 目录越多越费电。 */
    private static final String[] PUBLIC_PROJECT_DIRS = {
            "Download", "Documents", "Pictures", "DCIM", "Music", "Movies",
    };

    /** 公共目录在容器内的绝对路径 (存在的才返回), 供轮询枚举用。 */
    private java.util.List<String> publicProjectDirectories() {
        java.util.List<String> dirs = new java.util.ArrayList<>();
        File sd = externalRootDir();
        if (sd == null) return dirs;
        for (String name : PUBLIC_PROJECT_DIRS) {
            File d = new File(sd, name);
            if (d.isDirectory()) dirs.add("/sdcard/" + name);
        }
        return dirs;
    }

    /** 首次使用在公开目录放一个说明文件, 提示用户项目都放这里 */
    private static void seedReadme(File dir) {
        File readme = new File(dir, "README.md");
        if (readme.exists()) return;
        try (OutputStream out = new FileOutputStream(readme)) {
            out.write(("# OpenCode Projects\n\n"
                    + "该目录是 OpenCode 内置 Linux 环境的工作目录 (/workspace)。\n"
                    + "在此新建/克隆的代码项目、配置都会保存在这里, 卸载 App 也不会丢失。\n")
                    .getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    private void startProcess(File bin) throws IOException {
        File root = dataRoot();
        File rootfs = new File(root, "rootfs");
        File prootDir = new File(root, "proot");
        // HOME 指向私有目录: 安全存放 opencode 的登录态、API Key、模型配置
        // (容器内可见为 /root)
        File home = new File(ctx.getFilesDir(), "home");
        // 项目/代码目录 → 容器内 /workspace。
        // 固定为公开目录 /sdcard/opencode (文件管理器可见, 卸载不丢);
        // 未授予"所有文件访问"权限或创建失败时回退 app 专属外部目录 (卸载会删)。
        File projects = projectsDir();
        projects.mkdirs();
        home.mkdirs();
        // 整个共享存储 → 容器内 /sdcard: Download/Documents/DCIM 等公共目录都能直接用。
        // 与 /workspace (默认项目根) 并存, 不改变已有会话的路径语义。
        File sdcardRoot = externalRootDir();
        logFile = new File(root, "server.log");
        // 日志轮转: 超过 5MB 归档为 .old (覆盖旧归档), 防止长期使用占满存储
        if (logFile.length() > 5 * 1024 * 1024L) {
            File old = new File(root, "server.log.old");
            old.delete();
            logFile.renameTo(old);
        }

        // 写入默认 opencode 配置 (容器内 XDG_CONFIG_HOME=/root/.config)
        writeDefaultConfig(new File(home, ".config"));

        // 设备桥认证 + agent 使用说明 (见 startProcess 上方注释; 容器内 /root 可见)
        writeBridgeHints(home);

        // 清理上次残留的 proot 进程 (APP 被系统杀时子进程会成孤儿继续占端口)
        killStaleServer(root);

        // 写入真实 DNS 配置, 绑定到容器 /etc/resolv.conf
        writeResolvConf();

        File nativeLibDir = bin.getParentFile();
        // proot 参数用列表拼, 因为共享存储挂载是条件性的 (未授权/取不到就不挂)
        java.util.List<String> args = new java.util.ArrayList<>();
        args.add(bin.getAbsolutePath());
        args.add("-0");         // 容器内所有文件看起来属主为 root
        args.add("-r");
        args.add(rootfs.getAbsolutePath());
        args.add("-b");
        args.add(projects.getAbsolutePath() + ":/workspace");
        args.add("-b");
        args.add(home.getAbsolutePath() + ":/root");
        // 共享存储 → 容器内 /sdcard: 公共目录 (Download/Documents/DCIM…) 直接可用,
        // 不必先拷进 /workspace。与 /workspace 并存, 不改变已有会话的路径语义。
        if (sdcardRoot != null) {
            args.add("-b");
            args.add(sdcardRoot.getAbsolutePath() + ":/sdcard");
        }
        args.add("-b");
        args.add(new File(root, "resolv.conf").getAbsolutePath() + ":/etc/resolv.conf");
        args.add("-b");
        args.add("/dev");
        args.add("-b");
        args.add("/proc");
        args.add("-b");
        args.add("/sys");
        args.add("-w");
        args.add("/workspace");
        args.add("--kill-on-exit");
        args.add("/bin/sh");
        args.add("-c");
        // LD_PRELOAD 必须写在容器内命令上而不是 proot 进程的环境里:
        // proot 是 bionic 链接的 Android 二进制, 不能吃 musl/glibc 垫片。
        // 原因: opencode musl 版内嵌的终端 pty 原生库是 glibc 链接的,
        // Bun dlopen 时在 musl 下解析不到 glibc 符号 → /pty 接口 500 →
        // Web UI 终端永远空白。gcompat 垫片先载入全局作用域后实测
        // pty 建会话 + WS 流式输出全部正常 (沙盒端到端验证过)。
        args.add("LD_PRELOAD=/lib/libc.so.6:/lib/libpthread.so.0:/lib/libutil.so.1:/lib/libdl.so.2 "
                + "opencode serve --port " + PORT + " --hostname "
                + (isLanEnabled() ? "0.0.0.0" : "127.0.0.1"));
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(true);
        // proot 的 -w 会覆盖 cwd, 这里不设也无妨
        pb.directory(projects);

        Map<String, String> env = pb.environment();
        env.put("PATH", "/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin");
        env.put("HOME", "/root");
        env.put("XDG_CONFIG_HOME", "/root/.config");
        env.put("XDG_DATA_HOME", "/root/.local/share");
        env.put("XDG_CACHE_HOME", "/root/.cache");
        env.put("TMPDIR", "/tmp");
        env.put("TERM", "xterm-256color");
        // proot 需要可写临时目录 (f2fs 探测/glue rootfs)。PROOT_TMP_DIR 是宿主路径,
        // 默认编译进 termux 的路径不存在, 覆盖为 app 私有可写目录
        File prootTmp = new File(prootDir, "tmp");
        prootTmp.mkdirs();
        env.put("PROOT_TMP_DIR", prootTmp.getAbsolutePath());
        env.put("SSL_CERT_FILE", "/etc/ssl/certs/ca-certificates.crt");
        // proot 是 bionic 链接的: 从私有目录加载 libtalloc/libandroid-shmem
        env.put("LD_LIBRARY_PATH", prootDir.getAbsolutePath());
        // termux 编译的 proot 写死了 loader 路径 (/data/data/com.termux/...),
        // 用 PROOT_LOADER / PROOT_LOADER_32 覆盖为 nativeLibraryDir 里的 loader
        // (opencode/容器内二进制都经由 loader 加载, 只需读权限)
        env.put("PROOT_LOADER", new File(nativeLibDir, "libproot-loader.so").getAbsolutePath());
        env.put("PROOT_LOADER_32", new File(nativeLibDir, "libproot-loader32.so").getAbsolutePath());
        // HTTP Basic 认证: 局域网开放时必须; 本机回环也统一启用 (WebView/内部 HTTP 都带凭证)
        env.put("OPENCODE_SERVER_PASSWORD", lanPassword());

        process = pb.start();
        final Process proc = process;
        writePidFile(root, pidOf(proc));
        Log.i(TAG, "proot started: " + bin.getAbsolutePath());

        Thread logThread = new Thread(() -> {
            try (InputStream in = proc.getInputStream();
                 PrintStream ps = new PrintStream(new FileOutputStream(logFile, true), true)) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) ps.write(buf, 0, n);
            } catch (IOException ignored) {
            }
        }, "opencode-log");
        logThread.setDaemon(true);
        logThread.start();
    }

    /** 单次响应体上限。第二道锁: 任何端点 (含旧版 server 无视 limit 的全量 /message)
     *  都不许无界读内存, 超限抛 IOException 走各调用方的降级分支, 绝不 OOM 闪退。 */
    static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;

    private static String readText(InputStream in) throws IOException {
        try (InputStream is = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = is.read(buf)) > 0) {
                total += n;
                if (total > MAX_RESPONSE_BYTES) throw new IOException("response too large");
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    // ------------------------------------------------------------------
    // 极简 tar 解压 (支持 ustar/GNU longname/pax, 符号链接/硬链接)
    // ------------------------------------------------------------------

    private static void extractTarGz(InputStream gzIn, File destDir) throws IOException {
        // 兼容纯 tar 与 gzip tar: 探测 gzip magic (0x1f 0x8b)
        BufferedInputStream buffered = new BufferedInputStream(gzIn, 64 * 1024);
        buffered.mark(2);
        int b0 = buffered.read();
        int b1 = buffered.read();
        buffered.reset();
        InputStream in = (b0 == 0x1f && b1 == 0x8b)
                ? new GZIPInputStream(buffered, 64 * 1024)
                : buffered;
        try (InputStream stream = in) {
            String pendingName = null;
            String pendingLink = null;
            List<TarEntry> deferredHardlinks = new ArrayList<>();
            TarEntry e;
            while ((e = readEntry(in)) != null) {
                switch (e.type) {
                    case 'L': // GNU longname
                        pendingName = e.data;
                        break;
                    case 'K': // GNU longlink
                        pendingLink = e.data;
                        break;
                    case 'x': // pax header
                        for (String rec : parsePax(e.data)) {
                            int eq = rec.indexOf('=');
                            if (eq < 0) continue;
                            String k = rec.substring(0, eq);
                            String v = rec.substring(eq + 1);
                            if ("path".equals(k)) pendingName = v;
                            else if ("linkpath".equals(k)) pendingLink = v;
                        }
                        break;
                    default: {
                        String name = pendingName != null ? pendingName : e.name;
                        String link = pendingLink != null ? pendingLink : e.linkname;
                        pendingName = null;
                        pendingLink = null;
                        name = stripDotSlash(name);
                        if (name.isEmpty() || name.startsWith("..") || name.startsWith("/")) break;
                        File target = new File(destDir, name);
                        try {
                            String canonDest = destDir.getCanonicalPath() + File.separator;
                            String canonTarget = target.getCanonicalPath();
                            if (!canonTarget.startsWith(canonDest) && !canonTarget.equals(destDir.getCanonicalPath())) break;
                        } catch (IOException ignored) { break; }
                        if (e.type == '5' || e.type == 'D') { // dir
                            target.mkdirs();
                        } else if (e.type == '2') { // symlink
                            target.getParentFile().mkdirs();
                            target.delete();
                            try {
                                // android.system.Os 从 API 21 就有 (java.nio.file 要 API 26+)
                                android.system.Os.symlink(link, target.getAbsolutePath());
                            } catch (Exception ex) {
                                Log.w(TAG, "symlink failed: " + name, ex);
                            }
                        } else if (e.type == '1') { // hardlink
                            target.getParentFile().mkdirs();
                            File src = new File(destDir, stripDotSlash(link));
                            if (src.exists()) {
                                linkOrCopy(src, target);
                            } else {
                                e.name = name;
                                e.linkname = link;
                                deferredHardlinks.add(e);
                            }
                        } else { // regular file (0 / '\0')
                            target.getParentFile().mkdirs();
                            try (OutputStream out = new FileOutputStream(target)) {
                                copyN(in, out, e.size);
                            }
                            if ((e.mode & 0100) != 0) target.setExecutable(true, false);
                            setReadable(target);
                        }
                        skipPad(in, e.size);
                        break;
                    }
                }
            }
            // 处理目标位置在归档中靠后的硬链接
            for (TarEntry h : deferredHardlinks) {
                File target = new File(destDir, h.name);
                File src = new File(destDir, stripDotSlash(h.linkname));
                if (src.exists()) {
                    linkOrCopy(src, target);
                } else {
                    Log.w(TAG, "hardlink target missing: " + h.linkname);
                }
            }
        }
    }

    private static void linkOrCopy(File src, File target) throws IOException {
        target.delete();
        try {
            android.system.Os.link(src.getAbsolutePath(), target.getAbsolutePath());
        } catch (Exception e) {
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = new FileOutputStream(target)) {
                copyN(in, out, Long.MAX_VALUE);
            }
        }
    }

    private static String stripDotSlash(String s) {
        while (s.startsWith("./")) s = s.substring(2);
        return s;
    }

    private static List<String> parsePax(String data) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < data.length()) {
            int sp = data.indexOf(' ', i);
            if (sp < 0) break;
            try {
                int len = Integer.parseInt(data.substring(i, sp));
                if (len <= 0 || sp + len > data.length()) break;
                String rec = data.substring(sp + 1, sp + len - 1); // drop trailing \n
                out.add(rec);
                i = sp + len;
            } catch (NumberFormatException e) {
                break;
            }
        }
        return out;
    }

    /** 读一个 512B tar 头 + 数据; 文件块类型时 e.data 为内容 (仅 'L'/'K'/'x'), 其余为空 */
    private static TarEntry readEntry(InputStream in) throws IOException {
        byte[] hdr = readExact(in, TarEntry.BLOCK);
        if (hdr == null || isAllZero(hdr)) return null;
        TarEntry e = new TarEntry();
        e.name = cstr(hdr, 0, 100);
        e.mode = (int) parseOctal(hdr, 100, 8);
        long size = parseOctal(hdr, 124, 12);
        e.type = (char) hdr[156];
        e.linkname = cstr(hdr, 157, 100);
        String magic = cstr(hdr, 257, 6);
        String prefix = cstr(hdr, 345, 155);
        if (!prefix.isEmpty()) e.name = prefix + "/" + e.name;
        e.size = size;
        e.data = null;
        if (e.type == 'L' || e.type == 'K' || e.type == 'x') {
            byte[] data = readExact(in, (int) size);
            e.data = data != null ? new String(data, StandardCharsets.UTF_8) : "";
            skipPad(in, size);
        }
        return e;
    }

    private static byte[] readExact(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) return off == 0 ? null : buf;
            off += r;
        }
        return buf;
    }

    private static void skipPad(InputStream in, long size) throws IOException {
        long pad = (TarEntry.BLOCK - (size % TarEntry.BLOCK)) % TarEntry.BLOCK;
        while (pad > 0) {
            long r = in.skip(pad);
            if (r <= 0) {
                if (in.read() < 0) return;
                pad--;
            } else {
                pad -= r;
            }
        }
    }

    private static void copyN(InputStream in, OutputStream out, long n) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long left = n;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) return;
            out.write(buf, 0, r);
            left -= r;
        }
    }

    private static boolean isAllZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static String cstr(byte[] b, int off, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = off; i < off + len && i < b.length; i++) {
            if (b[i] == 0) break;
            sb.append((char) (b[i] & 0xff));
        }
        return sb.toString();
    }

    /** 解析 tar 八进制数字 (兼容 base-256 大尺寸) */
    private static long parseOctal(byte[] b, int off, int len) {
        int end = off + len;
        if (end > b.length) end = b.length;
        // base-256 (GNU 大文件)
        if (off < end && (b[off] & 0x80) != 0) {
            long v = b[off] & 0x7f;
            for (int i = off + 1; i < end; i++) v = (v << 8) | (b[i] & 0xff);
            return v;
        }
        long v = 0;
        for (int i = off; i < end; i++) {
            byte c = b[i];
            if (c == ' ' || c == 0) break;
            if (c < '0' || c > '7') continue;
            v = (v << 3) | (c - '0');
        }
        return v;
    }

    private static final class TarEntry {
        static final int BLOCK = 512;
        String name;
        String linkname;
        long size;
        char type;
        int mode;
        String data;
    }
}
