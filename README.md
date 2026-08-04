# VR Player（Quest 3）

Meta Quest 3 原生 VR 播放器。支持本地视频（SAF 选择器）、115 网盘（App 内 WebView 登录 + 网页会话凭据 + HLS 多清晰度 + 可用时原画下载直链边下边播）、普通手机播放、VR180 半球 SBS 立体投影，沉浸空间内含播放/暂停 / ±15s / 进度条控制面板。

> 本项目的 iOS / visionOS 版本见：[decemberLi/pan_player](https://github.com/decemberLi/pan_player)（SwiftUI + RealityKit + KSPlayer）。两个仓库共用本地代理语义和 VR180 网格算法，可互为参考实现。

## 平台与依赖

- 设备：Meta Quest 3 / Quest 3S / Quest Pro（Horizon OS）
- Android `minSdk = 29`，`targetSdk = 34`，仅 `arm64-v8a`
- Android Studio Hedgehog (2024.2) 或更新；NDK r26.3+，CMake 3.22+
- OpenXR Loader：[`org.khronos.openxr:openxr_loader_for_android`](https://repo1.maven.org/maven2/org/khronos/openxr/openxr_loader_for_android/) 1.1.36（自动通过 Gradle 拉取）
- 视频解码：AndroidX Media3 (ExoPlayer) 1.4

## 工程结构

```
vr-player/
├── settings.gradle.kts                    Gradle 配置入口
├── build.gradle.kts                       根 build
├── gradle/libs.versions.toml              依赖版本目录
└── app/
    ├── build.gradle.kts                   AGP / NDK / Compose / Media3 配置
    ├── proguard-rules.pro                 release proguard 规则
    └── src/main/
        ├── AndroidManifest.xml            VR-only 包，OpenXR queries，2D + 沉浸式 Activity
        ├── res/...                        主题、SAF 网络配置、应用图标
        ├── java/space/vrplayer/
        │   ├── VrPlayerApp.kt             Application：初始化 token + 启动本地代理
        │   ├── MainActivity.kt            2D 面板，Compose 三屏导航
        │   ├── ui/                        HomeScreen / FileList115Screen / SettingsScreen
        │   ├── auth/AuthWebViewActivity.kt 内嵌 115 网页，JS + CookieManager 捕获网页会话
        │   ├── cloud115/                  TokenManager115 / DataManager115 + 数据模型
        │   ├── proxy/LocalHttpProxy.kt    本地 HTTP 代理（Range / 8 MiB 钳制）
        │   ├── local/SafVideoPicker.kt    SAF 视频选择器
        │   ├── net/HttpClient.kt          全局 OkHttp
        │   ├── player/PlayerSession.kt    ExoPlayer 封装
        │   └── immersive/
        │       ├── NativeBridge.kt        JNI 接口
        │       └── ImmersiveActivity.kt   OpenXR 入口 Activity
        └── cpp/
            ├── CMakeLists.txt
            ├── openxr_app.{h,cpp}         OpenXR 会话 + 渲染线程
            ├── multiview_pipeline.{h,cpp} GL_TEXTURE_2D_ARRAY 多视图 FBO
            ├── vr180_mesh.{h,cpp}         VR180 半球网格生成
            ├── video_texture.{h,cpp}      OES 纹理 + SurfaceTexture 桥
            ├── control_panel.{h,cpp}      浮动控制面板 + 手柄射线命中
            ├── jni_bridge.cpp             JNI 导出
            ├── gl_helpers.{h,cpp}         GL 编程 + 矩阵工具
            └── shaders.h                  内嵌 GLSL（vr180_sbs / panel）
```

## 首次构建

1. 进入工程目录：`cd /Users/easeus/Documents/mine/easy-vr-player-android`
2. 用 Android Studio "Open Existing Project" 打开。它会自动生成 `gradlew`、`gradle/wrapper/gradle-wrapper.jar` 和 `local.properties`（指向 SDK / NDK）。
3. 或者命令行里：
    ```bash
    gradle wrapper --gradle-version 8.9
    echo "sdk.dir=$ANDROID_HOME" > local.properties
    ./gradlew :app:assembleDebug
    ```
4. 安装：
    ```bash
    adb install -r app/build/outputs/apk/debug/app-debug.apk
    ```

## 运行

设备需在开发者模式下，并接通 USB 调试。

### 1. 本地视频

```bash
adb push your-vr180-sbs.mp4 /sdcard/Movies/
```

戴上 Quest 3 → 启动 "VR Player" → "选择视频文件" → 在 SAF 弹窗里挑刚 push 的文件 → 自动进入沉浸式空间。VR180 半球应贴合视场，左右眼各取 SBS 的左右半边。

### 2. 115 登录

主页点 "115 网盘" → 弹出登录提示 → 确定 → 内嵌 WebView 加载 115 网页端 → 完成登录后，应用通过 JS 读取网页登录状态，并用 CookieManager 获取 HttpOnly 会话 cookie，随后加密保存网页会话。再次点击 "115 网盘" 直接进入文件列表。

### 3. 115 播放

进入目录 → 选视频 → 先选择播放方式：

- **普通播放**：使用 Android Media3 播放器，适合在手机上验证流程。
- **VR 播放**：进入 Quest 沉浸式播放器。

随后进入“选择视频质量”弹窗：

- HLS 主播放列表中的清晰度会解析成实际分辨率，例如 `720P（1920×800）`，选择后播放对应的固定 HLS 变体。
- **原画**只在 115 返回真实下载直链时显示。它不会把 HLS 播放地址冒充成原画。
- 原画直链通过本地 HTTP 代理按 Range 分段边下边播，logcat 里应能看到：

```
LocalHttpProxy: forward client=GET range=bytes=0-8388607 url=https://...
```

ExoPlayer 会按 8 MiB 块持续向本地代理请求，代理转发到 115 上游，并携带网页登录会话所需的 Cookie / User-Agent。

115 网页下载接口可能拒绝较大的文件并返回“文件大小超出限制，请使用 115 电脑端下载”。这种情况下不会显示“原画”下载项，只显示可用的 HLS 清晰度。

### 4. 沉浸空间内的控制面板

- 面板浮在头部前下方 1.5 m。
- 控制面板 3 秒无手柄输入后自动隐藏；隐藏后按任意 trigger / A / B / 摇杆即可重新显示。
- 用 Touch 控制器 trigger 按钮选择按钮：
  - `[-15s]` `[▶/⏸]` `[+15s]` 在面板左侧
  - 进度条占面板右半，命中位置即跳到对应比例
- 右手 A：播放/暂停；右手 B：退出播放模式。
- 左/右摇杆：左右长按连续滑动进度，按下播放/暂停，下推隐藏控制面板。
- 手柄射线命中由 OpenXR 的 aim pose 提供，面板光标只跟随左右手柄射线，不再使用头部凝视点控制。

## 调试常见问题

| 现象 | 排查 |
|---|---|
| 安装后图标只在 Quest "未知来源" 列表里 | 正常，VR-only 应用都在那。`adb shell am start -n space.vrplayer/.MainActivity` 也能起 |
| 进入沉浸空间后黑屏 | logcat `OpenXR call failed` 关键字；确认 Quest OS 已启用 OpenXR runtime（默认开） |
| 视频画面拉伸 / 上下颠倒 | 视频不是 SBS VR180。临时把 `NativeBridge.setStereoMode(StereoMode.Mono.raw)` 试一下 |
| 115 登录后仍提示未登录 | 确认 WebView 已完成 115 登录；清除 115 登录后重新进入 WebView。检查 logcat 中 `AuthWebViewActivity` 和 `DataManager115`，不要打印或提交 Cookie 内容 |
| 115 原画不可用 | 原画要求真实下载直链；如果接口返回文件过大或没有 `download_url`，只能选择 HLS 清晰度 |
| 115 原画卡住 | logcat 看 `LocalHttpProxy` 是否有 `502 Bad Gateway`；下载直链签名失效就重新选择质量 |
| 控制面板射线偏 | 确认 Quest 手柄已连接并处于追踪状态；logcat 查看 `controller bindings suggested` 是否包含 Touch Plus 或 Oculus Touch profile |

## 后续工作（v0 暂未做）

- 播放过程中手动切换 HLS 清晰度（当前已支持播放前选择固定清晰度）
- 投影模式选择 UI（VR180 / VR360 / 2D 平面）
- Spatial Video / MV-HEVC 拆流（Quest 3 解码器对此格式支持有限）
