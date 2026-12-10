package com.opencode.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OpenCode Android APP
 *
 * 内置模式: APK 内嵌完整 Alpine Linux (arm64) 容器 (PRoot), 本 APP 直接拉起
 * opencode server 到 127.0.0.1:18888, 任何手机都能用。
 * 打开即显示加载界面, server 就绪后自动载入 Web UI。
 */
public class MainActivity extends Activity {

    private WebView webView;
    private ProgressBar progressBar;
    private TextView statusView;
    private ProgressBar spinner;
    private FrameLayout startupOverlay;
    private SharedPreferences prefs;
    private ServerManager embedded;
    private boolean hadAllFilesAccess;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean polling = new AtomicBoolean(false);
    /** ping 在途标志: 弱网下 ping 超时可达 5s, 防止慢 ping 在单线程池里排队堆积 */
    private final AtomicBoolean pingInFlight = new AtomicBoolean(false);
    /** 健康检查专用单线程: 避免每秒新建线程 */
    private final java.util.concurrent.ExecutorService pingExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "opencode-ping");
                t.setDaemon(true);
                return t;
            });
    private boolean wasBackgrounded = false;
    /** App 是否在前台 (供 ServerService 看护线程判断"用户是否在看", 决定要不要发完成通知) */
    public static volatile boolean foreground;
    /** 人正在看页面时，系统不弹顶部横幅。由页面自己在顶部显示同一条审批。 */
    public interface ApprovalBanner {
        void show(String id, String title, String text, String dir, String session);
        void dismiss(String id);
        void dismissAll();
    }
    public static volatile ApprovalBanner approvalBanner;
    private final ApprovalBanner bannerSink = new ApprovalBanner() {
        @Override public void show(String id, String title, String text, String dir, String session) {
            MainActivity.this.show(id, title, text, dir, session);
        }
        @Override public void dismiss(String id) { MainActivity.this.dismiss(id); }
        @Override public void dismissAll() { MainActivity.this.dismissAll(); }
    };
    private boolean pendingFileChooser = false;
    /** 刚从文件选择器返回: 短时间内的回前台不做对齐/刷新 (选附件不该打断页面) */
    private boolean skipResyncOnce = false;
    private boolean pageFailed = false;
    /** 当前页面 URL (onPageStarted 在 UI 线程更新; 供 JS 桥后台线程做来源校验) */
    private volatile String webViewUrl;
    /** 进入后台时的墙上时间, 用于和 server 侧会话更新时间比较, 判断离开期间有无进展 */
    private long lastPauseWall;
    /** 回前台先让页面自己重连并画出内容, 再查 server。并行查会占满单线程 server, 页面像没返回数据 */
    private static final long RESYNC_DEFER_MS = 1500;
    /** 待批请求已在 server 上、页面却没有审批卡时, 先留这点时间给还活着的 SSE 自己画出来 */
    private static final long PERM_CARD_GRACE_MS = 1000;
    /** 取消过期的回前台对齐 (再次进后台时递增) */
    private int resyncGen;
    /** 取消过期的审批卡对账 (深链已经整页跳走, 或又一次进入后台) */
    private int permReconcileGen;
    private static final int FILECHOOSER_RESULT_CODE = 1001;
    /** 页面脚本通过 OcLan.pickFiles() 拉起系统相册 (绕开 WebView 吞掉 chooser 的 ROM) */
    private static final int PICK_FILES_JS_CODE = 1002;
    private ValueCallback<Uri[]> filePathCallback;
    /** 最近一次 WebView 自己触发 onShowFileChooser 的时刻 (elapsedRealtime) */
    private volatile long lastChooserElapsed;
    // 深链：来自审批横幅的目录/会话，点开后 WebView 需切到对应项目/会话
    private String pendingDirectory;
    private String pendingSessionId;
    /** 上次离开 App 时的页面路由 (server 冷启动后回到它, 不再一律回首页) */
    private static final String KEY_LAST_PAGE_PATH = "last_page_path";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        prefs = getSharedPreferences("opencode_prefs", MODE_PRIVATE);
        embedded = ServerManager.get(this);
        hadAllFilesAccess = Environment.isExternalStorageManager();
        handlePermissionIntent(getIntent());

        buildUI();
        setupRetry();
        startServer();
        maybePromptAllFilesAccess();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handlePermissionIntent(intent);
        // 若 WebView 已就绪，直接尝试深链跳转；否则 pending 会在 onPageFinished 时消费。
        // 已经停在目标会话上时跳转是空操作, 漏掉的审批卡要靠对账补一次刷新。
        if (webView != null && pendingSessionId != null) {
            webView.evaluateJavascript(pendingDeepLinkJs(), v -> {
                if ("true".equals(v)) {
                    permReconcileGen++;
                    return;
                }
                schedulePromptReconcile();
            });
        } else {
            schedulePromptReconcile();
        }
    }

    private void handlePermissionIntent(Intent intent) {
        if (intent == null) return;
        String dir = intent.getStringExtra("opencode_directory");
        String sess = intent.getStringExtra("opencode_session");
        if (dir != null && !dir.isEmpty()) pendingDirectory = dir;
        if (sess != null && !sess.isEmpty()) pendingSessionId = sess;
        // 兼容旧横幅仅带 perm_id 的情况：不清除已有的 pending
        if (dir != null || sess != null) {
            Log.i("MainActivity", "deep link from perm: dir=" + dir + " sess=" + sess);
        }
    }

    private String pendingDeepLinkJs() {
        if (pendingDirectory == null && pendingSessionId == null) return "null";
        String sess = pendingSessionId != null ? pendingSessionId.replace("'", "\\'") : "";
        // 深链: 2.x 路由是 /server/<urlsafe-b64(serverUrl)>/session/<id>。
        // serverKey 就是连接 URL, 页面自身就是从它加载的, 所以直接取 location.origin,
        // 不必在 Java 侧再拼端口。无会话只有目录时不动当前页 (目录靠请求头透传)。
        return "(function(){try{"
                + "var s='" + sess + "';"
                + "if(!s)return false;"
                + "var b=btoa(location.origin)"
                + ".replace(/\\+/g,'-').replace(/\\//g,'_').replace(/=/g,'');"
                + "var target='/server/'+b+'/session/'+encodeURIComponent(s);"
                + "if(location.pathname!==target){location.href=target;return true;}"
                + "return false;"
                + "}catch(e){return false}})()";
    }

    /** server 快照里还有审批或提问、页面 1 秒后仍没有对应卡片 → 先再问一次 server, 确认后才刷新。
     *  快照在 SSE 健康时最多大约一分钟才更新, 页面里刚批完不能拿旧快照直接刷新。 */
    private void schedulePromptReconcile() {
        if (webView == null) return;
        final boolean permSnap = ServerService.lastPermState == ServerService.PERM_NONEMPTY;
        final boolean questionSnap = ServerService.lastQuestionState == ServerService.PERM_NONEMPTY;
        if (!permSnap && !questionSnap) return;
        final int gen = ++permReconcileGen;
        handler.postDelayed(() -> {
            if (gen != permReconcileGen || isFinishing() || isDestroyed() || webView == null) return;
            webView.evaluateJavascript(
                    "(function(){try{var p=document.querySelector('[data-kind=\"permission\"]')?1:0;"
                            + "var q=document.querySelector('[data-kind=\"question\"]')?2:0;"
                            + "return p+q}catch(e){return 0}})()",
                    v -> {
                        if (gen != permReconcileGen || isFinishing() || isDestroyed() || webView == null) {
                            return;
                        }
                        int flags = 0;
                        try {
                            flags = Integer.parseInt(v);
                        } catch (Exception ignored) {}
                        final boolean needPerm = permSnap && (flags & 1) == 0;
                        final boolean needQuestion = questionSnap && (flags & 2) == 0;
                        if (!needPerm && !needQuestion) return;
                        new Thread(() -> {
                            boolean stillPerm = false;
                            boolean stillQuestion = false;
                            if (needPerm) {
                                int state = ServerService.permStateOf(embedded.listPendingPermissions());
                                ServerService.lastPermState = state;
                                stillPerm = state == ServerService.PERM_NONEMPTY;
                            }
                            if (needQuestion) {
                                int state = ServerService.permStateOf(embedded.listPendingQuestions());
                                ServerService.lastQuestionState = state;
                                stillQuestion = state == ServerService.PERM_NONEMPTY;
                            }
                            if (!stillPerm && !stillQuestion) return;
                            runOnUiThread(() -> {
                                if (gen != permReconcileGen || isFinishing() || isDestroyed()
                                        || webView == null) {
                                    return;
                                }
                                Log.i("MainActivity", "pending prompt missing on page, reload");
                                permReconcileGen++;
                                resyncGen++;
                                webView.reload();
                            });
                        }, "opencode-prompt").start();
                    });
        }, PERM_CARD_GRACE_MS);
    }

    private FrameLayout contentRoot;
    private LinearLayout approvalHost;

    private void buildUI() {
        contentRoot = new FrameLayout(this);
        contentRoot.setBackgroundColor(0xFF0E1116);

        webView = new WebView(this);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        // 整页缩放会按错误宽度重排窄屏布局。代码块自己横向滚动, 不靠捏合放大。
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        // 响应式页面按 viewport meta 排版, 不再整体缩小适配 (字小/布局挤的主因之一)
        ws.setLoadWithOverviewMode(false);
        ws.setUseWideViewPort(true);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        ws.setMediaPlaybackRequiresUserGesture(false);
        // 白屏前底色与启动覆盖层一致, 避免 WebView 默认白色闪屏
        webView.setBackgroundColor(0xFF0E1116);

        // JS 桥: Web UI 里的悬浮 "LAN" 按钮点击后唤起原生设置对话框。
        // 桥只暴露 openSettings() 一个信号方法, 密码等敏感数据不经 JS 传递
        webView.addJavascriptInterface(new LanBridge(), "OcLan");
        // 远程调试 (仅 debug 包): chrome://inspect 或 CDP 可直连手机 WebView 排查注入问题
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                pageFailed = false;
                webViewUrl = url;
                progressBar.setProgress(5);
                progressBar.setVisibility(View.VISIBLE);
            }
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                progressBar.setVisibility(View.GONE);
                embedded.noteClientActivity();
                if (pageFailed) return;
                // 页面框架载入完成, 但 SPA 还在 hydration: 覆盖层等首屏有实质内容再撤,
                // 否则出现"覆盖层消失→白屏→UI 突然出现"的闪烁 (白屏投诉主因之一)
                view.evaluateJavascript(mobileCssJs(), null);
                waitForSpaReady();
                // 注入 "局域网访问": 挂在设置页签「服务器」(旧页仍认「通用」),
                // 底部追加开关和改密码。走 OcLan JS 桥。
                String lanJs = lanInjectJs();
                if (lanJs != null) {
                    view.evaluateJavascript(
                            lanJs.replace("__SERVER_URL__", embedded.serverUrl()), null);
                }
                // 聊天图片渲染: opencode 前端不渲染 tool 附件图, 这里轮询会话 API
                // 把 image/* 附件以 <img> 插到对应 tool 消息下 (按 data-timeline-part-id 定位)
                String imgJs = chatImagesJs();
                if (imgJs != null) {
                    view.evaluateJavascript(
                            imgJs.replace("__SERVER_URL__", embedded.serverUrl()), null);
                }
                // 僵尸审批卡自愈: server 重启会清空待批请求, 页面里的审批卡因收不到
                // permission.replied 而永久残留。脚本检测到卡 + 原生确认无待批后浮 pill,
                // 用户点一下 reload (同步 store 是内存态, 僵尸必消失)
                String healJs = permHealJs();
                if (healJs != null) {
                    view.evaluateJavascript(
                            healJs.replace("__SERVER_URL__", embedded.serverUrl()), null);
                }
                // 删除/更新请求补上目录参数。页面只在 GET 上带 directory,
                // 写请求会落到容器默认目录, 会话删不掉。
                String dirJs = directoryInjectJs();
                if (dirJs != null) {
                    view.evaluateJavascript(
                            dirJs.replace("__SERVER_URL__", embedded.serverUrl()), null);
                }
                // 触摸点菜单项后，补发的 click 会打在刚打开的确认框遮罩上，把弹窗立刻关掉
                String touchMenuJs = touchMenuInjectJs();
                if (touchMenuJs != null) {
                    view.evaluateJavascript(
                            touchMenuJs.replace("__SERVER_URL__", embedded.serverUrl()), null);
                }
                // 项目目录弹窗: 手机端没有 Tab 键进入子目录, 也没有"新建文件夹", 这里补上
                String drillJs = folderDrillJs();
                if (drillJs != null) {
                    view.evaluateJavascript(
                            drillJs.replace("__SERVER_URL__", embedded.serverUrl()), null);
                }
                // 附件修复: 点菜单「图片和文件」时直接走原生相册, 选完回注 File
                // (本机 WebView 的 input.click() 不触发 onShowFileChooser, chooser 被静默丢弃)
                String attachFixJs = attachFixJs();
                if (attachFixJs != null) {
                    view.evaluateJavascript(
                            attachFixJs.replace("__SERVER_URL__", embedded.serverUrl()), null);
                }
                // 输入栏刷新: 发送按钮左侧, SPA 重绘后轮询补回; 模型名过长时省略
                String refreshJs = refreshInjectJs();
                if (refreshJs != null) {
                    view.evaluateJavascript(
                            refreshJs.replace("__SERVER_URL__", embedded.serverUrl()), null);
                }
                // 深链：审批横幅点进来的目录/会话，切到对应项目并打开会话
                if (pendingDirectory != null || pendingSessionId != null) {
                    String deepJs = pendingDeepLinkJs();
                    if (deepJs != null && !"null".equals(deepJs)) {
                        view.evaluateJavascript(deepJs, null);
                    }
                    // 消费会话，其余目录保留给 shouldInterceptRequest 的头注入短期使用
                    pendingSessionId = null;
                    // 3s 后清掉 pendingDirectory，避免后续正常请求一直带旧目录
                    final String dirSnapshot = pendingDirectory;
                    if (dirSnapshot != null) {
                        new Handler(Looper.getMainLooper()).postDelayed(() -> {
                            if (dirSnapshot.equals(pendingDirectory)) pendingDirectory = null;
                        }, 3000);
                    }
                }
                // 页面切到这个会话后会自己画审批卡, 两次延迟检查把它对应的页内横幅撤掉
                handler.postDelayed(() -> reconcileBannersWithPage(), 1500);
                handler.postDelayed(() -> reconcileBannersWithPage(), 4000);
            }
            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                super.doUpdateVisitedHistory(view, url, isReload);
                // SPA 内部切换会话不会重新加载页面, 靠历史变更补一次检查
                handler.postDelayed(() -> reconcileBannersWithPage(), 1500);
            }
            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view,
                    android.webkit.WebResourceRequest request) {
                Uri u = request.getUrl();
                // 主文档: opencode Web UI 缺 viewport meta, 窄屏按桌面宽度排版导致
                // 布局错乱/字小。提交前把 meta 拼进 <head>; 任何失败返回 null 走原生加载
                if (request.isForMainFrame() && isLocalUrl(u)) {
                    // 配对换来的地址要由 WebView 自己打开，才能收下 Set-Cookie。
                    // 这里把响应读走再交回去，cookie 进不了页面。
                    String path = u.getPath();
                    if (path == null || !path.startsWith("/auth/connect/")) {
                        android.webkit.WebResourceResponse doc = injectViewport(u);
                        if (doc != null) return doc;
                    }
                }
                String path = u.getPath();
                // 只补 ghostty 光标; 不要代理全部 /assets/*
                // (主包 index-*.js 远超 2MB, 截断返回会让 SPA 白屏)
                if (path != null && path.startsWith("/assets/ghostty-web-")
                        && path.endsWith(".js") && isLocalUrl(u)) {
                    byte[] body = fetchAsset(u);
                    if (body != null) {
                        return new android.webkit.WebResourceResponse(
                                "text/javascript", "UTF-8",
                                new ByteArrayInputStream(body));
                    }
                }
                return null;
            }
            @Override
            public void onReceivedHttpAuthRequest(WebView view,
                    android.webkit.HttpAuthHandler handler, String host, String realm) {
                // 仅对本机 server 回应凭证，外部站点 401 不泄露密码
                String url = embedded.serverUrl();
                boolean localHost = "127.0.0.1".equals(host) || "localhost".equals(host);
                // serverUrl 形如 http://127.0.0.1:18888，端口也需匹配。
                // 并存包 (beta) 端口是 18889, 不能硬编码 — 直接从 serverUrl 解析实际端口
                boolean portOk = true;
                try {
                    int port = Uri.parse(url).getPort();
                    int serverPort = Uri.parse(embedded.serverUrl()).getPort();
                    portOk = port == -1 || port == serverPort;
                } catch (Exception ignored) {}
                if (localHost && portOk) {
                    handler.proceed(ServerManager.lanUsername(), embedded.lanPassword());
                } else {
                    handler.cancel();
                    Log.w("MainActivity", "auth rejected for foreign host: " + host);
                }
            }
            @Override
            public void onReceivedError(WebView view, android.webkit.WebResourceRequest request,
                    android.webkit.WebResourceError error) {
                super.onReceivedError(view, request, error);
                // 只处理主文档加载失败: 子资源 (图片/favicon 等) 失败不该盖错误页
                if (!request.isForMainFrame()) return;
                pageFailed = true;
                progressBar.setVisibility(View.GONE);
                error("内置服务器连接失败\n" + request.getUrl() +
                        "\n\n点击重试 (可先查看上方 server 日志)");
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                super.onProgressChanged(view, newProgress);
                if (newProgress >= 100) {
                    progressBar.setVisibility(View.GONE);
                } else {
                    progressBar.setProgress(newProgress);
                    progressBar.setVisibility(View.VISIBLE);
                }
            }
            // WebView 默认不实现 JS 对话框: alert 直接丢弃, confirm/prompt 恒返回取消值。
            // 上游任何依赖原生弹窗的流程 (删除确认等) 在此之前都是"点了没反应"。
            @Override
            public boolean onJsAlert(WebView view, String url, String message,
                    final android.webkit.JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok,
                                (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.confirm())
                        .setCancelable(true)
                        .show();
                return true;
            }
            @Override
            public boolean onJsConfirm(WebView view, String url, String message,
                    final android.webkit.JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok,
                                (d, w) -> result.confirm())
                        .setNegativeButton(android.R.string.cancel,
                                (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .setCancelable(true)
                        .show();
                return true;
            }
            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue,
                    final android.webkit.JsPromptResult result) {
                final android.widget.EditText input = new android.widget.EditText(MainActivity.this);
                input.setText(defaultValue == null ? "" : defaultValue);
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setView(input)
                        .setPositiveButton(android.R.string.ok,
                                (d, w) -> result.confirm(input.getText().toString()))
                        .setNegativeButton(android.R.string.cancel,
                                (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .setCancelable(true)
                        .show();
                return true;
            }
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb,
                    FileChooserParams params) {
                // 上一次弹窗还没返回时, 先通知它取消
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                    filePathCallback = null;
                }
                filePathCallback = cb;
                pendingFileChooser = true;
                skipResyncOnce = true;
                lastChooserElapsed = SystemClock.elapsedRealtime();
                Intent launch = buildFileChooserIntent(params);
                try {
                    startActivityForResult(launch, FILECHOOSER_RESULT_CODE);
                    return true;
                } catch (Exception e) {
                    // 选择器启动失败时退回 WebView 自带的文档选择
                    try {
                        startActivityForResult(params.createIntent(), FILECHOOSER_RESULT_CODE);
                        return true;
                    } catch (Exception e2) {
                        filePathCallback.onReceiveValue(null);
                        filePathCallback = null;
                        return false;
                    }
                }
            }
        });

        contentRoot.addView(webView);

        // 顶部细进度条 (Web UI 页面加载)
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgressTintList(android.content.res.ColorStateList.valueOf(0xFF3FB950));
        progressBar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0x333FB950));
        FrameLayout.LayoutParams pbp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(3));
        pbp.gravity = android.view.Gravity.TOP;
        progressBar.setLayoutParams(pbp);
        progressBar.setVisibility(View.GONE);
        contentRoot.addView(progressBar);

        // 启动覆盖层: 渐变底 + Logo + 状态
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF161B22, 0xFF0D1117});
        startupOverlay = new FrameLayout(this);
        startupOverlay.setBackground(bg);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(40), 0, dp(40), 0);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        blp.gravity = android.view.Gravity.CENTER;
        box.setLayoutParams(blp);

        ImageView logo = new ImageView(this);
        logo.setImageDrawable(getPackageManager().getApplicationIcon(getApplicationInfo()));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(dp(84), dp(84));
        logo.setLayoutParams(llp);
        box.addView(logo);

        TextView title = new TextView(this);
        title.setText("OpenCode");
        title.setTextSize(26);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setTextColor(0xFFE6EDF3);
        title.setGravity(android.view.Gravity.CENTER);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(24);
        title.setLayoutParams(tlp);
        box.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("AI 编程助手 · 内置 Linux 环境");
        subtitle.setTextSize(13);
        subtitle.setTextColor(0xFF8B949E);
        subtitle.setGravity(android.view.Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(6);
        subtitle.setLayoutParams(slp);
        box.addView(subtitle);

        spinner = new ProgressBar(this);
        spinner.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(0xFF3FB950));
        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        spinLp.topMargin = dp(32);
        spinLp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        spinner.setLayoutParams(spinLp);
        box.addView(spinner);

        statusView = new TextView(this);
        statusView.setTextSize(13);
        statusView.setTextColor(0xFF8B949E);
        statusView.setGravity(android.view.Gravity.CENTER);
        statusView.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams sllp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sllp.topMargin = dp(20);
        statusView.setLayoutParams(sllp);
        box.addView(statusView);

        startupOverlay.addView(box);
        contentRoot.addView(startupOverlay);

        setContentView(contentRoot);
    }

    /** 页面顶部的审批条。系统在本应用处于前台时不弹横幅，按钮仍直接回复。
     *  页面自己已经画出审批卡 (当前正看着这个会话) 时不再叠加: 延迟 1 秒等页面渲染,
     *  再问一次服务端该请求是否仍待处理 + 页面里有没有审批卡。 */
    public void show(String id, String title, String text, String dir, String session) {
        if (id == null || id.isEmpty()) return;
        handler.postDelayed(() -> {
            if (!ServerService.isApprovalOpen(id)) return;
            WebView wv = webView;
            if (wv == null) {
                addApprovalCard(id, title, text, dir, session);
                return;
            }
            wv.evaluateJavascript("(function(){try{return document.querySelector('[data-kind=\"permission\"]')?'1':'0'}catch(e){return '0'}})()", v -> {
                if (v != null && v.contains("1")) return;
                addApprovalCard(id, title, text, dir, session);
            });
        }, 1000);
    }

    /** 页面已经画出对应审批卡后撤掉页内横幅, 避免同一件事两套 UI。
     *  正文是 "AI 请求: <命令>", 页面卡里显示的正是命令本身, 用命令片段匹配 */
    private void reconcileBannersWithPage() {
        WebView wv = webView;
        if (wv == null) return;
        for (String[] r : ServerService.openApprovalRows()) {
            final String id = r[0];
            String text = r[2] == null ? "" : r[2];
            String needle = text.startsWith("AI 请求: ") ? text.substring(7) : text;
            if (needle.trim().isEmpty()) continue;
            wv.evaluateJavascript(
                    "(function(){try{return document.body&&document.body.innerText.indexOf("
                            + org.json.JSONObject.quote(needle) + ")>=0?'1':'0'}catch(e){return '0'}})()",
                    v -> {
                        if (v != null && v.contains("1")) ServerService.retractApproval(id);
                    });
        }
    }

    private void addApprovalCard(String id, String title, String text, String dir, String session) {        if (!ServerService.isApprovalOpen(id)) return;
        if (contentRoot == null) return;
        if (approvalHost == null) {
            approvalHost = new LinearLayout(this);
            approvalHost.setOrientation(LinearLayout.VERTICAL);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = android.view.Gravity.TOP;
            lp.topMargin = dp(8);
            lp.leftMargin = dp(12);
            lp.rightMargin = dp(12);
            approvalHost.setLayoutParams(lp);
            contentRoot.addView(approvalHost);
        }
        View existing = approvalHost.findViewWithTag(id);
        if (existing != null) {
            setTreeClickable(existing, true);
            approvalHost.bringToFront();
            return;
        }
        approvalHost.addView(approvalCard(id, title, text, dir, session));
        approvalHost.bringToFront();
    }

    public void dismiss(String id) {
        runOnUiThread(() -> {
            if (approvalHost == null || id == null) return;
            View card = approvalHost.findViewWithTag(id);
            if (card != null) approvalHost.removeView(card);
        });
    }

    public void dismissAll() {
        runOnUiThread(() -> {
            if (approvalHost != null) approvalHost.removeAllViews();
        });
    }

    private View approvalCard(String id, String title, String text, String dir, String session) {
        LinearLayout card = new LinearLayout(this);
        card.setTag(id);
        card.setClickable(true);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF2FFFFFF);
        bg.setCornerRadius(dp(16));
        card.setBackground(bg);
        card.setElevation(dp(10));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(8);
        card.setLayoutParams(clp);

        TextView heading = new TextView(this);
        heading.setText("需要批准 · " + (title == null ? "" : title));
        heading.setTextColor(0xFF111111);
        heading.setTextSize(15);
        heading.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        card.addView(heading);

        TextView body = new TextView(this);
        body.setText(text == null ? "" : text);
        body.setTextColor(0xFF333333);
        body.setTextSize(13);
        body.setMaxLines(3);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(4);
        body.setLayoutParams(blp);
        card.addView(body);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.END);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(10);
        row.setLayoutParams(rlp);
        TextView reject = approvalChip("拒绝", 0xFFC0392B);
        TextView approve = approvalChip("批准", 0xFF1F8A3B);
        reject.setOnClickListener(v -> {
            reject.setClickable(false);
            approve.setClickable(false);
            sendApproval(id, "reject", dir, session);
        });
        approve.setOnClickListener(v -> {
            approve.setClickable(false);
            reject.setClickable(false);
            sendApproval(id, "once", dir, session);
        });
        row.addView(reject);
        row.addView(approve);
        card.addView(row);
        return card;
    }

    private TextView approvalChip(String label, int color) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(0xFFFFFFFF);
        tv.setTextSize(14);
        tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(18), dp(8), dp(18), dp(8));
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(20));
        tv.setBackground(d);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(8);
        tv.setLayoutParams(lp);
        return tv;
    }

    private void setTreeClickable(View v, boolean clickable) {
        v.setClickable(clickable);
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) setTreeClickable(g.getChildAt(i), clickable);
        }
    }

    private void sendApproval(String id, String reply, String dir, String session) {
        Intent i = new Intent(this, ServerService.class).setAction(ServerService.ACTION_PERM_REPLY);
        i.putExtra("perm_id", id);
        i.putExtra("perm_reply", reply);
        if (dir != null && !dir.isEmpty()) i.putExtra("perm_dir", dir);
        if (session != null && !session.isEmpty()) i.putExtra("perm_session", session);
        startService(i);
    }

    /** 显示启动覆盖层 */
    private void showOverlay() {
        startupOverlay.setVisibility(View.VISIBLE);
    }

    /** 加载中状态: 转圈 + 文案 */
    private void busy(String text) {
        showOverlay();
        spinner.setVisibility(View.VISIBLE);
        statusView.setText(text);
    }

    /** 错误状态: 停转圈, 显示错误文案 (点击覆盖层重试) */
    private void error(String text) {
        showOverlay();
        spinner.setVisibility(View.GONE);
        statusView.setText(text);
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 打开即进入: 后台服务仍在跑则直接连上, 否则异步启动内置 server; UI 一直显示过渡状态 */
    private void startServer() {
        if (embedded.isRunning()) {
            // 上次的后台服务还在跑, 直接连上, 不再等待
            ensureServerService();
            load();
            return;
        }
        embeddedConnect();
    }

    /** 内置模式: 异步启动内嵌 server, 阶段进度实时显示, 就绪后自动载入 UI */
    private void embeddedConnect() {
        if (!embedded.isSupported()) {
            error("当前设备不是 arm64, 无法使用内置服务器。\n\n点击重试");
            return;
        }
        if (!embedded.hasEmbeddedBinary()) {
            error("APK 未包含内置 opencode 运行环境。\n\n点击重试");
            return;
        }
        ensureServerService();
        ensureNotificationPermission();
        embedded.start((ok, msg) -> {
            // "已在运行"/"正在启动中" 是并发启动时的正常返回值, 不视为失败
            if (ok || (msg != null && (msg.contains("已在运行") || msg.contains("正在启动中")))) {
                maybePromptBatteryOptimization();
                pollHealth(120);
            } else {
                error("内置服务器启动失败\n" + msg + "\n\n" +
                        "日志:\n" + embedded.getLogTail(1500) + "\n\n点击重试");
            }
        }, stage -> runOnUiThread(() -> {
            busy(stage + "\n\n首次启动约需 30 秒~1 分钟, 请稍候");
        }));
    }

    private void safeExecute(Runnable r) {
        try {
            pingExecutor.execute(r);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            Log.w("MainActivity", "executor rejected: " + e.getMessage());
        }
    }

    /** 每 0.5s ping 一次内置 server (500ms 粒度比 1s 平均早发现就绪约 0.25s)。
     *  最多 seconds 秒 (首次启动含解压+加载 192MB 二进制, 放宽到 2 分钟) */
    private void pollHealth(final int seconds) {
        if (!polling.compareAndSet(false, true)) return;
        busy("OpenCode 服务启动中...\n\n正在等待就绪, 请稍候");
        final int[] waited = {0};
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (!polling.get()) return;
                final Runnable self = this;
                safeExecute(() -> {
                    // 上一轮 ping 还没回来就跳过本轮 (弱网超时堆积防护)
                    if (!pingInFlight.compareAndSet(false, true)) {
                        handler.postDelayed(self, 500);
                        return;
                    }
                    boolean ok;
                    try {
                        ok = ping(embedded.serverUrl());
                    } finally {
                        pingInFlight.set(false);
                    }
                    runOnUiThread(() -> {
                        if (ok) {
                            polling.set(false);
                            safeExecute(() -> {
                                boolean fixed = embedded.autoFixModel();
                                runOnUiThread(() -> {
                                    if (fixed) {
                                        Log.i("MainActivity", "model fixed, restarting server");
                                        embedded.stop();
                                        embedded.start((ok2, msg2) -> {
                                            if (ok2) pollHealth(120);
                                            else error("服务重启失败\n" + msg2 + "\n\n点击重试");
                                        }, null);
                                    } else {
                                        load();
                                    }
                                });
                            });
                        } else if (waited[0] >= seconds * 2) {
                            polling.set(false);
                            error("内置服务器启动超时\n\n日志:\n" +
                                    embedded.getLogTail(2000) + "\n\n点击重试");
                        } else {
                            waited[0]++;
                            handler.postDelayed(this, 500);
                        }
                    });
                });
            }
        });
    }

    private void load() {
        busy("正在加载界面...");
        // Activity 可能在 ping 返回前后被销毁 (webView 已置空), 此时不能再碰
        if (webView == null) return;
        safeExecute(() -> {
            final String cookie = embedded.browserSessionCookie();
            runOnUiThread(() -> {
                if (webView == null) return;
                if (cookie != null) {
                    android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
                    cm.setAcceptCookie(true);
                    cm.setAcceptThirdPartyCookies(webView, true);
                    cm.setCookie(embedded.serverUrl(), cookie);
                    cm.flush();
                }
                // 冷启动回到上次离开的那一页 (审批随 server 重启失效, 但人得回到那条会话里接着发);
                // 审批横幅深链例外: 目标页由 onPageFinished 里的 pendingDeepLinkJs 决定
                String path = pendingSessionId != null || pendingDirectory != null
                        ? "" : prefs.getString(KEY_LAST_PAGE_PATH, "");
                webView.loadUrl(embedded.serverUrl() + path);
            });
        });
    }

    /** 记下离开时的 SPA 路由 (pushState 后 getUrl 即为当前页), 供 load() 回来时用 */
    private void rememberLastPage() {
        if (webView == null) return;
        String url = webView.getUrl();
        if (url == null) return;
        Uri u = Uri.parse(url);
        if (!isLocalUrl(u)) return;
        String path = u.getPath() == null ? "" : u.getPath();
        if (u.getQuery() != null) path += "?" + u.getQuery();
        if (path.isEmpty() || path.equals("/")) {
            prefs.edit().remove(KEY_LAST_PAGE_PATH).apply();
        } else {
            prefs.edit().putString(KEY_LAST_PAGE_PATH, path).apply();
        }
    }

    /** 点击覆盖层/状态文字重试 */
    private void setupRetry() {
        View.OnClickListener retry = v -> {
            if (embedded.isStarting()) {
                // 正在启动中, 不要打断, 重新等一轮
                pollHealth(120);
            } else {
                embedded.stop();
                embeddedConnect();
            }
        };
        startupOverlay.setOnClickListener(retry);
        statusView.setOnClickListener(retry);
    }

    /** 文件选择器结果回传: 单选/多选均支持, 取消则返回 null */
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == PICK_FILES_JS_CODE) {
            pendingFileChooser = false;
            if (resultCode == RESULT_OK) deliverPickedFiles(data);
            return;
        }
        if (requestCode != FILECHOOSER_RESULT_CODE) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }
        pendingFileChooser = false;
        if (filePathCallback == null) return;
        Uri[] results = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                int n = data.getClipData().getItemCount();
                results = new Uri[n];
                for (int i = 0; i < n; i++) {
                    results[i] = data.getClipData().getItemAt(i).getUri();
                }
            } else if (data.getData() != null) {
                results = new Uri[]{data.getData()};
            }
        }
        filePathCallback.onReceiveValue(results);
        filePathCallback = null;
    }

    /**
     * 原生相册选择结果: 压缩成 JPEG + base64 后交给页面脚本注入 composer。
     * 走 WebView 自身 chooser 的机型根本到不了这里; 本机 chooser 被 ROM 吞掉,
     * 只能由页面 tap 菜单项时主动调 OcLan.pickFiles()。
     */
    private void deliverPickedFiles(Intent data) {
        java.util.List<Uri> uris = new java.util.ArrayList<>();
        try {
            if (data.getClipData() != null) {
                int n = data.getClipData().getItemCount();
                for (int i = 0; i < n; i++) uris.add(data.getClipData().getItemAt(i).getUri());
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
        } catch (Exception ignored) {
        }
        if (uris.isEmpty()) return;
        org.json.JSONArray arr = new org.json.JSONArray();
        long totalBytes = 0;
        boolean tooLarge = false;
        for (int i = 0; i < uris.size(); i++) {
            try {
                Uri u = uris.get(i);
                String mime = getContentResolver().getType(u);
                String name = queryDisplayName(u);
                if (name == null || name.trim().isEmpty()) name = "file_" + (i + 1);
                byte[] bytes = null;
                boolean animatedOrVector = "image/gif".equals(mime) || "image/svg+xml".equals(mime);
                if (mime != null && mime.startsWith("image/") && !animatedOrVector) {
                    bytes = compressToJpeg(u, 1568, 85);
                    if (bytes != null) {
                        int dot = name.lastIndexOf('.');
                        if (dot > 0) name = name.substring(0, dot);
                        name = name + ".jpg";
                        mime = "image/jpeg";
                    }
                }
                if (bytes == null) {
                    bytes = readAllBytes(u, 8 * 1024 * 1024);
                    if (bytes == null) {
                        tooLarge = true;
                        continue;
                    }
                    if (mime == null || mime.trim().isEmpty()) mime = "application/octet-stream";
                }
                // evaluateJavascript 的字符串要过 IPC, 加个总闸防止超大附件把传输卡死
                totalBytes += bytes.length;
                if (totalBytes > 20L * 1024 * 1024) {
                    tooLarge = true;
                    break;
                }
                arr.put(new org.json.JSONObject()
                        .put("name", name)
                        .put("mime", mime)
                        .put("data", android.util.Base64.encodeToString(
                                bytes, android.util.Base64.NO_WRAP)));
            } catch (Exception ignored) {
            }
        }
        if (tooLarge) {
            android.widget.Toast.makeText(this, "部分文件过大, 已跳过 (单个最大 8MB)",
                    android.widget.Toast.LENGTH_LONG).show();
        }
        if (arr.length() == 0) return;
        try {
            webView.evaluateJavascript(
                    "window.__ocPickedFiles && window.__ocPickedFiles(" + arr + ");", null);
        } catch (Exception e) {
            android.widget.Toast.makeText(this, "附件注入失败",
                    android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    /** 解码 + 纠正 EXIF 方向 + 缩放到 maxDim 内, 压成 JPEG */
    private byte[] compressToJpeg(Uri uri, int maxDim, int quality) {
        try {
            android.graphics.BitmapFactory.Options bounds =
                    new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) return null;
                android.graphics.BitmapFactory.decodeStream(in, null, bounds);
            }
            int w = bounds.outWidth, h = bounds.outHeight;
            if (w <= 0 || h <= 0) return null;
            int sample = 1;
            while (Math.max(w / sample, h / sample) > maxDim * 2) sample *= 2;
            android.graphics.BitmapFactory.Options opts =
                    new android.graphics.BitmapFactory.Options();
            opts.inSampleSize = sample;
            android.graphics.Bitmap bmp;
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) return null;
                bmp = android.graphics.BitmapFactory.decodeStream(in, null, opts);
            }
            if (bmp == null) return null;
            int rotate = 0;
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                if (in != null) {
                    android.media.ExifInterface exif = new android.media.ExifInterface(in);
                    int o = exif.getAttributeInt(
                            android.media.ExifInterface.TAG_ORIENTATION,
                            android.media.ExifInterface.ORIENTATION_NORMAL);
                    if (o == android.media.ExifInterface.ORIENTATION_ROTATE_90) rotate = 90;
                    else if (o == android.media.ExifInterface.ORIENTATION_ROTATE_180) rotate = 180;
                    else if (o == android.media.ExifInterface.ORIENTATION_ROTATE_270) rotate = 270;
                }
            } catch (Exception ignored) {
            }
            float scale = Math.min(1f, (float) maxDim / Math.max(bmp.getWidth(), bmp.getHeight()));
            int tw = Math.max(1, Math.round(bmp.getWidth() * scale));
            int th = Math.max(1, Math.round(bmp.getHeight() * scale));
            android.graphics.Bitmap scaled =
                    android.graphics.Bitmap.createScaledBitmap(bmp, tw, th, true);
            if (scaled != bmp) bmp.recycle();
            android.graphics.Matrix m = new android.graphics.Matrix();
            if (rotate != 0) m.postRotate(rotate);
            android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(
                    scaled, 0, 0, scaled.getWidth(), scaled.getHeight(), m, true);
            if (out != scaled) scaled.recycle();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            out.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, bos);
            out.recycle();
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    /** 读整个文件; 超过 max 字节返回 null (太大不适合走 base64 注入) */
    private byte[] readAllBytes(Uri uri, int max) {
        try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bos.size() + n > max) return null;
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private String queryDisplayName(Uri uri) {
        try (android.database.Cursor c = getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * 组装文件选择 Intent:
     * Web UI 的 accept 是一长串混合类型 (图片/PDF/文本/代码), WebView 生成的选择器
     * 在部分 ROM 上只开文档界面, 相册里的图片不可见。页面要图片时改为
     * 系统相册选择器 (Android 13+ 的 photo picker) 为主, 文档选择作为备选。
     */
    private Intent buildFileChooserIntent(WebChromeClient.FileChooserParams params) {
        boolean wantsImage = false;
        try {
            String[] types = params.getAcceptTypes();
            if (types != null) {
                for (String t : types) {
                    if (t == null) continue;
                    String s = t.trim().toLowerCase();
                    if (s.isEmpty()) continue;
                    if (s.equals("*/*") || s.startsWith("image/")) {
                        wantsImage = true;
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        boolean multiple = false;
        try {
            multiple = params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE;
        } catch (Exception ignored) {
        }
        Intent documents = null;
        try {
            documents = params.createIntent();
        } catch (Exception ignored) {
        }
        if (!wantsImage) {
            if (documents != null) return documents;
            Intent any = new Intent(Intent.ACTION_GET_CONTENT);
            any.addCategory(Intent.CATEGORY_OPENABLE);
            any.setType("*/*");
            return any;
        }
        Intent photos = photoPickerIntent(multiple);
        if (documents == null) return photos;
        // 图片为主入口, 文档界面收进 chooser 的"其他"里
        Intent chooser = Intent.createChooser(photos, "选择图片或文件");
        chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{documents});
        return chooser;
    }

    /** 系统相册: Android 13+ 用 photo picker, 低版本退回 image/* 的 GET_CONTENT */
    private Intent photoPickerIntent(boolean multiple) {
        if (Build.VERSION.SDK_INT >= 33) {
            Intent pick = new Intent(MediaStore.ACTION_PICK_IMAGES);
            if (multiple) {
                pick.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 20);
            }
            if (pick.resolveActivity(getPackageManager()) != null) return pick;
        }
        return fallbackImageIntent(multiple);
    }

    private Intent fallbackImageIntent(boolean multiple) {
        Intent get = new Intent(Intent.ACTION_GET_CONTENT);
        get.addCategory(Intent.CATEGORY_OPENABLE);
        get.setType("image/*");
        if (multiple) get.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        return get;
    }

    // ------------------------------------------------------------------
    // 所有文件访问 (写固定项目目录 /sdcard/opencode 需要) — 启动时弹窗授权
    // ------------------------------------------------------------------

    /** 未授予"所有文件访问"权限时, 首次启动弹窗引导授权; 拒绝则回退 app 专属目录 */
    private void maybePromptAllFilesAccess() {
        if (Environment.isExternalStorageManager()) return;
        new AlertDialog.Builder(this)
                .setTitle("使用公开项目目录")
                .setMessage("项目目录固定为 /sdcard/opencode (卸载 App 不丢失)。\n\n" +
                        "写该目录需要「所有文件访问」权限, 请前往系统设置授予。\n\n" +
                        "若暂不授权, 将使用 App 专属目录 (卸载会删除)。")
                .setCancelable(true)
                .setPositiveButton("去授权", (d, w) -> requestAllFilesAccess())
                .setNegativeButton("暂不", (d, w) -> d.dismiss())
                .show();
    }

    private void requestAllFilesAccess() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
        }
    }

    // ------------------------------------------------------------------
    // 息屏后台运行: 前台服务保活 + 唤醒锁 + 电池优化豁免
    // ------------------------------------------------------------------

    /** 启动前台保活服务 (通知栏常驻 + PARTIAL_WAKE_LOCK 息屏不休眠) */
    private void ensureServerService() {
        Intent i = new Intent(this, ServerService.class);
        i.setAction(ServerService.ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Exception e) {
            // 通知权限被拒等, 忽略 (服务仍能跑, 只是看不到通知)
        }
    }

    /** Android 13+ 通知需要运行时权限, 否则前台服务通知不显示 */
    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1002);
        }
    }

    /** 关闭系统对应用的电池优化, 防止息屏后 Doze 中断长任务 (只引导一次) */
    private void maybePromptBatteryOptimization() {
        if (Build.VERSION.SDK_INT < 23) return;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm.isIgnoringBatteryOptimizations(getPackageName())) return;
        if (prefs.getBoolean("battery_opt_prompted", false)) return;
        prefs.edit().putBoolean("battery_opt_prompted", true).apply();
        new AlertDialog.Builder(this)
                .setTitle("允许后台运行")
                .setMessage("为保证息屏后长任务不被系统中断, 请对本应用关闭电池优化。\n\n" +
                        "小米/OPPO 等手机还可在「设置 → 应用 → 电池/自启动」允许后台运行, 效果更好。")
                .setPositiveButton("去设置", (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Exception e) {
                        startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    }
                })
                .setNegativeButton("暂不", (d, w) -> d.dismiss())
                .show();
    }

    // ------------------------------------------------------------------
    // 局域网访问设置 (Web UI 悬浮按钮 → JS 桥 → 原生对话框)
    // ------------------------------------------------------------------

    private class LanBridge {
        private boolean guard() {
            String u = webViewUrl;
            if (u == null) return false;
            try {
                Uri uri = Uri.parse(u);
                Uri srv = Uri.parse(embedded.serverUrl());
                String h = uri.getHost();
                String sh = srv.getHost();
                int p = uri.getPort();
                int sp = srv.getPort();
                return h != null && h.equals(sh) && p == sp;
            } catch (Exception e) {
                return false;
            }
        }

        @android.webkit.JavascriptInterface
        public String info() {
            if (!guard()) return "{}";
            try {
                return new org.json.JSONObject()
                        .put("enabled", embedded.isLanEnabled())
                        .put("url", embedded.lanUrl())
                        .put("user", ServerManager.lanUsername())
                        .put("password", embedded.lanPassword())
                        .toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @android.webkit.JavascriptInterface
        public void setEnabled(boolean on) {
            if (!guard()) return;
            runOnUiThread(() -> {
                embedded.setLanEnabled(on);
                restartServerSoon();
            });
        }

        @android.webkit.JavascriptInterface
        public void setPassword(String pw) {
            if (!guard() || pw == null) return;
            final String v = pw.trim();
            runOnUiThread(() -> {
                if (v.length() < 6 || v.length() > 64) {
                    android.widget.Toast.makeText(MainActivity.this,
                            "密码长度需 6~64 位", android.widget.Toast.LENGTH_SHORT).show();
                    return;
                }
                embedded.setLanPassword(v);
                restartServerSoon();
            });
        }

        /** 待批请求三态 (-1 未知 / 0 确认无待批 / 1 有待批), 供页面内僵尸审批卡自愈:
         *  server 确认空但页面还挂着审批卡 = 请求已随 server 重启消失, 卡是僵尸。 */
        @android.webkit.JavascriptInterface
        public int pendingPermissionState() {
            if (!guard()) return -1;
            try {
                return ServerService.lastPermState;
            } catch (Exception e) {
                return -1;
            }
        }

        @android.webkit.JavascriptInterface
        public void copy() {
            if (!guard()) return;
            runOnUiThread(() -> {
                String url = embedded.lanUrl();
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("opencode-lan",
                        (url.isEmpty() ? "(未获取到 IP)" : url) + "\n"
                                + ServerManager.lanUsername() + " / " + embedded.lanPassword()));
                android.widget.Toast.makeText(MainActivity.this, "已复制",
                        android.widget.Toast.LENGTH_SHORT).show();
            });
        }


        /** WebView 自己最近是否触发过文件选择 (部分 ROM 会静默丢弃, 页面据此决定是否走原生桥) */
        @android.webkit.JavascriptInterface
        public boolean chooserSeenRecently() {
            if (!guard()) return false;
            return SystemClock.elapsedRealtime() - lastChooserElapsed < 2500;
        }

        /** 页面请求拉起选择器 (图片走相册, 其他文件走文档); 选完回注 __ocPickedFiles */
        @android.webkit.JavascriptInterface
        public boolean pickFiles() {
            if (!guard()) return false;
            runOnUiThread(() -> {
                if (SystemClock.elapsedRealtime() - lastChooserElapsed < 2500) return;
                skipResyncOnce = true;
                // 直接用文档选择器: 它本身就能选图片和其他文件, 不需要先问"图片还是文件"
                Intent it = new Intent(Intent.ACTION_GET_CONTENT);
                it.addCategory(Intent.CATEGORY_OPENABLE);
                it.setType("*/*");
                it.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    startActivityForResult(it, PICK_FILES_JS_CODE);
                } catch (Exception e) {
                    android.widget.Toast.makeText(MainActivity.this, "无法打开文件选择器",
                            android.widget.Toast.LENGTH_SHORT).show();
                }
            });
            return true;
        }

        /** 目录弹窗里"新建"项目文件夹: 原生输入名字, 建好后页面自动选中打开 */
        @android.webkit.JavascriptInterface
        public boolean newProjectFolder(String basePath) {
            if (!guard()) return false;
            String base = basePath == null ? "" : basePath.trim();
            if (!base.equals("/workspace") && !base.startsWith("/workspace/")) return false;
            final String parent = base.endsWith("/") ? base : base + "/";
            runOnUiThread(() -> {
                android.widget.EditText edit = new android.widget.EditText(MainActivity.this);
                edit.setSingleLine(true);
                edit.setHint("文件夹名 (如 my-app)");
                android.widget.FrameLayout box = new android.widget.FrameLayout(MainActivity.this);
                int pad = dp(20);
                box.setPadding(pad, dp(8), pad, 0);
                box.addView(edit, new android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT));
                AlertDialog dlg = new AlertDialog.Builder(MainActivity.this)
                        .setTitle("新建项目文件夹")
                        .setView(box)
                        .setNegativeButton("取消", null)
                        .setPositiveButton("创建", (d, w) -> {
                            String name = edit.getText().toString().trim();
                            if (name.isEmpty() || name.length() > 64
                                    || name.equals(".") || name.equals("..")
                                    || name.matches(".*[/\\\\:*?\"<>|].*")) {
                                android.widget.Toast.makeText(MainActivity.this,
                                        "名字不合法", android.widget.Toast.LENGTH_SHORT).show();
                                return;
                            }
                            String serverPath = parent + name;
                            try {
                                java.io.File target = new java.io.File(
                                        embedded.hostProjectsDir(),
                                        serverPath.substring("/workspace/".length()));
                                boolean ok = target.isDirectory() || target.mkdirs();
                                if (!ok) {
                                    android.widget.Toast.makeText(MainActivity.this,
                                            "创建失败", android.widget.Toast.LENGTH_SHORT).show();
                                    return;
                                }
                                webView.evaluateJavascript(
                                        "window.__ocFolderCreated && window.__ocFolderCreated("
                                                + org.json.JSONObject.quote(serverPath) + ");", null);
                            } catch (Exception e) {
                                android.widget.Toast.makeText(MainActivity.this,
                                        "创建失败", android.widget.Toast.LENGTH_SHORT).show();
                            }
                        })
                        .create();
                dlg.getWindow().setSoftInputMode(
                        android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
                dlg.show();
            });
            return true;
        }
    }

    private String lanInjectJsCache;
    private String chatImagesJsCache;
    private String mobileCssCache;
    private String permHealJsCache;
    private String refreshJsCache;
    private String directoryJsCache;
    private String touchMenuJsCache;
    private String attachFixJsCache;
    private String folderDrillJsCache;

    /** 读取注入脚本 (assets/inject/lan.js), 缺失时返回 null 静默跳过 */
    private String lanInjectJs() {
        if (lanInjectJsCache != null) return lanInjectJsCache.isEmpty() ? null : lanInjectJsCache;
        try (InputStream in = getAssets().open("inject/lan.js")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            lanInjectJsCache = bos.toString("UTF-8");
        } catch (Exception e) {
            lanInjectJsCache = "";
        }
        return lanInjectJsCache.isEmpty() ? null : lanInjectJsCache;
    }

    /** 读取注入脚本 (assets/inject/chat-images.js): 把 tool 附件图片渲染进聊天 DOM */
    private String chatImagesJs() {
        if (chatImagesJsCache != null) return chatImagesJsCache.isEmpty() ? null : chatImagesJsCache;
        try (InputStream in = getAssets().open("inject/chat-images.js")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            chatImagesJsCache = bos.toString("UTF-8");
        } catch (Exception e) {
            chatImagesJsCache = "";
        }
        return chatImagesJsCache.isEmpty() ? null : chatImagesJsCache;
    }

    /** 读取注入脚本 (assets/inject/permission-heal.js): 僵尸审批卡检测 + 刷新 pill */
    private String permHealJs() {
        if (permHealJsCache != null) return permHealJsCache.isEmpty() ? null : permHealJsCache;
        try (InputStream in = getAssets().open("inject/permission-heal.js")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            permHealJsCache = bos.toString("UTF-8");
        } catch (Exception e) {
            permHealJsCache = "";
        }
        return permHealJsCache.isEmpty() ? null : permHealJsCache;
    }

    /** 读取注入脚本 (assets/inject/directory.js): 写请求补上会话所在目录 */
    private String directoryInjectJs() {
        if (directoryJsCache != null) return directoryJsCache.isEmpty() ? null : directoryJsCache;
        try (InputStream in = getAssets().open("inject/directory.js")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(2048);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            directoryJsCache = bos.toString("UTF-8");
        } catch (Exception e) {
            directoryJsCache = "";
        }
        return directoryJsCache.isEmpty() ? null : directoryJsCache;
    }

    /** 读取注入脚本 (assets/inject/touch-menu.js): 丢掉菜单项触摸后补发的 click */
    private String touchMenuInjectJs() {
        if (touchMenuJsCache != null) return touchMenuJsCache.isEmpty() ? null : touchMenuJsCache;
        try (InputStream in = getAssets().open("inject/touch-menu.js")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(2048);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            touchMenuJsCache = bos.toString("UTF-8");
        } catch (Exception e) {
            touchMenuJsCache = "";
        }
        return touchMenuJsCache.isEmpty() ? null : touchMenuJsCache;
    }

    /** 读取注入脚本 (assets/inject/folder-drill.js): 目录弹窗加"进入下一级/新建文件夹" */
    private String folderDrillJs() {
        if (folderDrillJsCache != null) return folderDrillJsCache.isEmpty() ? null : folderDrillJsCache;
        try (InputStream in = getAssets().open("inject/folder-drill.js")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(2048);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            folderDrillJsCache = bos.toString("UTF-8");
        } catch (Exception e) {
            folderDrillJsCache = "";
        }
        return folderDrillJsCache.isEmpty() ? null : folderDrillJsCache;
    }

    /** 读取注入脚本 (assets/inject/attach-fix.js): 附件入口改走原生相册 (绕开被 ROM 吞掉的 chooser) */
    private String attachFixJs() {
        if (attachFixJsCache != null) return attachFixJsCache.isEmpty() ? null : attachFixJsCache;
        try (InputStream in = getAssets().open("inject/attach-fix.js")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(2048);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            attachFixJsCache = bos.toString("UTF-8");
        } catch (Exception e) {
            attachFixJsCache = "";
        }
        return attachFixJsCache.isEmpty() ? null : attachFixJsCache;
    }

    /** 读取注入脚本 (assets/inject/refresh.js): 发送按钮左侧的手动刷新 */
    private String refreshInjectJs() {
        if (refreshJsCache != null) return refreshJsCache.isEmpty() ? null : refreshJsCache;
        try (InputStream in = getAssets().open("inject/refresh.js")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(2048);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            refreshJsCache = bos.toString("UTF-8");
        } catch (Exception e) {
            refreshJsCache = "";
        }
        return refreshJsCache.isEmpty() ? null : refreshJsCache;
    }

    /** 读取移动端适配 CSS (assets/inject/mobile.css), 缺失返回 null 静默跳过 */
    private String mobileCss() {
        if (mobileCssCache != null) return mobileCssCache.isEmpty() ? null : mobileCssCache;
        try (InputStream in = getAssets().open("inject/mobile.css")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            mobileCssCache = bos.toString("UTF-8");
        } catch (Exception e) {
            mobileCssCache = "";
        }
        return mobileCssCache.isEmpty() ? null : mobileCssCache;
    }

    /** 移动端 CSS 注入语句 (去掉了旧的 *{max-width:100%} 全局大锤, 它会压扁弹窗/弹性布局) */
    private String mobileCssJs() {
        String css = mobileCss();
        if (css == null) return "(function(){})()";
        return "(function(){try{var s=document.createElement('style');"
                + "s.setAttribute('data-oc-mobile','1');"
                + "s.innerHTML=" + org.json.JSONObject.quote(css) + ";"
                + "document.head.appendChild(s);}catch(e){}})()";
    }

    /** 等 SPA 首屏有实质内容再撤覆盖层, 20s 兜底 (hydration 慢也不至于一直盖住) */
    private void waitForSpaReady() {
        final long deadline = SystemClock.elapsedRealtime() + 20_000;
        final Handler h = new Handler(Looper.getMainLooper());
        final Runnable[] check = new Runnable[1];
        check[0] = () -> {
            if (isFinishing() || isDestroyed() || webView == null) return;
            webView.evaluateJavascript(
                    "(function(){try{var t=document.body?document.body.textContent.trim():'';return t.length}catch(e){return -1}})()",
                    v -> {
                        if (isFinishing() || isDestroyed() || webView == null) return;
                        boolean ready = false;
                        try {
                            ready = Integer.parseInt(v) > 120;
                        } catch (Exception ignored) {
                        }
                        if (ready || SystemClock.elapsedRealtime() >= deadline) {
                            startupOverlay.setVisibility(View.GONE);
                        } else {
                            h.postDelayed(check[0], 500);
                        }
                    });
        };
        h.postDelayed(check[0], 500);
    }

    /** 是否本机 server 地址 (拦截/注头只对它做, 防凭证外泄) */
    private boolean isLocalUrl(Uri u) {
        if (u == null) return false;
        String h = u.getHost();
        if (!"127.0.0.1".equals(h) && !"localhost".equals(h)) return false;
        try {
            return u.getPort() == Uri.parse(embedded.serverUrl()).getPort();
        } catch (Exception e) {
            return false;
        }
    }

    /** 主文档拼 viewport meta (缺失时窄屏按桌面宽度排版)。失败返回 null 走原生加载 */
    private android.webkit.WebResourceResponse injectViewport(Uri u) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(u.toString()).openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("Authorization", embedded.basicAuth());
            if (conn.getResponseCode() != 200) return null;
            String ct = conn.getContentType();
            if (ct == null || !ct.contains("text/html")) return null;
            String charset = "UTF-8";
            java.util.regex.Matcher m =
                    java.util.regex.Pattern.compile("charset=([^;\\s]+)").matcher(ct);
            if (m.find()) charset = m.group(1);
            byte[] raw;
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024)) {
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > 2 * 1024 * 1024) return null;
                    bos.write(buf, 0, n);
                }
                raw = bos.toByteArray();
            }
            String html = new String(raw, charset);
            if (html.contains("name=\"viewport\"") || html.contains("name='viewport'")) return null;
            String patched = html.replaceFirst("(?i)<head([^>]*)>",
                    "<head$1><meta name=\"viewport\" content=\"width=device-width, initial-scale=1, viewport-fit=cover\">");
            if (patched.equals(html)) return null;
            return new android.webkit.WebResourceResponse("text/html", charset,
                    new ByteArrayInputStream(patched.getBytes(charset)));
        } catch (Exception e) {
            Log.d("MainActivity", "viewport inject skipped: " + e);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 只拉 ghostty-web 做光标补丁; 超 2MB 或失败返回 null, 走 WebView 原生完整加载 */
    private byte[] fetchAsset(Uri u) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(u.toString()).openConnection();
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(2500);
            conn.setRequestProperty("Authorization", embedded.basicAuth());
            if (conn.getResponseCode() != 200) return null;
            try (InputStream rawIn = conn.getInputStream();
                 ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024)) {
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = rawIn.read(buf)) != -1) {
                    total += n;
                    if (total > 2 * 1024 * 1024) return null;
                    bos.write(buf, 0, n);
                }
                byte[] body = bos.toByteArray();
                // ISO-8859-1 按字节原样往返, 不破坏 UTF-8 多字节字符
                String js = new String(body, "ISO-8859-1");
                final String anchor =
                        "const k=D.x!==this.lastCursorPosition.x||D.y!==this.lastCursorPosition.y;";
                if (js.contains(anchor)) {
                    js = js.replace(anchor, anchor + "k&&(g=!0);");
                    body = js.getBytes("ISO-8859-1");
                }
                return body;
            }
        } catch (Exception e) {
            Log.w("MainActivity", "asset fetch skipped: " + e);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 改动 LAN 配置后重启 server, 就绪后自动重载页面 */
    private void restartServerSoon() {
        android.widget.Toast.makeText(this, "服务重启中...", android.widget.Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            embedded.stop();
            embedded.start((ok, msg) -> {
                if (ok) pollHealth(30);
                else error("服务重启失败\n" + msg + "\n\n点击重试");
            }, null);
        }, "opencode-restart").start();
    }

    private boolean ping(String url) {
        HttpURLConnection conn = null;
        try {
            // v2 没有 /api/health。探活不返回 200 时页面不会 loadUrl。
            URL u = new URL(url + "/api/info");
            conn = (HttpURLConnection) u.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(2500);
            conn.setRequestProperty("Authorization", embedded.basicAuth());
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView != null && webView.canGoBack()) {
            webView.goBack();
            embedded.noteClientActivity();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onPause() {
        super.onPause();
        foreground = false;
        if (approvalBanner == bannerSink) approvalBanner = null;
        // 前台不弹系统提醒 (页面自己有卡片), 切后台补发: 用户可能在看到审批前就切走了
        ServerService.onAppBackground();
        // 不暂停 WebView: 保留页面 DOM/滚动位置, 后台回来不闪白、不整页重载。
        // 后台耗电由 ServerService 看护兜底 (空闲释放唤醒锁 / 长时间空闲自动停止 server)。
        wasBackgrounded = true;
        resyncGen++;
        permReconcileGen++;
        lastPauseWall = System.currentTimeMillis();
        rememberLastPage();
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        approvalBanner = bannerSink;
        // 页面自己会画审批卡/结果: 进前台撤掉后台留下的系统通知; 页内横幅由
        // replayApprovals 重画 (页面已有审批卡的不叠)
        ServerService.onAppForeground();
        ServerService.replayApprovals();
        embedded.noteClientActivity();
        // 从"所有文件访问"设置页返回: 授权后重启服务以生效公开项目目录
        boolean granted = Environment.isExternalStorageManager();
        if (!hadAllFilesAccess && granted && embedded.isRunning()) {
            embedded.stop();
            embeddedConnect();
            hadAllFilesAccess = granted;
            wasBackgrounded = false;
            return;
        }
        hadAllFilesAccess = granted;
        if (wasBackgrounded) {
            wasBackgrounded = false;
            // 刚选完附件回来: 2 分钟内不刷新, 页面状态本身就是新的
            if (skipResyncOnce && System.currentTimeMillis() - lastPauseWall < 120_000) {
                skipResyncOnce = false;
                return;
            }
            skipResyncOnce = false;
            // 文件选择器返回不打断当前页。其余回到前台都唤醒并对齐正文,
            // 离开多久都一样: 短时间切走时 WebView 也可能被冻住, 漏掉的回复不会自己补上。
            if (pendingFileChooser) return;
            schedulePromptReconcile();
            if (embedded.isRunning()) {
                resyncAfterBackground();
            } else {
                // server 已被空闲看护停止, 重新拉起 (覆盖层会显示启动/加载进度)
                embeddedConnect();
            }
        }
    }

    /**
     * 后台回到前台后与 server 对齐。
     *
     * 关键: 对齐判断必须基于 st.pending (存在未完成消息), 不能只看 st.replying。
     * replying = pending 且 20 分钟内有进展; 后台被冻结/中断的回复进展时间戳早已变旧,
     * replying=false 而会话也没有新完成的消息 → 旧版两个分支都不命中, 什么都不做,
     * 页面就停在断掉的 SSE 订阅上永远显示"思考中"。
     *
     * 对齐动作 (全部以 server 最新状态为准, 拒绝用 body 长度猜):
     *   - 立刻轻唤醒页面, 让它自己重连 SSE 并先画出内容;
     *   - 等一小段再查 server。立刻并行 status() 会按目录扇出占满单线程 server,
     *     页面请求排不上, 看起来像没有返回、也没有渲染;
     *   - 无未完成且离开期间无新结果 → 不动;
     *   - 否则用 textContent 对一下最新文本 (不用 innerText, 那会强制整页布局, 绘制被卡住):
     *       · 页面已有该文本 → 已同步, 零 reload、零 abort;
     *       · 再等一轮仍没有 → 走对齐判定 (reload/abort)。
     *
     * HTTP 探测必须放子线程: 主线程上 HttpURLConnection 会抛 NetworkOnMainThreadException,
     * 之前直接在 onResume 里调用, 异常被 catch 吞掉后恒等于"没在回复", 于是每次回来都整页
     * reload (既闪白又让回复中分支成了死代码)。
     */
    private void resyncAfterBackground() {
        final int gen = ++resyncGen;
        final long pausedAtWall = lastPauseWall;
        nudgePage();
        handler.postDelayed(() -> {
            if (gen != resyncGen || isFinishing() || isDestroyed() || webView == null) return;
            new Thread(() -> {
                ServerManager.Status st = embedded.statusFocused();
                runOnUiThread(() -> {
                    if (gen != resyncGen || isFinishing() || isDestroyed() || webView == null) return;
                    // 门槛只看 sessionUpdated 会漏: 实测 session.time.updated 在消息完成时不推进
                    // (真机落后完成时刻约 4 分钟), 后台刚跑完的回复会被判成"页面已是最新"直接返回,
                    // 表现就是回前台正文永远停在后台断掉的那一帧。completed 才是真正推进的字段, 拿它兜底。
                    boolean newerBySession = st.sessionUpdated > 0 && st.sessionUpdated > pausedAtWall;
                    boolean newerByCompleted = st.lastCompletedMs > 0 && st.lastCompletedMs > pausedAtWall;
                    if (!st.pending && !newerBySession && !newerByCompleted) {
                        return; // 无未完成且离开期间无新结果: 页面即最新, 不打扰
                    }
                    final String snippet = ServerManager.probeText(st.lastText);
                    if (snippet.isEmpty()) {
                        // 纯工具进度无文本可比对: 沿用文本长度变化检测, 冻结才走对齐
                        nudgePageAndCheckIfFrozen(() -> alignPageWithServer());
                        return;
                    }
                    probeSnippetLoop(gen, snippet, 0);
                });
            }, "opencode-resync").start();
        }, RESYNC_DEFER_MS);
    }

    /** 内容探针: 页面出现目标文本即停 (已同步, 不打扰);
     *  用 textContent, 不触发整页布局。查两次, 间隔 2s, 仍没有才走 alignPageWithServer。
     *  追不上 = 事件流真死了, reload 才有意义。 */
    private void probeSnippetLoop(final int gen, final String snippet, final int attempt) {
        if (gen != resyncGen || isFinishing() || isDestroyed() || webView == null) return;
        webView.evaluateJavascript(pageHasSnippetJs(snippet), v -> {
            if (gen != resyncGen || isFinishing() || isDestroyed() || webView == null) return;
            if ("true".equals(v)) return;
            if (attempt >= 1) {
                alignPageWithServer();
                return;
            }
            handler.postDelayed(() -> probeSnippetLoop(gen, snippet, attempt + 1), 2000);
        });
    }

    /** 页面是否包含片段。只读最近几条时间线, 不拷整页正文, 也不用 innerText 强制布局。
     *  没有时间线节点时才退回整页 textContent。 */
    private static String pageHasSnippetJs(String snippet) {
        return "(function(){try{"
                + "var nodes=document.querySelectorAll('[data-timeline-part-id]');"
                + "var t='';"
                + "if(nodes.length){var i=Math.max(0,nodes.length-8);for(;i<nodes.length;i++)t+=nodes[i].textContent||'';}"
                + "else if(document.body)t=document.body.textContent||'';"
                + "t=t.replace(/\\s+/g,' ');"
                + "return t.indexOf(" + org.json.JSONObject.quote(snippet) + ")>=0"
                + "}catch(e){return false}})()";
    }

    /** 轻唤醒页面 (派发 visibilitychange/focus 让页面自己重连 SSE/拉取), 只唤醒不判断 */
    private void nudgePage() {
        if (webView == null) return;
        webView.evaluateJavascript(
                "(function(){try{" +
                "document.dispatchEvent(new Event('visibilitychange'));" +
                "window.dispatchEvent(new Event('focus'));" +
                "}catch(e){}})()", null);
    }

    /**
     * 以 server 最新状态为基准对齐页面 (后台回来更新不即时的根治)。
     * 用 server 侧最新回复文本做"内容探针": 页面里找得到 = 已同步, 全程零 reload;
     * 找不到 = 页面掉队, 再按 server 状态决定 reload / abort+reload。
     * 这就是"局部刷新"的等价实现: 只在真正掉队时才整页重载。
     * (真 DOM 补丁不可行: SPA 内部渲染状态对不上, 硬插会导致消息双条/错乱)
     */
    private void alignPageWithServer() {
        new Thread(() -> {
            // 判定必须用等窗后的最新值: 5s 内回复可能已完成, 拿旧快照会误判
            final ServerManager.Status fresh = embedded.statusFocused();
            final String snippet = ServerManager.probeText(fresh.lastText);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || webView == null) return;
                if (snippet.isEmpty()) {
                    // 纯工具进度无文本可比对: 退化为 body 变化检测
                    nudgePageAndCheckIfFrozen(() -> decideStalledFresh(fresh));
                    return;
                }
                webView.evaluateJavascript(pageHasSnippetJs(snippet),
                        v -> {
                            if (isFinishing() || isDestroyed() || webView == null) return;
                            if ("true".equals(v)) return; // 页面已有最新内容, 不打扰
                            if (!fresh.pending) {
                                // 已完成但页面没渲染出结果: reload 一次把结果拉下来
                                webView.reload();
                                return;
                            }
                            decideStalledFresh(fresh);
                        });
            });
        }, "opencode-align").start();
    }

    /** 冻结判定的轮次: 长度连续这么多轮不变才认定页面冻住; 用尽轮数仍判不出就默认 reload */
    private static final int FREEZE_ROUNDS = 1;
    /** 每轮冻结检查之间的等待 (ms) */
    private static final long FREEZE_WAIT_MS = 5000;

    /** 轻唤醒页面 (派发 visibilitychange/focus 让页面自己重连 SSE/拉取),
     *  之后检查 body 是否变化; 连续多轮无变化视为冻结, 回调 onFrozen (通常整页 reload)。
     *  比直接 reload 温和: 不重建 SPA, 不会触发 tab 状态重建。 */
    private void nudgePageAndCheckIfFrozen(final Runnable onFrozen) {
        if (webView == null) return;
        webView.evaluateJavascript(
                "(function(){try{" +
                "window.__ocBodyLen=document.body?document.body.textContent.length:-1;" +
                "document.dispatchEvent(new Event('visibilitychange'));" +
                "window.dispatchEvent(new Event('focus'));" +
                "}catch(e){}})()", null);
        // 冻结判定: 原先只看「5s 内长度一字不差」, 但 inject 脚本每秒重绘 DOM,
        // 长度几乎必然变化 → 假阴性 → 静默放弃且不打日志, 页面永远停在后台那一帧。
        // 现在多测一轮; 仍判不出冻结就默认 reload (宁可多刷一次也不停在旧帧)。
        checkFrozen(0, onFrozen);
    }

    /** 第 attempt 轮冻结检查: body 文本长度连续 FREEZE_ROUNDS 轮不变才算冻结;
     *  轮数用尽 (attempt >= FREEZE_ROUNDS) 说明既没冻结也没在动, 一律按"掉队"处理。 */
    private void checkFrozen(int attempt, final Runnable onFrozen) {
        if (isFinishing() || isDestroyed() || webView == null) return;
        if (attempt >= FREEZE_ROUNDS) {
            // 判不出冻结: 宁可多刷一次, 也不要停在旧帧让用户以为回复丢了
            Log.i("MainActivity", "resume: page not provably alive, reload to be safe");
            onFrozen.run();
            return;
        }
        webView.evaluateJavascript(
                "(function(){try{" +
                "return window.__ocBodyLen===document.body.textContent.length" +
                "}catch(e){return false}})()",
                v -> {
                    if (isFinishing() || isDestroyed() || webView == null) return;
                    if (!"true".equals(v)) return; // 页面在自己恢复/流式输出中, 不打扰
                    handler.postDelayed(() -> checkFrozen(attempt + 1, onFrozen), FREEZE_WAIT_MS);
                });
    }

    /** 页面卡死时的收尾: 按 server 侧最新状态决定 reload 还是 abort+reload。
     *  注意入参必须是等窗后的新鲜快照 (alignPageWithServer 里重拉的), 不能拿 5s 前的旧值。
     *  已完成的会话 (pending=false) 只 reload, 不发 abort —— 没有孤儿可收。 */
    private void decideStalledFresh(ServerManager.Status fresh) {
        if (fresh.replying) {
            // 回复活跃: 重订阅 SSE 即可, 绝不能 abort (会杀掉正在跑的任务)
            webView.reload();
            return;
        }
        if (!fresh.pending) {
            // 已完成 (无未完成消息且不在回复): 没有孤儿可收, reload 把结果拉下来即可。
            // 之前这里会继续走 CPU 空检并对已落定的会话发 abort, 纯属多余扰动。
            Log.i("MainActivity", "resume: already finished, reload only");
            webView.reload();
            return;
        }
        // 未完成但已无进展: 用两轮间隔的 CPU 快检区分"活着的慢任务"和"冻结的孤儿"。
        // 单次 2s 采样可能恰好落在网络等待的低谷而误判, 双重确认后才敢 abort,
        // 绝不能把正在跑的回复杀掉 (误杀的表现就是"一进 App 会话就断了")
        new Thread(() -> {
            boolean cpuBusy = embedded.cpuActiveQuickCheck();
            if (!cpuBusy) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    return;
                }
                cpuBusy = embedded.cpuActiveQuickCheck();
            }
            if (cpuBusy) {
                Log.i("MainActivity", "resume: pending stalled but cpu busy, reload only");
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || webView == null) return;
                    webView.reload();
                });
                return;
            }
            Log.i("MainActivity", "resume: orphan reply detected, abort + reload");
            if (!fresh.sessionId.isEmpty()) embedded.abortSession(fresh.sessionId);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || webView == null) return;
                webView.reload();
            });
        }, "opencode-orphan").start();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        polling.set(false);
        handler.removeCallbacksAndMessages(null);
        pingExecutor.shutdownNow();
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
        if (webView != null) {
            webView.removeAllViews();
            webView.destroy();
            webView = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            embedded.noteClientActivity();
            return;
        }
        super.onBackPressed();
    }
}
