# 放映厅（BiliSync Clean）— 独立安卓版

原 BiliSync 安卓工程的**独立第二 App**：包名/图标/名称独立，可与原版共存安装，互不影响。

- 应用名：放映厅
- applicationId：`top.bilisync.clean`
- versionName：0.48-clean.1（基于原版 0.48 源码）
- 功能与原版完全一致（同步放映 / B站解析 / 夸克 / 本地播放 / 聊天），仅 UI 换肤

## 本版 UI 改动（对照《BiliSync 简洁风统一设计规范 v1.0》）
1. **双主题**：明暗双色自动跟随系统（AppUi.applyTheme，onCreate 时整组 token 切换 + 窗口/状态栏适配）
2. **Clean 色板**：暗 #0E0E10 / 卡片 #17171A→#1B1B1E→#2A2A2F / 主操作白 #F2F2F5 / 强调色 #828282 仅选中染色；亮 #F4F4F7 / 白卡 / 深墨主操作
3. **首页 Hero**："开房间"单卡
4. **历史片源改横版**：单列 16:9 缩略图卡（原双列竖版海报删除）
5. **IosUi 39 处引用全部纳入双主题**（弹层/输入/播放器共用一套调度）
6. **删除 GlassUi.kt** 死代码（-398 行）

## 构建
```
cd BiliSyncCleanApp
./gradlew assembleRelease   # 或 Android Studio 打开直接 Run
```
签名沿用原工程配置（signingConfig 未改动，如需独立签名请在 build.gradle.kts 自行添加）。

## 回滚
本目录完全独立，原工程未做任何修改；删除本目录即回滚。
