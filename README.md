# Opencode WebView 壳

把 [Opencode](https://github.com/anomalyco/opencode) 的网页面板原样装进一个 Android App。
**它只是壳**：不启动、不停止、不修改 Opencode，页面本身一行都不动。

## 它怎么工作

```
Eta（启停 Opencode）                    这个 App
  └─ opencode serve --port 4096   ←——  WebView.loadUrl("http://127.0.0.1:4096/")
     （固定端口，只监听回环）
```

- **启停全在 Eta**：壳子不管理进程。Opencode 没在跑时它会显示「连不上」，并提示先去 Eta 启动。
- **第一次要输一次密码**：Opencode 的 Web UI 有登录页，要它的服务密码
  （Eta「Linux 工具环境 → Opencode → 复制密码」）。壳子用这个密码走 Opencode 官方的
  pairing 通道（`POST /api/pair` → `/auth/connect/<code>`）换 400 天的 session token，
  存进 WebView 的 localStorage——之后不用再输。（Opencode 没有 dsh 那种回环免 token 插件。）
- **页面不改动**：WebView 加载的就是 Opencode 自己的前端，UI 与浏览器里完全一致。

## 端口约定

| 程序 | 端口 |
|---|---|
| Opencode | 4096 |
| dsh（另一个面板） | 4097 |

端口由 Eta 固定。换端口时这里和 Eta 的 `OpenCodeRuntimeManager.PANEL_PORT` 要一起改。

## 构建

推 `main` 会自动跑 GitHub Actions，产物在 Actions 的 `opencode-webview-apk` artifact 里。

本地构建：

```sh
./gradlew :app:assembleDebug
```

## 首次设置

1. 在 Eta 里点「打开 Opencode」（让它把服务起起来）。
2. Eta 的 Linux 工具环境 → Opencode 那一行 → 「复制密码」。
3. 打开这个 App，粘贴密码 → 连接。之后这个 App 直接进面板。

## 已知边界

- **文件选择**：`onShowFileChooser` 已实现，含相机（ACTION_IMAGE_CAPTURE + FileProvider）。
- **主题**：Opencode 的界面跟 `prefers-color-scheme` 走，壳子读它切换系统栏图标与底色。
- **明文 HTTP 只对回环放开**。
- **cookie 与 localStorage 持久化**：登录态存在这里，必须持久化。
- **外部链接交给系统浏览器**。
