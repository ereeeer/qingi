# 轻译 (Qingyi) · 从零重构的 Android 原位 AI 翻译软件

> **轻于操作，精于理解，自然于表达。**
> 固定包名：`com.qingyi.translator` · 固化正式签名指纹（SHA-256）：`DC:27:44:86:77:38:F1:02:99:00:2B:58:4A:C4:43:51:0D:BE:A5:2A:16:80:A3:E6:79:F2:2F:7A:82:FA:8E:2F`

## 一、诚实物理边界与核心同步机制

1. **非 Root Android 物理边界**：
   - 目标应用与无障碍悬浮层（`TYPE_ACCESSIBILITY_OVERLAY`）在 `SurfaceFlinger` 中分属独立进程 `BufferQueue`，运动中存在 **1–2 个 VSYNC 帧（8.3–25ms）的物理固有因果延迟**；`FLAG_SECURE` 安全窗口禁止截屏；虚拟化未加载内容需进入渲染树后再抓取翻译。
   - **彻底废除前向速度预测（`Lead = 0`）**：急停与反向滑动属于无限加速度阶跃输入，任何前向外推必然导致过冲与回弹。坚持零预测 + 单调门控，实现**静止 0 抖动、单向 0 回弹、停稳 $\le 1\text{px}$ 锁死**。
2. **四大根源同步机制**：
   - **容器刚体文档坐标系**：段落（含空闲态识别并绑定的 OCR 图文块）固定在容器文档坐标 `docBounds`，共享唯一滚动相位 `y_screen = y_doc - scrollY_container`，一次性烘焙不可变 `StaticLayout`，视口边缘与吸顶栏采用 `clipRect + clipOutRect` 精确几何挖孔裁剪，滚动中绝不重排字号。
   - **无遮挡亚像素视觉里程计 + 时间对齐环缓冲融合**：支持 Android 14+「单个应用」零自遮挡镜像与全屏共享动态遮罩剔除（Stencil Mask Exclusion），3 点抛物线亚像素插值消除慢滑阶梯抖动，512ms 历史积分环缓冲对齐异步无障碍双哨兵读数。
   - **原子显隐状态机**：`MountedBlock` 在类型层面禁止空译文挂装（0% 空白遮罩），一旦 `MOUNTED` 在滚动期间绝不退回英文（0 次中英交替闪烁）。

## 二、四层彻底解耦目录结构

- `com.qingyi.translator.model`：唯一权威不可变 `SceneState`、`ContainerTrack`、`DocumentBlock`、`MountedBlock`、`BlockLifecycle`。
- `com.qingyi.translator.capture`：`PrivacyGuard`（自动避让密码框/输入框/助记词/金融安全页）、`LanguageFilter`、`TreeExtractor`、`WindowPixelSampler`（易失内存无遮罩配色采样，零落盘）。
- `com.qingyi.translator.tracking`：`StencilVisualOdometer`（掩码剔除亚像素视觉里程计）、`MonotonicScrollFusion`（零预测时间对齐单调融合器）。
- `com.qingyi.translator.render`：`TypesettingEngine`（防横切中文排版缓存）、`OverlayView`（VSYNC 驱动，静止态 0 FPS 休眠）。
- `com.qingyi.translator.translation`：`TranslationCache`（L0 双级缓存）、`BuiltinLexicon`、`TranslationCoordinator`（ML Kit 离线 + 智能在线 16s 预算 + OpenAI 兼容自定义 AI 整屏语境合批 24s 预算）。
- `com.qingyi.translator.metrics`：`AcceptanceMetrics`（跟滚偏移、译文完整率、遮挡裁切率、翻译成功率四项硬指标采集与导出）。
- `com.qingyi.translator.ui`：极简自适应深浅色 `MainActivity` 与独立 `:benchmark` 跨进程真机跟滚试炼场 `ScrollBenchmarkActivity`。

## 三、构建与 GitHub Actions 持续交付

- GitHub Actions 工作流：`.github/workflows/android-release.yml`
  - 必需仓库 Secrets：`QINGYI_KEYSTORE_B64`、`QINGYI_KEYSTORE_PASS`、`QINGYI_KEY_ALIAS`、`QINGYI_KEY_PASS`。
  - 自动递增 `versionCode = 10000 + GITHUB_RUN_NUMBER`，每次编译自动运行单测并强制校验 `apksigner` SHA-256 指纹与 `keystore/CERT-SHA256.txt` 一致，确保每一版 APK 均可直接覆盖安装、不丢权限与设置。
