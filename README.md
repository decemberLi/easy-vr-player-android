# VR Player（Quest 3）

Meta Quest 3 原生 VR 播放器。支持本地视频（SAF 选择器）、Emby 媒体库（原画直放、进度同步与断点续播）、Drivemby 网盘文件浏览、115 网盘（App 内 WebView 登录 + 网页会话凭据 + HLS 多清晰度 + 可用时原画下载直链边下边播）、普通手机播放、VR180 半球 SBS 立体投影，沉浸空间内含播放/暂停 / ±15s / 进度条控制面板。

> 本项目的 iOS / visionOS 版本见：[decemberLi/pan_player](https://github.com/decemberLi/pan_player)（SwiftUI + RealityKit + KSPlayer）。两个仓库都使用分段读取和 VR180 网格算法，可互为参考实现。

## 平台与依赖

- 设备：Meta Quest 3 / Quest 3S / Quest Pro（Horizon OS）
- Android `compileSdk = 35`，`minSdk = 29`，`targetSdk = 34`，仅 `arm64-v8a`
- Android Studio Ladybug (2024.2.1) 或更新；NDK r26.3+，CMake 3.22+
- OpenXR Loader：[`org.khronos.openxr:openxr_loader_for_android`](https://repo1.maven.org/maven2/org/khronos/openxr/openxr_loader_for_android/) 1.1.58（自动通过 Gradle 拉取）
- 视频解码：AndroidX Media3 (ExoPlayer) 1.6.1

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
        │   ├── VrPlayerApp.kt             Application：初始化 token
        │   ├── MainActivity.kt            2D 面板，Compose 导航
        │   ├── ui/                        HomeScreen / EmbyScreen / FileList115Screen / SettingsScreen
        │   ├── emby/                      EmbyApi / EmbyStore，服务器登录、媒体库与播放源
        │   ├── auth/AuthWebViewActivity.kt 内嵌 115 网页，JS + CookieManager 捕获网页会话
        │   ├── cloud115/                  TokenManager115 / DataManager115 + 数据模型
        │   ├── player/RangeStream.kt      115 原画分段读取与预取
        │   ├── local/SafVideoPicker.kt    SAF 视频选择器
        │   ├── net/HttpClient.kt          全局 OkHttp
        │   ├── player/PlayerSession.kt    ExoPlayer 封装与 VR 播放状态
        │   └── immersive/
        │       ├── NativeBridge.kt        JNI 接口
        │       └── ImmersiveActivity.kt   OpenXR 入口 Activity
        └── cpp/
            ├── CMakeLists.txt
            ├── openxr_app.{h,cpp}         OpenXR 会话 + 渲染线程
            ├── frame_timing.{h,cpp}       刷新率选择、渲染帧率和 GPU 计时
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

### Quest 真机回归测试

安装调试包并在头显内完成安全边界确认后，执行 `./scripts/test-vr-reentry.sh`。脚本会重启 VR Player，在同一进程内连续三次进入并退出沉浸模式，检查 OpenXR 实例、会话和视频纹理能否重新创建。测试使用无效的播放标识触发自动退出，不访问网盘，也不验证视频解码。退出码 1 表示发生崩溃或会话错误，2 表示未完成测试。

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
- 原画直链使用 Media3 自定义数据源。每次向上游请求最多 8 MiB，剩余 2 MiB 时预取下一段。根据 Content-Range 校验位置和文件大小，向播放器提供连续字节流。跳转或结束读取时取消当前请求和预取。服务端忽略 Range 返回 200 时按完整响应顺序读取。

115 网页下载接口可能拒绝较大的文件并返回“文件大小超出限制，请使用 115 电脑端下载”。这种情况下不会显示“原画”下载项，只显示可用的 HLS 清晰度。

### 4. Emby

1. 在主页打开「Emby」，输入服务器地址、服务器用户名和密码。远程连接请用 HTTPS，例如 `https://media.example.com`。局域网可填 `http://192.168.1.10:8096`，HTTP 会明文传输密码和令牌，仅在可信网络使用。地址支持反向代理子路径和末尾的 `/emby`，请勿填写 Web 登录页面地址。
2. 登录后选择媒体库，逐层进入文件夹、剧集或季。列表每页最多 100 项，点击「加载更多」继续浏览。
3. 点击视频，选择「普通播放」或「VR 播放」。如果同一视频有多个版本，再选择要播放的版本。VR 模式适合 VR180 左右分屏视频。
4. 有断点的视频会显示「已播至」。播放前会重新读取该账号在 Emby 上的进度，可选「继续播放」或「从头播放」。如果断点已超出所选版本时长，将从头开始。

普通和 VR 播放都会在开始、暂停、恢复、拖动、退出和播完时向 Emby 上报进度，播放期间每 10 秒更新一次。返回列表时会刷新刚播放的视频。断点是否保留、何时标记为已看由 Emby 服务器决定。网络中断时不会阻塞播放，未送达的进度不会离线补传。

应用一次保存一个 Emby 账号，使用加密存储保留会话，默认不在磁盘保存密码。要切换服务器或账号，在 Emby 页面右上角选择「退出登录」。当前使用原画直放，设备需支持源文件的容器和编码，暂不请求服务器转码。

#### 通过 Drivemby 浏览 115 网盘

1. 使用 [Drivemby 控制台](https://drivemby.com/console/) 提供的 HTTPS 服务器地址、登录邮箱和连接密码登录 Emby。支持 `drivemby.com` 及其子域名和 `drivemby.inch.red`。
2. 点击 Emby 页面右上角的文件夹图标，选择已绑定的 115 网盘。通过只读 WebDAV 浏览当前连接有权访问的目录，可在当前文件夹内搜索并以普通或 VR 模式播放未入库视频。无需另行登录 115。
3. 旧版保留的 Emby 会话只有令牌，首次打开文件浏览时需补填 Drivemby 连接密码。默认仅在本次应用进程中复用密码，勾选「在本机加密保存连接密码」后可跨重启使用。退出 Emby 登录会清除保存的连接密码。

直接打开的网盘文件没有关联 Emby 条目，无法向 Emby 同步进度或读取断点。如需跨设备续播，请从 Emby 媒体库打开对应视频。

### 5. 沉浸空间内的控制面板

面板出现在视线下方约 1.55 米处，显示后固定在空间中。播放时空闲 3 秒自动隐藏，暂停、指向控件或拖动时保持显示。面板隐藏后快捷键依然生效。当前操作的手柄显示白色射线，点击时有短震动反馈。

| 操作 | 功能 |
|---|---|
| 扳机 | 唤出面板。瞄准控件后按扳机操作，点击空白处或右上角箭头收起面板 |
| 右手 A 或短按任一摇杆 | 播放或暂停 |
| 右手 B 或面板左上角返回 | 退出 VR 播放 |
| 长按右摇杆约 0.65 秒 | 将面板重新定位到当前视线下方 |
| 摇杆左右轻拨 | 快退或快进 15 秒 |
| 摇杆左右持续推 | 预览目标时间，持续 0.5、2、4 秒后分别以每秒 30、120、300 秒的速度移动，回中后跳转一次 |
| 扳机按住进度条 | 预览时间和偏移量，松开后跳转。蓝色为已播放，浅灰为已缓冲 |
| 摇杆上下或拖动音量条 | 调节本次播放的音量。点击扬声器静音或恢复，系统音量不变 |

缓冲超过 0.5 秒时显示提示。视频时长未知或不支持定位时，跳转控件不可用。

### 6. 播放性能设置

主页打开「设置」，下次进入 VR 播放时生效。

| 档位 | 每眼宽高倍率 | MSAA 目标 |
|---|---:|---:|
| 省电 | 1.0× | 关闭 |
| 均衡（默认） | 1.1× | 2× |
| 高清 | 1.25× | 4× |

- 自动匹配刷新率默认开启。兼容的 OpenXR 运行时会优先请求视频帧率的整数倍，例如 24、30、60 fps 分别匹配 72、90、120 Hz。连续两个 2 秒窗口内渲染帧率低于所请求刷新率的 90% 时，尝试降低一档。没有匹配档位时由系统选择。
- 快进快退默认允许在目标前后 1 秒内寻找关键帧。拖动进度条、跳到开头和结尾仍使用精确定位。
- 性能面板默认关闭。打开后每秒更新视频格式、解码器、标称码率、缓冲时长、解码器丢帧与已渲染帧数、头显刷新率、XR 帧率和 GPU 绘制耗时。无法获取的数据以「—」显示。XR 帧率按 2 秒窗口计算，GPU 耗时为异步抽样，不含合成器耗时。调试时可运行 `adb logcat -s VideoMetrics vrplayer`。
- 普通和 VR 播放共用缓冲配置。本地文件目标 5–10 秒，起播 0.3 秒、卡顿后恢复 0.5 秒。网络视频目标 15–30 秒，起播 1.5 秒、卡顿后恢复 3 秒。压缩数据的目标大小按应用堆预算的三分之一计算，最低 24 MiB，本地最高 96 MiB、网络最高 256 MiB。高码率视频可能先达到字节目标。

运行 `./gradlew :app:testDebugUnitTest` 可验证分段读取、跳转和 VR 操作。真机检查时，使用同一段视频依次切换三个档位，记录首帧、播放中段丢帧和渲染耗时。测试原画时应覆盖跨越多个 8 MiB 分段的连续播放和随机拖动。

## 调试常见问题

| 现象 | 排查 |
|---|---|
| 安装后图标只在 Quest "未知来源" 列表里 | 正常，VR-only 应用都在那。`adb shell am start -n space.vrplayer/.MainActivity` 也能起 |
| 进入沉浸空间后黑屏 | logcat `OpenXR call failed` 关键字；确认 Quest OS 已启用 OpenXR runtime（默认开） |
| 视频画面拉伸 / 上下颠倒 | 视频不是 SBS VR180。临时把 `NativeBridge.setStereoMode(StereoMode.Mono.raw)` 试一下 |
| 115 登录后仍提示未登录 | 确认 WebView 已完成 115 登录；清除 115 登录后重新进入 WebView。检查 logcat 中 `AuthWebViewActivity` 和 `DataManager115`，不要打印或提交 Cookie 内容 |
| 115 原画不可用 | 原画要求真实下载直链；如果接口返回文件过大或没有 `download_url`，只能选择 HLS 清晰度 |
| 115 原画卡住 | 查看 `VideoMetrics` 和 `PlayerSession`，检查缓冲时长和 Range 响应。下载直链签名失效时重新选择质量 |
| 控制面板射线偏 | 确认 Quest 手柄已连接并处于追踪状态；logcat 查看 `controller bindings suggested` 是否包含 Touch Plus 或 Oculus Touch profile |

## 后续工作（v0 暂未做）

- 播放过程中手动切换 HLS 清晰度（当前已支持播放前选择固定清晰度）
- 投影模式选择 UI（VR180 / VR360 / 2D 平面）
- Spatial Video / MV-HEVC 拆流（Quest 3 解码器对此格式支持有限）
