# 放映厅（BiliSync Clean · Android）

BiliSync 的安卓客户端（Clean 版），包名 `top.bilisync.clean`，应用名「放映厅」，可与原版 BiliSync 共存安装。与 iOS 端（[BiliSync-iOS](https://github.com/sky1483140308/BiliSync-iOS)）通过同一套同步协议跨端互通。

## 核心功能

- **同步放映（房主基准制）**：房主为播放进度/播放暂停的权威；新成员进房对齐房主进度后自动起播，房主未启播时成员发送 `SYNCREQPLAY` 信令请求房主统一启播，避免成员与房主互点暂停打架；支持切 P 跟随房主、粘贴换源、进度纠偏、房主解散广播 `SYNCDESTROY`。
- **B 站解析**：`view` + `playurl`（单文件 durl / DASH 分轨）、登录态 1080P、字幕轨、分 P 选集，以及 **合集（`ugc_season`）选集**（每集为独立 BV 号，按换源链路切换）。
- **夸克网盘**：Cookie 登录、多档位取链（含原文件 raw）、切 P / 换档。
- **播放内核**：`libmpv`（`MpvView` / `MPVLib`，随仓库附带 arm64-v8a / armeabi-v7a / x86 / x86_64 四 ABI 的 `.so`），支持软解/硬解切换；首页预览用 ExoPlayer。
- **弹幕与字幕**：自定义 `DanmakuView`（覆盖区域、字号精细调节、避让底部字幕，MD3 规范 Bottom Sheet）、外挂/内嵌字幕。
- **UI**：Clean 双主题（明暗跟随系统或就地切换）、底部浮层卡片（`IosSheet`）、Material Symbols Rounded 播放器图标、横屏控件自动隐藏、画中画（PiP）、横竖屏适配。

## 构建

需要 JDK 17+ 与 Android SDK（`compileSdk 37`，`minSdk 24`）。本机环境变量 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 指向 SDK 目录即可。

```bash
# 命令行离线构建（已缓存依赖时）
gradle assembleDebug --no-daemon --offline

# 或 Android Studio 打开本目录直接 Run
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。`local.properties` 含本机 SDK 绝对路径，已加入 `.gitignore`，不会提交。

## 目录结构

```
app/src/main/java/top/bilisync/
  MainActivity.kt       首页 / 房间 / 导航
  PlayerActivity.kt     播放页 / 控件 / 选集 / 设置面板
  SyncplayClient.kt     同步协议客户端（Chat 信令）
  BiliParser.kt         B 站 view/playurl/合集解析
  QuarkParser.kt        夸克网盘取链
  MpvView.kt / MPVLib.kt libmpv 封装
  IosSheet.kt / IosUi.kt / AppUi.kt / PlayerUi.kt  主题与 UI 组件
app/src/main/jniLibs/    libmpv + FFmpeg 四 ABI 动态库
```

## 跨端同步说明

安卓与 iOS 共用 Chat 通道私有信令：`\u0001SYNCREQPLAY|`（成员请求房主启播）、`\u0001SYNCDESTROY|`（房主解散房间）及直链 JSON（含分 P 与合集字段，可空以兼容旧版/iOS）。改动协议时请同步两端。

## 相关

- iOS 端：https://github.com/sky1483140308/BiliSync-iOS
