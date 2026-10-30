# opencode-android 升级 OpenCode 2.0 技术方案

> 目标：内置二进制从 v1.18.25 升到 v2.2.2，手机上的会话、审批、提问、局域网、空闲退出、再打开回到上次页面，行为与现在一致。
> 本文件是方案，不含实现。

---

## 0. 结论

2.0 可以升，但不能只换二进制。OpenCode 2.0 的服务端接口和网页界面都换了，这个 Android 壳现在绑在 1.x 上。
丢掉 1.x/2.x 双栈，按下面四步做，每步不过就停。

不做：1.x 与 2.x 双版本并存、插件 API、桌面端、`opencode service` 常驻。继续用前台 `opencode serve --port --hostname`（V2 仍保留这条）。

配置和已有会话尽量沿用：官方说 V1 配置字段兼容，旧会话有兼容解码。

---

## 1. 现在绑在 1.x 的地方

| 块 | 位置 | V2 要换成 |
|---|---|---|
| 健康检查 | `ServerManager` `/api/health` | `GET /api/info` |
| 会话列表 / 消息 | `/session`、`/session/{id}/message` | `GET /api/session`、`GET /api/session/{sid}/message`；发消息 `POST /api/session/{sid}/prompt` |
| 中止 | `/session/{id}/abort` | `POST /api/session/{sid}/interrupt` |
| 审批 | `/permission`、`/permission/{id}/reply` | `GET /api/permission/request`；回复 `POST /api/session/{sid}/permission/{rid}/reply`，必须带 sessionID |
| 提问 | `/question` | `GET /api/form`；回复 `POST /api/session/{sid}/form/{fid}/reply` |
| 模型 | `/provider` | `GET /api/provider` |
| 多目录 | `?directory=` 和 `x-opencode-directory`（`ServerManager.java` 约 323 行起，`inject/directory.js`） | `/api/location`，会话自带 location |
| 事件流 | `/global/event`、`/event`；`permission.asked` / `question.asked` / `session.idle` | `GET /api/event`，事件名和负载按 2.0 重映射 |
| 网页注入 | `assets/inject/` 下 9 个脚本 | 按 V2 网页 DOM 重写 |
| 深链 | `MainActivity` 的 `/<b64>/session/<id>` | 按 V2 网页路由改 |
| 构建 | `build.gradle.kts` 约 241 行拉 `releases/latest` | 钉死 `v2.2.2` |
| 单测 | 5 个测试类、78 个用例，全是 V1 JSON | 按 V2 负载重写 |

注入脚本：`permission-heal.js`、`directory.js`、`attach-fix.js`、`chat-images.js`、`folder-drill.js`、`refresh.js`、`lan.js`、`touch-menu.js`、`mobile.css`。

认证不用动：用户名本来就是 `opencode`，`OPENCODE_SERVER_PASSWORD` 在 V2 仍有效。

---

## 2. 阶段

### 0. 闸门（先做，不过就不改客户端）

在现有 proot + Alpine musl 里只跑 V2 二进制：

```sh
opencode serve --port 18888 --hostname 127.0.0.1
```

打通：`GET /api/info`、建会话、发一句、审批回复、form 回复、`/api/event` 收到一条、`/pty` 能出字。

V1 的终端是靠 gcompat 垫片修的，V2 的 pty 实现变了，这里最可能直接起不来。

### 1. 钉版本

`downloadRootfs` 不再跟 `releases/latest`。今天 latest 还是 v1.19.5，哪天指到 2.x 会静默打进不兼容包。tag 写死 `v2.2.2`。

`version.txt` 的 bin 指纹变了会走现成的原位覆盖，用户在容器里 `apk add` 的工具还在。

### 2. 服务端客户端

在 `ServerManager` 里按上表改 URL 和 JSON，不另做适配层。审批、提问的回复必须带上 sessionID（现在只按请求 id + 目录）。

`ServerService` 的 SSE、看护、横幅按钮跟着改。空闲 20 分钟停服、待批不算空闲，这两条逻辑保持。

### 3. 网页壳

先抓一版 V2 页面，再改 9 个注入脚本和深链。审批卡自愈、附件回注、目录弹窗这三块最容易碎，每改一个就在真机上看一次。

`MainActivity.load()` 回到上次页面的逻辑不动，只换路由格式。

### 4. 测试与验收

单测按 V2 样例重写。真机看：冷启动、发消息、审批横幅批准/拒绝、提问、息屏长任务不被停、空闲 20 分钟通知消失、再打开回到原会话、局域网开关。

---

## 3. 风险

- musl + proot 下 V2 起不来或 pty 又空白：阶段 0 失败就停，不要先改 Java。
- V2 网页 DOM 和文档不一致：注入脚本以真机页面为准，不以文档为准。
- 旧会话能打开但消息结构对不上：官方有兼容解码，仍要用一台已有会话的机器试。
- 待批请求在升级重启后失效：和现在一样，回到原会话重发，不试图把 V1 的待批 id 迁过去。
