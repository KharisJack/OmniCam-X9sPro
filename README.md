# OmniCam X9s Pro (v4.0 · Real `suqi8/coui` Compose Edition)

专为 **OPPO Find X9s Pro (`PME110`, ColorOS 17 / `OplusCamera 7.006.420` / `OppoGallery2 17.31.12`)** 定制的统一 **KernelSU + LSPosed (libxposed API 102)** 相机与相册增强模块，采用开源 Jetpack Compose 组件库 **[`suqi8/coui`](https://github.com/suqi8/coui) (`io.github.suqi8.coui.kmp:coui-ui:2.1.0` + `coui-preference:2.1.0` + `coui-icons:2.1.0`)** 构建，遵循 ColorOS 17 与 **OmniCam-Muse** 二级分组导航架构，**零空开关**。

## 致谢 (Credits)
- UI 设计库：[suqi8/coui](https://github.com/suqi8/coui)（Compose Multiplatform COUI 17）
- 影像功能参考：[benbaobaoshigemi/OmniCam-Opus-Oss](https://github.com/benbaobaoshigemi/OmniCam-Opus-Oss) / [OmniCam-Muse](https://github.com/benbaobaoshigemi/OmniCam-Muse)

## 已验证核心特性
### 画质与色彩科学
- **普通模式 25MP 直出放宽（已实拍验证）**：解密本机 `oplus_camera_preview_decision_config.json` 放宽 3 个 25MP 节点（`ALGO_HR_REAR_W1X/UW/T2P8X_DAYTIME_2DOL_25M`）。夜间室内直拍实测 **`5780 × 4352 = 25.15 MP`（11.69 MB）**。
- **Muse 大师色彩科学（7 款 32³ Meishe LUT 已部署并注入全部 6 个滤镜组）**：
  - `哈苏 HNCS`、`徕卡 M9`、`松下 Neo`、`佳能 R5`、`AgX 胶片`、`Portra 400`、`50D 电影`
- **真我滤镜**：海岛 / 山野 / 城市 + **X10 滤镜**：清透 / 琥珀 / 霓虹
- **清理过时调色盘补丁**：兼容 ColorOS 17 OTA 原生调色盘支持。

### 影像模式
- **理光 GR 模式完整移植**（色彩、预览、原声快门、GR 水印）
- **真我影调模式 (`vibe`)**：已补齐 `camera_unit_config`（`vibe_mode`）、`VibeMode -> PhotoMode` 委托与 `AlgoSwitchConfig` 回退（零 `APP_MISS_FRAME`、零 `RuntimeException`）
- **POP 拍立得画框独立开关**（按预设独立记忆）
- **前置自由变焦（0.8x–4x 轮盘）**（Reno17 Pro 原生方案，零改动后置变焦动画）
- **AI 构图**（实景 + 灵感构图）
- **哈苏超清滤镜支持** (`HighPixelEffects`) 与 **XPAN 实况支持** (`XpanLivePhoto`)

### HDR 显示均衡 & 专业 / 相册增强
- 相机取景框 HDR 亮度均衡 & 相册实况/查看器 HDR 亮度均衡
- 相册编辑松手跳变修复（`HdrTransform.f/g`，实测由 `+40%` 降至 `+1.7%`）
- 专业模式 AF 峰值、分模式独立闪光/实况状态、大师/GR 独立专业参数、4K/60fps 视频滤镜解锁、前摄 POP 防崩溃、视频水印空缓冲保护、自定义水印机型、快门音效切换、快门计数
- 相册全系列水印解锁、实况 60s 导出上限 (`tjk.b() -> 60000ms`)、按文件大小排序、相册滤镜顺序同步 (`n9n0`)

## Release 文件
- `OmniCam-X9sPro-v4.0.apk`：真实 `suqi8/coui 2.1.0` Compose APK（`versionCode=5`, `versionName=4.0`，`compileOnly libxposed`）
- `OmniCam-X9sPro-KSU-Module-v4.0.zip`：KernelSU 系统资源模块（含 25MP 决策树、`vibe_mode` 流配置、7 款 Muse 色彩科学 LUT 与 GR/POP 资源）
