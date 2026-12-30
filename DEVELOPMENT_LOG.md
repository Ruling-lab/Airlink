# AirLink 开发历程与技术演进记录

**项目定位**：面向多终端场景（Android 手机、平板、安卓大屏及车载平板）的收发一体化低延迟无线投屏与跨设备互联软件（单 APK 同时集成发送端与接收端）。

---

## 一、核心技术架构

| 模块 | 技术选型与实现方案 | 设计目的 |
| :--- | :--- | :--- |
| **应用形态** | 单 APK 一体化架构（Kotlin + ViewBinding，minSdk 26 / targetSdk 34） | 各类安卓设备安装同一安装包，首页按需切换发送端/接收端 |
| **视频采集与编码** | `MediaProjection` + `VirtualDisplay` + `MediaCodec (H.264)` | 硬件加速采集编码，Baseline Profile 禁用 B 帧消除重排延迟 |
| **网络发现与配对** | `NetworkInterface` 多网卡探测 + ZXing 二维码生成/扫码 + IP 直连 | 兼容同局域网 Wi-Fi、设备热点与 USB 共享，支持历史 IP 记忆 |
| **视频传输与解码** | 自定义二进制帧协议 (`YCAS`) + 双线程 TCP 收包/高优先级渲染 | 紧缩缓冲区 + `TCP_NODELAY` + `IPTOS_LOWDELAY`，避免帧堆积 |
| **画面自适应渲染** | `TextureView` + GPU `Matrix` 正/逆矩阵变换 + 动态 `TYPE_RESIZE` | 随发送端横竖屏实时重建解码器与画布比例，适配任意屏幕尺寸 |
| **音频同步（可选）** | 独立 UDP 端口（视频端口 + 1）+ 48kHz `AudioPlaybackCapture` + Fast Track `AudioTrack` + 可选视频微延时 | 10ms 分块无阻塞传输、零积压追帧，配合 0–300ms 音画同步补偿消除声音滞后 |
| **反向触控（可选）** | TCP 全双工反向通道 + `AccessibilityService` 实时流式 `continueStroke` | 接收端手势与侧滑返回实时映射到发送端，支持滑动距离比例调节 |
| **云端构建与自更新** | GitHub Actions + GitHub Releases + `UpdateManager` (`FileProvider`) | 自动编译并发布 Release APK，客户端支持可选自动检查/下载更新 |

---

## 二、版本演进时间线

### v1.0.0 — 基础收发一体投屏原型
- 搭建标准 Gradle / Kotlin Android 工程结构，实现收发一体首页、多网卡（Wi-Fi / 热点）IPv4 自动枚举、二维码生成/扫码与 IP 手动直连。
- 打通 `MediaProjection` 前台服务 + `MediaCodec (H.264)` 硬件编码 + TCP 推流 + 接收端硬解渲染基础链路。

### v1.1.0 — 60FPS 超低延迟重构与参数设置页
- 编码端强制 `AVCProfileBaseline` + `KEY_MAX_B_FRAMES = 0`（禁用 B 帧重排），启用 `KEY_LATENCY = 0`、`KEY_LOW_LATENCY = 1` 与实时优先级。
- 接收端拆分为网络收包线程与高优先级独立渲染线程，消除单线程排队延迟。
- 新增 `SettingsActivity` 支持分辨率、30/60FPS、1–16Mbps 码率、关键帧间隔与端口配置；新增 `PortraitCaptureActivity` 修复扫码页被三方库锁死横屏的问题。

### v1.2.0 — 浅色清新 UI 重构与自适应图标设计
- 全套界面升级为冰蓝白画布（`#EEF3FB`）、24dp 纯白分组卡片、钴蓝胶囊按钮与开关（`#2563EB`）以及底部悬浮胶囊导航栏，重绘浅色矢量自适应桌面图标。

### v1.3.0 — 旋转缩放修复、全机型响应式排版与后台保活锁
- 接收端渲染层切换为 `TextureView` + `Matrix` 精确矩阵变换，监听布局变化与解码器裁剪尺寸，解决旋转后显示不全或缩放异常。
- 新增 `InsetsHelper` 适配刘海/挖孔屏与底部手势条，全页面采用 `ConstraintLayout (maxWidth=560dp)` 响应式居中，兼顾小屏手机与宽屏平板。
- 发送端服务新增 `PARTIAL_WAKE_LOCK`、`WIFI_MODE_FULL_LOW_LATENCY` 及 Android 14+ 默认整屏共享配置。

### v1.4.0 — 防杀后台实时体检与多品牌引导
- 新增 `KeepAliveHelper`，实时检测电池优化与通知权限，自动识别华为/荣耀、小米/HyperOS、OPPO/一加、vivo/OriginOS 等主流品牌并提供后台启动管理一键直达引导。

### v1.5.0 — 可选 Wi-Fi 音频回传与跨屏反向触控
- 新增独立通道低延迟 PCM 音频回传（`视频端口 + 1`）与基于全双工 TCP + `AccessibilityService` 的反向触控功能，均在设置页提供独立开关且默认关闭。

### v1.6.0 — 动态横竖屏无缝同步、悬浮灵动球与全接管侧滑映射
- 发送端通过 `DisplayManager.DisplayListener` 实时监听旋转并动态重配编码与 `VirtualDisplay` 分辨率，通过 `TYPE_RESIZE` 通知接收端无缝重建解码器并自动跟随旋转铺满画面。
- 移除遮挡画面的顶部信息栏，改为可拖拽吸边的半透明「悬浮灵动球」（15%–100% 不透明度可调），反控模式下接管接收端边缘侧滑返回直接映射至发送端，点击灵动球可「解冻本机」。
- 新增 `CTRL_PING / TYPE_PONG` 实时往返延迟探测（ms）与 FPS / 延迟 / 码率 / 分辨率独立显示开关。

### v1.7.0 — 实时流式连续反控、滑动阻尼调节、品牌更名与云端构建
- 协议升级为实时流式 `CTRL_TOUCH_DOWN / MOVE / UP`，发送端通过 `StrokeDescription.continueStroke()` 实现手指按下即跟手滑动，并在主线程派发、开启 `flagRetrieveInteractiveWindows` 以兼容 H5 / 混合框架应用。
- 设置页新增「反控滑动距离比例」滑块（40%–150%，默认 75%），解决大屏操控小屏时滑动距离过长的问题。
- 正式更名为 **AirLink 轻映**（包名 `com.airlink.cast`），定位升级为通用多设备投屏与互联工具，并集成 `.github/workflows/build-apk.yml` 实现 GitHub Actions 云端自动编译 Release APK。

### v1.7.1 — 超低延迟 UDP 48kHz 音频重构与音画同步补偿
- 音频采样率由 `44.1kHz` 升级为 Android 原生 HAL 频率 `48kHz`，单次采集分块压缩至 `10ms (960 B)`，避免重采样并命中 `AudioTrack` 低延迟 Fast Track。
- 独立音频通道（`视频端口 + 1`）由 TCP 重构为低延迟 UDP（附加 `[sessionId: 4B][seq: 4B]` 包头与 `IPTOS_LOWDELAY`），接收端采用非阻塞 `DatagramChannel + Selector` 每次唤醒排空网卡队列并最多仅保留最新 2 帧（20ms），彻底杜绝 Wi-Fi 重传和时钟漂移造成的声音累积滞后；重连或静音超 200ms 自动 `flush()`。
- 接收端 `CastServer` 新增可选压缩帧微延时队列（不影响 `TYPE_PONG` 与横竖屏 `TYPE_RESIZE`），并在设置页新增「音画同步补偿（视频微延时）」滑块（0–300ms，默认 0ms），用于精准对齐系统采集固有延迟或接收端蓝牙耳机延迟。

### v1.8.0 — 可选 GitHub 自动检查更新与云端自动发布 Release
- 新增 `UpdateManager` 与 `FileProvider`（`res/xml/file_paths.xml` + `REQUEST_INSTALL_PACKAGES` 权限），支持对接 GitHub Releases API (`Ruling-lab/Airlink`) 进行语义化版本对比、处理多级 CDN 重定向下载 APK 并自动检测与引导「安装未知应用」权限。
- 全程保持非强制：设置页新增「应用更新与版本」分组，提供「启动时自动检查更新」（默认开）、「查到新版本自动下载更新」（默认关）独立开关与「立即检查更新」「GitHub 发布页」按钮；弹窗支持「立即更新」「暂不更新」「忽略此版本」；主页概览卡片同步增加版本号显示与快捷「检查更新」入口。
- 升级 `app/build.gradle.kts` 与 `.github/workflows/build-apk.yml`：支持环境变量注入固定签名密钥（保证覆盖安装不报签名冲突，未配置时仍自动兼容 debug 签名），并在推送 `v*` 标签或手动勾选 `publish_release` 时自动创建 GitHub Release 并附带命名规范的 APK 文件。

---

## 三、后续多设备互联规划方向
- **局域网设备自动发现（mDNS / UDP）**：同网段设备自动出现在「附近设备」列表，一键发起投屏与互联。
- **跨设备剪贴板与文件快传**：基于现有控制通道扩展文本剪贴板同步与局域网高速文件互传。
- **多端扩展（PC / Web / iOS）**：基于统一的 `YCAS` 二进制协议，后续可扩展 Windows/macOS 接收端或轻量跨平台桌面客户端。
